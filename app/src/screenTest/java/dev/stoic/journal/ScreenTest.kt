package dev.stoic.journal

import android.media.MediaFormat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.Shadows.shadowOf
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w393dp-h850dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private fun capture(name:String){
        rule.waitForIdle()
        rule.runOnIdle{
            val view=rule.activity.window.decorView
            val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val dir=File("build/screenshots").apply{mkdirs()}
            File(dir,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        }
    }
    private fun compressedImport() {
        val dir=rule.activity.application.noBackupFilesDir
        val (vault,entries)=Vault.open(dir,"only-for-test".toCharArray(),false)
        // The compressed path must never instantiate the model during import.
        val data=ByteArray(SOURCE_BLOCK*2+73){(it%233).toByte()}
        val m4a=File(rule.activity.cacheDir,"Fast.m4a").apply { writeBytes(data) }
        DataSource.setFileDescriptorTransform { _,_ -> "aac-fixture" }
        m4a.inputStream().use {
            val fmt=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,44100,2)
            fmt.setLong(MediaFormat.KEY_DURATION,60_000_000L)
            ShadowMediaExtractor.addTrack(DataSource.toDataSource(it.fd),fmt,data)
        }
        val added=importAudio(rule.activity,vault,Incoming(file=m4a),entries){error("Unexpected VAD")}!!
        assertTrue(added.pending)
        assertEquals(60_000L,added.duration)
        val combined=entries+added
        assertNull(importAudio(rule.activity,vault,Incoming(file=m4a),combined){error("Unexpected VAD")})
        val (opened,saved)=Vault.open(dir,"only-for-test".toCharArray(),false)
        assertEquals(combined,saved)
        val compressed=saved.last().clips.single()
        assertFalse(opened.file(compressed.id).exists())
        OriginalSource(opened,compressed).use { audio ->
            val buf=ByteArray(150)
            assertEquals(120,audio.readAt(SOURCE_BLOCK-59L,buf,8,120))
            assertArrayEquals(data.copyOfRange(SOURCE_BLOCK-59,SOURCE_BLOCK+61),buf.copyOfRange(8,128))
            assertEquals(73,audio.readAt(SOURCE_BLOCK*2L,buf,0,150))
            assertEquals(-1,audio.readAt(audio.size,buf,0,150))
        }
        assertTrue(m4a.readBytes().contentEquals(data))
    }
    @Test fun firstRunAndLock() {
        rule.onNodeWithText("Protect your journal").assertIsDisplayed()
        capture("password")
        for(field in listOf("New password","Confirm password"))
            rule.onNodeWithContentDescription(field).performTextInput("only-for-test")
        rule.onNodeWithText("Create password").performClick()
        rule.waitUntil(20000){rule.onAllNodesWithText("Your journal is empty").fetchSemanticsNodes().isNotEmpty()}
        capture("journal")
        rule.onNodeWithContentDescription("Journal settings").performClick()
        rule.onNodeWithText("Import audio files").assertExists()
        rule.onNodeWithText("Enable fingerprint unlock").performClick()
        rule.onNodeWithText("Enable fingerprint unlock?").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Ask AI").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithText("Add API key").fetchSemanticsNodes().isNotEmpty()}
        capture("ask-ai")
        rule.onNodeWithText("Add API key").performClick()
        rule.onNodeWithText("Save key").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Gemini API key").performTextInput("synthetic-key-for-ui-only")
        rule.onNodeWithText("Save key").assertIsEnabled()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Add API key").assertExists()
        rule.onNodeWithText("Journal").performClick()
        rule.onNodeWithContentDescription("Lock journal").performClick()
        rule.onNodeWithText("Unlock journal").assertExists()
        capture("unlock")
        // Add an encrypted synthetic entry to this test's private journal.
        val dir=rule.activity.application.noBackupFilesDir
        val (vault,_) = Vault.open(dir,"only-for-test".toCharArray(),false)
        val added=System.currentTimeMillis()-45000
        val clip=Clip(newId(),added,HZ*3L,List(95){i->(1+(i*53)%74)},listOf(Span(6000,37500)))
        val extra=clip.copy(id=newId(),added=added+25000)
        val e=Entry(newId(),"Discipline",added,extra.added,listOf(clip,extra))
        for ((n,part) in e.clips.withIndex()) vault.file(part.id).outputStream().use{out->
            repeat(3){i->vault.append(out,part.id,i.toLong(),ByteArray(BLOCK){(i+n*4).toByte()})}
        }
        vault.save(listOf(e))
        val source=JournalSource(vault,Timeline(e,false))
        val buffer=ByteArray(128)
        assertEquals(128,source.readAt(44+BLOCK*3L-64,buffer,0,128))
        assertEquals(2,buffer[63].toInt())
        assertEquals(4,buffer[64].toInt())
        assertEquals(-1,source.readAt(source.size,buffer,0,128))
        val speech=JournalSource(vault,Timeline(e,true))
        assertEquals(44+31500*4L,speech.size)
        rule.onNodeWithContentDescription("Password").performTextInput("only-for-test")
        rule.onNodeWithText("Unlock journal").performClick()
        rule.waitUntil(20000){rule.onAllNodesWithText("Discipline").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("Journal settings").performClick()
        rule.onNodeWithText("Dark mode").performClick()
        rule.onNodeWithText("Close").performClick()
        capture("journal-night")
        rule.onNodeWithText("Discipline").performClick()
        rule.onNodeWithText("Extend recording").assertIsDisplayed()
        rule.onNodeWithText("Last edited on").assertDoesNotExist()
        rule.onNodeWithContentDescription("Entry options").performClick()
        rule.onNodeWithText("Added on").assertExists()
        rule.onNodeWithText("Last edited on").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        capture("player-night")
        rule.onNodeWithText("Original").performClick()
        rule.onNodeWithText("00:06").assertExists()
        val speedButton=rule.onNodeWithContentDescription("Playback speed")
        speedButton.performTouchInput{click()}
        rule.onNodeWithContentDescription("Speed arc").assertExists()
        capture("speed-arc")
        rule.onNodeWithText("1.75×").performTouchInput{click()}
        rule.onNodeWithContentDescription("Speed arc").assertDoesNotExist()
        rule.onNodeWithText("1.75×").assertExists()
        speedButton.performTouchInput{
            down(center)
            advanceEventTime(400)
            moveBy(androidx.compose.ui.geometry.Offset(0f,-height*.76f))
            up()
        }
        rule.onNodeWithContentDescription("Speed arc").assertDoesNotExist()
        rule.onNodeWithText("1.5×").assertExists()
        speedButton.performTouchInput{
            down(center)
            advanceEventTime(400)
            moveBy(androidx.compose.ui.geometry.Offset(0f,height*1.50f))
            up()
        }
        rule.onNodeWithContentDescription("Speed arc").assertDoesNotExist()
        rule.onNodeWithText("2×").assertExists()
        rule.onNodeWithContentDescription("Back to journal").performClick()
        rule.onNodeWithContentDescription("Options for Discipline").performClick()
        rule.onNodeWithText("Rename").performClick()
        rule.onNodeWithContentDescription("Entry title").performTextReplacement("Patience")
        rule.onNodeWithText("Save").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithText("Patience").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("Options for Patience").performClick()
        rule.onNodeWithText("Delete").performClick()
        rule.onNodeWithText("Delete").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithText("Your journal is empty").fetchSemanticsNodes().isNotEmpty()}
        compressedImport()
        val (v,_) = Vault.open(dir,"only-for-test".toCharArray(),false)
        val long=Clip(newId(),added,600L*HZ,List(6000){i->
            if(i%60<13) 1 else (abs(kotlin.math.sin(i*.71))*90+abs(kotlin.math.sin(i*.17))*70).toInt()
        },emptyList())
        v.save(listOf(Entry(newId(),"Morning reflection",added,added,listOf(long))))
        rule.onNodeWithContentDescription("Lock journal").performClick()
        capture("unlock-night")
        rule.onNodeWithContentDescription("Password").performTextInput("only-for-test")
        rule.onNodeWithText("Unlock journal").performClick()
        rule.waitUntil(20000){rule.onAllNodesWithText("Morning reflection").fetchSemanticsNodes().isNotEmpty()}
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(600000,0) }
        capture("journal-title")
        rule.onNodeWithText("Morning reflection").performClick()
        rule.onNodeWithContentDescription("Seek recording").performTouchInput{click(center)}
        rule.onNodeWithText("05:00").assertExists()
        rule.onNodeWithContentDescription("Scroll waveform").performTouchInput{swipeLeft()}
        rule.onNodeWithText("05:00").assertDoesNotExist()
        capture("long-night")
        rule.onNodeWithContentDescription("Back to journal").performClick()
        rule.onNodeWithContentDescription("Journal settings").performClick()
        rule.onNodeWithText("Dark mode").performClick()
        rule.onNodeWithText("Close").performClick()
        rule.onNodeWithText("Morning reflection").performClick()
        rule.onNodeWithContentDescription("Seek recording").performTouchInput{click(center)}
        capture("long-light")
        val scenario=rule.activityRule.scenario
        val model=rule.runOnIdle{ViewModelProvider(rule.activity)[JournalModel::class.java]}
        val before=model.current
        scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals(Page.PLAYER,model.page)
        assertSame(before,model.current)
        assertEquals(300000L,model.position)
        scenario.moveToState(Lifecycle.State.RESUMED)
        rule.onNodeWithText("05:00").assertExists()
        rule.onNodeWithContentDescription("Play").performClick()
        rule.waitForIdle()
        assertTrue(model.playing)
        val service=Robolectric.buildService(PlaybackService::class.java).create()
        rule.runOnIdle {
            service.get().onStartCommand(android.content.Intent(rule.activity,PlaybackService::class.java),0,1)
            assertNotNull(shadowOf(service.get()).lastForegroundNotification)
        }
        scenario.moveToState(Lifecycle.State.CREATED)
        assertTrue(model.playing)
        assertEquals(Page.PLAYER,model.page)
        assertSame(before,model.current)
        scenario.moveToState(Lifecycle.State.RESUMED)
        rule.onNodeWithText("Unlock journal").assertDoesNotExist()
        rule.runOnIdle { service.get().onTaskRemoved(null) }
        assertFalse(model.playing)
        assertNull(model.current)
        assertTrue(model.entries.isEmpty())
        rule.onNodeWithText("Unlock journal").assertExists()
        service.destroy()
    }
}
