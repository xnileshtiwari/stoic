package dev.stoic.journal

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import java.io.File
import org.robolectric.annotation.GraphicsMode
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w393dp-h850dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AiScreenTest {
    @get:Rule val rule=createAndroidComposeRule<MainActivity>()

    private fun capture(name:String){
        rule.waitForIdle()
        rule.runOnIdle {
            val view=rule.activity.window.decorView
            val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val dir=File("build/screenshots").apply{mkdirs()}
            File(dir,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        }
    }

    @Test fun optInSearchAndPlayback(){
        val fake=PreviewChat()
        var played:AiHit?=null
        rule.runOnUiThread {
            rule.activity.setContent {
                MaterialTheme(colorScheme=nightPalette){
                    CompositionLocalProvider(LocalTextStyle provides TextStyle(fontFamily=sans,color=ink,fontSize=15.sp)){
                        Box(Modifier.fillMaxSize().background(paper).safeDrawingPadding()){
                            AiScreen(fake){played=it}
                        }
                    }
                }
            }
        }
        capture("ai-setup-night")
        rule.onNodeWithText("Choose recordings").performClick()
        rule.onNodeWithText("Most recent · 5").assertExists()
        rule.onNodeWithText("All · 8").assertExists()
        assertFalse(fake.state.enabled)
        rule.onNodeWithText("Start indexing").performScrollTo().assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle {
            assertTrue("Consent must enable AI",fake.state.enabled)
            assertTrue("Offer the five-recording trial by default",fake.state.trial)
        }
        rule.onNodeWithContentDescription("Question").performTextInput("What did I practice?")
        rule.onNodeWithContentDescription("Send question").performClick()
        rule.onNodeWithText("Searched your journal").performClick()
        rule.onNodeWithText("Practice routines").assertExists()
        rule.onNodeWithText("Thinking summary").performClick()
        rule.onNodeWithText("Compared related passages.").assertExists()
        rule.onNodeWithText("Thinking summary").performClick()
        rule.onNodeWithText("Compared related passages.").assertDoesNotExist()
        capture("ai-chat-night")
        rule.onNodeWithContentDescription("Play source 1").performClick()
        assertEquals(fake.source,played)
        rule.onNodeWithText("Chats").performClick()
        rule.onNodeWithText("Practice").assertExists()
        rule.onNodeWithText("New chat").performClick()
        rule.onNodeWithText("Ask your journal").assertExists()
    }

    // All responses are local fixtures. No network access or journal files are used.
    private class PreviewChat:AiActions{
        override var state by mutableStateOf(AiState(ready=true,keyHint="•••• demo",count=8,
            totalMs=480000,trialMs=300000))
        val source=AiHit("clip","Afternoon",3000,18000,60000,1700000000000,1701000000000)
        override fun enable(value:Boolean){state=state.copy(enabled=value)}
        override fun startIndex(firstFive:Boolean){
            state=state.copy(trial=firstFive,progress=AiProgress(5,5,chunks=25))
        }
        override fun send(question:String){
            val turn=AiTurn(question,"You practiced chord changes on the guitar. You slowed the tempo when a transition felt uneven. [1]",listOf(
                AiStep("Thinking summary","Compared related passages.",true),
                AiStep("Searched your journal","Practice routines"),
                AiStep("Listened to 1 excerpt","Afternoon · 00:03–00:18")), listOf(source))
            state=state.copy(selected="one",threads=listOf(AiThread("one","Practice", listOf(turn))))
        }
        override fun select(id:String){state=state.copy(selected=id)}
        override fun saveKey(key:String)=error("Unexpected key change")
        override fun pauseIndex()=error("Unexpected pause")
        override fun resumeIndex()=error("Unexpected resume")
        override fun deleteIndex()=error("Unexpected deletion")
        override fun stopChat()=error("Unexpected stop")
        override fun rename(id:String,title:String)=error("Unexpected rename")
        override fun deleteChat(id:String)=error("Unexpected deletion")
        override fun dismissError()=error("Unexpected message")
    }
}
