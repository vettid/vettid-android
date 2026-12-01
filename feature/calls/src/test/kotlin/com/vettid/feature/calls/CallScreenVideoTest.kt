package com.vettid.feature.calls

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vettid.core.calls.CallDirection
import com.vettid.core.calls.CallNotice
import com.vettid.core.calls.CallPhase
import com.vettid.core.calls.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/** (C4, ANDROID-PLAN 0.1.148/0.1.149) The call screen with video: its buttons, its lines, and the screenshot hold. */
@RunWith(RobolectricTestRunner::class)
class CallScreenVideoTest {
    @get:Rule
    val rule = createComposeRule()

    private val t0 = Instant.parse("2026-12-01T10:00:00Z")

    private fun live(
        phase: CallPhase = CallPhase.ACTIVE,
        video: Boolean = false,
        videoCall: Boolean = video,
        asked: Boolean = false,
        asking: Boolean = false,
        cameraOn: Boolean = true,
        canSwitch: Boolean = true,
    ) = CallState.Live(
        "c1", CallDirection.INCOMING, phase, "01JB2Z6V9K3M4N5P6Q7R8S9T50", activeSince = t0,
        video = video, videoCall = videoCall, videoAsked = asked, askingVideo = asking, cameraOn = cameraOn,
        canSwitchCamera = canSwitch,
    )

    private fun state(call: CallState, notice: CallNotice? = null) =
        CallUiState(call = call, name = "Ada Lovelace", firstName = "Ada", notice = notice, videoCalls = true)

    /** (Owner decision a, #21358) The hold is taken when video starts and released when video is dropped. */
    @Test
    fun theScreenIsSecureWhileVideoIsOnAndOnlyThen() {
        var s by mutableStateOf(state(live()))
        lateinit var activity: Activity
        rule.setContent {
            activity = LocalActivity.current!!
            CallScreen(s, CallActions({}, {}, {}, {}, {}, {}), now = { t0 })
        }
        fun secure() = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        rule.waitForIdle()
        assertFalse("a voice call is unchanged", secure())
        s = state(live(video = true))
        rule.waitForIdle()
        assertTrue("video on: held", secure())
        s = state(live(video = false, videoCall = true))
        rule.waitForIdle()
        assertFalse("video dropped: released", secure())
    }

    @Test
    fun anIncomingVideoCallOffersVideoOrVoiceOnly() {
        val taps = mutableListOf<String>()
        rule.setContent {
            CallScreen(
                state(live(phase = CallPhase.INCOMING, videoCall = true)),
                CallActions({ taps += "voice" }, {}, {}, {}, {}, {}, onAnswerVideo = { taps += "video" }),
                now = { t0 },
            )
        }
        // Names are isolated (bidi): the rest of the line.
        rule.onNodeWithText("is video calling", substring = true).assertExists()
        rule.onNodeWithTag("call_answer_video").performClick()
        rule.onNodeWithTag("call_answer").performClick()
        assertEquals(listOf("video", "voice"), taps)
        rule.onNodeWithText("Voice only").assertExists()
    }

    @Test
    fun aVideoCallHasItsSixButtons() {
        val taps = mutableListOf<String>()
        rule.setContent {
            CallScreen(
                state(live(video = true, cameraOn = false)),
                CallActions(
                    {}, {}, { taps += "end" }, { taps += "mute" }, { taps += "speaker" }, {},
                    onVoiceOnly = { taps += "voice" }, onCamera = { taps += "camera" }, onSwitchCamera = { taps += "switch" },
                ),
                now = { t0 },
            )
        }
        for (tag in listOf("call_mute", "call_camera_toggle", "call_switch_camera", "call_voice_only", "call_hang_up")) {
            rule.onNodeWithTag(tag).performClick()
        }
        // The camera is not running: Switch camera is off.
        assertEquals(listOf("mute", "camera", "voice", "end"), taps)
        // The camera off: no self-view, and the button says so.
        assertEquals(0, rule.onAllNodesWithTagCount("call_video_self"))
        rule.onNodeWithTag("call_camera_toggle").assertContentDescription("Camera, off")
    }

    @Test
    fun theOtherSidesQuestionAndTheLines() {
        var answer: Boolean? = null
        rule.setContent {
            CallScreen(
                state(live(asked = true), notice = CallNotice.CHANGE_FAILED),
                CallActions({}, {}, {}, {}, {}, {}, onVideoOffer = { answer = it }),
                now = { t0 },
            )
        }
        rule.onNodeWithText("wants to turn on video.", substring = true).assertExists()
        rule.onNodeWithText("Couldn't change the call. It's still going.").assertExists()
        rule.onNodeWithTag("call_video_turn_on").performClick()
        assertEquals(true, answer)
    }

    @Test
    fun aVoiceCallsVideoButtonAndTheWait() {
        var asked = 0
        var s by mutableStateOf(state(live()))
        rule.setContent { CallScreen(s, CallActions({}, {}, {}, {}, {}, {}, onVideo = { asked++ }), now = { t0 }) }
        rule.onNodeWithTag("call_video").assertContentDescription("Video, off").performClick()
        assertEquals(1, asked)
        s = state(live(asking = true))
        rule.waitForIdle()
        rule.onNodeWithText("to turn on video…", substring = true).assertExists()
    }

    /** (The review) The self-view and Switch camera only while the camera runs. */
    @Test
    fun theSelfViewAndTheSwitchFollowTheRunningCamera() {
        var s by mutableStateOf(state(live(video = true).copy(cameraRunning = false)))
        var switched = 0
        rule.setContent { CallScreen(s, CallActions({}, {}, {}, {}, {}, {}, onSwitchCamera = { switched++ }), now = { t0 }) }
        assertEquals(0, rule.onAllNodesWithTagCount("call_video_self"))
        rule.onNodeWithTag("call_switch_camera").performClick()
        assertEquals(0, switched)
        s = state(live(video = true).copy(cameraRunning = true))
        rule.waitForIdle()
        assertEquals(1, rule.onAllNodesWithTagCount("call_video_self"))
        rule.onNodeWithTag("call_switch_camera").performClick()
        assertEquals(1, switched)
    }

    /** (GC #21845 item 4) Switch camera only on a phone with a camera facing each way. */
    @Test
    fun noSwitchWithOneCamera() {
        val s = state(live(video = true, canSwitch = false).copy(cameraRunning = true))
        rule.setContent { CallScreen(s, CallActions({}, {}, {}, {}, {}, {}), now = { t0 }) }
        assertEquals(0, rule.onAllNodesWithTagCount("call_switch_camera"))
        rule.onNodeWithTag("call_camera_toggle").assertExists()
    }

    /** (GC #21845 item 4) Without a usable camera: no Video in a voice call, and a video call is answered as voice. */
    @Test
    fun noVideoButtonsWithoutACamera() {
        var s by mutableStateOf(state(live()).copy(videoCalls = false))
        rule.setContent { CallScreen(s, CallActions({}, {}, {}, {}, {}, {}), now = { t0 }) }
        assertEquals(0, rule.onAllNodesWithTagCount("call_video"))
        s = state(live(phase = CallPhase.INCOMING, videoCall = true)).copy(videoCalls = false)
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTagCount("call_answer_video"))
        rule.onNodeWithTag("call_answer").assertExists()
    }

    /** (Owner decision a, GC #21846) The camera stopping shows its line. */
    @Test
    fun theCameraStoppedLine() {
        val s = state(live(video = true), CallNotice.CAMERA_STOPPED)
        rule.setContent { CallScreen(s, CallActions({}, {}, {}, {}, {}, {}), now = { t0 }) }
        rule.onNodeWithText("Your camera stopped. The call is still going.").assertExists()
    }

    /** (GC #21845 item 5) Dismissing the camera prompt only closes it: no answer, granted or refused. */
    @Test
    fun dismissingTheCameraPromptOnlyClosesIt() {
        val answered = mutableListOf<Boolean>()
        var dismissed = 0
        rule.setContent { CameraPrompt(onAnswered = { answered += it }, onDismiss = { dismissed++ }) }
        androidx.test.espresso.Espresso.pressBack()
        rule.waitForIdle()
        assertEquals(1, dismissed)
        assertTrue("never an answer", answered.isEmpty())
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertContentDescription(text: String) =
        assert(androidx.compose.ui.test.hasContentDescription(text))
}
