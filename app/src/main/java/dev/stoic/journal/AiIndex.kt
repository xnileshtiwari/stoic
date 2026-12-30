package dev.stoic.journal

import android.media.AudioFormat
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val WINDOW_MS = 15_000L
private const val OVERLAP_MS = 3_000L
private const val MAX_AUDIO_MS = 120_000L
private const val FRAMES_PER_MS = HZ / 1000
private const val WAV_HEADER = 44

// Stable across rename, extension and Silero's conversion of a pending import to PCM.
private val Clip.indexId get() = if (encodedBytes > 0) originalId else id
private val Clip.lengthMs get() = samples * 1000 / HZ
private val audioExtension = Regex("\\.(m4a|mp3|ogg|opus|flac|wav|aac|mp4|3gp|amr|webm)$", RegexOption.IGNORE_CASE)

// Symmetric int8 quantization keeps the resident index small. The scale cancels
// out of cosine similarity. Neither original audio nor plaintext titles live here.
private data class Chunk(
    val start: Long, val end: Long, val embedded: Long, val last: Boolean, val vector: ByteArray
) {
    val norm = sqrt(vector.sumOf { it.toInt() * it }.toFloat())
    fun score(query: FloatArray, queryNorm: Float): Float {
        if (query.size != vector.size) throw AiError("Embedding size changed. Rebuild the AI index.")
        var dot = 0f
        for (i in vector.indices) dot += query[i] * vector[i]
        return (dot / (queryNorm * norm)).coerceIn(-1f, 1f)
    }
}

private fun quantize(vector: FloatArray): ByteArray {
    val max = vector.maxOfOrNull { abs(it) } ?: 0f
    if (vector.size > 4096 || !max.isFinite() || max == 0f) throw AiError("Invalid embedding from Google.")
    return ByteArray(vector.size) { (vector[it] / max * 127).roundToInt().toByte() }
}

/** Per-clip append log. Each row is authenticated with the clip ID and ordinal.
 * A crash during append leaves only an incomplete trailing row to discard. */
private class ClipLog(val file: File, private val vault: Vault) {
    val rows = mutableListOf<Chunk>()
    val complete get() = rows.lastOrNull()?.last == true
    private fun label() = "embedding2.v1.${file.name}.${rows.size}"

    init {
        if (file.exists()) RandomAccessFile(file, "rw").use { input ->
            while (input.filePointer < input.length()) {
                val at = input.filePointer
                if (input.length() - at < 4) { input.setLength(at); break }
                val size = input.readInt()
                require(size in 54..4149)
                if (input.length() - input.filePointer < size) { input.setLength(at); break }
                val data = ByteBuffer.wrap(vault.aiOpen(label(), ByteArray(size).also { input.readFully(it) }))
                val chunk = Chunk(data.long, data.long, data.long, data.get().toInt() == 1,
                    ByteArray(data.remaining()).also { data.get(it) })
                rows.add(chunk)
            }
        }
    }

    fun append(chunk: Chunk) {
        val plain = ByteBuffer.allocate(25 + chunk.vector.size)
            .putLong(chunk.start).putLong(chunk.end).putLong(chunk.embedded)
            .put(if (chunk.last) 1.toByte() else 0.toByte()).put(chunk.vector).array()
        val encrypted = vault.aiSeal(label(), plain)
        file.parentFile!!.mkdirs()
        RandomAccessFile(file, "rw").use { out ->
            val at = out.length()
            try {
                out.seek(at)
                out.writeInt(encrypted.size)
                out.write(encrypted)
                out.fd.sync()
            } catch (e: Exception) {
                out.setLength(at)
                throw e
            }
        }
        rows.add(chunk)
    }
}

class AiIndex(private val vault: Vault) : LocalIndex {
    private val directory = File(vault.dir, "ai-vectors")
    private val logs = mutableMapOf<String, ClipLog>()
    private val writer = Mutex()

    @Synchronized private fun log(clip: Clip): ClipLog = logs.getOrPut(clip.indexId) {
        require(clip.indexId.matches(Regex("[A-Za-z0-9_-]+")))
        ClipLog(File(directory, clip.indexId), vault)
    }

    @Synchronized override fun clear() {
        logs.clear()
        if (!directory.deleteRecursively()) throw AiError("Could not remove the AI index.")
    }

    @Synchronized override fun prune(entries: List<Entry>) {
        val keep = entries.flatMap { it.clips }.map { it.indexId }.toSet()
        logs.keys.retainAll(keep)
        directory.listFiles()?.filter { it.name !in keep }?.forEach {
            if (!it.delete()) throw AiError("Could not remove an old AI index.")
        }
    }

    @Synchronized override fun progress(entries: List<Entry>): AiProgress {
        val done = entries.count { entry -> entry.clips.all { log(it).complete } }
        val chunks = entries.sumOf { entry -> entry.clips.sumOf { log(it).rows.size } }
        return AiProgress(done, entries.size, chunks = chunks)
    }

    override suspend fun sync(entries: List<Entry>, api: AiApi, progress: (AiProgress) -> Unit) =
        writer.withLock {
            val context = currentCoroutineContext()
            var status = this@AiIndex.progress(entries)
            progress(status)
            for (entry in entries) {
                context.ensureActive()
                if (entry.clips.all { log(it).complete }) continue
                status = status.copy(current = entry.title)
                progress(status)
                for (clip in entry.clips) {
                    val store = log(clip)
                    while (!store.complete) {
                        context.ensureActive()
                        val start = store.rows.lastOrNull()?.let { it.end - OVERLAP_MS } ?: 0L
                        val limit = minOf(clip.lengthMs, start + WINDOW_MS)
                        val audio = readWav(vault, listOf(clip), start, limit) { context.ensureActive() }
                        val end = if (limit == clip.lengthMs) limit else splitAtPause(audio, start, limit, clip)
                        val wav = if (end == limit) audio else audio.copyOf(wavSize(end - start)).withHeader()
                        context.ensureActive()
                        val result = try { api.embedAudio(wav) } finally {
                            wav.fill(0)
                            if (audio !== wav) audio.fill(0)
                        }
                        context.ensureActive()
                        val chunk = Chunk(start, end, System.currentTimeMillis(), end == clip.lengthMs, quantize(result))
                        synchronized(this@AiIndex) {
                            context.ensureActive()
                            if (logs[clip.indexId] !== store) throw CancellationException("Index was removed")
                            store.append(chunk)
                        }
                        status = status.copy(chunks = status.chunks + 1)
                        progress(status)
                    }
                }
                status = status.copy(done = status.done + 1, current = "")
                progress(status)
            }
        }

    private data class Part(val base: Long, val rows: List<Chunk>)
    private data class Indexed(val entry: Entry, val parts: List<Part>, val limit: Long) {
        fun hit(chunk: Chunk, start: Long, end: Long, score: Float = 0f) =
            AiHit(entry.id, entry.title, start, end, entry.duration, entry.added, chunk.embedded, score, limit)
    }

    // Snapshot only contiguous, already committed audio. Never trust the title,
    // duration or indexedUntilMs sent back by a tool call for access control.
    @Synchronized private fun indexed(entry: Entry): Indexed? {
        val parts = mutableListOf<Part>()
        var frames = 0L
        var limit = 0L
        for (clip in entry.clips) {
            val store = log(clip)
            if (store.rows.isEmpty()) break
            val base = frames / FRAMES_PER_MS
            parts.add(Part(base, store.rows.toList()))
            frames += clip.samples
            if (!store.complete) {
                limit = base + store.rows.last().end
                break
            }
            limit = frames / FRAMES_PER_MS
        }
        return if (limit > 0) Indexed(entry, parts, limit.coerceAtMost(entry.duration)) else null
    }

    override fun tools(entries: List<Entry>, api: AiApi): AiTools = object : AiTools {
        private fun matches(filter: AiFilter): Sequence<Indexed> {
            // Import strips the original audio extension when it sets the title.
            val title = filter.title.trim()
            val stem = title.replace(audioExtension, "").ifBlank { title }
            return entries.asSequence().filter {
                it.title.contains(stem, ignoreCase = true) &&
                    it.added >= (filter.after ?: Long.MIN_VALUE) && it.added < (filter.before ?: Long.MAX_VALUE) &&
                    it.duration >= (filter.minDurationMs ?: 0L) && it.duration <= (filter.maxDurationMs ?: Long.MAX_VALUE)
            }.mapNotNull { indexed(it) }
        }

        override suspend fun find(filter: AiFilter): List<AiHit> = matches(filter)
            .sortedByDescending { it.entry.added }.map { it.hit(it.parts.last().rows.last(), 0, it.limit) }.toList()

        override suspend fun search(query: String, filter: AiFilter): List<AiHit> {
            val candidates = matches(filter).toList()
            if (query.isBlank() || candidates.isEmpty()) return emptyList()
            val vector = api.embedText(query)
            val norm = sqrt(vector.sumOf { it.toDouble() * it }).toFloat()
            if (norm <= 0 || !norm.isFinite()) throw AiError("Invalid search embedding from Google.")
            val best = PriorityQueue<AiHit>(compareBy { it.score })
            for (recording in candidates) {
                currentCoroutineContext().ensureActive()
                for (part in recording.parts) for (row in part.rows) {
                    val score = row.score(vector, norm)
                    if (best.size == 5 && score <= best.peek()!!.score) continue
                    val start = part.base + row.start
                    val end = minOf(recording.limit, part.base + row.end)
                    if (end <= start) continue
                    if (best.size == 5) best.poll()
                    best.add(recording.hit(row, start, end, score))
                }
            }
            return best.sortedByDescending { it.score }
        }

        override suspend fun audio(hit: AiHit): ByteArray {
            val context = currentCoroutineContext()
            val recording = entries.firstOrNull { it.id == hit.entryId }?.let { indexed(it) }
                ?: throw AiError("This recording is no longer indexed.")
            if (hit.startMs < 0 || hit.endMs <= hit.startMs || hit.endMs > recording.limit ||
                hit.endMs - hit.startMs > MAX_AUDIO_MS)
                throw AiError("The requested excerpt is outside the indexed audio.")
            return readWav(vault, recording.entry.clips, hit.startMs, hit.endMs) { context.ensureActive() }
        }
    }
}

// End near a speech boundary when one is known. Pending imports have no VAD
// metadata yet, so look for a quiet 300 ms interval close to the target instead.
private fun splitAtPause(wav: ByteArray, start: Long, limit: Long, clip: Clip): Long {
    val span = clip.speech.lastOrNull { it.until / FRAMES_PER_MS <= limit }
    if (span != null && span.until / FRAMES_PER_MS >= limit - 1500) return span.until / FRAMES_PER_MS
    if (clip.speech.isNotEmpty()) return limit
    var quiet = 0
    for (step in 0 until 17) {
        val at = WAV_HEADER + ((limit - start - (step + 1) * 100) * FRAMES_PER_MS * 2).toInt()
        var peak = 0
        for (i in at until at + FRAMES_PER_MS * 200 step 2) peak = maxOf(peak, abs(sample(wav, i)))
        quiet = if (peak < 180) quiet + 1 else 0
        if (quiet == 3) return limit - (step - 2) * 100L
    }
    return limit
}

private fun wavSize(ms: Long) = WAV_HEADER + (ms * FRAMES_PER_MS * 2).toInt()

private fun ByteArray.withHeader(): ByteArray {
    ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(size - 8); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(1); putInt(HZ); putInt(HZ * 2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(size - WAV_HEADER)
    }
    return this
}

private fun readWav(vault: Vault, clips: List<Clip>, start: Long, end: Long, active: () -> Unit): ByteArray {
    require(start >= 0 && end - start in 1..MAX_AUDIO_MS)
    val output = ByteArray(wavSize(end - start)).withHeader()
    val reader = PcmReader(vault)
    var base = 0L
    for (clip in clips) {
        active()
        val from = maxOf(0L, start * FRAMES_PER_MS - base)
        val to = minOf(clip.samples, end * FRAMES_PER_MS - base)
        if (to > from) {
            val offset = WAV_HEADER + ((base + from - start * FRAMES_PER_MS) * 2).toInt()
            val length = ((to - from) * 2).toInt()
            if (clip.pending) {
                val window = AudioWindow(from, output, offset, length)
                OriginalSource(vault, clip).use { source ->
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(source)
                        decodeAudio(extractor, null, active, window)
                    } finally { extractor.release() }
                }
                if (window.written == 0 || length - window.written > BLOCK)
                    throw AiError("Unable to decode this part of the recording.")
            } else reader.copy(clip, from * 2, output, offset, length)
        }
        base += clip.samples
        if (base >= end * FRAMES_PER_MS) break
    }
    return output
}

// Seek near the requested interval, drop codec pre-roll and downmix at the
// normal import rate. No temporary files or full-recording decode are needed.
internal class AudioWindow(
    private val first: Long, private val output: ByteArray, private val offset: Int, private val length: Int
) : DecoderWindow {
    override val startMs = first / FRAMES_PER_MS
    private val converter = Mono16()
    var written = 0
        private set
    override val done get() = written >= length

    override fun add(buffer: ByteBuffer, fmt: MediaFormat, pts: Long) {
        val rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            else AudioFormat.ENCODING_PCM_16BIT
        accept(buffer, rate, channels, encoding, pts)
    }

    internal fun accept(buffer: ByteBuffer, rate: Int, channels: Int, encoding: Int, pts: Long) {
        var frame = pts * HZ / 1_000_000L
        converter.accept(buffer, rate, channels, encoding) { sample ->
            if (frame++ >= first && !done) {
                output[offset + written++] = sample.toByte()
                output[offset + written++] = (sample shr 8).toByte()
            }
        }
    }
}
