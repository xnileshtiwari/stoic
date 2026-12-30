package dev.stoic.journal

import android.media.*
import kotlinx.coroutines.*

/** A WAV header has a fixed duration. Feed the growing speech timeline to a
 * streaming AudioTrack instead, without restarting playback at each update. */
internal class StreamPlayer(private val vault:Vault, initial:Timeline) {
    @Volatile var timeline=initial
    @Volatile var finished=false
    @Volatile var speed=1f

    suspend fun play(attributes:AudioAttributes,startMs:Long,onPosition:(Long,Boolean)->Unit) {
        val format=AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setSampleRate(HZ).build()
        val size=maxOf(BLOCK/2,2*AudioTrack.getMinBufferSize(HZ,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT))
        val track=AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
            .setBufferSizeInBytes(size).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            var current=timeline
            var source=JournalSource(vault,current)
            val start=(startMs*HZ/1000).coerceAtMost(current.samples)
            var sent=start
            var rate=0f
            var head=0L
            var last=0L
            var stalled=false
            val packet=ByteArray(4096)
            val silence=ByteArray(4096)
            var padded=0
            track.play()
            while(true){
                currentCoroutineContext().ensureActive()
                val complete=finished
                val next=timeline
                if(next!==current){current=next;source=JournalSource(vault,current)}
                if(rate!=speed){
                    rate=speed
                    track.playbackParams=PlaybackParams().setSpeed(rate).setPitch(1f)
                }
                // Leave the trailing ramp until we know the end of this speech span.
                val end=if(complete)current.samples else (current.samples-80).coerceAtLeast(0)
                if(sent<end){
                    val n=minOf(packet.size.toLong(),(end-sent)*2).toInt()
                    check(source.readAt(44+sent*2,packet,0,n)==n)
                    val wrote=track.write(packet,0,n,AudioTrack.WRITE_NON_BLOCKING)
                    check(wrote>=0)
                    sent+=wrote/2
                } else if(complete && padded<size){
                    // Even a very short final phrase must fill the device start threshold.
                    val extra=track.write(silence,0,silence.size,AudioTrack.WRITE_NON_BLOCKING)
                    check(extra>=0)
                    padded+=extra
                }
                val low=track.playbackHeadPosition.toLong() and 0xffffffffL
                if(low<(head and 0xffffffffL))head+=1L shl 32
                head=(head and -4294967296L) or low
                val played=start+head
                if(complete && played>=end)break
                val waiting=!complete && played>=end
                if(played-last>=HZ/20 || stalled!=waiting){
                    onPosition(played*1000/HZ,waiting)
                    last=played;stalled=waiting
                }
                delay(if(waiting)40 else 12)
            }
        }finally{
            runCatching {track.pause();track.flush()}
            track.release()
        }
    }
}
