package dev.stoic.journal

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Offline scripted API. A test must never open a socket or use a real API key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class GeminiTest {
    private class Reply(url:URL,val payload:String,val code:Int=200):HttpURLConnection(url) {
        val bytes=ByteArrayOutputStream()
        val json get()=JSONObject(bytes.toString("UTF-8"))
        override fun getOutputStream()=bytes
        override fun getInputStream()=payload.byteInputStream()
        override fun getErrorStream()=payload.byteInputStream()
        override fun getResponseCode()=code
        override fun getHeaderField(name:String)="https://generativelanguage.googleapis.com/upload/session"
        override fun connect()=Unit
        override fun disconnect()=Unit
        override fun usingProxy()=false
    }
    private val hit=AiHit("local-only","Sunrise",0,15000,120000,1000,2000,indexedUntilMs=60000)
    private val reads=mutableListOf<AiHit>()
    private val questions=mutableListOf<String>()
    private val tools=object:AiTools {
        override suspend fun search(query:String,filter:AiFilter):List<AiHit> {
            questions.add(query)
            return if(questions.size==1) listOf(hit) else listOf(hit.copy(startMs=12000,endMs=27000))
        }
        override suspend fun find(filter:AiFilter)=listOf(hit)
        override suspend fun audio(hit:AiHit):ByteArray {
            reads.add(hit)
            return ByteArray(44+32*(hit.endMs-hit.startMs).toInt())
        }
    }
    private fun event(parts:String,stop:Boolean=true):String {
        val finish=if(stop) ""","finishReason":"STOP"""" else ""
        return """data: {"candidates":[{"content":{"role":"model","parts":[$parts]}$finish}]}"""+"\n\n"
    }
    private fun call(name:String,args:String,id:String="1")=
        """{"thoughtSignature":"opaque","functionCall":{"name":"$name","args":$args,"id":"$id"}}"""

    @Test fun embeddingUsesOneVectorSpaceAndHeaderOnlyKey()=runBlocking {
        val requests=mutableListOf<Reply>()
        val values=List(768){1}.joinToString()
        val client=Gemini("test-secret") { url ->
            Reply(url,"""{"embedding":{"values":[$values]}}""").also(requests::add)
        }
        assertEquals(768,client.embedText("test").size)
        assertEquals(768,client.embedAudio(ByteArray(100)).size)
        requests.forEach {
            assertFalse(it.url.toString().contains("test-secret"))
            assertEquals("test-secret",it.getRequestProperty("x-goog-api-key"))
            assertTrue(it.url.path.endsWith("gemini-embedding-2:embedContent"))
            assertEquals(768,it.json.getInt("outputDimensionality"))
        }
        assertTrue(requests[0].json.toString().contains("task: search result | query: test"))
        assertTrue(requests[1].json.toString().contains("inlineData"))
    }

    @Test fun toolsMergeExpandStreamAndCleanUp()=runBlocking {
        val requests=mutableListOf<Reply>()
        val responses=listOf(
            event("""{"thought":true,"text":"Looking up entries"}""",false)+
                event(call("search_journal","""{"queries":["first","second","excess"]}""")),
            event(call("listen","""{"recording":"R1","startMs":0,"endMs":100000}""","2")),
            "",
            """{"file":{"name":"files/test","state":"ACTIVE","uri":"https://generativelanguage.googleapis.com/v1beta/files/test"}}""",
            event("""{"text":"The sun "}""",false)+event("""{"text":"rose. [2] [42]"}"""),
            ""
        )
        val client=Gemini("test-secret") { url -> Reply(url,responses[requests.size]).also(requests::add) }
        val partials=mutableListOf<AiTurn>()
        val result=client.chat("Morning?",emptyList(),tools) { partials.add(it) }
        assertEquals(listOf("first","second"),questions)
        assertEquals(listOf(27000L,60000L),reads.map { it.endMs })
        assertEquals("The sun rose. [1]",result.answer)
        assertEquals(listOf(reads.last()),result.sources)
        assertEquals("Thinking",result.steps.first().label)
        assertTrue(partials.any { it.answer=="The sun " })
        assertTrue(requests[0].url.path.endsWith("gemini-4-neon:streamGenerateContent"))
        val contents=requests[1].json.getJSONArray("contents")
        val signedParts=contents.getJSONObject(1).getJSONArray("parts")
        assertTrue(signedParts.getJSONObject(0).getBoolean("thought"))
        assertEquals("opaque",signedParts.getJSONObject(1).getString("thoughtSignature"))
        assertEquals("search_journal",signedParts.getJSONObject(1).getJSONObject("functionCall").getString("name"))
        val response=contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("1",response.getString("id"))
        assertEquals(1,response.getJSONArray("parts").length())
        assertTrue(requests[4].json.toString().contains("fileData"))
        assertFalse(requests[4].json.toString().contains("local-only"))
        assertEquals("DELETE",requests.last().requestMethod)
        assertEquals("/v1beta/files/test",requests.last().url.path)
    }

    @Test fun unknownRecordingAndUntrustedProviderError()=runBlocking {
        val requests=mutableListOf<Reply>()
        val client=Gemini("test-secret") { url ->
            when(requests.size) {
                0 -> Reply(url,event(call("find_recordings","{}")))
                1 -> Reply(url,event(call("listen","""{"recording":"local-only","startMs":0,"endMs":15000}""")))
                else -> Reply(url,"PRIVATE PROVIDER RESPONSE",429)
            }.also(requests::add)
        }
        val failure=runCatching { client.chat("test",emptyList(),tools) { } }.exceptionOrNull()
        assertTrue(failure is AiError && !failure.safeMessage.contains("PRIVATE") && failure.safeMessage.contains("rate limit"))
        assertTrue(reads.isEmpty())
        assertTrue(requests.last().json.toString().contains("Invalid arguments"))
    }
}
