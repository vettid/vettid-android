package com.vettid.core.calls

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the call screen uses of the calls ([CallsController] is it): the call, its audio, the prompts and lines to show,
 * and the member's taps. An interface so that the screen's view model can be tested on its own (GC #21900 item 5).
 */
@Suppress("TooManyFunctions") // one per tap of the call screen
interface CallScreenCalls {
    val state: StateFlow<CallState>
    val audioState: StateFlow<AudioState>
    val microphoneNeeded: SharedFlow<MicrophoneRequest>
    val cameraNeeded: SharedFlow<CameraRequest>
    val notices: SharedFlow<CallLine>
    val videoCalls: Boolean

    fun call(connectionId: String)

    fun callVideo(connectionId: String)

    fun answer(withVideo: Boolean = false)

    fun decline()

    fun hangUp()

    fun dismiss()

    fun setVideo(on: Boolean)

    fun answerVideoOffer(accept: Boolean)

    fun setCameraOn(on: Boolean)

    fun switchCamera()

    fun cameraAnswered(request: CameraRequest, granted: Boolean)

    fun setMuted(muted: Boolean)

    fun setRoute(route: AudioRoute)

    fun tapped(what: String)

    fun screenName(connectionId: String): String?

    fun screenFirstName(connectionId: String): String?
}
