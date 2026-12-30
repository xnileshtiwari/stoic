package dev.stoic.journal

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.*
import org.junit.Test

class MigrationTest {
    @Test fun importMetadataAndIdentity() {
        val start=LocalDateTime.of(2024,2,29,21,23,57).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(start,importedDate("Recording_20240229_212357",23))
        assertEquals(23L,importedDate("Recording_20230229_212357",23))
        assertEquals(23L,importedDate("Discipline",23))
        val bytes=ByteArray(140000){it.toByte()}
        val id=importId(bytes.inputStream())
        assertEquals(id,importId(bytes.copyOf().inputStream()))
        bytes[130000]=1
        assertNotEquals(id,importId(bytes.inputStream()))
    }

    @Test fun stereoConversionAndWrappedKeyRoundTrip() {
        val dir=Files.createTempDirectory("stoic-import").toFile()
        try {
            val password="only-for-test"
            val (vault,_)=Vault.open(dir,password.toCharArray(),true)
            val id=newId()
            val clip=vault.file(id).outputStream().use { out ->
                val pcm=PcmImport(vault,id,out)
                var frames=52920
                while(frames>0){
                    val count=minOf(1024,frames)
                    val data=ByteBuffer.allocate(count*4).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(count){ data.putShort(4800);data.putShort(-800) }
                    data.flip()
                    pcm.accept(data,44100,2,android.media.AudioFormat.ENCODING_PCM_16BIT)
                    frames-=count
                }
                pcm.finish(42)
            }
            assertEquals(19200L,clip.samples)
            assertEquals(12,clip.peaks.size)
            val e=Entry(importId("a recording".byteInputStream()),"Test",42,42,listOf(clip))
            vault.save(listOf(e))
            val key=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()
            val enc=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.ENCRYPT_MODE,key)}
            val wrapped=vault.wrap(enc)
            val dec=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,enc.iv))}
            val raw=dec.doFinal(wrapped)
            val (opened,entries)=Vault.fromBiometric(dir,raw)
            assertTrue(raw.all { it==0.toByte() })
            assertEquals(listOf(e),entries)
            val pcm=ByteBuffer.wrap(opened.readBlock(id,0)+opened.readBlock(id,1)).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(38400,pcm.remaining())
            while(pcm.hasRemaining())assertEquals(2000,pcm.short.toInt())
            assertTrue(runCatching{Vault.fromBiometric(dir,ByteArray(32))}.isFailure)
            assertEquals(entries,Vault.open(dir,password.toCharArray(),false).second)
        }finally{dir.deleteRecursively()}
    }
}
