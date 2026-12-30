package dev.stoic.journal

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opt-in only. No default network calls. Uses three fixed public speech samples,
 * generic titles and a fresh temporary vault. Never read the Android app's data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class PublicAudioTest {
    @Test fun publicSpeech() = runBlocking {
        val root=System.getenv("STOIC_PUBLIC_AUDIO")
        assumeTrue(root!=null)
        val names=listOf("Armstrong_Small_Step","1941_Roosevelt_speech_pearlharbor_p1","Gettysburg_by_Britton")
        val dir=Files.createTempDirectory("public-speech").toFile()
        try {
            val v=Vault.open(dir,newId().toCharArray(),true).first
            val samples=names.map { File(root,"$it.ogg.pcm").readBytes() }
            val list=samples.mapIndexed { i,raw ->
                val clip=Clip(newId(),1,raw.size/2L,emptyList(),emptyList())
                v.file(clip.id).outputStream().use { out ->
                    for(at in raw.indices step BLOCK)
                        v.append(out,clip.id,at/BLOCK.toLong(),raw.copyOfRange(at,minOf(at+BLOCK,raw.size)))
                }
                Entry(newId(),"Sample ${i+1}",i+1L,i+1L,listOf(clip))
            }
            val pipe=System.getenv("STOIC_LIVE_TEST_PIPE")
            val filesOnly=System.getenv("STOIC_FILES_CHECK")=="1"
            val connections=mutableListOf<java.net.HttpURLConnection>()
            val client=if(pipe!=null) Gemini(File(pipe).readText().trim()) { url ->
                (url.openConnection() as java.net.HttpURLConnection).also { connections.add(it) }
            } else null
            val windows=mutableListOf<ByteArray>()
            val api=object:AiApi {
                override suspend fun embedAudio(wav:ByteArray):FloatArray {
                    windows.add(wav.copyOfRange(44,wav.size))
                    return if(filesOnly || client==null) floatArrayOf(1f,1f) else client.embedAudio(wav)
                }
                override suspend fun embedText(text:String)=requireNotNull(client).embedText(text)
                override suspend fun chat(question:String,history:List<AiTurn>,tools:AiTools,update:(AiTurn)->Unit)=
                    requireNotNull(client).chat(question,history,tools,update)
            }
            val index=AiIndex(v)
            index.sync(list,api){}
            val tools=AiIndex(v).tools(list,api)
            for((i,recording) in list.withIndex()) {
                val hit=tools.find(AiFilter(title=recording.title)).single()
                val wav=tools.audio(hit)
                assertArrayEquals(samples[i].copyOf((recording.duration*32).toInt()),wav.copyOfRange(44,wav.size))
            }
            assertTrue(windows.size>=7)
            assertTrue(windows.all { it.size in 1..480000 })
            println("Verified ${windows.size} windows and three reconstructed excerpts.")
            if(client!=null && filesOnly) {
                val answer=client.chat("Find the recording by exact title Sample 3. Use listen once to hear the entire 0 to 36000 ms range. What principles are mentioned in its opening? Cite the full clip.",emptyList(),tools){}
                println("Long clip: ${answer.answer} tools ${answer.steps.map { it.label }}")
                assertTrue(answer.sources.any { it.entryId==list.last().id && it.endMs-it.startMs>30000 })
                assertTrue(connections.any { it.url.path=="/upload/v1beta/files" })
                assertTrue(connections.any { it.requestMethod=="DELETE" && it.url.path.startsWith("/v1beta/files/") })
            } else if(client!=null) {
                val queries=listOf("A giant leap for mankind on the moon","Attack on the United States in December 1941",
                    "A nation founded on liberty and equality four score and seven years ago")
                var correct=0
                for((i,q) in queries.withIndex()) {
                    val best=tools.search(q,AiFilter()).first()
                    println("Expected ${i+1} top ${best.title} at ${best.startMs}..${best.endMs}, score ${best.score}")
                    if(best.entryId==list[i].id)correct++
                }
                val answer=client.chat("What did the speaker say about a small step? Find the exact words and cite the clip.",emptyList(),tools){}
                println("Answer ${answer.answer} sources ${answer.sources.map { it.title }} tools ${answer.steps.map { it.label }}")
                assertTrue(answer.sources.any { it.entryId==list.first().id })
                assertTrue(answer.answer.contains("leap",true))
                assertEquals(3,correct)
            }
        } finally { dir.deleteRecursively() }
        Unit
    }
}
