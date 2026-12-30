package dev.stoic.journal

import ai.onnxruntime.*
import java.nio.FloatBuffer
import kotlin.math.*

/** A single block is decrypted at a time. No plain audio file is created. */
class PcmReader(private val vault: Vault) {
    private var id = ""
    private var block = -1L
    private var data = ByteArray(0)
    fun copy(clip: Clip, atByte: Long, output: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val pos = atByte + done
            val index = pos / BLOCK
            if (id != clip.id || index != block) {
                data = vault.readBlock(clip.id, index)
                id = clip.id
                block = index
            }
            val from = (pos % BLOCK).toInt()
            val n = minOf(data.size - from, length - done)
            check(n > 0)
            data.copyInto(output, offset + done, from, from + n)
            done += n
        }
    }
}
fun sample(b: ByteArray, i: Int) = (b[i].toInt() and 255) or (b[i+1].toInt() shl 8)

// Silero sequence VAD uses 512 new samples plus the previous 64 per frame.
object Speech {
    /** A single recurrent session for the entire clip, including across PCM blocks.
     * Only advertise samples safely behind the model's speech/padding lookahead. */
    class Stream(model:ByteArray): AutoCloseable {
        private val env=OrtEnvironment.getEnvironment()
        private val session=OrtSession.SessionOptions().use {
            it.setIntraOpNumThreads(1)
            it.setInterOpNumThreads(1)
            env.createSession(model,it)
        }
        private val h=FloatArray(128)
        private val c=FloatArray(128)
        private val previous=FloatArray(64)
        private val pending=ByteArray(BLOCK+1024)
        private var tail=0
        private val probs=mutableListOf<Float>()
        var samples=0L
            private set
        fun feed(data:ByteArray) {
            require(data.size<=BLOCK && data.size%2==0)
            data.copyInto(pending,tail)
            tail+=data.size
            samples+=data.size/2
            process(tail/1024)
        }
        private fun process(count:Int){
            if(count==0)return
            val frames=FloatArray(576*count)
            for(j in 0 until count){
                previous.copyInto(frames,j*576)
                for(i in 0 until 512)frames[j*576+64+i]=sample(pending,j*1024+i*2)/32768f
                frames.copyInto(previous,0,j*576+512,j*576+576)
            }
            tail-=count*1024
            pending.copyInto(pending,0,count*1024,count*1024+tail)
            fun tensor(f:FloatArray,vararg shape:Long)=OnnxTensor.createTensor(env,FloatBuffer.wrap(f),shape)
            tensor(frames,count.toLong(),576).use { input ->
                tensor(h,1,1,128).use { hidden ->
                    tensor(c,1,1,128).use { cell ->
                        session.run(mapOf("input" to input,"h" to hidden,"c" to cell)).use { result ->
                            fun resultBuffer(name:String)=(result.get(name).get() as OnnxTensor).floatBuffer
                            val p=resultBuffer("speech_probs")
                            repeat(count){probs.add(p.get())}
                            resultBuffer("hn").get(h)
                            resultBuffer("cn").get(c)
                        }
                    }
                }
            }
        }
        fun available():List<Span> {
            val safe=(probs.size-20)*512L
            if(safe<=0)return emptyList()
            return segments(probs,samples).takeWhile{it.from<safe}.map{Span(it.from,minOf(it.until,safe))}
        }
        fun finish():List<Span> {
            if(tail>0){
                pending.fill(0,tail,1024)
                tail=1024
                process(1)
            }
            return segments(probs,samples)
        }
        override fun close(){session.close()}
    }
    fun detect(model:ByteArray,vault:Vault,clip:Clip,checkActive:()->Unit={}):List<Span> =
        Stream(model).use { stream ->
            var block=0L
            while(stream.samples<clip.samples){
                checkActive()
                stream.feed(vault.readBlock(clip.id,block++))
            }
            stream.finish()
        }
    fun segments(probs: List<Float>, samples: Long): List<Span> {
        val spans = mutableListOf<Span>()
        var start = -1
        var last = -1
        fun finish() {
            if (start >= 0 && last-start >= 3) {
                val a = maxOf(0L,start*512L-2240)
                val b = minOf(samples,(last+1)*512L+3040)
                if (spans.isNotEmpty() && a-spans.last().until < 2240) {
                    spans[spans.lastIndex] = Span(spans.last().from,b)
                } else spans.add(Span(a,b))
            }
            start = -1
            last = -1
        }
        for ((i,p) in probs.withIndex()) {
            if (start < 0 && p >= .5f) start = i
            if (start >= 0) {
                if (p >= .35f) last = i
                if (i-last >= 11) finish()
            }
        }
        finish()
        return spans
    }
}

/** Hann-windowed radix-2 FFT, returned as 64 logarithmic frequency bands. */
class Spectrum {
    private val real = DoubleArray(512)
    private val imag = DoubleArray(512)
    private val window = DoubleArray(512) { .5-.5*cos(2*PI*it/511) }
    private val edges = IntArray(65) { 256.0.pow(it/64.0).toInt() }
    fun analyze(input: ShortArray): FloatArray {
        for (i in 0..511) {
            val j = Integer.reverse(i) ushr 23
            real[j] = input[i]*window[i]/32768
            imag[j] = 0.0
        }
        var size = 2
        while (size <= 512) {
            val half = size/2
            for (k in 0 until half) {
                val wr = cos(2*PI*k/size)
                val wi = -sin(2*PI*k/size)
                for (i in k until 512 step size) {
                    val j=i+half
                    val a=real[j]*wr-imag[j]*wi
                    val b=real[j]*wi+imag[j]*wr
                    real[j]=real[i]-a; imag[j]=imag[i]-b
                    real[i]+=a; imag[i]+=b
                }
            }
            size*=2
        }
        return FloatArray(64) { i ->
            var power=0.0
            for (j in edges[i] until maxOf(edges[i]+1,edges[i+1]))
                power=maxOf(power,real[j]*real[j]+imag[j]*imag[j])
            ((10*log10(power/16384+1e-10)+86)/68).coerceIn(0.0,1.0).toFloat()
        }
    }
}
