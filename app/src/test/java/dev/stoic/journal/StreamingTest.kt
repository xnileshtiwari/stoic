package dev.stoic.journal

import org.junit.Test
import org.junit.Assert.*
import java.io.File

class StreamingTest {
    @Test fun visibleRangeAndSilence(){
        val peaks=List(6000){ if(it in 3020..3039) 201 else 0 }
        val clip=Clip("x",1,600L*HZ,peaks,listOf(Span(302L*HZ,304L*HZ)))
        val entry=Entry("e","Test",1,1,listOf(clip))
        val t=Timeline(entry,false)
        assertEquals(0,windowStart(0,t.duration))
        assertEquals(295000,windowStart(300000,t.duration))
        assertEquals(590000,windowStart(t.duration,t.duration))
        assertEquals(0,t.peakAt(301900,100))
        assertEquals(201,t.peakAt(302000,100))
        assertEquals(0,t.peakAt(304000,100))
        assertEquals(201,Timeline(entry,true).peakAt(500,100))
    }
    @Test fun verticalSpeedSteps(){
        assertEquals(2,rateIndex(2,0f,36f))
        assertEquals(1,rateIndex(2,-35f,36f))
        assertEquals(3,rateIndex(2,36f,36f))
        assertEquals(0,rateIndex(2,-500f,36f))
        assertEquals(6,rateIndex(2,500f,36f))
    }
    @Test fun streamingPrefixIsStable(){
        val input=System.getenv("STOIC_VAD_FIXTURE")?.let{File(it).readBytes()} ?: ByteArray(BLOCK*4)
        val model=File("src/main/assets/silero.onnx").readBytes()
        fun analyze(step:Int):List<Span>{
            val snapshots=mutableListOf<List<Span>>()
            val result=Speech.Stream(model).use { detector->
                for(i in input.indices step step){
                    detector.feed(input.copyOfRange(i,minOf(input.size,i+step)))
                    snapshots.add(detector.available())
                }
                detector.finish()
            }
            if(result.isNotEmpty())assertTrue(snapshots.dropLast(1).any{it.isNotEmpty()})
            snapshots.forEach { spans->
                spans.forEachIndexed { i,span->
                    assertEquals(result[i].from,span.from)
                    assertTrue(span.until<=result[i].until)
                    if(i<spans.lastIndex)assertEquals(result[i],span)
                }
            }
            return result
        }
        assertEquals(analyze(BLOCK),analyze(7142))
    }
}
