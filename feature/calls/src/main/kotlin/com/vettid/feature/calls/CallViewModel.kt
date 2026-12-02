package com.vettid.feature.calls

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.calls.AudioRoute
import com.vettid.core.calls.CallLine
import com.vettid.core.calls.CallNotice
import com.vettid.core.calls.CallPhase
import com.vettid.core.calls.CallState
import com.vettid.core.calls.CallScreenCalls
import com.vettid.core.calls.CameraRequest
import com.vettid.core.calls.CameraUse
import com.vettid.core.calls.MicrophoneRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Immutable UI state of the call screen. */
data class CallUiState(
    val call: CallState = CallState.Idle,
    /** The connection's name as the app shows it; null when it has none to show. */
    val name: String? = null,
    /** (C2) The connection's first name, for the endings that name it so; null when it has none. */
    val firstName: String? = null,
    val speaker: Boolean = false,
    /** Whether this phone can switch to its speaker right now. */
    val canSpeaker: Boolean = false,
    /** The microphone permission is needed for this: the prompt is shown. */
    val microphone: MicrophoneRequest? = null,
    /** (C4) The camera permission is needed for this: the rationale, then the system's prompt. */
    val camera: CameraRequest? = null,
    /** (C4) The one-time line shown now, if any ([CallNotice]). */
    val notice: CallNotice? = null,
    /** (C4, GC #21845 item 4) This phone can make video calls: without a usable camera no video button shows. */
    val videoCalls: Boolean = false,
)

/**
 * The call screen (CALLS-PLAN 0.1.1 §6.4): one screen for a call from its first moment to its last line, over the
 * process's [CallsController]. It holds nothing of the call but what it shows.
 */
@Suppress("TooManyFunctions") // one per button of the call screen
@HiltViewModel
class CallViewModel @Inject constructor(private val calls: CallScreenCalls) : ViewModel() {
    private val prompt = MutableStateFlow<MicrophoneRequest?>(null)
    private val cameraPrompt = MutableStateFlow<CameraRequest?>(null)
    private val notice = MutableStateFlow<CallLine?>(null)

    val uiState: StateFlow<CallUiState> = combine(
        calls.state, calls.audioState, prompt, cameraPrompt, notice,
    ) { call, audio, mic, cam, line ->
        val connectionId = (call as? CallState.Live)?.connectionId ?: (call as? CallState.Ended)?.connectionId
        CallUiState(
            call = call,
            // The name as it is known for the screen: never hidden here by the notification setting.
            name = connectionId?.let(calls::screenName),
            firstName = connectionId?.let(calls::screenFirstName),
            speaker = audio.route == AudioRoute.SPEAKER,
            canSpeaker = AudioRoute.SPEAKER in audio.available,
            microphone = mic,
            camera = cam,
            // (GC #21845 item 6) A line shows only for the call it belongs to.
            notice = shownNotice(line, call),
            videoCalls = calls.videoCalls,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, CallUiState())

    init {
        viewModelScope.launch { calls.microphoneNeeded.collect { r -> prompt.update { r } } }
        // The prompt for answering a call goes when that call does (the caller gave up, or it ended another way).
        viewModelScope.launch { calls.state.collect { call -> prompt.update { p -> p?.takeIf { stillWanted(it, call) } } } }
        // (C4) The camera prompt, as the microphone's: it goes with what it was for.
        // (GC #21900 item 1) A request is shown only while what it is for is still there.
        viewModelScope.launch {
            calls.cameraNeeded.collect { r -> if (cameraStillWanted(r, calls.state.value)) cameraPrompt.value = r }
        }
        viewModelScope.launch {
            calls.state.collect { call ->
                cameraPrompt.value?.let { r -> if (!cameraStillWanted(r, call)) cameraPrompt.value = null }
                // A line is about the call it came in: it goes when that call does.
                if (call !is CallState.Live) notice.value = null
            }
        }
        // (C4) Each line is shown for a while, the newest replacing the one before.
        viewModelScope.launch {
            calls.notices.collectLatest { n ->
                notice.value = n
                delay(NOTICE_MS)
                notice.value = null
            }
        }
    }

    fun answer() = calls.answer()

    /** (C4) "Answer with video". */
    fun answerVideo() = calls.answer(withVideo = true)

    /** (C4) "Video" in a voice call. */
    fun addVideo() {
        calls.tapped("video")
        calls.setVideo(true)
    }

    /** (C4) "Voice only" in a video call: it takes effect at once. */
    fun voiceOnly() {
        calls.tapped("voice only")
        calls.setVideo(false)
    }

    /** (C4) "Camera": off and on, with no update. */
    fun toggleCamera() {
        calls.tapped("camera")
        (uiState.value.call as? CallState.Live)?.let { calls.setCameraOn(!it.cameraOn) }
    }

    /** (C4) "Switch camera". */
    fun switchCamera() {
        calls.tapped("switch camera")
        calls.switchCamera()
    }

    /** (C4) "Turn on video" ([accept]) or "Not now" to the other side's offer. */
    fun answerVideoOffer(accept: Boolean) = calls.answerVideoOffer(accept)

    /**
     * (C4, GC #21845 item 5) The camera prompt dismissed (Back, a tap outside): it only closes. Nothing is placed, answered
     * or refused.
     */
    fun cameraDismissed() {
        cameraPrompt.value = null
    }

    /** (C4) The member answered the camera prompt (and the system's): what waited goes on, with video or as voice. */
    fun cameraAnswered(granted: Boolean) {
        val request = cameraPrompt.value ?: return
        cameraPrompt.value = null
        calls.cameraAnswered(request, granted)
    }

    companion object {
        /** Whether a microphone prompt still has something to do: a call to place always, an answer only while it rings. */
        fun stillWanted(request: MicrophoneRequest, call: CallState): Boolean {
            val live = call as? CallState.Live
            // (GC #21845 item 5) An answer holds only for the call it was for, while it rings.
            // (GC #21900 item 1) A call to place only while no call is live: one that rings meanwhile wins.
            if (request.call != null) return live == null
            return live?.phase == CallPhase.INCOMING && live.callId == request.callId
        }

        /**
         * (C4) Whether a camera prompt still has something to do: a call to place always; an answer while the call rings;
         * an add while the call is active without video; an accept while the other side's offer waits.
         */
        fun cameraStillWanted(request: CameraRequest, call: CallState): Boolean {
            val live = call as? CallState.Live
            // A request for a live call holds only for that call.
            if (request.use != CameraUse.CALL && (live == null || live.callId != request.callId)) return false
            return when (request.use) {
                // (GC #21845 item 5) A call to place goes once a call is live: that call wins.
                CameraUse.CALL -> live == null
                CameraUse.ANSWER -> live?.phase == CallPhase.INCOMING
                CameraUse.ADD -> live?.phase == CallPhase.ACTIVE && !live.video
                CameraUse.ACCEPT -> live?.videoAsked == true
            }
        }

        /** (GC #21845 item 6) The line shown with [call]: only one that belongs to it, and none once it has ended. */
        fun shownNotice(line: CallLine?, call: CallState): CallNotice? =
            line?.takeIf { it.callId != null && it.callId == (call as? CallState.Live)?.callId }?.notice

        /** How long a one-time line stays. */
        const val NOTICE_MS = 6_000L
    }

    fun decline() = calls.decline()

    fun hangUp() = calls.hangUp()

    fun dismiss() = calls.dismiss()

    fun toggleMute() {
        calls.tapped("mute")
        (uiState.value.call as? CallState.Live)?.let { calls.setMuted(!it.muted) }
    }

    fun toggleSpeaker() {
        calls.tapped("speaker")
        val s = uiState.value
        if (s.canSpeaker) calls.setRoute(if (s.speaker) AudioRoute.EARPIECE else AudioRoute.SPEAKER)
    }

    /** The member answered the microphone prompt: with the permission, what was held back goes on. */
    fun microphoneAnswered(granted: Boolean) {
        val request = prompt.value ?: return
        prompt.value = null
        if (!granted || !stillWanted(request, calls.state.value)) return
        val connectionId = request.call
        when {
            // (C4) A video call or answer goes on to the camera's question.
            connectionId != null && request.video -> calls.callVideo(connectionId)
            connectionId != null -> calls.call(connectionId)
            else -> calls.answer(withVideo = request.video)
        }
    }
}
