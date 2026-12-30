package dev.stoic.journal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class AiIndexTest {
    private class FakeApi : AiApi {
        var onEmbed: (ByteArray) -> Unit = {}
        var calls = 0
        override suspend fun embedAudio(wav: ByteArray): FloatArray {
            assertEquals("RIFF", String(wav, 0, 4))
            assertEquals(wav.size - 44, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
            onEmbed(wav)
            calls++
            return floatArrayOf(10f, sample(wav, 44).toFloat() / 1000)
        }
        override suspend fun embedText(text: String) = floatArrayOf(0f, 5f)
        override suspend fun chat(question: String, history: List<AiTurn>, tools: AiTools, update: (AiTurn) -> Unit): AiTurn =
            error("Unexpected chat request")
    }

    private fun recording(vault: Vault, seconds: Int, level: Int = 1000): Clip {
        val id = newId()
        vault.file(id).outputStream().use { out ->
            repeat(seconds) { n ->
                val bytes = ByteBuffer.allocate(BLOCK).order(ByteOrder.LITTLE_ENDIAN)
                repeat(HZ) { bytes.putShort((level + n).toShort()) }
                vault.append(out, id, n.toLong(), bytes.array())
            }
        }
        return Clip(id, 100, seconds.toLong() * HZ, emptyList(), emptyList())
    }

    private fun testIndex(block: suspend (Vault, FakeApi) -> Unit) {
        val dir = Files.createTempDirectory("stoic-ai-index").toFile()
        try {
            val vault = Vault.open(dir, "only-for-tests".toCharArray(), true).first
            runBlocking { block(vault, FakeApi()) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun boundedCodecBufferDropsPrerollAndStopsAtEnd() {
        val output = ByteArray(2 * HZ + 8)
        val window = AudioWindow(HZ.toLong(), output, 4, 2 * HZ)
        // Four half-second stereo buffers, starting 500 ms before the chosen window.
        for (n in 1..4) {
            val decoded = ByteBuffer.allocate(22050 * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(22050) { decoded.putShort((n * 2000).toShort()).putShort(0) }
            decoded.flip()
            window.accept(decoded, 44100, 2, android.media.AudioFormat.ENCODING_PCM_16BIT, n * 500000L)
        }
        assertTrue(window.done)
        assertEquals(2 * HZ, window.written)
        assertEquals(0, sample(output, 2))
        assertEquals(2000, sample(output, 4))
        assertEquals(3000, sample(output, 4 + HZ))
        assertEquals(0, sample(output, 4 + 2 * HZ))
    }

    @Test fun resumePartialAfterCancellationAndIncompleteWrite() = testIndex { vault, api ->
        val clip = recording(vault, 30)
        val entry = Entry("e", "A private title", 120, 150, listOf(clip))
        val entries = listOf(entry)
        val index = AiIndex(vault)
        api.onEmbed = { if (api.calls > 0) throw CancellationException("pause") }
        val failure = runCatching { index.sync(entries, api) {} }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(AiProgress(0, 1, chunks = 1), index.progress(entries))
        val tools = index.tools(entries, api)
        val partial = tools.find(AiFilter()).single()
        assertEquals(15000L, partial.indexedUntilMs)
        assertTrue(runCatching { tools.audio(partial.copy(endMs = 16000, indexedUntilMs = 30000)) }.exceptionOrNull() is AiError)
        val file = File(vault.dir, "ai-vectors").listFiles()!!.single()
        assertFalse(file.readText().contains(entry.title))
        file.appendBytes(byteArrayOf(0, 0, 0, 55, 9, 1))
        val restored = AiIndex(vault)
        val starts = mutableListOf<Int>()
        api.onEmbed = { starts.add(sample(it, 44) - 1000) }
        restored.sync(entries, api) {}
        assertEquals(listOf(12, 24), starts)
        assertEquals(AiProgress(1, 1, chunks = 3), restored.progress(entries))
        restored.sync(entries, api) {}
        assertEquals(3, api.calls)
        val tampered = file.readBytes()
        tampered[20] = (tampered[20].toInt() xor 1).toByte()
        file.writeBytes(tampered)
        assertTrue(runCatching { AiIndex(vault).progress(entries) }.isFailure)
    }

    @Test fun speechBoundaryRenameAppendAndOriginalAudioAcrossClips() = testIndex { vault, api ->
        val clip = recording(vault, 16).copy(speech = listOf(Span(0, 14L * HZ)))
        val old = Entry("e", "Earlier", 120, 150, listOf(clip))
        val index = AiIndex(vault)
        val progress = mutableListOf<AiProgress>()
        index.sync(listOf(old), api) { progress.add(it) }
        assertEquals(AiProgress(1, 1, chunks = 2), progress.last())
        val extended = old.copy(title = "Morning Walk", clips = listOf(clip, recording(vault, 8, 20000)))
        val entries = listOf(extended)
        val tools = index.tools(entries, api)
        assertEquals(16000L, tools.find(AiFilter()).single().indexedUntilMs)
        index.sync(entries, api) {}
        assertEquals(3, api.calls)
        assertTrue(tools.find(AiFilter(title = "Earlier")).isEmpty())
        assertEquals("e", tools.find(AiFilter(title = "Morning Walk.m4a")).single().entryId)
        assertTrue(tools.find(AiFilter(before = 120)).isEmpty())
        assertTrue(tools.find(AiFilter(minDurationMs = 24001)).isEmpty())
        val hits = tools.search("walk", AiFilter("WALK", after = 120, maxDurationMs = 24000))
        assertEquals(3, hits.size)
        assertEquals(listOf(0L, 11000L, 16000L), hits.map { it.startMs }.sorted())
        assertEquals(14000L, hits.single { it.startMs == 0L }.endMs)
        val best = hits.first()
        assertEquals(16000L, best.startMs)
        assertTrue(best.score > 0.8f)
        val excerpt = tools.audio(best.copy(startMs = 15000, endMs = 17000))
        assertEquals(44 + 2 * BLOCK, excerpt.size)
        assertEquals(1015, sample(excerpt, 44))
        assertEquals(20000, sample(excerpt, 44 + BLOCK))
        index.prune(emptyList())
        assertTrue(tools.find(AiFilter()).isEmpty())
        assertTrue(runCatching { tools.audio(best) }.exceptionOrNull() is AiError)
        assertTrue(vault.file(clip.id).isFile)
    }

    @Test fun topFiveAndClearWhileEmbedding() = testIndex { vault, api ->
        val entries = (1..7).map { n ->
            Entry("e$n", "Entry $n", n.toLong(), 10, listOf(recording(vault, 1, n * 1000)))
        }
        val index = AiIndex(vault)
        index.sync(entries, api) {}
        val tools = index.tools(entries, api)
        val hits = tools.search("test", AiFilter())
        assertEquals(listOf("e7", "e6", "e5", "e4", "e3"), hits.map { it.entryId })
        index.clear()
        assertEquals(AiProgress(0, 7), index.progress(entries))
        api.onEmbed = { index.clear() }
        val failure = runCatching { index.sync(entries, api) {} }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(tools.find(AiFilter()).isEmpty())
        assertFalse(File(vault.dir, "ai-vectors").exists())
    }
}
