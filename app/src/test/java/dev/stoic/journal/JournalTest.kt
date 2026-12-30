package dev.stoic.journal

import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.*
import kotlin.math.*

class JournalTest {
    @Test fun encryptedAudioAndIndex() {
        val dir=Files.createTempDirectory("stoic-test").toFile()
        try {
            val (vault,_) = Vault.open(dir,"passphrase-test".toCharArray(),true)
            val bytes=ByteArray(BLOCK+500){(it%113).toByte()}
            val c=Clip(newId(),45L,bytes.size/2L,listOf(3,127,255),listOf(Span(250,322)))
            vault.file(c.id).outputStream().use {
                vault.append(it,c.id,0,bytes.copyOfRange(0,BLOCK))
                vault.append(it,c.id,1,bytes.copyOfRange(BLOCK,bytes.size))
            }
            val entry=Entry("id","A private title",45,72,listOf(c))
            vault.save(listOf(entry))
            assertFalse(File(dir,"index").readText().contains(entry.title))
            assertTrue(runCatching { Vault.open(dir,"wrong password".toCharArray(),false) }.isFailure)
            val (reopened,entries)=Vault.open(dir,"passphrase-test".toCharArray(),false)
            assertEquals(listOf(entry),entries)
            val out=ByteArray(1000)
            PcmReader(reopened).copy(c,BLOCK-500L,out,0,1000)
            assertArrayEquals(bytes.takeLast(1000).toByteArray(),out)
            reopened.save(emptyList())
            assertTrue(Vault.open(dir,"passphrase-test".toCharArray(),false).second.isEmpty())
        } finally { dir.deleteRecursively() }
    }
    @Test fun speechAndExtensionClocks() {
        val clip=Clip("id",1,48000,listOf(12,45),listOf(Span(8000,24000)))
        val e=Entry("e","hello",1,2,listOf(clip,clip.copy(id="b",added=2)))
        val t=Timeline(e,true)
        assertEquals(6000L,Timeline(e,false).duration)
        assertEquals(2000L,t.duration)
        assertEquals(1000L,t.markers.single().first)
        assertEquals(1000L,t.seekOriginal(3000))
        assertEquals(3500L,t.originalAt(1000))
        assertEquals(1175L,t.seekOriginal(t.originalAt(1175)))
        assertEquals(2,Speech.segments(List(170){ if(it in 4..33||it in 85..140) .9f else .01f },170*512L).size)
    }
    @Test fun spectralPeak() {
        val spec=Spectrum().analyze(ShortArray(512){(16000*sin(2*PI*1000*it/HZ)).toInt().toShort()})
        assertTrue(spec.slice(38..42).max()>.95f)
        assertTrue(spec.take(8).max()<.3f)
    }
    @Test fun sileroInference() {
        val dir=Files.createTempDirectory("stoic-vad").toFile()
        try {
            val (vault,_) = Vault.open(dir,"temporary-pass".toCharArray(),true)
            val file = System.getenv("STOIC_VAD_FIXTURE")
            val bytes=if (file!=null) File(file).readBytes() else ByteArray(BLOCK*2)
            val c=Clip(newId(),1L,bytes.size/2L,emptyList(),emptyList())
            vault.file(c.id).outputStream().use { out ->
                for(i in bytes.indices step BLOCK) vault.append(out,c.id,(i/BLOCK).toLong(),bytes.copyOfRange(i,minOf(i+BLOCK,bytes.size)))
            }
            val speech=Speech.detect(File("src/main/assets/silero.onnx").readBytes(),vault,c)
            if (file==null) assertTrue(speech.isEmpty()) else {
                println("Speech ranges: "+speech)
                assertEquals(2,speech.size)
                assertTrue(speech.sumOf { it.size } in HZ*2L..HZ*4L)
            }
        } finally {dir.deleteRecursively()}
    }
}
