package dev.stoic.journal

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.FileOutputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs

class Recorder(private val vault: Vault, val parentId: String?) {
    val id = newId()
    val added = System.currentTimeMillis()
    private val stream = FileOutputStream(vault.file(id))
    // Keep inference off the capture thread. A slow device can catch up from the
    // encrypted file, so the microphone never waits on the model or an audio queue.
    private val written=Channel<Long>(Channel.CONFLATED)
    private var analysis:Deferred<List<Span>>?=null
    fun analyze(app:android.app.Application) {
        val scope=CoroutineScope(Dispatchers.IO)
        analysis=scope.async(Dispatchers.IO){
            Speech.Stream(app.assets.open("silero.onnx").use{it.readBytes()}).use { detector->
                var read=0L
                for(count in written)while(read<count){
                    ensureActive()
                    detector.feed(vault.readBlock(id,read++))
                }
                detector.finish()
            }
        }
    }
    suspend fun speech():List<Span> = requireNotNull(analysis).await()
    private var thread: Thread? = null
    private var mic: AudioRecord? = null
    private val fft = Spectrum()
    private val block = ByteArray(BLOCK)
    private val peaks = mutableListOf<Int>()
    private var tail = 0
    private var blocks = 0L
    @Volatile var samples = 0L
        private set
    @Volatile var running = false
        private set
    @Volatile var failed = false
        private set
    var closed = false
        private set
    private val spectrum = ArrayDeque<FloatArray>()
    fun graph(): List<FloatArray> = synchronized(spectrum) { spectrum.toList() }

    @SuppressLint("MissingPermission")
    fun start() {
        check(!closed && !running && !failed)
        val mono=AudioFormat.CHANNEL_IN_MONO
        val format=AudioFormat.ENCODING_PCM_16BIT
        val recorder=AudioRecord(MediaRecorder.AudioSource.MIC,HZ,mono,format,
            maxOf(AudioRecord.getMinBufferSize(HZ,mono,format)*3,8192))
        try {
            recorder.startRecording()
            check(recorder.recordingState==AudioRecord.RECORDSTATE_RECORDING)
        } catch (e: Exception) { recorder.release(); throw e }
        mic=recorder
        running=true
        thread=thread(name="Stoic microphone") {
            val data=ShortArray(512)
            try {
                while (running) {
                    val n=recorder.read(data,0,data.size)
                    if (n<=0) {
                        if (running) failed=true
                        break
                    }
                    var peak=0
                    for (i in 0 until n) {
                        val v=data[i].toInt()
                        peak=maxOf(peak,abs(v))
                        block[tail++]=v.toByte()
                        block[tail++]=(v shr 8).toByte()
                        if (tail==BLOCK) {
                            vault.append(stream,id,blocks,block)
                            blocks++
                            written.trySend(blocks)
                            tail=0
                        }
                    }
                    peaks.add((peak/128).coerceAtMost(255))
                    samples+=n
                    if(n<data.size) data.fill(0,n)
                    val frame=fft.analyze(data).copyOf(65)
                    // The 65th value is measured amplitude, independent of the color scale.
                    frame[64]=kotlin.math.sqrt(peak/32768f)
                    synchronized(spectrum) {
                        if(spectrum.size>=240) spectrum.removeFirst()
                        spectrum.addLast(frame)
                    }
                }
            } catch (_: Exception) { failed=true }
            finally { running=false }
        }
    }
    fun pause() {
        running=false
        runCatching { mic?.stop() }
        thread?.join()
        mic?.release()
        mic=null
        thread=null
    }
    fun finish(): Clip {
        pause()
        if (!closed) {
            check(!failed)
            if (tail>0) {
                vault.append(stream,id,blocks,block.copyOf(tail))
                written.trySend(blocks+1)
            }
            written.close()
            stream.fd.sync()
            stream.close()
            closed=true
        }
        return Clip(id,added,samples,peaks.toList(),emptyList())
    }
    fun discard() {
        pause()
        analysis?.cancel();written.close()
        runCatching { stream.close() }
        vault.file(id).delete()
    }
}
