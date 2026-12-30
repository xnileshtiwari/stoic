package dev.stoic.journal

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

data class Incoming(val file: File? = null, val uri: Uri? = null) {
    fun nameAndTime(context: Context): Pair<String, Long> {
        if(file!=null)return file.name to file.lastModified()
        val resolver=context.contentResolver
        return runCatching {
            resolver.query(requireNotNull(uri),null,null,null,null)?.use { c ->
                check(c.moveToFirst())
                val name=c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                val column=c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                name to if(column>=0)c.getLong(column) else 0L
            }
        }.getOrNull() ?: ("Recording" to 0L)
    }
    fun input(context:Context): InputStream = file?.inputStream()
        ?: requireNotNull(context.contentResolver.openInputStream(requireNotNull(uri)))
    fun setSource(context:Context,extractor:MediaExtractor) {
        if(file!=null)file.inputStream().use { extractor.setDataSource(it.fd) }
        else extractor.setDataSource(context,requireNotNull(uri),null)
    }
}

// Match only complete date-time stamps. Use the source modification date if unavailable.
fun importedDate(name:String, modified:Long):Long {
    val found=Regex("""(?<!\d)(20\d\d)[._-]?(\d\d)[._-]?(\d\d)[T _.-]?(\d\d)[:_.-]?(\d\d)[:_.-]?(\d\d)(?!\d)""").find(name)
    val date=found?.let { match ->
        runCatching {
            LocalDateTime.parse(match.groupValues.drop(1).joinToString(""),
                DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(java.time.format.ResolverStyle.STRICT))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }
    val now=System.currentTimeMillis()
    return date?.takeIf {it<=now+86400000} ?: modified.takeIf{it>0} ?: now
}

fun importId(input:InputStream):String {
    val digest=MessageDigest.getInstance("SHA-256")
    input.use {
        val buf=ByteArray(65536)
        while(true) {
            val n=it.read(buf)
            if(n<0)break
            digest.update(buf,0,n)
        }
    }
    return digest.audioId()
}

/** Downmix and integrate each output sample's time window. Fractional
 * phase carries across decoder buffers so long 44.1 kHz clips stay in sync. */
internal class Mono16 {
    private var phase=0
    private var weighted=0.0
    private var rate=0
    inline fun accept(buffer:ByteBuffer, hz:Int, channels:Int, encoding:Int, put:(Int)->Unit) {
        require(hz in 4000..384000 && channels in 1..16 && (rate==0||rate==hz))
        rate=hz
        val width=when(encoding){
            AudioFormat.ENCODING_PCM_FLOAT->4
            AudioFormat.ENCODING_PCM_16BIT->2
            AudioFormat.ENCODING_PCM_8BIT->1
            else->throw IllegalArgumentException("Unsupported PCM")
        }
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        while(buffer.remaining()>=width*channels) {
            var sum=0.0
            repeat(channels){
                sum+=when(width){
                    4->buffer.float.coerceIn(-1f,1f)*32767.0
                    2->buffer.short.toDouble()
                    else->((buffer.get().toInt() and 255)-128)*256.0
                }
            }
            var remaining=HZ
            while(remaining>0) {
                val n=minOf(hz-phase,remaining)
                weighted+=sum*n
                phase+=n
                remaining-=n
                if(phase==hz) {
                    val v=(weighted/(hz*channels)).roundToInt().coerceIn(-32768,32767)
                    put(v)
                    phase=0
                    weighted=0.0
                }
            }
        }
    }
}

class PcmImport(private val vault:Vault, private val id:String, private val output:FileOutputStream) {
    var onBlock:((ByteArray,List<Int>)->Unit)?=null
    private val block=ByteArray(BLOCK)
    private var tail=0
    private var blocks=0L
    private var peak=0
    private val peaks=mutableListOf<Int>()
    var samples=0L
        private set
    private val converter=Mono16()
    fun accept(buffer:ByteBuffer, hz:Int, channels:Int, encoding:Int) {
        converter.accept(buffer,hz,channels,encoding) { v ->
            block[tail++]=v.toByte()
            block[tail++]=(v shr 8).toByte()
            peak=maxOf(peak,abs(v))
            samples++
            if(samples%1600==0L){peaks.add((peak/128).coerceAtMost(255));peak=0}
            if(tail==BLOCK) {
                vault.append(output,id,blocks++,block)
                onBlock?.invoke(block,peaks)
                tail=0
            }
        }
    }
    fun finish(added:Long):Clip {
        check(samples>0)
        if(tail>0){
            val last=block.copyOf(tail)
            vault.append(output,id,blocks,last)
            onBlock?.invoke(last,peaks)
        }
        if(samples%1600!=0L)peaks.add((peak/128).coerceAtMost(255))
        output.fd.sync()
        return Clip(id,added,samples,peaks,emptyList())
    }
}

private fun MediaFormat.intOr(key:String,default:Int)=if(containsKey(key))getInteger(key) else default

internal interface DecoderWindow {
    val startMs: Long
    val done: Boolean
    fun add(buffer:ByteBuffer,fmt:MediaFormat,pts:Long)
}

internal fun decodeAudio(extractor:MediaExtractor,pcm:PcmImport?,checkActive:()->Unit,
                        preview:DecoderWindow?=null) {
    val track=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }
    extractor.selectTrack(track)
    val input=extractor.getTrackFormat(track)
    val mime=requireNotNull(input.getString(MediaFormat.KEY_MIME))
    val durationUs=if(input.containsKey(MediaFormat.KEY_DURATION))input.getLong(MediaFormat.KEY_DURATION) else 0L
    if(preview!=null)extractor.seekTo((preview.startMs-150).coerceAtLeast(0)*1000,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    fun push(data:ByteBuffer,fmt:MediaFormat,pts:Long) {
        if(preview!=null){preview.add(data,fmt,pts);return}
        requireNotNull(pcm)
        pcm.accept(data,fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
            fmt.intOr(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT))
    }
    if(mime==MediaFormat.MIMETYPE_AUDIO_RAW){
        val buf=ByteBuffer.allocateDirect(input.intOr(MediaFormat.KEY_MAX_INPUT_SIZE,65536).coerceIn(65536,4194304))
        while(true){
            checkActive()
            buf.clear()
            val n=extractor.readSampleData(buf,0)
            if(n<0)break
            buf.position(0);buf.limit(n);push(buf,input,extractor.sampleTime)
            if(preview?.done==true || !extractor.advance())break
        }
    } else {
        val codec=MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(input,null,null,0)
            codec.start()
            val info=MediaCodec.BufferInfo()
            var inputDone=false
            var idle=0
            while(true){
                checkActive()
                check(++idle<3000){"Decoder stalled"}
                if(!inputDone){
                    val slot=codec.dequeueInputBuffer(if(idle>1)2000L else 0L)
                    if(slot>=0) {
                        val buf=requireNotNull(codec.getInputBuffer(slot))
                        buf.clear()
                        val n=extractor.readSampleData(buf,0)
                        if(n<0){
                            inputDone=true
                            codec.queueInputBuffer(slot,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }else{
                            codec.queueInputBuffer(slot,0,n,extractor.sampleTime.coerceAtLeast(0),0)
                            extractor.advance()
                        }
                        idle=0
                    }
                }
                val slot=codec.dequeueOutputBuffer(info,if(inputDone || idle>1)2000L else 0L)
                if(slot>=0){
                    try{
                        if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                            val data=requireNotNull(codec.getOutputBuffer(slot))
                            data.position(info.offset);data.limit(info.offset+info.size)
                            push(data,codec.getOutputFormat(slot),info.presentationTimeUs)
                            if(preview?.done==true)break
                        }
                    }finally{codec.releaseOutputBuffer(slot,false)}
                    idle=0
                    if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)break
                }
            }
        } finally { codec.release() }
    }
    // Don't commit a partially decoded long recording as a successful import.
    if(pcm!=null && durationUs>2_000_000)check(pcm.samples*1_000_000/HZ+maxOf(1_000_000L,durationUs/50)>=durationUs)
}

private fun MessageDigest.audioId() = "audio-"+digest().joinToString("") { "%02x".format(it.toInt() and 255) }

// Encrypt and hash in one pass. The file is only referenced once the index commits.
fun copyEncoded(vault:Vault,id:String,input:InputStream):Pair<String,Long>{
    val hash=MessageDigest.getInstance("SHA-256")
    var length=0L
    var number=0L
    DigestInputStream(input,hash).use { src ->
        vault.file(id).outputStream().use { out ->
            val buf=ByteArray(SOURCE_BLOCK)
            while(true){
                var n=0
                while(n<buf.size){
                    val count=src.read(buf,n,buf.size-n)
                    if(count<0)break
                    check(count>0)
                    n+=count
                }
                if(n==0)break
                vault.append(out,id,number++,if(n==buf.size)buf else buf.copyOf(n))
                length+=n
                if(n<buf.size)break
            }
            check(length>0)
            out.fd.sync()
        }
    }
    return hash.audioId() to length
}

private fun MediaExtractor.encodedSamples(): Long? {
    val audio=(0 until trackCount).map { getTrackFormat(it) }.first { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }
    val mime=audio.getString(MediaFormat.KEY_MIME)
    if(mime !in listOf(MediaFormat.MIMETYPE_AUDIO_AAC,MediaFormat.MIMETYPE_AUDIO_MPEG,
                MediaFormat.MIMETYPE_AUDIO_FLAC,MediaFormat.MIMETYPE_AUDIO_OPUS,MediaFormat.MIMETYPE_AUDIO_VORBIS)
        || !audio.containsKey(MediaFormat.KEY_DURATION))return null
    val us=audio.getLong(MediaFormat.KEY_DURATION)
    if(us<=0 || us>Long.MAX_VALUE/HZ)return null
    return (us*HZ/1_000_000).coerceAtLeast(1L)
}

fun importAudio(context:Context,vault:Vault,source:Incoming,existing:List<Entry>,model:()->ByteArray): Entry? {
    val (name,mtime)=source.nameAndTime(context)
    val title=name.substringBeforeLast('.').trim().ifBlank{"Recording"}.take(220)
    val added=importedDate(title,mtime)
    val id=newId()
    val extractor=MediaExtractor()
    var committed=false
    try{
        source.setSource(context,extractor)
        val samples=extractor.encodedSamples()
        val fingerprint:String
        val clip:Clip
        if(samples!=null) {
            val (digest,length)=copyEncoded(vault,"$id-src",source.input(context))
            if(existing.any{it.id==digest})return null
            if(source.file!=null)check(length==source.file.length())
            fingerprint=digest
            clip=Clip(id,added,samples,emptyList(),emptyList(),encodedBytes=length)
        } else {
            fingerprint=importId(source.input(context))
            if(existing.any{it.id==fingerprint})return null
            clip=decodeClip(vault,extractor,id,added,model){}
        }
        val result=Entry(fingerprint,title,added,added,listOf(clip))
        vault.save(existing+result)
        committed=true
        return result
    }finally{
        extractor.release()
        if(!committed){vault.file(id).delete();vault.file("$id-src").delete()}
    }
}

private fun decodeClip(vault:Vault,extractor:MediaExtractor,id:String,added:Long,
                       model:()->ByteArray,checkActive:()->Unit):Clip {
    val clip=vault.file(id).outputStream().use { out ->
        val pcm=PcmImport(vault,id,out)
        decodeAudio(extractor,pcm,checkActive)
        pcm.finish(added)
    }
    checkActive()
    return try { clip.copy(speech=Speech.detect(model(),vault,clip,checkActive)) }
    catch(e:CancellationException){ throw e }
    catch(_:Exception){ clip.copy(analysisFailed=true) }
}

// Stream decrypted source directly into the codec. Publish readable, authenticated
// blocks from a unique file. Keep the original index untouched until completion.
fun prepareOriginal(vault:Vault,clip:Clip,model:()->ByteArray,checkActive:()->Unit):Clip =
    streamOriginal(vault,clip,model,checkActive){_,_->}

fun streamOriginal(vault:Vault,clip:Clip,model:()->ByteArray,checkActive:()->Unit,
                   publish:(Long,Clip?)->Unit):Clip {
    require(clip.pending)
    val temp=newId()
    val extractor=MediaExtractor()
    try{
        OriginalSource(vault,clip).use { source ->
            extractor.setDataSource(source)
            val detector=runCatching{Speech.Stream(model())}.getOrNull()
            detector.use { stream ->
                var failed=stream==null
                var last=0L
                val pcmClip=vault.file(temp).outputStream().use { out ->
                    val pcm=PcmImport(vault,temp,out)
                    pcm.onBlock={bytes,peaks->
                        checkActive()
                        if(!failed)try { stream!!.feed(bytes) } catch(_:Exception){ failed=true }
                        val n=pcm.samples
                        if(!failed && (n<=2L*HZ || n-last>=4L*HZ)){
                            val spans=stream!!.available()
                            val part=if(spans.isEmpty())null else Clip(temp,clip.added,n,peaks.toList(),spans)
                            publish(n,part)
                            last=n
                        }
                    }
                    decodeAudio(extractor,pcm,checkActive)
                    pcm.finish(clip.added)
                }
                checkActive()
                val spans=if(failed)emptyList() else try { stream!!.finish() }catch(_:Exception){failed=true;emptyList()}
                return pcmClip.copy(speech=spans,analysisFailed=failed,encodedBytes=clip.encodedBytes,sourceId=clip.originalId)
            }
        }
    }catch(e:Throwable){vault.file(temp).delete();throw e}
    finally{extractor.release()}
}

// Preview small sections of an imported recording without running the model or
// writing PCM to storage. Decoded timestamps anchor each bar after a random seek.
internal class PeakWindow(override val startMs:Long,val lengthMs:Long) : DecoderWindow {
    val peaks=IntArray((lengthMs/100).toInt())
    override var done=false
        private set
    override fun add(buffer:ByteBuffer,fmt:MediaFormat,pts:Long) {
        val rate=fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels=fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding=fmt.intOr(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT)
        val width=when(encoding){
            AudioFormat.ENCODING_PCM_FLOAT->4
            AudioFormat.ENCODING_PCM_16BIT->2
            AudioFormat.ENCODING_PCM_8BIT->1
            else->error("Unsupported preview encoding")
        }
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val stride=width*channels
        require(stride>0 && rate>0)
        val start=buffer.position()
        val frames=buffer.remaining()/stride
        for(i in 0 until frames step 4){
            val us=pts+i*1_000_000L/rate-startMs*1000
            if(us<0)continue
            val bar=(us/100000).toInt()
            if(bar>=peaks.size){done=true;break}
            val at=start+i*stride
            for(ch in 0 until channels){
                val offset=at+ch*width
                val value=when(width){
                    4->(abs(buffer.getFloat(offset))*255).toInt()
                    2->abs(buffer.getShort(offset).toInt())/128
                    else->abs((buffer.get(offset).toInt() and 255)-128)*2
                }
                peaks[bar]=maxOf(peaks[bar],minOf(255,value))
            }
        }
    }
}

internal fun previewPeaks(vault:Vault,clip:Clip,start:Long,length:Long,active:()->Unit):IntArray {
    val extractor=MediaExtractor()
    try{
        OriginalSource(vault,clip).use { src ->
            extractor.setDataSource(src)
            val window=PeakWindow(start,length)
            decodeAudio(extractor,null,active,window)
            return window.peaks
        }
    }finally{extractor.release()}
}
