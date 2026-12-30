package dev.stoic.journal

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

const val HZ = 16000
const val BLOCK = HZ * 2
private const val OVERHEAD = 12 + 16
data class Span(val from: Long, val until: Long) {
    val size get() = until - from
}
data class Clip(
    val id: String, val added: Long, val samples: Long,
    val peaks: List<Int>, val speech: List<Span>, val analysisFailed: Boolean = false,
    val encodedBytes: Long = 0, val sourceId: String = ""
) {
    val originalId get() = sourceId.ifEmpty { "$id-src" }
    val pending get() = encodedBytes > 0 && peaks.isEmpty()
}
data class Entry(
    val id: String, val title: String, val added: Long, val edited: Long, val clips: List<Clip>
) {
    val compressed get() = clips.singleOrNull()?.takeIf { it.encodedBytes>0 }
    val pending get() = clips.first().pending
    val samples get() = clips.sumOf { it.samples }
    val duration get() = samples * 1000 / HZ
}

private val rng = SecureRandom()
private fun random(n: Int) = ByteArray(n).also { rng.nextBytes(it) }
fun newId(): String = UUID.randomUUID().toString()

// Every block has a fresh nonce and a tag bound to its clip and sequence number.
private fun encrypt(key: SecretKey, label: String, data: ByteArray): ByteArray {
    val iv = random(12)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
    cipher.updateAAD(label.toByteArray())
    return iv + cipher.doFinal(data)
}
private fun decrypt(key: SecretKey, label: String, data: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
    cipher.updateAAD(label.toByteArray())
    return cipher.doFinal(data, 12, data.size - 12)
}

private class PeakList(val data: ByteArray): AbstractList<Int>(), RandomAccess {
    override val size get() = data.size
    override fun get(index: Int) = data[index].toInt() and 255
}

class Vault private constructor(val dir: File, private val key: SecretKey, private val salt: ByteArray) {
    internal fun aiSeal(label:String, bytes:ByteArray) = encrypt(key,"stoic.ai.$label",bytes)
    internal fun aiOpen(label:String, bytes:ByteArray) = decrypt(key,"stoic.ai.$label",bytes)
    fun wrap(cipher: Cipher): ByteArray {
        val raw = key.encoded
        return try { cipher.doFinal(raw) } finally { raw.fill(0) }
    }
    companion object {
        fun fromBiometric(dir: File, raw: ByteArray): Pair<Vault, List<Entry>> {
            try {
                require(raw.size == 32)
                val bytes = File(dir, "index").readBytes()
                val vault = Vault(dir, SecretKeySpec(raw, "AES"), bytes.copyOfRange(0,16))
                return vault to vault.read(bytes)
            } finally { raw.fill(0) }
        }
        fun exists(dir: File) = File(dir, "index").isFile
        fun open(dir: File, password: CharArray, create: Boolean): Pair<Vault, List<Entry>> {
            val index = File(dir, "index")
            check(create != index.exists())
            val bytes = if (create) null else index.readBytes()
            val salt = bytes?.copyOfRange(0, 16) ?: random(16)
            val raw = try {
                NativeUnlock.tryKey(password, salt) ?: run {
                    val spec = PBEKeySpec(password, salt, 600000, 256)
                    try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
                    finally { spec.clearPassword() }
                }
            } finally { password.fill('\u0000') }
            val vault = Vault(dir, SecretKeySpec(raw, "AES"), salt)
            raw.fill(0)
            if (bytes == null) vault.save(emptyList())
            return vault to if (bytes == null) emptyList() else vault.read(bytes)
        }
    }
    private fun read(bytes: ByteArray): List<Entry> {
        val plain = decrypt(key, "index.1", bytes.copyOfRange(16, bytes.size))
        return DataInputStream(plain.inputStream()).use { input ->
            with(input) {
                val format = readInt()
                require(format in 1..2)
                List(readInt()) {
                    val id = readUTF()
                    val title = readUTF()
                    val added = readLong()
                    val edited = readLong()
                    val parts = List(readInt()) {
                        val clipId = readUTF()
                        val start = readLong()
                        val samples = readLong()
                        val failed = readBoolean()
                        val encoded = if (format>=2) readLong() else 0L
                        val sourceId = if (encoded>0) readUTF() else ""
                        val data = ByteArray(readInt()).also { readFully(it) }
                        val peaks = PeakList(data)
                        val speech = List(readInt()) { Span(readLong(), readLong()) }
                        Clip(clipId, start, samples, peaks, speech, failed, encoded, sourceId)
                    }
                    Entry(id, title, added, edited, parts)
                }
            }
        }
    }
    // A failed write leaves the previous index and all its recordings intact.
    fun save(entries: List<Entry>) {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            with(out) {
                writeInt(2); writeInt(entries.size)
                for (entry in entries) {
                    writeUTF(entry.id); writeUTF(entry.title)
                    writeLong(entry.added); writeLong(entry.edited)
                    writeInt(entry.clips.size)
                    for (c in entry.clips) {
                        writeUTF(c.id); writeLong(c.added); writeLong(c.samples)
                        writeBoolean(c.analysisFailed); writeLong(c.encodedBytes)
                        if(c.encodedBytes>0) writeUTF(c.sourceId)
                        writeInt(c.peaks.size)
                        if(c.peaks is PeakList) write(c.peaks.data) else write(ByteArray(c.peaks.size) { c.peaks[it].toByte() })
                        writeInt(c.speech.size)
                        c.speech.forEach { writeLong(it.from); writeLong(it.until) }
                    }
                }
            }
        }
        val temp = File(dir, "index.new")
        FileOutputStream(temp).use {
            it.write(salt); it.write(encrypt(key, "index.1", buffer.toByteArray())); it.fd.sync()
        }
        Files.move(temp.toPath(), File(dir, "index").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
    fun file(id: String) = File(dir, "$id.pcmx")
    fun append(out: OutputStream, id: String, number: Long, bytes: ByteArray) {
        out.write(encrypt(key, "$id:$number", bytes))
    }
    fun readBlock(id: String, number: Long, blockSize: Int = BLOCK): ByteArray {
        return RandomAccessFile(file(id), "r").use { f ->
            f.seek(number * (blockSize + OVERHEAD))
            val n = minOf(f.length() - f.filePointer, (blockSize + OVERHEAD).toLong()).toInt()
            require(n > OVERHEAD)
            decrypt(key, "$id:$number", ByteArray(n).also { f.readFully(it) })
        }
    }
}

// All offsets below are frames of mono 16 kHz PCM. One reversible timeline
// covers all appended clips, even if some clips contain no speech.
data class Slice(val clip: Clip, val first: Long, val length: Long, val output: Long, val original: Long)
class Timeline(val entry: Entry, val filtered: Boolean) {
    val slices = mutableListOf<Slice>()
    val markers = mutableListOf<Pair<Long,Long>>()
    var samples = 0L
        private set
    val duration get() = samples * 1000 / HZ
    init {
        var base = 0L
        for ((index,c) in entry.clips.withIndex()) {
            val spans = if (filtered && !c.analysisFailed) c.speech else listOf(Span(0,c.samples))
            if (index > 0 && spans.isNotEmpty()) markers.add(samples * 1000 / HZ to c.added)
            for (span in spans) {
                slices.add(Slice(c, span.from, span.size, samples, base + span.from))
                samples += span.size
            }
            base += c.samples
        }
    }
    fun originalAt(ms: Long): Long {
        if (ms == 0L || !filtered) return ms
        val frame = ms * HZ / 1000
        val s = slices.lastOrNull { it.output <= frame } ?: return 0
        return (s.original + (frame - s.output).coerceIn(0,s.length)) * 1000 / HZ
    }
    fun seekOriginal(ms: Long): Long {
        val frame = ms * HZ / 1000
        val s = slices.firstOrNull { it.original + it.length > frame } ?: return duration
        return (s.output + maxOf(0,frame-s.original)) * 1000 / HZ
    }
}
