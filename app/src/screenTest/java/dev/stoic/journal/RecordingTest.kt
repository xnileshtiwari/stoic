package dev.stoic.journal

import android.Manifest
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAudioRecord
import java.io.File
import android.graphics.Bitmap
import android.graphics.Canvas
import kotlin.math.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w393dp-h850dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecordingTest {
    @get:Rule val rule=createAndroidComposeRule<MainActivity>()

    @Test fun recordAcrossScreenLock() {
        val app=rule.activity.application
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS)
        ShadowAudioRecord.setSource(object:ShadowAudioRecord.AudioRecordSource {
            var frame=0
            override fun readInShortArray(data:ShortArray,offset:Int,size:Int,blocking:Boolean):Int{
                Thread.sleep(5)
                val volume=if(frame%58<13)0.0 else (0.5+0.4*sin(frame*.4))*15000
                for(i in 0 until size)data[offset+i]=(volume*sin(i*(.05+.04*sin(frame*.25)))).toInt().toShort()
                frame++
                return size
            }
        })
        val model=rule.runOnIdle{ViewModelProvider(rule.activity)[JournalModel::class.java]}
        for(field in listOf("New password","Confirm password"))
            rule.onNodeWithContentDescription(field).performTextInput("test-password")
        rule.onNodeWithText("Create password").performClick()
        rule.waitUntil(20000){rule.onAllNodesWithText("Your journal is empty").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithContentDescription("Record new entry").performClick()
        val capture=requireNotNull(RecordingService.active)
        val service=Robolectric.buildService(RecordingService::class.java).create()
        try{
            rule.runOnIdle{
                service.get().onStartCommand(Intent(app,RecordingService::class.java),0,1)
                assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,service.get().foregroundServiceType)
                assertNotNull(shadowOf(service.get()).lastForegroundNotification)
            }
            rule.waitUntil(12000){capture.samples>HZ*8}
            shadowOf(android.os.Looper.getMainLooper()).idleFor(150,java.util.concurrent.TimeUnit.MILLISECONDS)
            rule.mainClock.advanceTimeBy(140)
            assertTrue(model.graph.size>=230)
            rule.waitForIdle()
            rule.runOnIdle{
                val view=rule.activity.window.decorView
                val bmp=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bmp))
                val dir=File("build/screenshots").apply{mkdirs()}
                File(dir,"recording.png").outputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it)}
            }
            val scenario=rule.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            assertEquals(Page.RECORD,model.page)
            assertSame(capture,model.recorder)
            val atLock=capture.samples
            rule.waitUntil(8000){capture.samples>=atLock+HZ}
            assertTrue(capture.running)
            scenario.moveToState(Lifecycle.State.RESUMED)
            rule.onNodeWithText("Unlock journal").assertDoesNotExist()
            rule.onNodeWithText("Pause").assertExists()
            rule.onNodeWithContentDescription("Pause").performClick()
            assertNull(RecordingService.active)
            assertFalse(capture.running)
            service.destroy()
            val stopped=capture.samples
            assertTrue(stopped>atLock)
            rule.onNodeWithContentDescription("Resume").performClick()
            rule.waitUntil(8000){capture.samples>=stopped+HZ}
            rule.onNodeWithContentDescription("Save").performClick()
            assertFalse(capture.running)
            assertNull(RecordingService.active)
            rule.runOnIdle{model.saveRecording("Screen off test")}
            rule.waitUntil(30000){rule.onAllNodesWithText("Extend recording").fetchSemanticsNodes().isNotEmpty()}
            val (vault,entries)=Vault.open(app.noBackupFilesDir,"test-password".toCharArray(),false)
            val saved=entries.single().clips.single()
            assertEquals(capture.samples,saved.samples)
            assertFalse(saved.analysisFailed)
            assertTrue(vault.readBlock(saved.id,atLock/HZ+1).isNotEmpty())
        }finally{
            RecordingService.active?.let{RecordingService.end(app,it)}
            ShadowAudioRecord.clearSource()
        }
    }
}
