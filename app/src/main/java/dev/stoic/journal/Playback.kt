package dev.stoic.journal

import android.media.MediaDataSource
import java.nio.ByteBuffer
import java.nio.ByteOrder

// A seekable virtual WAV streams just the selected spans from encrypted blocks.
class JournalSource(vault: Vault, private val timeline: Timeline) : MediaDataSource() {
    private val reader = PcmReader(vault)
    private val bytes = timeline.samples * 2
    private val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt((bytes+36).toInt())
        put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
        putInt(HZ); putInt(HZ*2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(bytes.toInt())
    }.array()
    override fun getSize() = bytes + 44
    override fun close() = Unit
    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position >= getSize()) return -1
        var done=0
        if (position < 44) {
            done=minOf(44-position.toInt(),size)
            header.copyInto(buffer,offset,position.toInt(),position.toInt()+done)
        }
        while (done < size && position+done < getSize()) {
            val pos = position + done - 44
            val index = timeline.slices.binarySearchBy(pos/2) { it.output }
            val s = timeline.slices[if (index<0) -index-2 else index]
            val relative = pos-s.output*2
            val n = minOf(s.length*2-relative,(size-done).toLong()).toInt()
            reader.copy(s.clip, s.first*2+relative, buffer,offset+done,n)
            if (timeline.filtered && relative % 2 == 0L) {
                for (i in 0 until n-1 step 2) {
                    val at = (relative+i)/2
                    val ramp = minOf(at,s.length-1-at)
                    if (ramp < 80) {
                        val dest=offset+done+i
                        val scaled=sample(buffer,dest)*ramp/80
                        buffer[dest]=scaled.toByte(); buffer[dest+1]=(scaled.toInt() shr 8).toByte()
                    }
                }
            }
            done+=n
        }
        return done
    }
}

// The platform player and extractor can seek in the encrypted original without
// creating a plaintext temporary file or decoding the whole recording first.
const val SOURCE_BLOCK = 256 * 1024
class OriginalSource(private val vault:Vault,private val clip:Clip): MediaDataSource() {
    private var index = -1L
    private var block = ByteArray(0)
    override fun getSize() = clip.encodedBytes
    @Synchronized override fun close() { block.fill(0); index=-1L }
    @Synchronized override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int {
        if(size==0)return 0
        if(position<0 || position>=clip.encodedBytes)return -1
        val limit=minOf(size.toLong(),clip.encodedBytes-position).toInt()
        var copied=0
        while(copied<limit){
            val pos=position+copied
            val number=pos/SOURCE_BLOCK
            if(index!=number) {
                block=vault.readBlock(clip.originalId,number,SOURCE_BLOCK)
                index=number
            }
            val start=(pos%SOURCE_BLOCK).toInt()
            val n=minOf(limit-copied,block.size-start)
            if(n<=0)throw java.io.IOException("Incomplete audio block")
            block.copyInto(buffer,offset+copied,start,start+n)
            copied+=n
        }
        return copied
    }
}
