package com.vettid.core.calls

import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.vault.CallCandidate
import com.vettid.core.vault.CallLimits
import com.vettid.core.vault.CallReason
import com.vettid.core.vault.ReceivedUpdate
import com.vettid.core.vault.UpdateWindow
import com.vettid.core.vault.VaultOpException
import com.vettid.core.vault.highestSeq
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One call at a time, from the tap to the hang-up (CALLS-PLAN 0.1.1 §2, phase C1: voice, app open, the vault of
 * staging release 10 as it is). It speaks to the vault through [CallSignalling] and to the media stack through
 * [MediaEngine]; it holds no key (keys go from one to the other and are wiped there) and logs nothing.
 *
 * Every input (the member's taps, the vault's events, the engine's events, timers) goes through one queue and is
 * handled in order by one coroutine, which alone changes [state]. What takes time (the engine, the vault) runs in
 * the call's own jobs and reports back through the queue; a report for a call that is over is dropped.
 *
 * What the vault does not do at S10 and this does for it:
 * - the **caller** sends `call.end{timeout}` when the offer expires; the **callee** only stops ringing (if it sent
 *   the timeout itself, its vault would end the call first and never record the missed call);
 * - an address that cannot be gathered, a path that is not found and frames that do not decrypt each end the call
 *   with their own reason instead of leaving it waiting.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal class CallMachine(
    private val signalling: CallSignalling,
    private val engines: MediaEngineFactory,
    private val scope: CoroutineScope,
    private val now: () -> Instant = Instant::now,
    /** A clock that only moves forward, in milliseconds (for the measurements). */
    private val elapsedMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val timings: CallTimings = CallTimings(),
    /** Asked when a call's engine is made. */
    private val config: () -> MediaConfig = { MediaConfig() },
    /**
     * Whether the vault is open on this phone at this moment, read live each time the machine is about to start something
     * of a call (the controller gives the vault's phase as it is now). A lock makes it false before anything else is done
     * for the lock, so a call request, an offer or a glare's winner already waiting in the inbox when the lock begins is
     * refused when it is handled; an unlock makes it true again, with nothing to clear.
     */
    private val vaultOpen: () -> Boolean = { true },
    /** Call-test builds only: [tapToRing] is kept. Any other build records nothing of it (owner b, #18855). */
    private val keepTapToRing: Boolean = false,
    /**
     * (C5) Call-test builds only, as [keepTapToRing]: where each connected call's [CallPathRecord] is kept across
     * restarts ([pathRecords]). Null in any other build, which records nothing of it.
     */
    private val pathLog: CallPathLog? = null,
) {
    private val stateFlow = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = stateFlow.asStateFlow()

    private val diagnosticsFlow = MutableStateFlow(CallDiagnostics())

    /** Measurements of the current (or last) call. */
    val diagnostics: StateFlow<CallDiagnostics> = diagnosticsFlow.asStateFlow()

    private val pathsFlow = MutableStateFlow(CallPaths())

    /** Each call that connected, counted once when it ends, by the last path the stack reported for it. */
    val paths: StateFlow<CallPaths> = pathsFlow.asStateFlow()

    private val pathRecordsFlow = MutableStateFlow(readPaths().takeLast(CallPathLog.KEPT))

    /**
     * (C5) The last [CallPathLog.KEPT] connected calls' paths, oldest first, kept by [pathLog] across restarts (read by
     * the call test screen for the share of calls that needed a relay). Empty without a [pathLog].
     */
    val pathRecords: StateFlow<List<CallPathRecord>> = pathRecordsFlow.asStateFlow()

    private val tapToRingFlow = MutableStateFlow<List<Long>>(emptyList())

    /**
     * The last [TAP_TO_RING_KEPT] outgoing calls' times from the tap on Call to the first ringing or answer this phone saw,
     * oldest first: durations only, memory only, for the life of the process (read by the call test screen). Kept only
     * with [keepTapToRing]; empty otherwise.
     */
    val tapToRing: StateFlow<List<Long>> = tapToRingFlow.asStateFlow()

    private val restartsFlow = MutableStateFlow(0)

    /** How often the listening to the vault's call events had to be started again (expected: 0). */
    val listenRestarts: StateFlow<Int> = restartsFlow.asStateFlow()

    private val pendingEndsFlow = MutableStateFlow(0)

    /** `call.end` messages handed to the vault client and not yet with the relay. */
    val pendingEnds: StateFlow<Int> = pendingEndsFlow.asStateFlow()

    private val startsOutFlow = MutableStateFlow(0)

    /**
     * `call.start` requests sent and not yet handled: raised in the loop's step that lets the start go (the call still
     * current), lowered by a message posted after the answer's own, so a hang-up the answer needs (the call was ended
     * meanwhile) is already counted in [pendingEnds] when this goes down. A lock waits for both.
     */
    val startsOut: StateFlow<Int> = startsOutFlow.asStateFlow()

    private val inbox = Channel<Msg>(Channel.UNLIMITED)

    /** (C4) The app is in the background: a camera turned on meanwhile waits for its return. */
    private var inBackground = false

    /**
     * (C4, the lead's ruling GC #21795) The camera as it should be now, decided here alone: on only while the call has video,
     * the member's choice is on, no drop is pending, the decrypt hold is over and the app is in front. Told to the engine
     * only when it changes; the engine's camera is off until then (so an add's offer, the wait for the answer, a hold or the
     * background never capture).
     */
    private fun applyCamera(s: Session) {
        val engine = s.engine ?: return
        val on = s.videoOn && s.cameraChoice && !s.dropPending && !s.heldForDecrypt && !inBackground
        if (s.cameraApplied == on) return
        s.cameraApplied = on
        engine.setCameraOn(on)
    }
    private var session: Session? = null

    /** The current session's seq ([NO_SEQ] without one), readable off the loop: a start asks whether its call is still wanted. */
    private val liveSeq = java.util.concurrent.atomic.AtomicInteger(NO_SEQ)
    private var nextSeq = 0

    /**
     * Glare winners that ended while this device's lost call waited for them: an offer for one of them that still
     * arrives (late, or delivered again) is not rung or answered. A few ids, memory only.
     */
    private val endedWinners = ArrayDeque<String>()

    /**
     * Other calls known to have ended here: an end for a call that is neither the session's nor its held offer's (a call
     * turned away as busy, or one whose offer has not come yet: VAULT-MESSAGING §8.4 gives no order), the ends held while a
     * start was out (when the call ends before its id, and those a replay leaves), and incoming calls that rang here and
     * ended. An offer for one of them that still arrives is not rung or answered. Kept apart from [endedWinners] so that many
     * of them (a mailbox replayed after a reconnect) cannot push a glare's ended winner out. An end that arrives with no
     * session at all is remembered too (its offer may still come), so a replay of more than 32 old ends (a reconnect) can
     * push out an incoming call remembered here; and a start's own end remembered here (the held events full) can be
     * pushed out before the start is answered by about as many more, which then leaves the call to its usual end. Both
     * lists are memory only, and kept across a lock on purpose: a call that ended before a lock is still ended after it.
     * They are forgotten, with [endedOtherEnds], when the phone leaves its vault ([vaultChanged]): the next vault opened
     * here may be another one.
     */
    private val endedOthers = ArrayDeque<String>()

    /**
     * An end remembered among [endedOthers] while a start had no id (its own end may be one of them, when the held events
     * were full): if it is, its reason is what the placed call shows, and a glare's end (`superseded_by`) counts for the
     * winners' rule as a held one does ([onPlaced]). Kept with its id, gone with it.
     */
    private val endedOtherEnds = HashMap<String, SignalEvent.End>()

    private sealed interface Msg {
        data class Call(val connectionId: String, val video: Boolean = false, val cameraRefused: Boolean = false) : Msg
        /** [callId]: the call the member answered (null: whichever rings); another call it does not answer. */
        data class Answer(val video: Boolean = false, val callId: String? = null) : Msg

        /** (C4) How many video streams the stack receives now. */
        class VideoStreams(val seq: Int, val packets: Map<Long, Long>) : Msg

        /** (C4) The member adds video ([on]) or drops it, in an active call. */
        data class SetVideo(val on: Boolean) : Msg

        /** (C4) The app in the background, or back. */
        data class Background(val background: Boolean) : Msg

        /** (C4) The member's answer to the other side's offer to add video. */
        data class AnswerVideo(val accept: Boolean) : Msg

        /** (C4) The member's camera on or off. */
        data class Camera(val on: Boolean) : Msg

        /** (C4) The other camera. */
        data object SwitchCamera : Msg
        /** [callId]: the call the member declined (null: whichever rings); another call it does not decline. */
        data class Decline(val callId: String? = null) : Msg
        data object StopRinging : Msg
        data class HangUp(val reason: CallEnd) : Msg
        data class Mute(val muted: Boolean) : Msg
        data object Dismiss : Msg

        /** The phone left its vault: see [vaultChanged]. */
        data object VaultChanged : Msg
        class Signal(val event: SignalEvent) : Msg
        class Media(val seq: Int, val event: MediaEvent) : Msg
        class Placed(val seq: Int, val call: PlacedCall, val atMs: Long) : Msg

        /** (0.97.0) `call.start` goes for [seq] with [callId], its answer not here yet. */
        class Pending(val seq: Int, val callId: String) : Msg

        /**
         * (0.97.0) The `call.start` told by [Pending] is no call after all (the vault refused it, or nothing of it was sent):
         * nothing is to be ended for it.
         */
        class NotPlaced(val seq: Int, val callId: String) : Msg

        /** The offer for an outgoing call is made: `call.start` goes only if the call is still the current one. */
        class Offered(
            val seq: Int,
            val connectionId: String,
            val sdp: String,
            val suites: List<com.vettid.core.crypto.call.MediaSuite>,
        ) : Msg

        /** A `call.start` sent by [Offered] is done with (after its [Placed] or [Failed]). */
        data object StartDone : Msg
        class Answered(val seq: Int) : Msg
        class RemoteApplied(val seq: Int) : Msg
        class Gathering(val seq: Int) : Msg
        class Failed(val seq: Int, val reason: CallEnd) : Msg

        /** (GC #21889 item 3) The other side's SDP differs from this call's video history: an undone add was applied. */
        class VideoHistoryDiffers(val seq: Int) : Msg
        /** [gen]: the timer's generation ([timer]): one that is no longer the registered one is stale. */
        class Timer(val seq: Int, val kind: TimerKind, val gen: Long = 0) : Msg
        class Path(val seq: Int, val relayed: Boolean, val local: CandidateInfo? = null, val remote: CandidateInfo? = null) : Msg

        /** (C4) The phone's default network changed (Wi-Fi to mobile data, or back). */
        data object NetworkChanged : Msg

        /** (C5) [clearPathRecords]: handled in the loop, so it is ordered with a call's record; [done] once handled. */
        class ClearPaths(val done: CompletableDeferred<Unit>? = null) : Msg

        /** (C4) This device's update offer [update] made on the engine's lane ([sdp] null: it could not be). */
        class UpdateOfferMade(val seq: Int, val update: Int, val sdp: String?, val adds: Boolean = false) : Msg

        /** (C4) The answer to the other device's offer [update] made, not set ([sdp] null: not made, rolled back). */
        class UpdatePrepared(val seq: Int, val update: Int, val sdp: String?, val window: Duration, val adds: Boolean = false) : Msg

        /** (C4) The answer [update] set after its vault's `{}` ([ok]), or rolled back. */
        class UpdateCommitted(val seq: Int, val update: Int, val ok: Boolean) : Msg

        /** (C4) This device's update offer [update]: its vault's window, or why it was not accepted. */
        class UpdateSent(val seq: Int, val update: Int, val window: UpdateWindow?, val error: Exception?) : Msg

        /** (C4) The other device's update answer applied (or not) to this device's offer [update]. */
        class UpdateApplied(val seq: Int, val update: Int, val ok: Boolean) : Msg

        /** (C4) This device's answer to the other's offer [update]: accepted by its vault ([ok]), or not. */
        class UpdateAnswered(val seq: Int, val update: Int, val ok: Boolean) : Msg
    }

    private enum class TimerKind {
        RING_OUT, RING_IN, GATHER, CONNECT, DECRYPT, ICE_FLUSH, NET_SETTLE, UPDATE_ROLLBACK, UPDATE_RETRY, UPDATE_ANSWER_WINDOW,
        MAX_CALL, VIDEO_ASK, DROP_RETRY,
    }

    /** One call's working state. Touched only by the loop, except [lane], which is a queue. */
    private class Session(
        val seq: Int,
        val connectionId: String,
        val direction: CallDirection,
        val job: Job,
        val tappedAtMs: Long,
    ) {
        @Volatile
        var engine: MediaEngine? = null
        var callId: String? = null
        var phase: CallPhase = CallPhase.STARTING
        var offer: SignalEvent.Offer? = null
        var muted = false
        var activeSince: Instant? = null
        var reconnecting = false
        var keysSet = false

        /** (C2) The answering device's outgoing track is held until its receiver first decrypts a frame. */
        var heldForDecrypt = false

        /** (C2) The call is in form 2: placed in form 2, or answering a form 2 offer. */
        var formTwo = false
        var remoteApplied = false
        var canSendIce = false
        var gathered = 0
        var iceMessages = 0
        var flushScheduled = false
        var answeredAtMs: Long? = null

        /**
         * (C2, VAULT-MESSAGING §10.10 "Glare") This outgoing call lost a glare to the connection's call with this id:
         * the vault ended it (nothing more is sent for it) and rings for that call next, which this device answers
         * without asking as soon as its offer is here ([glareOffer]); until then the call screen stays as it was, and
         * the ring timer still bounds the wait (then it shows busy, as before C2).
         */
        var supersededBy: String? = null

        /**
         * This member ended the call here (a hang-up, a decline, a lock): the connection's held offer is then not rung,
         * since a call rings only while the vault is open and the member has just said no.
         */
        var memberEnded = false

        /** The connection's own offer that arrived while this outgoing call rang to it (a glare's winner, perhaps). */
        var glareOffer: SignalEvent.Offer? = null

        /**
         * Candidates of the call this one lost a glare to, or of its held offer, that came while this call was the
         * session: handed to that call when it is answered ([takeGlare]) or rung ([finish]). Bounded as [pendingRemote].
         */
        val glareIce = mutableListOf<CallCandidate>()

        /** The call [glareIce] is for: candidates are kept for one call at a time and handed only to that call. */
        var glareIceFor: String? = null

        /** The last path the stack reported for this call (relayed or direct); null while it has said nothing. */
        var relayed: Boolean? = null

        /** (C5) The two ends of the candidate pair of that last report, types only. */
        var localEnd: CandidateInfo? = null
        var remoteEnd: CandidateInfo? = null

        /** (C5) The stack reported a direct and a relayed path for this call, one after the other. */
        var pathChanged = false

        /** (C5) [MediaConfig.relayOnly] of the configuration the call's engine was made with. */
        var relayOnly = false

        /** Outgoing: its tap-to-ring time is counted ([tapToRing]), once, at its first ringing or answer. */
        var ringCounted = false

        /** The answer's keys until the engine has them (it wipes them); wiped here if the call ends first. */
        var keys: MediaKeys? = null

        /**
         * What the vault passed on for this call before its answer to `call.start` was handled here (the answer and
         * the events come through two queues: a `call.end{busy}` or even a `call.answer` can be first). Held while
         * the call has no id, and handled in order once it has.
         */
        val early = mutableListOf<SignalEvent>()

        /**
         * (VAULT-MESSAGING 0.97.0 §10.10 "Order") The `call_id`s this call's `call.start` went out with while it had no
         * answer (the gateway tells them before each start: a form 2 retry has a second one). A `call.end` for one of them
         * ends the pending call at once. One the gateway says is no call ([Msg.NotPlaced]: refused, or not sent) is
         * dropped: an end of the call sends no hang-up for it.
         */
        val pendingIds = mutableSetOf<String>()
        val pendingRemote = mutableListOf<CallCandidate>()
        val pendingLocal = ArrayDeque<CallCandidate>()
        val timers = mutableMapOf<TimerKind, Job>()

        /** Each registered timer's generation ([timer]). */
        val timerGen = mutableMapOf<TimerKind, Long>()

        /** The engine's work, in order. */
        val lane = Channel<suspend () -> Unit>(Channel.UNLIMITED)

        // (C4, VAULT-MESSAGING 0.98.0 "Changing a call") The call's updates.

        /** The highest `seq` seen from either side (an own offer its vault accepted, the other's offers, a stale `highest`). */
        var updateHighest = 0

        /** The highest `seq` of the other device's offers seen. */
        var peerUpdateHighest = 0

        /** The offer whose answer reached its window unanswered: a late `{}` to the resend asks for a restoring offer. */
        var answerExpired: Int? = null

        /** This device's own offer: its `seq` while it is sent and open; null when none is. */
        var ownUpdate: Int? = null

        /** Whether [ownUpdate] has been accepted by its vault (open), not only sent. */
        var ownUpdateOpen = false

        /** Whether the other side's answer to [ownUpdate] has come (its vault's own response no longer matters). */
        var ownUpdateAnswered = false

        /** The `seq` of an own offer rolled back: an answer to it that still comes asks for a restoring offer. */
        var rolledBackUpdate: Int? = null

        /**
         * (GC #21848 ruling 2, rebuilt by GC #21889) This device's own offer that added video, undone after the other side
         * could have applied it (not after a definite refusal by its vault, never made, or set aside as the callee in a
         * glare): an answer to that `seq` ends the call ([endForAnUndoneAdd]).
         */
        var undoneOwnAdd: Int? = null

        /**
         * (GC #21889) This device's answer to the other side's add, whatever its media (a declined or timed-out ask too),
         * undone after it could have reached the other side: the vault's `{}` to it ends the call.
         */
        var undoneAnswerToAdd: Int? = null

        /**
         * (The lead's ruling GC #21959) Whether the own offer in hand is an add: the engine made a new video transceiver
         * (a new mid) for it ([MediaEngine.updateAddsVideo]), told with the offer made. A re-add after a drop is one.
         */
        var ownUpdateAdds = false

        /** Whether this device's answer to the other side's offer is to an add: the engine made a new video transceiver. */
        var answeringAdds = false

        /** The other device's offer being answered here. */
        var answeringUpdate: Int? = null

        /** An update is owed once the one in flight is done (a network change during another update, a glare lost). */
        var updateOwed = false

        // (C4) Video.

        /** The call's signed `media` at its start. */
        var media: String = CallWire.MEDIA_AUDIO

        /** The call carries video now. */
        var videoOn = false

        /** (C4) The member's own camera choice while video is on ("Camera"); a new add or accept turns it on. */
        var cameraChoice = true

        /** (C4) The camera in use is the front one (the first), as the engine last said. */
        var frontCamera = true

        /** (GC #21845 item 6) Placed as voice for want of the camera: its line shows once the call has its id. */
        var cameraRefused = false

        /** (GC #21900 item 4) "Your camera stopped." still to be seen: shown when the call screen is seen again. */
        var cameraStoppedLineOwed = false

        /** When that line was last shown (it shows for [LINE_SHOWN_MS]). */
        var cameraStoppedLineAtMs: Long? = null

        /** (C4) What the engine was last told of the camera ([applyCamera]); null: nothing yet. */
        var cameraApplied: Boolean? = null

        /** The member wants video (an update offers it unless a drop is pending). */
        var videoWanted = false

        /**
         * (GC #21315, #21537 item 1) The member dropped video: it took effect here at once; every offer carries `audio`
         * until one is answered and applied, and an offer to add video is answered `audio` without asking meanwhile.
         */
        var dropPending = false

        /** The next own offer restarts ICE (a change of network). */
        var restartIce = false

        /** (GC #21795) The offer in hand is an ICE restart. */
        var ownUpdateRestart = false

        /**
         * (GC #21848 item 4) The network changes seen: a restart offer records the one it carries ([ownRestartGen]), and
         * applying it ends the owed restart only if no newer change came meanwhile.
         */
        var restartGen = 0
        var ownRestartGen = 0

        /** The `media` of this device's answer under way, and of the offer it answers. */
        var answerMedia: String = CallWire.MEDIA_AUDIO
        var answeringOfferMedia: String = CallWire.MEDIA_AUDIO

        /** The own offer's `media`, and its answer's. */
        var ownUpdateMedia: String = CallWire.MEDIA_AUDIO
        var ownAnswerMedia: String = CallWire.MEDIA_AUDIO

        /** The member asked for video again while the drop's offer was out: added once the drop is applied. */
        var reAddAfterDrop = false

        /** How many times the pending drop has been tried again after a failure. */
        var dropRetries = 0

        /** The own offer lost a glare carrying video: the other side's video offer is answered with video without asking. */
        var lostVideoOffer = false

        /** The other side's offer to add video, waiting for the member's choice (with when it came). */
        var videoAsk: Pair<ReceivedUpdate, Long>? = null

        /** (GC #21537 item 8) A change the member asked for is under way; counted once ([memberChangeCounted]) if it fails. */
        var memberChange = false
        var memberChangeCounted = false

        /** Each inbound video stream's packets at the last look, by SSRC. */
        var videoPacketsSeen: Map<Long, Long> = emptyMap()

        /** Since when a second inbound video stream is seen ([CallTimings.videoStreamWindow]). */
        var secondVideoSinceMs: Long? = null

        /**
         * The other side's offer not yet answered, with when it came ([elapsedMs]): it waits for what is in hand (see
         * [servePeerOffer]) and goes only when answered or when its window is over.
         */
        var peerOffer: Pair<ReceivedUpdate, Long>? = null
    }

    private val started = AtomicBoolean(false)

    /**
     * Starts reading the inbox and the vault's events; once, by whoever built the machine, after that is done. Nothing
     * runs from the constructor: the scope runs on Dispatchers.Default, so a message handled from there could find a
     * property of this machine not set yet (or reset by its initializer afterwards), or the half-built caller that the
     * signalling's callbacks read.
     */
    fun start() {
        check(started.compareAndSet(false, true)) { "the machine is started once" }
        scope.launch { for (m in inbox) handle(m) }
        scope.launch {
            // The vault's events are listened to for as long as the process lives: whatever ends the collection
            // (it should be nothing: the signalling refuses and counts what goes wrong), it starts again.
            while (true) {
                try {
                    signalling.events.collect { inbox.send(Msg.Signal(it)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                    restartsFlow.update { it + 1 }
                }
                delay(timings.relisten.toMillis())
            }
        }
    }

    // --- the member ---

    /** The vault is locking or locked on this phone ([vaultOpen] false): nothing of a call starts. */
    private val closed: Boolean get() = !vaultOpen()

    /** Calls [connectionId]. Ignored while a call is live, and while the vault is locking or locked ([closed]). */
    fun call(connectionId: String, video: Boolean = false) = post(Msg.Call(connectionId, video))

    /**
     * (GC #21845 item 6) A video call placed as voice because the camera was refused: "The camera isn't allowed" shows
     * once the call is placed, tied to it.
     */
    fun callWithoutCamera(connectionId: String) = post(Msg.Call(connectionId, video = false, cameraRefused = true))

    /** Answers the ringing call. */
    fun answer(withVideo: Boolean = false, callId: String? = null) = post(Msg.Answer(withVideo, callId))

    /** (C4) The member adds video to the call ([on]) or drops it. Dropping takes effect here at once (GC #21315). */
    fun setVideo(on: Boolean) = post(Msg.SetVideo(on))

    /** (C4, the lead's ruling GC #21334) The app went to the background ([background]) or came back: the camera with it. */
    fun appInBackground(background: Boolean) = post(Msg.Background(background))

    /** (C4) The member's answer to the other side's offer to add video ([CallState.Live.videoAsked]). */
    fun answerVideoOffer(accept: Boolean) = post(Msg.AnswerVideo(accept))

    /**
     * (C4, "Camera") The member's own camera on or off, with no update: off, the track stays enabled and sends black
     * frames. The choice is kept while video is on, through the background and the decrypt hold.
     */
    fun setCameraOn(on: Boolean) = post(Msg.Camera(on))

    /** (C4, "Switch camera") The other camera (front or back), with no update. */
    fun switchCamera() = post(Msg.SwitchCamera)

    /** (C5) Forgets the kept path records, here and in the path log (the call test screen, to start a measurement). */
    fun clearPathRecords() = post(Msg.ClearPaths())

    /**
     * (C5) The wipe: forgets the kept path records as [clearPathRecords] does, and returns once the loop has, so a call
     * that ends after it cannot write the earlier records back ([PATH_WIPE_WAIT] at most).
     */
    suspend fun forgetPathRecords() {
        val done = CompletableDeferred<Unit>()
        post(Msg.ClearPaths(done))
        withTimeoutOrNull(PATH_WIPE_WAIT) { done.await() }
    }

    /** (C5) What [pathLog] kept; nothing when there is none or it cannot be read (a log never stops the calls). */
    private fun readPaths(): List<CallPathRecord> = pathLog?.let { runCatching { it.read() }.getOrNull() }.orEmpty()

    /** (C5) Keeps [records] in [pathLog]; one that cannot be written is left as it was (a log never stops the calls). */
    private fun writePaths(log: CallPathLog, records: List<CallPathRecord>) {
        runCatching { log.write(records) }
    }

    private val noticesFlow = MutableSharedFlow<CallLine>(extraBufferCapacity = NOTICES_BUFFER)

    /** (C4) What the other side did with video, for the call screen's one-time line. */
    val notices: SharedFlow<CallLine> = noticesFlow.asSharedFlow()

    /** Declines the ringing call. */
    fun decline(callId: String? = null) = post(Msg.Decline(callId))

    /**
     * Stops the ringing call on this phone only, as its ring timer does: nothing is sent, so the member's other devices
     * may still answer, and the call is shown as missed here.
     */
    fun stopRingingHere() = post(Msg.StopRinging)

    /** Ends the call in any phase (a ringing incoming call is declined). */
    fun hangUp() = post(Msg.HangUp(CallEnd.HUNG_UP))

    /**
     * The vault is being locked: a live call ends. Whatever is still waiting in the inbox starts nothing, since the vault is
     * no longer open ([closed]).
     */
    fun vaultLocking() = post(Msg.HangUp(CallEnd.LOCKED))

    /**
     * The phone left the vault it was set up with (a sign-out, a wipe, the start of a new setup): a live call ends as at a
     * lock, and the calls known to have ended ([endedWinners], [endedOthers], [endedOtherEnds]) are forgotten, in this
     * order, so that the next vault opened here, which may be another one, starts with none of this one's. A lock keeps
     * them. A late event of the old vault (still in the inbox, or the echo of the end just sent) can put back a few of its
     * call ids afterwards; call ids are ULIDs, so another vault never shares them, and they cost only memory.
     */
    fun vaultChanged() = post(Msg.VaultChanged)

    fun setMuted(muted: Boolean) = post(Msg.Mute(muted))

    /** Clears an ended call. */
    fun dismiss() = post(Msg.Dismiss)

    private fun post(m: Msg) {
        inbox.trySend(m)
    }

    // --- the loop ---

    @Suppress("CyclomaticComplexMethod")
    private fun handle(m: Msg) {
        val s = session
        when (m) {
            is Msg.Call -> if (s == null && !closed) startOutgoing(m.connectionId, m.video, m.cameraRefused)
            // Not answered while the vault is not open: the lock's hang-up behind this (the hook's, or the one the
            // controller posts at every close, a lock an unlock overtook included) declines the call.
            is Msg.Answer -> if (s != null && s.ringsFor(m.callId) && !closed) answerIncoming(s, m.video)
            is Msg.SetVideo -> if (s != null) memberSetsVideo(s, m.on)
            is Msg.AnswerVideo -> if (s != null) memberAnswersVideo(s, m.accept)
            is Msg.Camera -> if (s != null && s.videoOn) {
                s.cameraChoice = m.on
                publish(s)
            }
            // The camera in use is told back by the engine (MediaEvent.Camera). A switch while one runs does nothing; one
            // that fails is the camera stopping (MediaEvent.CameraStopped, GC #21981, #22003).
            is Msg.SwitchCamera -> if (s != null && s.videoOn) s.engine?.switchCamera()
            is Msg.Background -> {
                // The camera stops in the background only (not for a system dialog or the app switcher: #21334), and comes
                // back with the member's choice; nothing is sent.
                inBackground = m.background
                if (s != null) {
                    publish(s) // the camera with it ([applyCamera]), and the self-view
                    cameraStoppedLineSeen(s, m.background)
                }
            }
            is Msg.VideoStreams -> if (s != null && s.seq == m.seq) onVideoStreams(s, m.packets)
            Msg.StopRinging -> if (s != null && s.phase == CallPhase.INCOMING) finish(s, CallEnd.MISSED, null)
            is Msg.Decline -> if (s != null && s.ringsFor(m.callId)) {
                s.memberEnded = true
                finish(s, CallEnd.DECLINED_HERE, CallReason.DECLINE)
            }
            is Msg.HangUp -> if (s != null) hangUp(s, m.reason)
            is Msg.Mute -> if (s != null) {
                s.muted = m.muted
                s.engine?.setMuted(m.muted)
                publish(s)
            }
            Msg.Dismiss -> if (s == null) stateFlow.value = CallState.Idle
            Msg.VaultChanged -> {
                if (s != null) hangUp(s, CallEnd.LOCKED)
                endedWinners.clear()
                endedOthers.clear()
                endedOtherEnds.clear()
            }
            is Msg.Signal -> if (!heldEarly(s, m.event)) onSignal(s, m.event)
            is Msg.Placed -> onPlaced(s, m)
            is Msg.Pending -> if (s != null && s.seq == m.seq && s.callId == null) s.pendingIds += m.callId else endPending(setOf(m.callId))
            is Msg.NotPlaced -> if (s != null && s.seq == m.seq) s.pendingIds -= m.callId
            is Msg.Offered -> onOffered(s, m)
            Msg.StartDone -> startsOutFlow.update { (it - 1).coerceAtLeast(0) }
            // A call that lost a glare has let its media go: what its engine still reports is of no use.
            is Msg.Media -> if (s != null && s.seq == m.seq && s.supersededBy == null) onMedia(s, m.event)
            is Msg.Answered -> if (s != null && s.seq == m.seq) onAnswered(s)
            is Msg.RemoteApplied -> if (s != null && s.seq == m.seq) onRemoteApplied(s)
            is Msg.Gathering -> if (s != null && s.seq == m.seq && s.gathered == 0) timer(s, TimerKind.GATHER, timings.gather)
            is Msg.Failed -> if (s != null && s.seq == m.seq && s.supersededBy == null) finish(s, m.reason, wireReason(m.reason))
            is Msg.VideoHistoryDiffers -> if (s != null && s.seq == m.seq && s.supersededBy == null) endForAnUndoneAdd(s)
            is Msg.Timer -> if (s != null && s.seq == m.seq) onTimer(s, m.kind, m.gen)
            is Msg.Path -> if (s != null && s.seq == m.seq) onPath(s, m)
            is Msg.ClearPaths -> clearPaths(m.done)
            Msg.NetworkChanged -> if (s != null && updatable(s)) timer(s, TimerKind.NET_SETTLE, timings.networkSettle)
            is Msg.UpdateSent -> if (s != null && s.seq == m.seq) onUpdateSent(s, m)
            is Msg.UpdateApplied -> if (s != null && s.seq == m.seq) onUpdateApplied(s, m)
            is Msg.UpdateAnswered -> if (s != null && s.seq == m.seq) onUpdateAnswered(s, m)
            is Msg.UpdateOfferMade -> if (s != null && s.seq == m.seq) onUpdateOfferMade(s, m)
            is Msg.UpdatePrepared -> if (s != null && s.seq == m.seq) onUpdatePrepared(s, m)
            is Msg.UpdateCommitted -> if (s != null && s.seq == m.seq) onUpdateCommitted(s, m)
        }
    }

    /** Keeps [e] for a call that has no id yet (see [Session.early]); true if it was kept. */
    private fun heldEarly(s: Session?, e: SignalEvent): Boolean = when {
        s == null || s.callId != null -> false
        endsPending(s, e) -> true
        s.early.size >= MAX_EARLY || e is SignalEvent.Offer -> false
        else -> s.early.add(e)
    }

    /**
     * (VAULT-MESSAGING 0.97.0) A call that ends here, however (a hang-up, a lock, a failure), while its `call.start` waits
     * for the answer, which may take 30 s; or a `call.start` told after its call ended: the hang-up for each such id goes
     * now, so the callee stops ringing now. Not for one the vault ended already. Remembered as ended, so the answer when it
     * comes sends no second one ([onPlaced]); `callStart`'s own hang-up, should it give up, is a second the vault ignores.
     */
    private fun endPending(ids: Set<String>) {
        for (id in ids) {
            if (id !in endedOthers) {
                rememberEndedOther(id)
                sendEnd(id, CallReason.HANGUP)
            }
        }
    }

    /**
     * (VAULT-MESSAGING 0.97.0 §10.10 "Order") The vault's `call.end` for the call this device is placing, before the answer
     * to its `call.start`: the call ends here at once, shown as any ended call, and the answer when it comes is ignored (the
     * end is remembered, so [onPlaced] lets the call go and sends nothing). A glare's end (`busy` naming a winner) is held
     * as before: the call waits for the winner's offer. True when [e] ended it.
     */
    private fun endsPending(s: Session, e: SignalEvent): Boolean {
        val ends = e is SignalEvent.End && e.callId in s.pendingIds && !(e.reason == CallReason.BUSY && e.supersededBy != null)
        if (ends) {
            e as SignalEvent.End
            rememberEndedOther(e.callId, e)
            finish(s, ended(s, e.reason), null)
        }
        return ends
    }

    private fun newSession(connectionId: String, direction: CallDirection): Session {
        val s = Session(nextSeq++, connectionId, direction, SupervisorJob(scope.coroutineContext.job), elapsedMs())
        session = s
        liveSeq.set(s.seq)
        // However the call's jobs end (also when the machine's scope goes away with a call live), the engine is
        // closed: the microphone and the keys do not outlive the call.
        s.job.invokeOnCompletion { s.engine?.close() }
        diagnosticsFlow.value = CallDiagnostics()
        val lane = CoroutineScope(scope.coroutineContext + s.job)
        lane.launch {
            for (work in s.lane) {
                try {
                    work()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CallSecurityException) {
                    post(Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED))
                } catch (_: MediaLoggingException) {
                    post(Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED))
                } catch (_: MediaNotEncryptedException) {
                    post(Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED))
                } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                    // The engine or the relay failed; what failed is in the diagnostics of the engine, never in a log.
                    post(Msg.Failed(s.seq, CallEnd.FAILED))
                }
            }
        }
        return s
    }

    private fun Session.launch(block: suspend () -> Unit): Job = CoroutineScope(scope.coroutineContext + job).launch { block() }

    /**
     * Creates the call's engine and listens to it. Null when it can be used; else the call is ended here, nothing
     * sent, and this is how it ended (`NOT_ENCRYPTED` when the stack cannot encrypt).
     */
    private fun openEngine(s: Session): CallEnd? {
        val (engine, failure) = try {
            val c = config()
            s.relayOnly = c.relayOnly
            engines.create(c).let { it to if (it.suites.isEmpty()) CallEnd.NOT_ENCRYPTED else null }
        } catch (_: MediaLoggingException) {
            null to CallEnd.NOT_ENCRYPTED
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null to CallEnd.FAILED
        }
        s.engine = engine
        if (engine == null || failure != null) {
            val end = failure ?: CallEnd.FAILED
            finish(s, end, null)
            return end
        }
        s.launch { engine.events.collect { inbox.send(Msg.Media(s.seq, it)) } }
        return null
    }

    @Suppress("ReturnCount")
    private fun startOutgoing(connectionId: String, video: Boolean = false, cameraRefused: Boolean = false) {
        val s = newSession(connectionId, CallDirection.OUTGOING)
        s.cameraRefused = cameraRefused
        publish(s)
        if (openEngine(s) != null) return
        val engine = s.engine ?: return
        // What this start offers (form 1: suite 1). The engine's cryptors are made for its first suite, the only
        // one the call can use: an answer that names another is refused by the engine, never remade for.
        val offered = signalling.offerable(engine.suites)
        if (offered.isEmpty()) {
            finish(s, CallEnd.NOT_ENCRYPTED, null)
            return
        }
        // (C4) A video call only from an engine that has video; its camera is the member's own choice (this call).
        val withVideo = video && engine.video
        s.media = if (withVideo) CallWire.MEDIA_VIDEO else CallWire.MEDIA_AUDIO
        // (GC #21845 item 3) As with an add, the caller's camera starts only once the answer has video: until then
        // this is the wish, and videoOn comes with the answer.
        s.videoWanted = withVideo
        s.lane.trySend {
            val sdp = engine.createOffer(offered.first(), withVideo)
            // The loop decides whether `call.start` goes: not for a call ended while its offer was made (a hang-up, a lock).
            post(Msg.Offered(s.seq, connectionId, sdp, offered))
        }
    }

    /**
     * The offer is made: `call.start` goes only while the call is still the current one, and is counted ([startsOut]) in
     * this same step, so a lock that ends the call from now on waits for its answer (and the hang-up that answer needs).
     */
    private fun onOffered(s: Session?, m: Msg.Offered) {
        // Ended while its offer was made: nothing was placed, so nothing is left to end when no answer comes.
        if (s == null || s.seq != m.seq) return
        // The vault closed while the offer was made: no `call.start` goes (the vault would refuse it during a lock), and the
        // call ends here, as the lock's hang-up would end it.
        if (closed) {
            endForLock(s)
            return
        }
        startsOutFlow.update { it + 1 }
        // In the machine's scope, not the call's, and not cancelled by a hang-up: once `call.start` may have left, its
        // answer is needed to end the call.
        scope.launch {
            withContext(NonCancellable) {
                try {
                    val placed = signalling.start(
                        m.connectionId,
                        m.sdp,
                        m.suites,
                        wanted = { liveSeq.get() == m.seq && !closed },
                        onCallId = { id -> post(Msg.Pending(m.seq, id)) },
                        notPlaced = { id -> post(Msg.NotPlaced(m.seq, id)) },
                    )
                    post(Msg.Placed(m.seq, placed, elapsedMs()))
                } catch (e: CallRefusedException) {
                    post(Msg.Failed(m.seq, refusal(e.code)))
                } catch (_: CallSecurityException) {
                    post(Msg.Failed(m.seq, CallEnd.NOT_ENCRYPTED))
                } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                    // The relay failed; what failed is never in a log.
                    post(Msg.Failed(m.seq, CallEnd.FAILED))
                } finally {
                    post(Msg.StartDone)
                }
            }
        }
    }

    private fun refusal(code: String): CallEnd = when (code) {
        "busy" -> CallEnd.OWN_VAULT_BUSY
        "calls_off" -> CallEnd.CALLS_OFF
        "not_found", "connection_unavailable" -> CallEnd.UNAVAILABLE
        "owner_check_required" -> CallEnd.OWNER_CHECK_REQUIRED
        else -> CallEnd.FAILED
    }

    @Suppress("ReturnCount") // the start no session shows, the call already ended, no engine
    private fun onPlaced(s: Session?, m: Msg.Placed) {
        if (s == null || s.seq != m.seq) {
            // No session shows the call (the member hung up, or a lock ended it, while the vault was answering): the
            // call exists there, so it is ended there, as hung up, however many such starts there were. Its key goes now.
            signalling.drop(m.call.callId)
            // Not when the vault ended it already: its end was held while the start was out and is remembered ([finish]).
            // Pushed out of that list by other ends, the hang-up goes all the same: a vault ignores a second end of a call.
            if (m.call.callId !in endedOthers) sendEnd(m.call.callId, CallReason.HANGUP)
            return
        }
        val early = s.early.toList()
        s.early.clear()
        s.callId = m.call.callId
        if (s.cameraRefused) {
            s.cameraRefused = false
            line(s, CallNotice.CAMERA_REFUSED)
        }
        // An offer held before the call had its id, that turns out to carry this very id, is no other call.
        if (s.glareOffer?.callId == m.call.callId) s.glareOffer = null
        forgetEndedGlareOffer(s, early)
        // The vault's end for this very call came while it had no id and was not held (the held events full): the call
        // is over, nothing is sent for it, no address is gathered, and what was held goes where it belongs. That end is
        // the remembered one, not a held one, and counts for the winners' rule all the same.
        val atOnce = ownEndRemembered(m.call.callId, early)
        val carried = if (atOnce) endedOtherEnds[m.call.callId] else null
        val lostToEnded = rememberHeldWinners(early, m.call.callId, carried)
        if (atOnce) {
            endPlacedAtOnce(s, early, carried, lostToEnded)
            return
        }
        s.formTwo = m.call.formTwo
        s.phase = CallPhase.CALLING
        s.canSendIce = true
        diagnosticsFlow.update { it.copy(tapToPlacedMs = m.atMs - s.tappedAtMs, ice = iceSummary(m.call.servers)) }
        val engine = s.engine ?: return
        // The vault's end for this very call may be among what arrived first: then no address is gathered for it (the
        // ICE servers are not asked with a dead call's credentials). The replay below ends it, or (a glare lost) lets its
        // media go and waits for the winner.
        if (early.none { it is SignalEvent.End && it.callId == m.call.callId }) {
            s.lane.trySend { engine.startGathering(m.call.servers) }
            timer(s, TimerKind.GATHER, timings.gather)
        }
        val ring = Duration.between(now(), m.call.exp).coerceIn(timings.minRing, timings.maxRing)
        timer(s, TimerKind.RING_OUT, ring)
        publish(s)
        // What arrived before this, in its order; each is checked against the call's id as usual. Once the replay has
        // finished the call, or handed the session to a glare's winner, the rest goes through [afterReplay].
        for (e in early) if (session === s) onSignal(s, e) else afterReplay(e)
    }

    /**
     * Before a replay: the winner of a glare this call [callId] lost, when the winner's own end is among the held events too
     * (or already known), is remembered among the winners first, so that the other calls' ends held with it cannot push it
     * out before the glare's end is applied. Only this call's own glare end counts, under the rule [superseded] applies
     * (`busy`, a lower winner): other calls' ends that name a winner do not fill the winners' list. On the at-once path
     * ([endPlacedAtOnce]) the glare's end is the one remembered while the start had no id ([carried]), not a held one: it
     * counts the same, so that a winner known to have ended only among [endedOthers] is not pushed out by the ends held
     * with the start. True when [carried] put its winner among the winners: the call lost a glare to a call that has ended.
     */
    private fun rememberHeldWinners(early: List<SignalEvent>, callId: String, carried: SignalEvent.End? = null): Boolean {
        val ended = early.filterIsInstance<SignalEvent.End>().map { it.callId }.toSet()
        for (e in early) (e as? SignalEvent.End)?.let { endedWinner(it, callId, ended) }?.let(::rememberEnded)
        val carriedWinner = carried?.let { endedWinner(it, callId, ended) } ?: return false
        rememberEnded(carriedWinner)
        return true
    }

    /** The winner [e] names, when it is the call [callId]'s own glare end (`busy`, a lower winner) and the winner has ended. */
    private fun endedWinner(e: SignalEvent.End, callId: String, ended: Set<String>): String? =
        e.supersededBy?.takeIf { e.callId == callId && e.reason == CallReason.BUSY && it < callId && (it in ended || hasEnded(it)) }

    /**
     * A held event left once the replay has finished the call, or handed the session to a glare's winner (or a held offer
     * that [finish] rang): an answer's keys are wiped; an end is applied to the session it is for, or remembered as another
     * call's ([endedOthers]); candidates and a ringing go to the current session, which checks their call id as usual.
     */
    private fun afterReplay(e: SignalEvent) {
        val current = session
        when (e) {
            is SignalEvent.Answer -> e.keys.wipe()
            is SignalEvent.End -> if (current != null && current.callId == e.callId) onSignal(current, e) else rememberEndedOther(e.callId)
            is SignalEvent.Ice, is SignalEvent.Ringing -> if (current != null) onSignal(current, e)
            else -> Unit
        }
    }

    /** Whether [s] rings and a member's action for [callId] (null: whichever rings) is for it. */
    private fun Session.ringsFor(callId: String?): Boolean = phase == CallPhase.INCOMING && (callId == null || callId == this.callId)

    @Suppress("ReturnCount")
    private fun answerIncoming(s: Session, withVideo: Boolean = false) {
        val offer = s.offer ?: return
        cancelTimer(s, TimerKind.RING_IN)
        s.phase = CallPhase.CONNECTING
        s.answeredAtMs = elapsedMs()
        publish(s)
        openEngine(s)?.let { end ->
            // openEngine sent nothing (the call is the offer's): the caller is told why, not_encrypted only for that.
            sendEnd(offer.callId, wireReason(end))
            return
        }
        val engine = s.engine ?: return
        // (C2, VAULT-MESSAGING "Key confirmation") A device answering a form 2 offer (it answers in form 2, whatever
        // the `call.list` read has found yet) sends no media, microphone or camera, until its receiver first decrypts a
        // frame: that proves the caller holds the same keys.
        if (offer.formTwo) {
            s.formTwo = true
            s.heldForDecrypt = true
            engine.setHeld(true)
            publish(s) // the screen shows the wait from the answer on
        }
        // (C4) A video call is answered with video only by the member's choice and an engine that has video.
        s.media = offer.media
        s.videoOn = offer.media == CallWire.MEDIA_VIDEO && withVideo && engine.video
        s.videoWanted = s.videoOn
        // (The pair on #473) The decrypt hold covers the camera too ([applyCamera]): nothing of it goes until the first
        // frame decrypts; the engine's camera is off until the machine turns it on.
        timer(s, TimerKind.MAX_CALL, timings.maxCall)
        diagnosticsFlow.update { it.copy(ice = iceSummary(offer.servers)) }
        // The callee gathers no address before the member answers (CALLS-PLAN §2 step 6).
        s.lane.trySend {
            // The cryptors are made for the suite chosen when the offer was checked, the one the keys will be for.
            val sdp = engine.acceptOffer(offer.sdp, offer.servers, offer.suite, offer.media, s.videoOn)
            post(Msg.Gathering(s.seq))
            // Not cancellable between the answer's return and the keys' hand-over: a hang-up at that instant must
            // not leave the keys with nobody to wipe them.
            withContext(NonCancellable) {
                val keys = signalling.answer(offer.callId, sdp, engine.suites)
                try {
                    handKeys(engine, keys)
                } finally {
                    keys.wipe()
                }
            }
            post(Msg.Answered(s.seq))
        }
        applyRemote(s)
    }

    private fun onAnswered(s: Session) {
        s.keysSet = true
        publish(s) // the answer is with the vault: keep-alives may go
        s.canSendIce = true
        timer(s, TimerKind.CONNECT, timings.connect)
        scheduleFlush(s, timings.iceBatch)
        startDiagnostics(s)
    }

    /** The other device's SDP is applied in the lane before this runs there: its candidates may follow. */
    private fun applyRemote(s: Session) {
        val engine = s.engine ?: return
        val waiting = s.pendingRemote.toList()
        s.pendingRemote.clear()
        s.lane.trySend {
            if (waiting.isNotEmpty()) engine.addRemoteCandidates(waiting)
            post(Msg.RemoteApplied(s.seq))
        }
    }

    /**
     * The other side's SDP is in: candidates go straight to the engine from now on, and those that came after
     * [applyRemote] took the waiting ones (while the offer or the answer was being applied) follow them.
     */
    private fun onRemoteApplied(s: Session) {
        s.remoteApplied = true
        val engine = s.engine ?: return
        if (s.pendingRemote.isEmpty()) return
        val late = s.pendingRemote.toList()
        s.pendingRemote.clear()
        s.lane.trySend { engine.addRemoteCandidates(late) }
    }

    private fun hangUp(s: Session, reason: CallEnd) {
        s.memberEnded = true
        when {
            s.phase == CallPhase.INCOMING -> finish(s, if (reason == CallEnd.HUNG_UP) CallEnd.DECLINED_HERE else reason, CallReason.DECLINE)
            s.callId == null || s.supersededBy != null -> finish(s, reason, null)
            else -> finish(s, reason, CallReason.HANGUP)
        }
    }

    // --- the vault ---

    @Suppress("CyclomaticComplexMethod")
    private fun onSignal(s: Session?, e: SignalEvent) {
        when (e) {
            is SignalEvent.Offer -> when {
                // A glare's winner, or another call, that already ended: let go in the signalling too.
                hasEnded(e.callId) -> signalling.drop(e.callId)
                // Never on a phone that is locking: the offer is let go, here and in the signalling.
                s == null -> if (!closed) ring(e) else signalling.drop(e.callId)
                // The winner is not answered on a phone that is locking: its offer is let go and the lost call ends here.
                glareWith(s, e) -> when {
                    s.supersededBy != e.callId -> s.glareOffer = e
                    !closed -> takeGlare(s, e)
                    else -> {
                        signalling.drop(e.callId)
                        endForLock(s)
                    }
                }
                else -> Unit // busy here: the vault rings every device, and this one is in another call
            }
            is SignalEvent.Ringing -> if (s != null && s.callId == e.callId && s.phase == CallPhase.CALLING) {
                s.phase = CallPhase.RINGING
                diagnosticsFlow.update { it.copy(tapToRingingMs = elapsedMs() - s.tappedAtMs) }
                countRing(s)
                publish(s)
            }
            is SignalEvent.Answer -> {
                val ringing = s != null && s.callId == e.callId && s.direction == CallDirection.OUTGOING &&
                    (s.phase == CallPhase.CALLING || s.phase == CallPhase.RINGING)
                if (s != null && ringing) countRing(s) // answered before any ringing reached this phone
                when {
                    s != null && ringing && !closed -> takeAnswer(s, e)
                    s != null && ringing -> {
                        // Not taken on a phone that is locking: the keys go, and the call is ended here and now (a lock
                        // overtaken by an unlock may post no hang-up of its own).
                        e.keys.wipe()
                        endForLock(s)
                    }
                    else -> e.keys.wipe()
                }
            }
            is SignalEvent.AnswerRejected -> if (s != null && s.callId == e.callId && s.direction == CallDirection.OUTGOING) {
                finish(s, CallEnd.NOT_ENCRYPTED, CallReason.NOT_ENCRYPTED)
            }
            is SignalEvent.Ice -> if (s != null) onIceEvent(s, e)
            // With no session the end is remembered all the same: its offer may still come (VAULT-MESSAGING §8.4 gives no
            // order), and an idle phone must not ring a call that already ended. Ids are unique (§10.10); the list is bounded.
            is SignalEvent.End -> if (s != null) onEnd(s, e) else rememberEndedOther(e.callId)
            is SignalEvent.Update -> if (s != null && s.callId == e.callId) onUpdate(s, e.update)
        }
    }

    /**
     * The call's own candidates, or those of the call it lost a glare to (its offer held, or waited for), kept for that
     * call ([Session.glareIce]) until it is answered or rung.
     */
    private fun onIceEvent(s: Session, e: SignalEvent.Ice) {
        val forWinner = s.glareOffer?.callId == e.callId || (s.glareOffer == null && s.supersededBy == e.callId)
        when {
            s.callId == e.callId -> onIce(s, e.candidates)
            forWinner -> {
                // Another held call than the one kept for (the held offer was replaced, or let go for another winner):
                // what was kept is not this call's.
                if (s.glareIceFor != e.callId) {
                    s.glareIce.clear()
                    s.glareIceFor = e.callId
                }
                if (s.glareIce.size + e.candidates.size <= MAX_PENDING_CANDIDATES) s.glareIce += e.candidates
            }
        }
    }

    /** Candidates for the call here: to the engine once the other side's SDP is applied, else kept until it is. */
    private fun onIce(s: Session, candidates: List<CallCandidate>) {
        if (candidates.isEmpty()) return
        val engine = s.engine
        if (s.remoteApplied && engine != null) {
            s.lane.trySend { engine.addRemoteCandidates(candidates) }
        } else if (s.pendingRemote.size + candidates.size <= MAX_PENDING_CANDIDATES) {
            s.pendingRemote += candidates
        }
    }

    /** The vault's `call.end` for the call here, for its held glare offer, or for neither. */
    private fun onEnd(s: Session, e: SignalEvent.End) {
        if (s.glareOffer?.callId == e.callId) {
            // The connection's held offer ended (its caller hung up): it is no longer one to ring or answer, and an
            // offer for it delivered again is not either. Its candidates go with it.
            s.glareOffer = null
            s.glareIce.clear()
            rememberEnded(e.callId)
        } else if (s.supersededBy != null && s.supersededBy == e.callId) {
            // The winner itself ended before its offer reached this device: there is nothing to answer, and the vault
            // ended this device's own call already. A late offer for it is not answered or rung.
            rememberEnded(e.callId)
            finish(s, CallEnd.MISSED, null)
        } else if (s.callId == e.callId && s.supersededBy == null) {
            // (While a lost glare waits for its winner, X's own end came already: a second one changes nothing.)
            if (superseded(s, e)) {
                val by = e.supersededBy
                // The winner ended already (its end came before the glare's): nothing to answer or wait for. Kept among the
                // winners, where other calls' ends cannot push it out.
                if (by != null && hasEnded(by)) {
                    rememberEnded(by)
                    finish(s, CallEnd.MISSED, null)
                    return
                }
                settleGlare(s, by)
            } else {
                finish(s, ended(s, e.reason), null)
            }
        } else if (s.callId != e.callId) {
            // Another call's end (its offer not here yet, or one turned away as busy): its late offer is not rung. While
            // the call has no id its own end may be among these (the early events full): no offer for this device's own
            // call comes here, and [onPlaced] ends the call at once when its id turns out to be one of them (the end kept
            // for that: its reason, or the glare's winner).
            rememberEndedOther(e.callId, e.takeIf { s.callId == null })
        }
    }

    /**
     * The vault is locking while this call waits on something the lock refuses (an answer, a glare's winner): it ends here
     * and now as the lock's own hang-up would end it, without waiting for that hang-up (the hook of a lock an unlock overtook posts none).
     */
    private fun endForLock(s: Session) = hangUp(s, CallEnd.LOCKED)

    /**
     * This call lost a glare to [by]: its held offer, when that is the winner and still current, is answered; otherwise the
     * call waits as lost. Not answered on a phone that is locking: the winner's offer is let go, and the lost call ends here
     * at once (nothing is sent: the vault ended it already).
     */
    private fun settleGlare(s: Session, by: String?) {
        val winner = s.glareOffer?.takeIf { it.callId == by && now().isBefore(it.exp) }
        when {
            winner != null && !closed -> takeGlare(s, winner)
            winner != null -> {
                // Lost first: the vault ended this call already, so the end here sends nothing.
                signalling.drop(winner.callId)
                lostGlare(s, by)
                endForLock(s)
            }
            else -> lostGlare(s, by)
        }
    }

    /**
     * Other calls' ends held while the start was out are not dropped with the session: an offer that comes after one of
     * them (VAULT-MESSAGING §8.4 gives no order) is not rung.
     */
    private fun rememberEarlyEnds(s: Session) {
        for (e in s.early) if (e is SignalEvent.End) rememberEndedOther(e.callId)
    }

    /**
     * An incoming call that rang here and has ended: its offer delivered again is not rung (chosen; not in the spec). That
     * includes one still live at the vault until its `exp` (this device's ring timer ran out): a redelivered offer for it
     * does not ring here again.
     */
    private fun rememberIncoming(s: Session) {
        val callId = s.callId ?: return
        if (s.direction == CallDirection.INCOMING) rememberEndedOther(callId)
    }

    /** Whether [callId]'s own end is remembered among [endedOthers] and not also among the [early] events held. */
    private fun ownEndRemembered(callId: String, early: List<SignalEvent>): Boolean =
        callId in endedOthers && early.none { it is SignalEvent.End && it.callId == callId }

    /**
     * The placed call ended already ([carried], its remembered end): it shows that end's reason. A glare it lost shows
     * missed when the winner has ended ([lostToEnded]: kept among the winners, its late offer is not rung, as on the live
     * path), else failed (the winner rings: §10.10 allows a device that does not answer it by itself to ring it). What was
     * held goes where it belongs.
     */
    private fun endPlacedAtOnce(s: Session, early: List<SignalEvent>, carried: SignalEvent.End?, lostToEnded: Boolean) {
        val reason = when {
            lostToEnded -> CallEnd.MISSED
            carried == null || carried.supersededBy != null -> CallEnd.FAILED
            else -> ended(s, carried.reason)
        }
        finish(s, reason, null)
        for (e in early) afterReplay(e)
    }

    /**
     * [callId] ended (another call's end, see [endedOthers]; [end] kept with it in [endedOtherEnds]);
     * a repeat moves it to the newest.
     */
    private fun rememberEndedOther(callId: String, end: SignalEvent.End? = null) {
        endedOthers.remove(callId)
        endedOthers.addLast(callId)
        if (end != null) endedOtherEnds[callId] = end
        if (endedOthers.size > MAX_ENDED_OTHERS) endedOtherEnds.remove(endedOthers.removeFirst())
    }

    /** Whether the call [callId] is known to have ended here ([endedWinners], [endedOthers]). */
    private fun hasEnded(callId: String): Boolean = callId in endedWinners || callId in endedOthers

    private fun rememberEnded(callId: String) {
        if (callId in endedWinners) return // once: a repeat would push out another
        endedWinners.addLast(callId)
        if (endedWinners.size > MAX_ENDED_WINNERS) endedWinners.removeFirst()
    }

    /** [e] is the connection's own call while this device's outgoing call to it still rings: a glare, perhaps. */
    private fun glareWith(s: Session, e: SignalEvent.Offer): Boolean =
        s.direction == CallDirection.OUTGOING && s.connectionId == e.connectionId && e.callId != s.callId &&
            s.supersededBy.let { it == null || it == e.callId } &&
            (s.phase == CallPhase.STARTING || s.phase == CallPhase.CALLING || s.phase == CallPhase.RINGING)

    /** The vault ended this device's ringing outgoing call because the connection's own call won a glare. */
    private fun superseded(s: Session, e: SignalEvent.End): Boolean {
        val by = e.supersededBy
        val own = s.callId
        // Both vaults let the lower call id win (its 26 ASCII bytes): a winner that is not lower is no glare's.
        return by != null && own != null && by < own && e.reason == CallReason.BUSY && s.direction == CallDirection.OUTGOING &&
            (s.phase == CallPhase.CALLING || s.phase == CallPhase.RINGING) && s.supersededBy == null
    }

    /**
     * The winner's offer is not here yet: this call's media goes (the microphone is let go), its screen stays, and the
     * offer is answered when it comes. Nothing is sent: the vault already ended this call.
     */
    private fun lostGlare(s: Session, by: String?) {
        s.supersededBy = by
        s.glareOffer = null
        cancelTimer(s, TimerKind.GATHER)
        cancelTimer(s, TimerKind.ICE_FLUSH)
        s.canSendIce = false
        s.pendingLocal.clear()
        s.pendingRemote.clear()
        // The lost call's queued engine work is dropped, not run on a closed engine.
        s.lane.cancel()
        s.engine?.close()
        s.engine = null
    }

    /**
     * (D21 a) The member asked for this call seconds ago: the winning call [offer] from the same connection is answered
     * here without asking, as soon as this device's own lost call is let go (nothing is sent for it). The answer never
     * carries more media than the lost call did (VAULT-MESSAGING 0.88.14, "Glare"'s table): a lost video call answers a
     * video winner with video; a lost audio call answers any winner with audio.
     */
    private fun takeGlare(s: Session, offer: SignalEvent.Offer) {
        val withVideo = s.media == CallWire.MEDIA_VIDEO && offer.media == CallWire.MEDIA_VIDEO
        val ice = s.glareIceFor(offer.callId)
        release(s)
        val y = incoming(offer)
        // The winner's candidates that came while this device's lost call was the session: waiting with the offer, as
        // a ringing call's own are, and applied with its SDP.
        onIce(y, ice)
        answerIncoming(y, withVideo)
    }

    private fun ring(offer: SignalEvent.Offer) {
        val s = incoming(offer)
        publish(s)
        s.launch { runCatching { signalling.ringing(offer.callId) } }
        // The caller's `call.end{timeout}` normally ends the ringing; this is for a caller that has gone.
        val ringFor = offer.ringFor.plus(timings.incomingGrace).coerceIn(timings.incomingGrace, timings.maxIncomingRing)
        timer(s, TimerKind.RING_IN, ringFor)
    }

    private fun incoming(offer: SignalEvent.Offer): Session {
        val s = newSession(offer.connectionId, CallDirection.INCOMING)
        s.callId = offer.callId
        s.offer = offer
        s.phase = CallPhase.INCOMING
        return s
    }

    private fun takeAnswer(s: Session, e: SignalEvent.Answer) {
        val engine = s.engine
        if (engine == null) {
            e.keys.wipe()
            return
        }
        cancelTimer(s, TimerKind.RING_OUT)
        // Answered: an offer from the connection now is no glare, and is not rung after this call either.
        s.glareOffer = null
        s.phase = CallPhase.CONNECTING
        s.answeredAtMs = elapsedMs()
        s.keysSet = true
        s.keys = e.keys
        // (GC #21468) The call is in form 2 as its answer is: the one source the signalling's updates use too.
        s.formTwo = e.formTwo
        // (C4) A video call answered without video is a voice call: no one-way video.
        s.videoOn = s.media == CallWire.MEDIA_VIDEO && CallMedia.mediaOf(e.sdp) == CallWire.MEDIA_VIDEO
        s.videoWanted = s.videoOn
        // The keys first, then the answer: no frame is ever sent or played without them.
        s.lane.trySend {
            handKeys(engine, e.keys)
            engine.acceptAnswer(e.sdp, s.media)
        }
        applyRemote(s)
        timer(s, TimerKind.CONNECT, timings.connect)
        // ("Nonce uniqueness of video") Every call ends 12 hours after its answer.
        timer(s, TimerKind.MAX_CALL, timings.maxCall)
        startDiagnostics(s)
        publish(s)
    }

    /**
     * (VAULT-MESSAGING 0.100.26) What the other side's (or this member's other device's) `call.end` means here:
     * `not_encrypted` is always "couldn't be encrypted", in any phase; `failed` never is, while the call waits for its
     * first decrypted frame too (this device's own 20 s rule says that).
     */
    private fun ended(s: Session, reason: String): CallEnd = if (reason == CallReason.NOT_ENCRYPTED) {
        CallEnd.NOT_ENCRYPTED
    } else when (s.phase) {
        CallPhase.INCOMING -> RINGING_HERE[reason] ?: CallEnd.MISSED
        CallPhase.STARTING, CallPhase.CALLING, CallPhase.RINGING -> RINGING_THERE[reason] ?: CallEnd.FAILED
        CallPhase.CONNECTING, CallPhase.ACTIVE -> ANSWERED[reason] ?: CallEnd.PEER_HUNG_UP
    }

    // --- the media engine ---

    private fun onMedia(s: Session, e: MediaEvent) {
        when (e) {
            is MediaEvent.LocalCandidate -> {
                s.gathered++
                cancelTimer(s, TimerKind.GATHER)
                s.pendingLocal.addLast(e.candidate)
                scheduleFlush(s, timings.iceBatch)
            }
            // Not an end: the stack can finish a round before the phone's network has reported its addresses, and the
            // engine keeps watching the networks (GATHER_CONTINUALLY), so a candidate may still come. The GATHER timer
            // alone decides NO_ADDRESS.
            is MediaEvent.GatheringDone -> Unit
            is MediaEvent.Connection -> onConnection(s, e.state)
            is MediaEvent.Cryptor -> if (cryptorFailed(s, e)) {
                finish(s, CallEnd.NOT_ENCRYPTED, CallReason.NOT_ENCRYPTED)
            } else if (audioDecrypted(e) && s.heldForDecrypt) {
                // Audio's first decrypted frame (GC #21779): a video frame does not lift the hold.
                // The first frame decrypted: the caller holds the same keys. The member's own mute still applies.
                s.heldForDecrypt = false
                cancelTimer(s, TimerKind.DECRYPT)
                s.engine?.setHeld(false)
                publish(s) // the screen's wait ends
            }
            is MediaEvent.Failed -> finish(s, CallEnd.FAILED, CallReason.FAILED)
            is MediaEvent.Camera -> {
                s.frontCamera = e.front
                publish(s)
            }
            // (GC #21845 item 4; owner decision a, GC #21846) The camera stopped on its own: off (the Camera toggle shows
            // off, the self-view goes), the call goes on with audio and the other side's video, and one line says why.
            // (GC #22021 item 3) The engine tells it only of a camera it was running on the member's choice, so a stop
            // that comes after the app went to the background (the camera turned off for it meanwhile) is still one:
            // the choice goes off, and the line waits for the return.
            MediaEvent.CameraStopped -> if (s.videoOn && s.cameraChoice) {
                s.cameraChoice = false
                publish(s)
                if (inBackground) s.cameraStoppedLineOwed = true else cameraStoppedLine(s)
            }
        }
    }

    private fun onConnection(s: Session, state: MediaConnection) {
        when (state) {
            MediaConnection.CONNECTED -> if (s.phase == CallPhase.CONNECTING || s.phase == CallPhase.ACTIVE) connected(s)
            MediaConnection.DISCONNECTED -> if (s.phase == CallPhase.ACTIVE) {
                s.reconnecting = true
                publish(s)
            }
            MediaConnection.FAILED ->
                finish(s, if (s.activeSince != null) CallEnd.CONNECTION_LOST else CallEnd.COULD_NOT_CONNECT, CallReason.FAILED)
            MediaConnection.NEW, MediaConnection.CONNECTING, MediaConnection.CLOSED -> Unit
        }
    }

    private fun connected(s: Session) {
        cancelTimer(s, TimerKind.CONNECT)
        cancelTimer(s, TimerKind.GATHER)
        if (s.heldForDecrypt && TimerKind.DECRYPT !in s.timers) timer(s, TimerKind.DECRYPT, timings.decrypt)
        if (s.activeSince == null) {
            s.activeSince = now()
            s.answeredAtMs?.let { at -> diagnosticsFlow.update { it.copy(answerToMediaMs = elapsedMs() - at) } }
        }
        s.phase = CallPhase.ACTIVE
        s.reconnecting = false
        publish(s)
        // (GC #21468) An offer held while the call first connected is answered now, if its window is still open.
        if (s.peerOffer != null) updateWork(s)
    }

    /**
     * Frames that do not decrypt are never played, and the call does not go on without them. A missing key is a
     * failure only once the keys have been set: before the answer the caller has none, and sends nothing.
     */
    private fun cryptorFailed(s: Session, e: MediaEvent.Cryptor): Boolean = when (e.state) {
        CryptorState.DECRYPTION_FAILED, CryptorState.ENCRYPTION_FAILED, CryptorState.INTERNAL_ERROR, CryptorState.UNKNOWN -> true
        CryptorState.MISSING_KEY -> s.keysSet && s.phase == CallPhase.ACTIVE
        CryptorState.NEW, CryptorState.OK -> false
    }

    // --- timers ---

    private fun timer(s: Session, kind: TimerKind, after: Duration) {
        s.timers.remove(kind)?.cancel()
        // (GC #21795 item 5) Each timer a generation of its own: a message of one cancelled, or replaced by a newer one
        // of the same kind, is stale even if a timer of its kind is registered again.
        val gen = ++timerGenNext
        s.timerGen[kind] = gen
        s.timers[kind] = s.launch {
            delay(after.toMillis())
            post(Msg.Timer(s.seq, kind, gen))
        }
    }

    private fun cancelTimer(s: Session, kind: TimerKind) {
        s.timers.remove(kind)?.cancel()
        s.timerGen.remove(kind)
    }

    /** The last timer generation given ([timer]). */
    private var timerGenNext = 0L

    /** Tests: the generation of the registered timer of kind [kind] (a [TimerKind] name), or null. */
    internal fun timerGenForTest(kind: String): Long? = session?.timerGen?.get(TimerKind.valueOf(kind))

    /**
     * Tests: a timer message of kind [kind] with generation [gen] queued as a real one is, so that a test can queue one
     * just ahead of or behind what cancels it (the order a real dispatcher can make).
     */
    internal fun queueTimerForTest(kind: String, gen: Long) {
        val s = session ?: return
        post(Msg.Timer(s.seq, TimerKind.valueOf(kind), gen))
    }

    @Suppress("CyclomaticComplexMethod") // one branch per timer
    private fun onTimer(s: Session, kind: TimerKind, gen: Long) {
        // A lost glare waits for its winner: only its ring timer still counts (a timer already queued is stale).
        if (s.supersededBy != null && kind != TimerKind.RING_OUT) return
        // (GC #21354, #21795 item 5) An update's timer already in the inbox when it was cancelled (the vault's {} just
        // before the answer's window ended, say), or replaced by a newer one of its kind, is stale: only the registered
        // generation counts.
        if (kind in UPDATE_TIMERS && (kind !in s.timers || s.timerGen[kind] != gen)) return
        when (kind) {
            TimerKind.RING_OUT -> ringOutOver(s)
            // Nothing is sent: the missed call is recorded by this member's vault when the caller's timeout arrives.
            TimerKind.RING_IN -> if (s.phase == CallPhase.INCOMING) finish(s, CallEnd.MISSED, null)
            TimerKind.GATHER -> if (s.gathered == 0) finish(s, CallEnd.NO_ADDRESS, CallReason.FAILED)
            TimerKind.CONNECT -> if (s.phase == CallPhase.CONNECTING) finish(s, CallEnd.COULD_NOT_CONNECT, CallReason.FAILED)
            TimerKind.DECRYPT -> if (s.heldForDecrypt) finish(s, CallEnd.NOT_ENCRYPTED, CallReason.NOT_ENCRYPTED)
            TimerKind.ICE_FLUSH -> flush(s)
            TimerKind.NET_SETTLE -> {
                s.updateOwed = true
                s.restartIce = true
                s.restartGen++
                updateWork(s)
            }
            TimerKind.MAX_CALL -> hangUp(s, CallEnd.HUNG_UP)
            TimerKind.VIDEO_ASK -> videoAskOver(s)
            TimerKind.DROP_RETRY -> if (s.dropPending) {
                s.updateOwed = true
                updateWork(s)
            }
            // The change refused busy goes again, unless it went meanwhile. Its entry goes first, so that the change
            // is not held back by its own timer.
            TimerKind.UPDATE_RETRY -> {
                s.timers.remove(TimerKind.UPDATE_RETRY)
                updateWork(s)
            }
            TimerKind.UPDATE_ROLLBACK -> ownUpdateUnanswered(s)
            TimerKind.UPDATE_ANSWER_WINDOW -> updateAnswerUnanswered(s)
        }
    }

    private fun ringOutOver(s: Session) {
        when {
            // The glare's winner never came: busy, as before C2; the vault already ended this call.
            s.supersededBy != null -> finish(s, CallEnd.BUSY, null)
            s.phase == CallPhase.CALLING || s.phase == CallPhase.RINGING -> finish(s, CallEnd.NO_ANSWER, CallReason.TIMEOUT)
        }
    }

    // --- this device's candidates ---

    private fun scheduleFlush(s: Session, after: Duration) {
        if (s.flushScheduled || !s.canSendIce || s.pendingLocal.isEmpty()) return
        s.flushScheduled = true
        timer(s, TimerKind.ICE_FLUSH, after)
    }

    /** Sends up to 16 candidates in one `call.ice`, then waits [CallTimings.iceInterval] before the next. */
    @Suppress("ReturnCount")
    private fun flush(s: Session) {
        s.flushScheduled = false
        val callId = s.callId ?: return
        if (!s.canSendIce || s.pendingLocal.isEmpty()) return
        // (C4) An ICE restart's candidates wait until its offer is accepted (the other side cannot use them before).
        if (holdingLocalCandidates(s)) return
        if (s.iceMessages >= timings.maxIceMessages) {
            s.pendingLocal.clear()
            return
        }
        val batch = List(minOf(CallLimits.MAX_CANDIDATES, s.pendingLocal.size)) { s.pendingLocal.removeFirst() }
        s.iceMessages++
        // A candidate that could not be sent is lost, like any ephemeral message; the call's own timeouts cover it.
        s.launch { runCatching { signalling.ice(callId, batch) } }
        scheduleFlush(s, timings.iceInterval)
    }

    // --- state ---

    private fun startDiagnostics(s: Session) {
        val engine = s.engine ?: return
        s.launch {
            while (true) {
                delay(timings.diagnosticsEvery.toMillis())
                val media = runCatching { engine.diagnostics() }.getOrNull() ?: continue
                diagnosticsFlow.update { it.copy(media = media) }
                media.relayed?.let { r -> post(Msg.Path(s.seq, r, media.local, media.remote)) }
                // A second audio stream is RTP on an SSRC nobody announced, in the one section the call has: its
                // frames go through the same decryption and are dropped, and the call does not go on beside it.
                if (media.inboundAudioStreams > 1) post(Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED))
                // (C4, the lead's note GC #21537) A second video stream likewise, once it has lasted the window (a
                // re-added sender's new stream can overlap the old one's last packets for a moment).
                post(Msg.VideoStreams(s.seq, media.inboundVideoPackets))
            }
        }
    }

    /** (C4, the lead's notes GC #21537, #21779) All four of the call's keys in one hand-over, every call. */
    private suspend fun handKeys(engine: MediaEngine, k: MediaKeys) {
        engine.setKeys(k.suite, k.send, k.receive, k.sendVideo, k.receiveVideo)
    }

    // --- (C4) updates: an ICE restart after a network change (VAULT-MESSAGING 0.98.0 "Changing a call") ---

    /** The phone's default network changed: an ICE restart follows after [CallTimings.networkSettle] with no other change. */
    fun networkChanged() = post(Msg.NetworkChanged)

    /** A call can be updated while it is active (or connecting again) in form 2, never while it rings. */
    private fun updatable(s: Session): Boolean =
        s.callId != null && s.formTwo && (s.phase == CallPhase.ACTIVE || s.phase == CallPhase.CONNECTING && s.activeSince != null)

    /**
     * Sends an ICE-restart offer with `seq` one more than the highest seen, only when this device holds no offer of
     * its own, answers none and holds no unanswered offer of the other's, and no `busy` retry is pending (else it is
     * owed until then). An update keeps the call's media: audio until video comes (C4 part 3). The offer is made on
     * the engine's lane and sent off it, so a slow vault holds no candidate or other engine work back.
     */
    @Suppress("ReturnCount") // each reason not to send is its own return
    private fun startUpdate(s: Session) {
        if (!updatable(s)) return
        dropExpiredPeerOffer(s)
        if (updateInHand(s)) {
            s.updateOwed = true
            return
        }
        val engine = s.engine ?: return
        s.updateOwed = false
        val seq = s.updateHighest + 1
        if (seq > CallWire.MAX_UPDATE_SEQ) return
        s.ownUpdate = seq
        s.ownUpdateOpen = false
        s.ownUpdateAnswered = false
        // (C4) Video while the member wants it, never while a drop is pending (GC #21315); an ICE restart after a change of
        // network only.
        val video = s.videoWanted && !s.dropPending
        s.ownUpdateMedia = if (video) CallWire.MEDIA_VIDEO else CallWire.MEDIA_AUDIO
        s.ownUpdateAdds = false // the engine tells with the offer made

        // (GC #21795 item 2) A restart stays owed until a restart offer is answered and applied (onUpdateApplied): a
        // resend after busy, a stale seq or a lost glare is a restart too.
        val restart = s.restartIce
        s.ownUpdateRestart = restart
        s.ownRestartGen = s.restartGen
        s.lane.trySend {
            val made = try {
                val sdp = engine.createUpdateOffer(restart, video)
                Msg.UpdateOfferMade(s.seq, seq, sdp, adds = engine.updateAddsVideo)
            } catch (e: CancellationException) {
                throw e
            } catch (_: MediaNotEncryptedException) {
                // (GC #21848 item 5) This device's own offer broke the SSRC or Sections rule: the call ends, as the
                // answer paths do, never retried as an ordinary failure.
                Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED)
            } catch (_: CallSecurityException) {
                Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED)
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                Msg.UpdateOfferMade(s.seq, seq, null)
            }
            post(made)
        }
    }

    /** An offer of this device's own, an answer, the other side's offer waiting, or a `busy` retry pending. */
    private fun updateInHand(s: Session): Boolean =
        s.ownUpdate != null || s.answeringUpdate != null || s.peerOffer != null || s.videoAsk != null ||
            TimerKind.UPDATE_RETRY in s.timers

    /**
     * After every step of an update: the other side's pending offer is served first ([servePeerOffer]), then a change
     * owed goes ([startUpdate] waits for whatever is still in hand).
     */
    private fun updateWork(s: Session) {
        servePeerOffer(s)
        if (s.updateOwed) startUpdate(s)
    }

    /** The other side's pending offer whose window is over is let go: it can no longer be answered. */
    private fun dropExpiredPeerOffer(s: Session) {
        val (u, at) = s.peerOffer ?: return
        if (elapsedMs() - at >= (u.window?.lasts?.toMillis() ?: 0L)) {
            s.peerOffer = null
            peerOfferHandled(s)
        }
    }

    /**
     * (GC #21468) The other side's offer was handled (answered, or let go at its window's end): a change of this device's
     * own that waited after `busy` goes now rather than at the end of the 30 s.
     */
    private fun peerOfferHandled(s: Session) {
        cancelTimer(s, TimerKind.UPDATE_RETRY)
    }

    /** A form 2 call answered and finding its first path: an offer then waits for it to be active. */
    private fun connectingFirst(s: Session): Boolean =
        s.callId != null && s.formTwo && s.phase == CallPhase.CONNECTING && s.activeSince == null

    /**
     * The other side's offer is answered as soon as nothing in hand stands in its way, and never dropped while its
     * window is open:
     * - this device answering another offer, or applying the answer to its own: after that;
     * - the caller's own offer not yet accepted by its vault: set aside (its vault decides; `busy` if the other's
     *   was first, and it is answered then);
     * - otherwise (the callee in a glare, the caller's own offer in its grace): its own is rolled back first, then
     *   the other's answered; the callee sends its own change again after.
     */
    @Suppress("ReturnCount")
    private fun servePeerOffer(s: Session) {
        dropExpiredPeerOffer(s)
        val (u, at) = s.peerOffer ?: return
        val engine = s.engine ?: return
        if (s.answeringUpdate != null) return
        if (s.ownUpdate != null) {
            if (s.ownUpdateAnswered) return
            if (!s.ownUpdateOpen && s.direction == CallDirection.OUTGOING) return
            // Its own change goes again after, whichever side (GC #21354: the caller's own, rolled back in its grace, too).
            s.updateOwed = true
            // ("Glare inside a call") A lost offer with video, and the other side's offer with video: answered with video
            // without asking again.
            s.lostVideoOffer = s.ownUpdateMedia == CallWire.MEDIA_VIDEO
            // The callee's offer that lost the glare is set aside by the caller: it was never applied there.
            rollBackOwn(s, retrying = true, reached = s.direction == CallDirection.OUTGOING)
        }
        s.peerOffer = null
        answerUpdate(s, engine, u, at)
    }

    private fun onUpdateOfferMade(s: Session, m: Msg.UpdateOfferMade) {
        if (s.ownUpdate != m.update) return
        s.ownUpdateAdds = m.adds
        val sdp = m.sdp
        val callId = s.callId
        if (sdp == null || callId == null) {
            rollBackOwn(s, reached = false) // never made
            retryDrop(s)
            updateWork(s)
            return
        }
        s.launch {
            val sent = try {
                Msg.UpdateSent(s.seq, m.update, signalling.updateOffer(callId, m.update, s.ownUpdateMedia, sdp), null)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Msg.UpdateSent(s.seq, m.update, null, e)
            }
            post(sent)
        }
    }

    @Suppress("ReturnCount") // already answered, open, and an own offer failing its own check
    private fun onUpdateSent(s: Session, m: Msg.UpdateSent) {
        // Answered already: the other side has the offer, so its vault accepted it; a late window or error changes nothing.
        if (s.ownUpdate != m.update || s.ownUpdateAnswered) return
        val window = m.window
        if (window != null) {
            // Open: the offerer rolls back only exp - now + 5 s after receipt (the vault's clock), so a late answer is
            // usable. Its new candidates, held until now, go.
            ownOfferAccepted(s, m.update)
            s.ownUpdateOpen = true
            timer(s, TimerKind.UPDATE_ROLLBACK, window.lasts.plus(UPDATE_GRACE))
            updateWork(s)
            return
        }
        if (m.error is CallSecurityException || m.error is MediaNotEncryptedException) {
            // (GC #21848 item 5) This device's own offer failed its own check (the SDP against its media): not encrypted,
            // never an ordinary failure retried.
            finish(s, CallEnd.NOT_ENCRYPTED, CallReason.NOT_ENCRYPTED)
            return
        }
        val e = m.error as? VaultOpException
        val highest = e?.highestSeq()
        val stale = highest != null && maxOf(s.updateHighest, highest) + 1 > m.update
        // A refusal by this device's vault (busy, stale, limit, not_found, ...) is definite: the other side never had it.
        rollBackOwn(s, retrying = e?.code == "busy" || stale, reached = (e == null || e.resent) && m.error !is CallNotUpdatableException)
        when {
            // The other side's offer is open at the vault: answered first (glare: the one set aside), then this
            // device's own change again after 30 s.
            e?.code == "busy" -> {
                s.updateOwed = true
                timer(s, TimerKind.UPDATE_RETRY, timings.updateBusyRetry)
            }
            // A stale seq (or both sides offered the same one): caught up and sent again while one above the highest
            // known is above the seq refused, so this cannot loop.
            stale -> {
                s.updateHighest = maxOf(s.updateHighest, highest ?: 0)
                s.updateOwed = true
            }
            // not_found, limit, unsupported_type, no answer: the call goes on as it was, and ends by its own rules; a
            // pending drop is tried again ([retryDrop]).
            else -> retryDrop(s)
        }
        updateWork(s)
    }

    /**
     * The own offer [seq] is known accepted by its vault (its window, or the other side's answer to it: [byVault] false).
     */
    private fun ownOfferAccepted(s: Session, seq: Int, byVault: Boolean = true) {
        // (GC #21959 item 2) The seq used again, and this copy accepted by its vault: the undone add's mark at that seq
        // goes. A stale refusal of the reuse keeps it (its first copy was accepted). (GC #21986) An answer alone may be
        // the first copy's: the mark then waits for that answer to apply ([onUpdateApplied]).
        if (byVault && s.undoneOwnAdd == seq) s.undoneOwnAdd = null
        // (GC #22230 item 3) Likewise a rollback at that seq: it was of an earlier copy, which its vault never took, so
        // a late answer at the seq is this copy's, and asks for no restoring offer. Only the vault's own acceptance says
        // so: an answer alone may be the first copy's.
        if (byVault && s.rolledBackUpdate == seq) s.rolledBackUpdate = null
        s.updateHighest = maxOf(s.updateHighest, seq)
        s.iceMessages = 0 // an accepted offer starts the call's 256 count again
        scheduleFlush(s, timings.iceBatch)
    }

    /** Whether this device's own candidates wait: an offer of its own is out and not yet accepted by its vault. */
    private fun holdingLocalCandidates(s: Session): Boolean = s.ownUpdate != null && !s.ownUpdateOpen

    /** The own offer's window passed unanswered: rolled back; the call goes on as it was. */
    private fun ownUpdateUnanswered(s: Session) {
        if (s.ownUpdate == null || !s.ownUpdateOpen || s.ownUpdateAnswered) return
        rollBackOwn(s)
        retryDrop(s)
        updateWork(s)
    }

    /**
     * (#21537 item 1; the lead's ruling GC #21795 item 3) A drop stays pending until an audio offer is answered and applied:
     * after a failure it is tried again after [CallTimings.updateBusyRetry], doubling to [DROP_RETRY_MAX] between tries,
     * with no count (the vault's cap of offers bounds them), the camera off meanwhile. A re-add waiting for it is refused.
     */
    private fun retryDrop(s: Session) {
        if (s.reAddAfterDrop) {
            // The re-add waited for a drop that did not go through: refused as an ordinary failure.
            s.reAddAfterDrop = false
            changeFailedLine(s)
        }
        // (The lead's ruling GC #21795 item 3) Tried again while it is pending: 30 s, doubling, at most DROP_RETRY_MAX
        // between tries, with no count (the vault's cap of offers bounds them).
        if (!s.dropPending) return
        val wait = timings.updateBusyRetry.multipliedBy(1L shl s.dropRetries.coerceAtMost(DROP_BACKOFF_STEPS))
        s.dropRetries++
        // Its own timer, which holds nothing back: an ICE restart meanwhile carries the drop itself (it offers audio).
        timer(s, TimerKind.DROP_RETRY, minOf(wait, DROP_RETRY_MAX))
    }

    /**
     * This device's own offer is undone. One the other side has answered (so applied an answer to it) is restored by a
     * fresh offer, owed from here (as for the answerer); one that added video and was answered ends the call
     * ([endForAnUndoneAdd]). [retrying]: its change goes again (a glare lost, `busy`, a stale seq), so a member's change is
     * not a failure yet; else it is counted once ([changeFailed]).
     */
    private fun rollBackOwn(s: Session, retrying: Boolean = false, reached: Boolean = true) {
        val seq = s.ownUpdate ?: return
        if (s.ownUpdateAdds && reached) {
            if (s.ownUpdateAnswered) {
                endForAnUndoneAdd(s)
                return
            }
            s.undoneOwnAdd = seq
        }
        // Counted only when this offer carried the member's change (an ICE restart that fails is not theirs).
        if (!retrying && s.ownUpdateMedia == wantedMedia(s)) changeFailed(s)
        // Candidates gathered for an offer the other side never saw are of no use.
        if (!s.ownUpdateOpen) s.pendingLocal.clear()
        if (s.ownUpdateAnswered) s.updateOwed = true
        s.ownUpdate = null
        s.ownUpdateOpen = false
        s.ownUpdateAnswered = false
        s.rolledBackUpdate = seq
        cancelTimer(s, TimerKind.UPDATE_ROLLBACK)
        val engine = s.engine
        if (engine != null) s.lane.trySend { runCatching { engine.rollbackUpdate() } }
    }

    /**
     * (GC #21889 item 1) The member's accept of the other side's video, undone with its answer (refused, unanswered,
     * expired, not committed): the wish goes back to what the call has, and the change counts as failed once.
     */
    private fun acceptUndone(s: Session) {
        if (s.answerMedia != CallWire.MEDIA_VIDEO || s.videoOn || !s.videoWanted) return
        s.videoWanted = s.videoOn
        changeFailuresFlow.update { it + 1 }
        publish(s)
    }

    /** (GC #21889) A newer update went through: the marks of updates undone before it no longer apply. */
    private fun clearUndoneAdds(s: Session, seq: Int) {
        s.undoneOwnAdd?.let { if (it < seq) s.undoneOwnAdd = null }
        s.undoneAnswerToAdd?.let { if (it < seq) s.undoneAnswerToAdd = null }
    }

    /**
     * (The lead's ruling GC #21848, 2) The other side applied a video add this device undid: the two sides' m-lines differ
     * and no offer can reconcile them. The call ends as an ordinary failure, never as not encrypted, recorded in the
     * diagnostics.
     */
    private fun endForAnUndoneAdd(s: Session) {
        diagnosticsFlow.update { it.copy(endedForAnUndoneAdd = true) }
        // (GC #21889 item 5) In the call's log, as the other ends are: no identifier.
        runCatching { android.util.Log.i(TAG, "call ended: the other side applied a video change undone here") }
        finish(s, CallEnd.FAILED, CallReason.FAILED)
    }

    /** A checked `call.update` from the other device (the signalling has verified it against the call). */
    @Suppress("ReturnCount") // not updatable, no engine, an answer, an offer already seen
    private fun onUpdate(s: Session, u: ReceivedUpdate) {
        if (!updatable(s)) {
            // (GC #21468) An offer that comes while the call first connects is held, and answered once the call is
            // active if its window is still open; anything else before that is not taken up.
            if (connectingFirst(s) && u.role == ReceivedUpdate.ROLE_OFFER && u.seq > s.peerUpdateHighest) {
                s.peerUpdateHighest = u.seq
                s.updateHighest = maxOf(s.updateHighest, u.seq)
                s.peerOffer = u to elapsedMs()
            }
            return
        }
        val engine = s.engine ?: return
        if (u.role == ReceivedUpdate.ROLE_ANSWER) {
            onUpdateAnswer(s, engine, u)
            return
        }
        // An offer: above every offer of the other's seen (while this device's own is open, the caller's may equal or
        // be below its own: the glare case). It waits, if need be, for what is in hand, and is never dropped while
        // its window is open.
        if (u.seq <= s.peerUpdateHighest) return
        s.peerUpdateHighest = u.seq
        s.updateHighest = maxOf(s.updateHighest, u.seq)
        s.peerOffer = u to elapsedMs()
        updateWork(s)
    }

    private fun onUpdateAnswer(s: Session, engine: MediaEngine, u: ReceivedUpdate) {
        when {
            // Only an answer to this device's own offer, at its seq.
            s.ownUpdate == u.seq && !s.ownUpdateAnswered -> {
                // The other side has it: its vault accepted it, whatever this device's vault says later. Its
                // candidates go.
                cancelTimer(s, TimerKind.UPDATE_ROLLBACK)
                s.ownUpdateAnswered = true
                if (!s.ownUpdateOpen) {
                    s.ownUpdateOpen = true
                    ownOfferAccepted(s, u.seq, byVault = false)
                }
                if (u.media == CallWire.MEDIA_VIDEO && s.ownUpdateMedia == CallWire.MEDIA_AUDIO) {
                    videoAnswerToAudio(s, u.seq)
                    return
                }
                s.ownAnswerMedia = u.media
                s.lane.trySend {
                    val ok = try {
                        engine.acceptUpdateAnswer(u.sdp, u.media)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: VideoHistoryMismatchException) {
                        // Their answer omits the section our offer just added: a malformed answer, not an undone add.
                        post(if (s.ownUpdateAdds) Msg.Failed(s.seq, CallEnd.FAILED) else Msg.VideoHistoryDiffers(s.seq))
                        false
                    } catch (_: MediaNotEncryptedException) {
                        post(Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED))
                        false
                    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                        false
                    }
                    post(Msg.UpdateApplied(s.seq, u.seq, ok))
                }
            }
            // An answer to an offer already rolled back: a fresh offer restores the call's current state.
            s.undoneOwnAdd == u.seq -> endForAnUndoneAdd(s)
            s.rolledBackUpdate == u.seq -> {
                s.rolledBackUpdate = null
                s.updateOwed = true
                updateWork(s)
            }
        }
    }

    /**
     * Answers the other device's offer [u], received at [receivedAtMs]: the answer made on the engine's lane but not
     * set ([MediaEngine.prepareUpdateAnswer]), sent off the lane, and set only after its vault's `{}`. With no response
     * by the offer's window (counted from receipt) it is rolled back, and the one resend that follows decides: a late
     * `{}` asks for a restoring offer.
     */
    @Suppress("ReturnCount") // video, no window, a window already over
    private fun answerUpdate(s: Session, engine: MediaEngine, u: ReceivedUpdate, receivedAtMs: Long, acceptVideo: Boolean? = null) {
        // (C4) An offer with video: answered `audio` without asking while a drop is pending (GC #21315) or with no video
        // here; with video, without asking, while the call has video (an ICE restart); else the member chooses first:
        // the camera never turns on by itself.
        val withVideo = videoAnswer(s, engine, u, acceptVideo) ?: run {
            askVideo(s, u, receivedAtMs)
            return
        }
        val window = u.window ?: return
        val left = window.lasts.minusMillis(elapsedMs() - receivedAtMs)
        if (left.isNegative || left.isZero) {
            // Its window is over: handled (a `busy` wait need not run out).
            peerOfferHandled(s)
            return
        }
        s.answeringUpdate = u.seq
        s.answerExpired = null
        s.answerMedia = if (withVideo) CallWire.MEDIA_VIDEO else CallWire.MEDIA_AUDIO
        s.answeringOfferMedia = u.media
        s.answeringAdds = false // the engine tells with the answer prepared (GC #21959)
        timer(s, TimerKind.UPDATE_ANSWER_WINDOW, left)
        s.lane.trySend {
            val sdp = try {
                engine.prepareUpdateAnswer(u.sdp, u.media, withVideo)
            } catch (e: CancellationException) {
                throw e
            } catch (_: VideoHistoryMismatchException) {
                runCatching { engine.rollbackUpdate() }
                post(Msg.VideoHistoryDiffers(s.seq))
                null
            } catch (_: MediaNotEncryptedException) {
                runCatching { engine.rollbackUpdate() }
                post(Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED))
                null
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                runCatching { engine.rollbackUpdate() }
                null
            }
            post(Msg.UpdatePrepared(s.seq, u.seq, sdp, left, adds = sdp != null && engine.updateAddsVideo))
        }
    }

    private fun onUpdatePrepared(s: Session, m: Msg.UpdatePrepared) {
        if (s.answeringUpdate != m.update) return
        s.answeringAdds = m.adds
        val sdp = m.sdp
        val callId = s.callId
        if (sdp == null || callId == null) {
            // Not made (rolled back on the lane already): nothing was sent.
            answerUndone(s)
            updateAnswerDone(s)
            return
        }
        s.launch {
            val answered = try {
                signalling.updateAnswer(callId, m.update, s.answerMedia, sdp, m.window)
                Msg.UpdateAnswered(s.seq, m.update, ok = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: CallSecurityException) {
                // (GC #21889 item 4) This device's own answer refused against its media: not encrypted.
                Msg.Failed(s.seq, CallEnd.NOT_ENCRYPTED)
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                // Refused, or no response: the only evidence that the other side applied it would be a late {} to its
                // resend, which only the window's path waits for (updateAnswerUnanswered, which marks it).
                Msg.UpdateAnswered(s.seq, m.update, ok = false)
            }
            post(answered)
        }
    }

    /** The offer being answered reached the end of its window with no response from this device's vault. */
    private fun updateAnswerUnanswered(s: Session) {
        val seq = s.answeringUpdate ?: return
        s.answerExpired = seq
        if (s.answeringAdds) s.undoneAnswerToAdd = seq // no response: it may have reached the other side
        s.engine?.let { engine -> s.lane.trySend { runCatching { engine.rollbackUpdate() } } }
        answerUndone(s)
        updateAnswerDone(s)
    }

    private fun onUpdateAnswered(s: Session, m: Msg.UpdateAnswered) {
        when {
            s.answeringUpdate == m.update -> {
                val engine = s.engine
                if (m.ok && engine != null) {
                    // Set only after the vault's {}. If setting it fails, the other side has applied an answer this
                    // device has not: a restoring offer follows. The window no longer counts.
                    cancelTimer(s, TimerKind.UPDATE_ANSWER_WINDOW)
                    s.iceMessages = 0 // an accepted offer starts the call's 256 count again
                    s.lane.trySend {
                        val set = runCatching { engine.commitUpdateAnswer() }.isSuccess
                        if (!set) runCatching { engine.rollbackUpdate() }
                        post(Msg.UpdateCommitted(s.seq, m.update, set))
                    }
                    return
                }
                // Refused, or no response by the resend: back to the call as it was.
                engine?.let { s.lane.trySend { runCatching { it.rollbackUpdate() } } }
                answerUndone(s)
                updateAnswerDone(s)
            }
            // The resend after the window got the vault's {}: the other side may apply an answer this device rolled
            // back, so a fresh offer restores the call's current state.
            s.answerExpired == m.update -> {
                s.answerExpired = null
                if (m.ok && s.undoneAnswerToAdd == m.update) {
                    endForAnUndoneAdd(s)
                    return
                }
                if (m.ok) {
                    s.updateOwed = true
                    updateWork(s)
                }
            }
        }
    }

    private fun onUpdateCommitted(s: Session, m: Msg.UpdateCommitted) {
        if (s.answeringUpdate != m.update) return
        if (!m.ok && s.answeringAdds) {
            // (GC #21889) After the vault's {}: the other side applies an answer to its add that this device undid.
            endForAnUndoneAdd(s)
            return
        }
        if (!m.ok) s.updateOwed = true
        if (m.ok) answerCommitted(s, m.update)
        updateAnswerDone(s)
    }

    /**
     * (C4) The answer to the other side's offer [update] is set: the call carries what it said; a drop the member made
     * meanwhile wins (its offer is owed). An answer without video to the other side's offer (it dropped video, or the
     * member said no) ends the wish.
     */
    private fun answerCommitted(s: Session, update: Int) {
        clearUndoneAdds(s, update)
        // The wish ends only when this answer ended video (the other side dropped it) or turned a video offer down; an
        // audio ICE restart of an audio call leaves the member's own add as it is.
        val endsVideo = s.videoOn || s.answeringOfferMedia == CallWire.MEDIA_VIDEO
        // ("{First} switched to a voice call.") The other side dropped the video the call had.
        if (s.videoOn && s.answeringOfferMedia == CallWire.MEDIA_AUDIO) line(s, CallNotice.SWITCHED_TO_VOICE)
        s.videoOn = s.answerMedia == CallWire.MEDIA_VIDEO && !s.dropPending
        if (s.answerMedia == CallWire.MEDIA_AUDIO && endsVideo) s.videoWanted = false
        if (s.answeringOfferMedia == CallWire.MEDIA_AUDIO && s.answerMedia == CallWire.MEDIA_AUDIO) {
            dropApplied(s) // the other side's audio offer, answered and applied: both sides agree on audio
            updateWork(s) // a re-add held back goes
        }
        publish(s)
    }

    /**
     * (The pair on #473) This device's answer was undone (refused, no response, not made). If it was the other side's
     * drop, it already stopped this side's video (a stopped section is not restored): the call shows it, and an audio
     * offer follows so that both sides agree.
     */
    private fun answerUndone(s: Session) {
        acceptUndone(s)
        if (s.videoOn && s.answeringOfferMedia == CallWire.MEDIA_AUDIO) {
            s.videoOn = false
            s.videoWanted = false
            s.updateOwed = true
            publish(s)
        }
    }

    private fun updateAnswerDone(s: Session) {
        s.answeringUpdate = null
        cancelTimer(s, TimerKind.UPDATE_ANSWER_WINDOW)
        peerOfferHandled(s)
        updateWork(s)
    }

    /**
     * A video answer to this device's audio offer [seq]: not used, rolled back (the other side applied it, so a restoring
     * offer follows), the call as it was. (GC #21986) At the undone add's seq while its reuse is out, it is the first
     * copy's answer: the other side applied the add, and the call ends.
     */
    private fun videoAnswerToAudio(s: Session, seq: Int) {
        if (s.undoneOwnAdd == seq) {
            endForAnUndoneAdd(s)
            return
        }
        rollBackOwn(s)
        updateWork(s)
    }

    /**
     * (GC #21986) The undone add's mark at [m]'s seq waits for that answer to apply: applied, it was the reuse's own
     * answer and the mark goes; not applied, it was the first copy's (the add was applied there), and the call ends.
     * Whether the call ended.
     */
    private fun undoneAddAnswerSettled(s: Session, m: Msg.UpdateApplied): Boolean {
        val ends = s.undoneOwnAdd == m.update && !m.ok
        when {
            s.undoneOwnAdd != m.update -> Unit
            m.ok -> s.undoneOwnAdd = null
            else -> endForAnUndoneAdd(s)
        }
        return ends
    }

    private fun onUpdateApplied(s: Session, m: Msg.UpdateApplied) {
        if (s.ownUpdate != m.update || undoneAddAnswerSettled(s, m)) return
        if (!m.ok) {
            // Not usable here, but the other side applied it: rolled back, and a restoring offer follows.
            rollBackOwn(s)
            updateWork(s)
            return
        }
        // Answered and applied (counted as accepted when the answer came: onUpdateAnswer). (GC #21941 item 4) A completed
        // exchange: the marks of undone adds before it go.
        clearUndoneAdds(s, m.update)
        if (s.ownUpdateRestart) {
            // The restart went through, unless the network changed again since this offer was made (GC #21848 item 4).
            if (s.ownRestartGen == s.restartGen) s.restartIce = false
            s.ownUpdateRestart = false
        }
        s.ownUpdate = null
        s.ownUpdateOpen = false
        s.ownUpdateAnswered = false
        // (C4) The call now carries what both said: video only if both did. An audio offer answered and applied ends a
        // pending drop (GC #21537 item 1); the member's change, if any, is done.
        // The member's change is done only when this offer carried it (an ICE restart in flight when they asked is not it:
        // their change is still owed); the other side's no to it is an answer too, not a failure.
        val carried = s.ownUpdateMedia == wantedMedia(s)
        // (GC #21795 item 4) The change this offer carried is done first, so that a re-add the drop held back starts
        // as a change of its own (counted if it fails).
        if (carried) changeDone(s)
        // A drop the member made meanwhile wins: its offer is owed.
        val hadVideo = s.videoOn
        s.videoOn = s.ownUpdateMedia == CallWire.MEDIA_VIDEO && s.ownAnswerMedia == CallWire.MEDIA_VIDEO && !s.dropPending
        if (s.ownUpdateMedia == CallWire.MEDIA_AUDIO) dropApplied(s)
        // The other side said no to this offer's video: the wish ends. Otherwise only the member's own change moves it.
        if (s.ownUpdateMedia == CallWire.MEDIA_VIDEO && s.ownAnswerMedia == CallWire.MEDIA_AUDIO) videoTurnedDown(s, hadVideo, carried)
        publish(s)
        updateWork(s)
    }

    // --- (C4) video: the member's changes, the other side's offers to add video, the streams ---

    /**
     * The other side answered this device's offer with video audio. [hadVideo]: the call had video, so it dropped it
     * ("{First} switched to a voice call."); else, only for the member's own ask that this offer [carried], "{First}
     * kept the call voice only." (not for a restart that carried video). The wish ends either way.
     */
    private fun videoTurnedDown(s: Session, hadVideo: Boolean, carried: Boolean) {
        when {
            hadVideo -> line(s, CallNotice.SWITCHED_TO_VOICE)
            carried && s.videoWanted && !s.dropPending -> line(s, CallNotice.KEPT_VOICE_ONLY)
        }
        s.videoWanted = false
    }

    private val changeFailuresFlow = MutableStateFlow(0)

    /**
     * (GC #21537 item 8) Changes the member asked for (adding or dropping video) that did not go through, counted once
     * each (a drop's retries once): part 4's "Couldn't change the call. It's still going."
     */
    val changeFailures: StateFlow<Int> = changeFailuresFlow.asStateFlow()

    @Suppress("ReturnCount") // no engine, not updatable, nothing to change
    private fun memberSetsVideo(s: Session, on: Boolean) {
        val engine = s.engine ?: return
        if (!updatable(s) || on && !engine.video) return
        if (on && s.videoAsk != null) {
            // (GC #21826 F11.1) Video tapped while the other side's ask is open: the member's yes to it.
            memberAnswersVideo(s, accept = true)
            return
        }
        val changed = if (on) memberAddsVideo(s) else memberDropsVideo(s)
        if (!changed) return
        s.memberChange = true
        s.memberChangeCounted = false
        s.updateOwed = true
        updateWork(s)
    }

    /** Audio's receiver decrypted a frame (a video frame is not one, GC #21779). */
    private fun audioDecrypted(e: MediaEvent.Cryptor): Boolean =
        e.direction == MediaDirection.RECEIVE && !e.video && e.state == CryptorState.OK

    /** "Video": whether a change is owed now. */
    @Suppress("ReturnCount") // already on, already asked, and the pending drop's two cases
    private fun memberAddsVideo(s: Session): Boolean {
        if (s.videoOn && !s.dropPending) return false
        // (GC #21795 nit) Video already asked for and on its way: a second tap sends nothing more.
        if (s.videoWanted && !s.dropPending && !s.reAddAfterDrop) return false
        if (s.dropPending) {
            // (The lead's ruling on #474) With the drop's audio offer still out, the add goes once it is applied;
            // with no drop in flight (it failed and waits for its retry), it is refused as an ordinary failure,
            // counted once, the drop pending as before. A re-add before the drop is negotiated would make a third
            // section.
            if (s.ownUpdate != null && s.ownUpdateMedia == CallWire.MEDIA_AUDIO) {
                s.reAddAfterDrop = true
            } else {
                changeFailedLine(s)
            }
            return false
        }
        s.dropRetries = 0
        cancelTimer(s, TimerKind.DROP_RETRY)
        s.videoWanted = true
        // The member's own choice: the camera on again (a drop turned it off).
        s.cameraChoice = true // the camera starts once the answer has video ([applyCamera])
        publish(s) // "Asking {First} to turn on video…"
        return true
    }

    /** "Voice only": whether a change is owed now. It takes effect here at once (GC #21315). */
    @Suppress("ReturnCount") // a waiting re-add cancelled, or nothing to drop
    private fun memberDropsVideo(s: Session): Boolean {
        // (GC #21795 item 4) A drop again while the drop's offer is out: the re-add asked for meanwhile is cancelled.
        if (s.reAddAfterDrop) {
            s.reAddAfterDrop = false
            return false
        }
        if (!s.videoOn && !s.videoWanted) return false
        // The camera off; the section stops with the offer.
        s.dropPending = true
        s.dropRetries = 0
        s.videoWanted = false
        s.videoOn = false
        publish(s)
        return true
    }

    /**
     * Whether the other side's offer [u] is answered with video: never while a drop is pending or with no video here;
     * the member's [acceptVideo] when given; with video, without asking, while the call has video or after a glare lost
     * by this device's own video offer; null: the member is asked.
     */
    private fun videoAnswer(s: Session, engine: MediaEngine, u: ReceivedUpdate, acceptVideo: Boolean?): Boolean? {
        val lostVideo = s.lostVideoOffer
        s.lostVideoOffer = false
        return when {
            u.media != CallWire.MEDIA_VIDEO || s.dropPending || !engine.video -> false
            acceptVideo != null -> acceptVideo
            s.videoOn || lostVideo -> true
            else -> null
        }
    }

    /** What the member wants the call to carry now. */
    private fun wantedMedia(s: Session): String =
        if (s.videoWanted && !s.dropPending) CallWire.MEDIA_VIDEO else CallWire.MEDIA_AUDIO

    /** The member's change went through. */
    private fun changeDone(s: Session) {
        s.memberChange = false
    }

    /**
     * Both sides now agree on audio: an offer with media audio answered and applied, this device's own (GC #21537 item 1)
     * or the other side's (the lead's ruling GC #21795 item 3). A pending drop ends; a re-add the member asked for while it
     * was out goes now, as a change of its own.
     */
    private fun dropApplied(s: Session) {
        if (!s.dropPending && !s.reAddAfterDrop) return
        s.dropPending = false
        s.dropRetries = 0
        cancelTimer(s, TimerKind.DROP_RETRY)
        if (s.reAddAfterDrop) {
            s.reAddAfterDrop = false
            s.videoWanted = true
            s.memberChange = true
            s.memberChangeCounted = false
            s.updateOwed = true
            s.cameraChoice = true // the camera starts once the answer has video ([applyCamera])
        }
    }

    /** An own offer failed (rolled back): a member's change is counted once; adding video then ends, a drop stays pending. */
    private fun changeFailed(s: Session) {
        if (!s.memberChange) return
        if (!s.dropPending && s.videoWanted == s.videoOn) {
            // (GC #21826 F11.2) The member's wish is already met (a lost glare answered with video): not a failure.
            changeDone(s)
            return
        }
        if (!s.memberChangeCounted) changeFailedLine(s)
        s.memberChangeCounted = true
        if (!s.dropPending) {
            s.memberChange = false
            s.videoWanted = s.videoOn
        }
    }

    /** The other side offers to add video: the member is asked, within the offer's window. */
    @Suppress("ReturnCount") // no window, its time already over
    private fun askVideo(s: Session, u: ReceivedUpdate, receivedAtMs: Long) {
        // ("Changing a call") The prompt counts down to exp - 5 s on the vault's clock; then the offer is answered audio.
        val left = (u.window ?: return).lasts.minusMillis(elapsedMs() - receivedAtMs).minus(UPDATE_GRACE)
        if (left.isNegative || left.isZero) {
            answerUpdate(s, s.engine ?: return, u, receivedAtMs, acceptVideo = false)
            return
        }
        s.videoAsk = u to receivedAtMs
        timer(s, TimerKind.VIDEO_ASK, left)
        publish(s)
    }

    private fun memberAnswersVideo(s: Session, accept: Boolean) {
        val (u, at) = s.videoAsk ?: return
        val engine = s.engine ?: return
        s.videoAsk = null
        cancelTimer(s, TimerKind.VIDEO_ASK)
        publish(s)
        // The member's tap: the camera starts with the call's video, once this answer is applied ([applyCamera]); and the
        // member now wants video, so a Voice only before the answer lands is a drop (GC #21826 F11.3).
        if (accept && !s.dropPending) {
            s.cameraChoice = true
            s.videoWanted = true
        }
        answerUpdate(s, engine, u, at, acceptVideo = accept)
        updateWork(s)
    }

    /** No choice by exp - 5 s: answered audio ("Changing a call"); nothing turned on. */
    private fun videoAskOver(s: Session) = memberAnswersVideo(s, accept = false)

    /**
     * (GC #21537, the pair on #473) A second inbound video stream receiving at the same time as another, for
     * [CallTimings.videoStreamWindow], ends the call; a stream that ended (no new packets) does not count.
     */
    private fun onVideoStreams(s: Session, packets: Map<Long, Long>) {
        val count = packets.count { (ssrc, n) -> n > (s.videoPacketsSeen[ssrc] ?: 0L) }
        s.videoPacketsSeen = packets
        if (count <= 1) {
            s.secondVideoSinceMs = null
            return
        }
        val since = s.secondVideoSinceMs ?: elapsedMs().also { s.secondVideoSinceMs = it }
        if (elapsedMs() - since >= timings.videoStreamWindow.toMillis()) finish(s, CallEnd.NOT_ENCRYPTED, CallReason.NOT_ENCRYPTED)
    }

    /**
     * (GC #21900 item 4) "Your camera stopped.": told now (the camera only runs in front), and told again on the return
     * if the member left within the time it shows ([cameraStoppedLineSeen]), so the toggle off never comes without its
     * reason.
     */
    private fun cameraStoppedLine(s: Session) {
        // In the background the camera is already off ([applyCamera]): a stop is told only while it ran, in front.
        s.cameraStoppedLineAtMs = elapsedMs()
        line(s, CallNotice.CAMERA_STOPPED)
    }

    private fun cameraStoppedLineSeen(s: Session, background: Boolean) {
        val at = s.cameraStoppedLineAtMs
        if (background && at != null && elapsedMs() - at < LINE_SHOWN_MS) s.cameraStoppedLineOwed = true
        if (!background && s.cameraStoppedLineOwed) {
            s.cameraStoppedLineOwed = false
            s.cameraStoppedLineAtMs = elapsedMs()
            line(s, CallNotice.CAMERA_STOPPED)
        }
    }

    /** A one-time line for [s]'s call (GC #21845 item 6). */
    private fun line(s: Session, notice: CallNotice) {
        noticesFlow.tryEmit(CallLine(notice, s.callId))
    }

    /** A change of the member's own failed: counted once, and its line ("Couldn't change the call.") for this call. */
    private fun changeFailedLine(s: Session) {
        changeFailuresFlow.update { it + 1 }
        line(s, CallNotice.CHANGE_FAILED)
    }

    private fun publish(s: Session) {
        applyCamera(s)
        stateFlow.value = CallState.Live(
            s.connectionId, s.direction, s.phase, s.callId, s.muted, s.activeSince, s.reconnecting, s.keysSet, s.formTwo,
            s.heldForDecrypt, video = s.videoOn, videoAsked = s.videoAsk != null,
            // A ringing call's media is its offer's until the answer sets the call's own.
            videoCall = s.media == CallWire.MEDIA_VIDEO || (s.phase == CallPhase.INCOMING && s.offer?.media == CallWire.MEDIA_VIDEO),
            askingVideo = s.videoWanted && !s.videoOn && !s.dropPending && s.phase == CallPhase.ACTIVE,
            cameraOn = s.cameraChoice,
            frontCamera = s.frontCamera,
            cameraRunning = s.cameraApplied == true,
            canSwitchCamera = s.engine?.canSwitchCamera == true,
        )
    }

    /** The `call.end` reason this device sends for its own failure [end] (0.100.26): `not_encrypted` only for that. */
    private fun wireReason(end: CallEnd): String =
        if (end == CallEnd.NOT_ENCRYPTED) CallReason.NOT_ENCRYPTED else CallReason.FAILED

    /** Ends the call here; [tell] is the `call.end` reason for the vault, or null when nothing is to be sent. */
    private fun finish(s: Session, reason: CallEnd, tell: String?) {
        if (session !== s) return
        // A held offer whose own end is held too (the call ends before it had its id: a refused or failed start) has
        // ended: it is not rung below.
        forgetEndedGlareOffer(s, s.early)
        rememberEarlyEnds(s)
        val held = s.glareOffer
        // Its candidates: those kept with it, and those still among the call's early events.
        val heldIce = held?.let { h ->
            val early = s.early.filterIsInstance<SignalEvent.Ice>().filter { it.callId == h.callId }.flatMap { it.candidates }
            (s.glareIceFor(h.callId) + early).take(MAX_PENDING_CANDIDATES)
        }.orEmpty()
        release(s)
        val callId = s.callId
        if (tell != null && callId != null) sendEnd(callId, tell)
        if (callId == null) endPending(s.pendingIds)
        rememberIncoming(s)
        // `call.start` may still be answered for a call without its id: the call it placed is ended when it is (onPlaced).
        val duration = s.activeSince?.let { Duration.between(it, now()) }
        if (duration != null) countPath(s)
        stateFlow.value = CallState.Ended(s.connectionId, s.direction, reason, callId, duration)
        // The connection's own call that arrived while this one rang to it is not lost when this one ended another way
        // (the vault, the other side, a refusal of `call.start` such as `busy`, a failure): it rings. Never after this
        // member's own end, a lock's above all, and never while the vault is not open on this phone ([closed]): nobody
        // would see it, and a lock would decline it unseen.
        val rings = held?.takeIf { !s.memberEnded && now().isBefore(it.exp) }
        // Not rung: let go in the signalling too (a lock's own hang-up included, which sets memberEnded).
        if (rings != null && !closed) {
            ring(rings)
            // Its candidates that came meanwhile wait for its answer, as a ringing call's own do.
            session?.takeIf { it.callId == rings.callId }?.let { onIce(it, heldIce) }
        } else {
            held?.let { signalling.drop(it.callId) }
        }
    }

    /** The candidates kept for [callId] alone ([Session.glareIceFor]); none when they are another call's. */
    private fun Session.glareIceFor(callId: String): List<CallCandidate> = if (glareIceFor == callId) glareIce.toList() else emptyList()

    /**
     * A held glare offer whose own end is among [early] has ended, as [onEnd] treats one live: it is let go and
     * remembered before they are applied (or dropped, when the call ends before it has its id). So the glare's end does
     * not answer it, the call is missed when the winner's end is applied, and a call that ends otherwise does not ring it.
     */
    private fun forgetEndedGlareOffer(s: Session, early: List<SignalEvent>) {
        val held = s.glareOffer ?: return
        if (early.none { it is SignalEvent.End && it.callId == held.callId }) return
        s.glareOffer = null
        s.glareIce.clear()
        rememberEnded(held.callId)
    }

    /**
     * An outgoing call's first ringing or answer: its tap-to-ring time, kept with the last [TAP_TO_RING_KEPT]. An answer
     * that comes while the phone is locking counts too: the other phone did answer, and this is a signalling time.
     */
    private fun countRing(s: Session) {
        // Both callers are an outgoing call's ringing or answer.
        if (!keepTapToRing || s.ringCounted) return
        s.ringCounted = true
        val ms = elapsedMs() - s.tappedAtMs
        tapToRingFlow.update { (it + ms).takeLast(TAP_TO_RING_KEPT) }
    }

    private fun onPath(s: Session, m: Msg.Path) {
        if (s.relayed != null && s.relayed != m.relayed) s.pathChanged = true
        s.relayed = m.relayed
        s.localEnd = m.local
        s.remoteEnd = m.remote
    }

    /**
     * A connected call ended: its path is counted, by the last one the stack reported (relayed, direct, or not said), and
     * with a [pathLog] recorded with why ([CallPathRecord]).
     */
    private fun countPath(s: Session) {
        pathsFlow.update {
            when (s.relayed) {
                true -> it.copy(relayed = it.relayed + 1)
                false -> it.copy(direct = it.direct + 1)
                null -> it.copy(unknown = it.unknown + 1)
            }
        }
        val log = pathLog ?: return
        val record = CallPathRecord(
            s.relayed, s.localEnd, s.remoteEnd, s.relayOnly, s.pathChanged, outgoing = s.direction == CallDirection.OUTGOING,
        )
        val kept = (pathRecordsFlow.value + record).takeLast(CallPathLog.KEPT)
        pathRecordsFlow.value = kept
        writePaths(log, kept)
    }

    private fun clearPaths(done: CompletableDeferred<Unit>?) {
        val log = pathLog
        if (log != null) {
            pathRecordsFlow.value = emptyList()
            writePaths(log, emptyList())
        }
        done?.complete(Unit)
    }

    /** Lets the call go: its jobs, engine and keys, and what the signalling keeps of it. Publishes nothing and sends nothing. */
    private fun release(s: Session) {
        if (session !== s) return
        session = null
        liveSeq.set(NO_SEQ)
        s.callId?.let { signalling.drop(it) }
        s.lane.close()
        s.job.cancel()
        s.engine?.close()
        s.keys?.wipe()
        s.early.forEach { (it as? SignalEvent.Answer)?.keys?.wipe() }
        s.early.clear()
        s.pendingRemote.clear()
        s.pendingLocal.clear()
        s.glareOffer = null
        s.glareIce.clear()
    }

    /** `call.end` outlives the call: it is durable in the device's outbox once it has been handed over. */
    private fun sendEnd(callId: String, reason: String) {
        pendingEndsFlow.update { it + 1 }
        scope.launch {
            try {
                // A `call.end` is durable (the outbox keeps it until the relay has it): a failure here is not its loss. One
                // held by a mailbox quota goes when the backoff ends; it is logged as held, with no member text (the other
                // side's ring timer bounds the wait). Only the failure's type is logged.
                runCatching { signalling.end(callId, reason) }.onFailure { e ->
                    if (e is CancellationException) return@onFailure
                    if (com.vettid.core.vault.VaultDevice.keptInOutbox(e)) {
                        android.util.Log.i(TAG, "call.end held for the outbox's next flush (${e.javaClass.simpleName})")
                    } else {
                        android.util.Log.w(TAG, "call.end not sent (${e.javaClass.simpleName})")
                    }
                }
            } finally {
                pendingEndsFlow.update { it - 1 }
            }
        }
    }

    private companion object {
        const val TAP_TO_RING_KEPT = 20

        /** (C5) How long the wipe waits for the loop to forget the path records. */
        const val PATH_WIPE_WAIT = 2_000L

        /** No session ([liveSeq]): seqs count up from 0. */
        const val NO_SEQ = -1

        const val TAG = "CallMachine"

        /** How long the call screen shows a one-time line (as CallViewModel's NOTICE_MS). */
        const val LINE_SHOWN_MS = 6_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_PENDING_CANDIDATES = 256

        /** (C4) The update timers: honoured only while registered (a cancelled one's message is stale). */
        val UPDATE_TIMERS = setOf(
            TimerKind.UPDATE_ROLLBACK, TimerKind.UPDATE_RETRY, TimerKind.UPDATE_ANSWER_WINDOW, TimerKind.NET_SETTLE, TimerKind.VIDEO_ASK,
            TimerKind.DROP_RETRY,
        )

        /** The longest wait between a pending drop's tries (GC #21795 item 3). */
        val DROP_RETRY_MAX: Duration = Duration.ofMinutes(10)

        /** Doublings past which the wait is DROP_RETRY_MAX anyway (30 s x 2^5 > 10 min). */
        const val DROP_BACKOFF_STEPS = 5

        /** (C4) Notices kept for a screen that is a moment late to read them. */
        const val NOTICES_BUFFER = 4

        /** (C4) The offerer's grace after its window's `exp` (chosen; not in the spec), so a late answer is still usable. */
        val UPDATE_GRACE: Duration = Duration.ofSeconds(5)
        const val MAX_EARLY = 64
        const val MAX_ENDED_WINNERS = 8
        const val MAX_ENDED_OTHERS = 32

        /** `call.end` reasons while an incoming call rings here; anything else is a missed call. */
        val RINGING_HERE = mapOf(CallReason.ANSWERED_ELSEWHERE to CallEnd.ANSWERED_ELSEWHERE, CallReason.DECLINE to CallEnd.DECLINED_HERE)

        /** While this device's call rings there; anything else is a failure. */
        val RINGING_THERE = mapOf(
            CallReason.DECLINE to CallEnd.DECLINED,
            CallReason.BUSY to CallEnd.BUSY,
            CallReason.TIMEOUT to CallEnd.NO_ANSWER,
            CallReason.UNAVAILABLE to CallEnd.UNAVAILABLE,
            CallReason.HANGUP to CallEnd.PEER_HUNG_UP,
        )

        /** After the answer; anything else is the other member hanging up. */
        val ANSWERED = mapOf(
            CallReason.UNAVAILABLE to CallEnd.UNAVAILABLE,
            CallReason.FAILED to CallEnd.FAILED,
            CallReason.ANSWERED_ELSEWHERE to CallEnd.ANSWERED_ELSEWHERE,
        )
    }
}
