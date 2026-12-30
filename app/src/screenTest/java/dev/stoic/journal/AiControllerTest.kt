package dev.stoic.journal

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class AiControllerTest {
    private fun until(condition:()->Boolean) {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if(condition())return
            Thread.sleep(10)
        }
        fail("Controller did not reach the requested state")
    }
    @Test fun pausingReplacingKeyAndLockCancelInflightRequests() {
        val dir=Files.createTempDirectory("ai-cancel-test").toFile()
        val started=AtomicInteger()
        val cancelled=AtomicInteger()
        val api=object:AiApi {
            override suspend fun embedAudio(wav:ByteArray):FloatArray {
                started.incrementAndGet()
                try { awaitCancellation() } finally { cancelled.incrementAndGet() }
            }
            override suspend fun embedText(text:String):FloatArray=error("Unexpected text")
            override suspend fun chat(question:String,history:List<AiTurn>,tools:AiTools,update:(AiTurn)->Unit):AiTurn=error("Unexpected chat")
        }
        try {
            val vault=Vault.open(dir,"only-for-test".toCharArray(),true).first
            val clip=Clip(newId(),1,HZ.toLong(),emptyList(),emptyList())
            vault.file(clip.id).outputStream().use {vault.append(it,clip.id,0,ByteArray(BLOCK))}
            val c=AiController(null,vault,listOf(Entry(newId(),"test",1,1,listOf(clip))),{api})
            until { c.state.ready }
            c.saveKey("synthetic-credential-one")
            c.enable(true)
            c.startIndex(false)
            until { started.get()==1 }
            c.pauseIndex()
            until { cancelled.get()==1 }
            c.resumeIndex()
            until { started.get()==2 }
            c.saveKey("synthetic-credential-two")
            until { cancelled.get()==2 }
            assertFalse(c.state.enabled)
            c.enable(true)
            c.resumeIndex()
            until { started.get()==3 }
            c.close()
            until { cancelled.get()==3 }
            assertFalse(c.state.ready)
            runBlocking { withContext(AiStore.lane){ assertEquals("synthetic-credential-two",AiStore(vault).settings().key) } }
        } finally { dir.deleteRecursively() }
    }

    @Test fun consentBoundariesHistoryAndLock() {
        val dir=Files.createTempDirectory("ai-session-test").toFile()
        val calls=AtomicInteger()
        val api=object:AiApi {
            override suspend fun embedAudio(wav:ByteArray):FloatArray {
                calls.incrementAndGet()
                return floatArrayOf(.5f,.75f)
            }
            override suspend fun embedText(text:String)=floatArrayOf(.5f,.75f)
            override suspend fun chat(question:String,history:List<AiTurn>,tools:AiTools,update:(AiTurn)->Unit):AiTurn {
                val found=tools.find(AiFilter())
                check(found.size==5 && found.all { it.durationMs==1000L })
                return AiTurn(question,"Audio [1]",listOf(AiStep("Found","Details")),listOf(found.first()))
            }
        }
        try {
            val vault=Vault.open(dir,"only-for-test".toCharArray(),true).first
            fun entry(n:Int):Entry {
                val clip=Clip(newId(),1,HZ.toLong(),emptyList(),emptyList())
                vault.file(clip.id).outputStream().use {vault.append(it,clip.id,0,ByteArray(BLOCK))}
                return Entry(newId(),"Item $n",n.toLong(),1,listOf(clip))
            }
            val rows=(1..7).map(::entry)
            val c=AiController(null,vault,rows,{api})
            until { c.state.ready }
            c.saveKey("synthetic-test-credential")
            c.enable(true)
            assertEquals(0,calls.get())
            c.startIndex(true)
            until { c.state.progress.done==5 && !c.state.indexing }
            assertEquals(5,calls.get())
            c.close()
            val newer=rows.dropLast(1)+rows.last().copy(clips=rows.last().clips+entry(9).clips)+entry(8)
            val restored=AiController(null,vault,newer,{api})
            until { restored.state.ready && restored.state.progress.done==5 }
            restored.send("A very private test question")
            until { !restored.state.busy }
            assertEquals("",restored.state.error)
            assertEquals(5,calls.get())
            val thread=restored.state.threads.single()
            assertEquals(rows.last().id,thread.turns.single().sources.first().entryId)
            restored.rename(thread.id,"My own name")
            restored.close()
            runBlocking { withContext(AiStore.lane) {
                val store=AiStore(vault)
                assertEquals(thread.copy(title="My own name"),store.history().single())
                assertEquals(5,store.settings().trial.size)
            } }
            assertFalse(dir.listFiles()!!.filter { it.isFile }.any {
                val raw=it.readText()
                "synthetic-test-credential" in raw || "private test question" in raw || "My own name" in raw
            })
            val full=AiController(null,vault,newer,{api})
            until { full.state.ready }
            full.startIndex(false)
            until { full.state.progress.done==8 && !full.state.indexing }
            assertEquals(9,calls.get())
            full.pauseIndex()
            full.changed(newer+entry(10))
            until { full.state.progress.total==9 }
            assertEquals(9,calls.get())
            full.resumeIndex()
            until { full.state.progress.done==9 }
            assertEquals(10,calls.get())
            full.deleteChat(thread.id)
            full.deleteIndex()
            full.saveKey("")
            full.close()
            runBlocking { withContext(AiStore.lane) {
                assertTrue(AiStore(vault).history().isEmpty())
                assertEquals("",AiStore(vault).settings().key)
                assertEquals(0,AiIndex(vault).progress(newer).chunks)
            } }
        } finally {dir.deleteRecursively()}
    }
}
