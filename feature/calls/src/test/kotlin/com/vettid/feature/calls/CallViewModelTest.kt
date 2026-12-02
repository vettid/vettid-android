package com.vettid.feature.calls

import com.vettid.core.calls.AudioRoute
import com.vettid.core.calls.AudioState
import com.vettid.core.calls.CallDirection
import com.vettid.core.calls.CallLine
import com.vettid.core.calls.CallPhase
import com.vettid.core.calls.CallScreenCalls
import com.vettid.core.calls.CallState
import com.vettid.core.calls.CameraRequest
import com.vettid.core.calls.CameraUse
import com.vettid.core.calls.MicrophoneRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** (GC #21900 item 5) The call screen's view model on its own: what it sends, and what it leaves alone. */
@OptIn(ExperimentalCoroutinesApi::class)
class CallViewModelTest {
    private class Calls : CallScreenCalls {
        override val state = MutableStateFlow<CallState>(CallState.Idle)
        override val audioState = MutableStateFlow(AudioState())
        override val microphoneNeeded = MutableSharedFlow<MicrophoneRequest>(extraBufferCapacity = 4)
        override val cameraNeeded = MutableSharedFlow<CameraRequest>(extraBufferCapacity = 4)
        override val notices = MutableSharedFlow<CallLine>(extraBufferCapacity = 4)
        override val videoCalls = true
        val sent = mutableListOf<String>()

        override fun call(connectionId: String) { sent += "call($connectionId)" }
        override fun callVideo(connectionId: String) { sent += "callVideo($connectionId)" }
        override fun answer(withVideo: Boolean) { sent += "answer($withVideo)" }
        override fun decline() { sent += "decline" }
        override fun hangUp() { sent += "hangUp" }
        override fun dismiss() { sent += "dismiss" }
        override fun setVideo(on: Boolean) { sent += "setVideo($on)" }
        override fun answerVideoOffer(accept: Boolean) { sent += "answerVideoOffer($accept)" }
        override fun setCameraOn(on: Boolean) { sent += "setCameraOn($on)" }
        override fun switchCamera() { sent += "switchCamera" }
        override fun cameraAnswered(request: CameraRequest, granted: Boolean) { sent += "cameraAnswered(${request.use}, $granted)" }
        override fun setMuted(muted: Boolean) { sent += "setMuted($muted)" }
        override fun setRoute(route: AudioRoute) { sent += "setRoute($route)" }
        override fun tapped(what: String) = Unit
        override fun screenName(connectionId: String): String? = "Ada Lovelace"
        override fun screenFirstName(connectionId: String): String? = "Ada"
    }

    private val calls = Calls()

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    private fun ringing(callId: String, phase: CallPhase = CallPhase.INCOMING) =
        CallState.Live("c1", CallDirection.INCOMING, phase, callId = callId, videoCall = true)

    /** (M22) Dismissing the camera prompt for an answer or an accept sends nothing at all. */
    @Test
    fun dismissingTheCameraPromptSendsNothing() {
        for ((use, phase) in listOf(CameraUse.ANSWER to CallPhase.INCOMING, CameraUse.ACCEPT to CallPhase.ACTIVE)) {
            calls.sent.clear()
            calls.state.value = ringing("A", phase).copy(videoAsked = true)
            val vm = CallViewModel(calls)
            calls.cameraNeeded.tryEmit(CameraRequest(use, callId = "A"))
            assertEquals(use, vm.uiState.value.camera?.use)
            vm.cameraDismissed()
            assertNull(vm.uiState.value.camera)
            assertEquals("$use", emptyList<String>(), calls.sent)
        }
    }

    /** (M12) A microphone answer for a call that has since changed does nothing. */
    @Test
    fun aMicrophoneAnswerAfterItsCallChangedDoesNothing() {
        calls.state.value = ringing("A")
        val vm = CallViewModel(calls)
        calls.microphoneNeeded.tryEmit(MicrophoneRequest(null, callId = "A"))
        calls.state.value = ringing("B") // another call rings now
        vm.microphoneAnswered(true)
        assertEquals(emptyList<String>(), calls.sent)
    }

    /** (Item 1) A video call's microphone prompt still open when a call rings: allowing it places nothing. */
    @Test
    fun aCallsMicrophonePromptOverARingingCallPlacesNothing() {
        val vm = CallViewModel(calls)
        calls.microphoneNeeded.tryEmit(MicrophoneRequest("c2", video = true))
        calls.state.value = ringing("A")
        vm.microphoneAnswered(true)
        assertEquals(emptyList<String>(), calls.sent)
    }

    /** (Item 1) A camera request for a call to place, coming while a call is live, is not shown. */
    @Test
    fun aCallsCameraRequestOverALiveCallIsNotShown() {
        calls.state.value = ringing("A")
        val vm = CallViewModel(calls)
        calls.cameraNeeded.tryEmit(CameraRequest(CameraUse.CALL, "c2"))
        assertNull(vm.uiState.value.camera)
    }

    /** "Not now" to the other side's question declines it. */
    @Test
    fun notNowDeclines() {
        val vm = CallViewModel(calls)
        vm.answerVideoOffer(false)
        assertEquals(listOf("answerVideoOffer(false)"), calls.sent)
    }
}
