package com.vettid.core.calls

import com.vettid.core.data.calls.CallAccess
import com.vettid.core.data.calls.CallAvailability
import com.vettid.core.data.calls.CallHistory
import com.vettid.core.data.calls.CallHistoryEntry
import com.vettid.core.data.calls.CallOutcome
import com.vettid.core.data.calls.CallPermissions
import com.vettid.core.data.calls.ConnectionCalls
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.vaultGuard
import com.vettid.core.vault.CallReason
import com.vettid.core.vault.CallLimits
import com.vettid.core.vault.CallList
import com.vettid.core.vault.CallRecord
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant

/**
 * [CallVault.unlocked] from the vault's phase and its count of openings (`VaultManager.opens`): open or not, with a
 * closed value put in between two open ones whose count differs. A lock and an unlock fast enough for the closed phase
 * to be conflated away are then still seen as a close, so nothing of the vault before the lock is kept after it (the
 * after-unlock read, the C2 flag, the permissions). Each pair must be read together (the phase first, then the count, both
 * as they are now), so that an open phase never comes with the count from before its own opening. A close put in this
 * way ends a call that began during the collector's lag, as a lock would: fail-secure, since the vault did close.
 */
fun vaultOpenings(phase: Flow<Pair<Boolean, Int>>): Flow<Boolean> = flow {
    var lastOpen: Boolean? = null
    var lastCount = 0
    phase.collect { (open, count) ->
        val reopened = open && lastOpen == true && count != lastCount
        if (reopened) emit(false)
        if (open != lastOpen || reopened) emit(open)
        lastOpen = open
        lastCount = count
    }
}

/** What the calls need of the app's vault; the app's wiring gives it from `VaultManager`. */
interface CallVault {
    /** True while the vault is open on this phone. */
    val unlocked: Flow<Boolean>

    /**
     * Whether the vault is open on this phone at this moment ([unlocked] as it is now, not as its collector has seen it
     * yet). A lock makes it false before its hooks run.
     */
    val unlockedNow: Boolean

    /**
     * Emits each time this phone leaves the vault it was set up with (a sign-out, a wipe, a deletion's end, the start of a
     * new setup, recovery or transfer to this phone): the next vault opened here may be another one. A lock is not that.
     */
    val vaultLeft: Flow<Unit>

    /** True while the release-update screen covers the app: no screen could answer a call, so none rings. */
    val updateShowing: Boolean get() = false

    /**
     * True while the daily owner check is due or held, as of now: this phone does not ring then (owner decision a,
     * 2026-11-17). The member's other devices may still answer.
     */
    val ownerCheckGated: Boolean

    /** [ownerCheckGated] as it changes: by the vault's word, and when the deadline passes. */
    val ownerCheckGatings: Flow<Boolean>

    val gateway: CallGateway

    /** The fingerprint of [connectionId]'s pinned identity key, as the connection's details show it; null if unknown. */
    suspend fun fingerprint(connectionId: String): String?

    /** (C2) This device's id in the vault (its own `device.list` entry): the stale sweep's own calls. */
    suspend fun deviceId(): String? = null

    /**
     * (C2) [connectionId]'s pinned identity key itself (32 bytes), the key [fingerprint] is of; null if unknown. A form 2
     * call names it (VAULT-MESSAGING 0.88.16).
     */
    suspend fun identityKey(connectionId: String): ByteArray? = null

    /** The name the app shows for [connectionId] on its screens; null if it has none. */
    fun name(connectionId: String): String?

    /** (C2) The connection's first name, for the lines that name it so ("Calls with <First> are off."); null if none. */
    fun firstName(connectionId: String): String? = null

    /**
     * The name for [connectionId] in a notification: [name], or null when the member's notifications show no names
     * (the choice the message notifications follow).
     */
    fun notificationName(connectionId: String): String?

    /** The types of the vault's messages this phone dropped for their time (a wrong clock shows here). */
    val droppedForTime: Flow<String>

    /** Reads the app's connections again (an offer can be handled before the list has been read after an unlock). */
    suspend fun refreshConnections()

    /**
     * Something changed that may make the vault answer where it refused before (the daily check was done, a vault
     * operation succeeded): if the after-unlock `call.list` read has not gone through yet, it is made again.
     */
    val recheck: Flow<Unit>

    /**
     * The class of the key this app is signed with, as the vault reports it (`vettid`, `google_play`,
     * `development`); null if the vault cannot be asked or does not say.
     */
    suspend fun signerClass(): String?
}

/** What was held back for the microphone permission: a call to [call], or (null) the answer to the ringing call. */
data class MicrophoneRequest(
    val call: String?,
    /** (C4) The call or answer that waits is a video one: the camera is asked for next. */
    val video: Boolean = false,
    /** (GC #21845 item 5) The ringing call an answer is for: a prompt answered after it has gone does nothing to the next. */
    val callId: String? = null,
)

/** (C4) What waits for the camera permission ([CallsController.cameraNeeded]). */
enum class CameraUse {
    /** Placing a video call ("Video call"). */
    CALL,

    /** Answering with video ("Answer with video"). */
    ANSWER,

    /** Adding video to the call ("Video"). */
    ADD,

    /** Accepting the other side's offer of video ("Turn on video"). */
    ACCEPT,
}

/**
 * (C4) A use of the camera that waits for its permission; [call] is the connection a video call goes to, [callId] the
 * live call an answer, add or accept is for (a prompt answered after that call has gone does nothing to the next).
 */
data class CameraRequest(val use: CameraUse, val call: String? = null, val callId: String? = null)

/**
 * What is known beyond one call, for the diagnostics view and the phone tests: counts, and the call ids of skipped
 * `call.list` entries ([listSkippedIds]), cleared at every lock. Prints its counts only.
 */
data class CallsDiagnostics(
    /** Offers and answers that failed their checks since the process started. */
    val refused: Int = 0,
    /**
     * Call messages from the vault that this phone dropped as expired or from the future. Not zero: this phone's
     * clock is probably wrong (an offer lives 45 s), and that is why it does not ring.
     */
    val droppedForTime: Int = 0,
    /** Calls left live in the vault by an earlier run of the app, ended at unlock. */
    val staleEnded: Int = 0,
    /** Of [refused], the ones where something failed (the vault client, the relay) rather than a check. */
    val errors: Int = 0,
    /** How often the listening to the vault's call events had to be started again (expected: 0). */
    val listenRestarts: Int = 0,
    /**
     * (GC #7718) The `call.list` entries the last read skipped (they did not read), and the call ids of those whose id read
     * (at most [CallsController.SKIPPED_IDS_KEPT]): kept in memory only, never logged, nothing else of an entry.
     */
    val listSkipped: Int = 0,
    val listSkippedIds: List<String> = emptyList(),
    /** Reads of a conversation's calls whose `call.list` did not read (the lines shown were kept), since the process started. */
    val historyFailed: Int = 0,
) {
    override fun toString(): String =
        "CallsDiagnostics(refused=$refused, droppedForTime=$droppedForTime, staleEnded=$staleEnded, errors=$errors, " +
            "listenRestarts=$listenRestarts, listSkipped=$listSkipped, listSkippedIds=${listSkippedIds.size}, " +
            "historyFailed=$historyFailed)"
}

/**
 * Calls in the app: the one [CallMachine] of the process and what goes on around a call (CALLS-PLAN 0.1.1 C1).
 *
 * - **Whether there are calls.** Every vault the app opens has them (the app requires the vault's current release, and
 *   [CallVault.unlocked] is false while that release is checked or must be updated): calls are
 *   [CallAvailability.READY] as soon as the vault is open on this phone, [CallAvailability.CLOSED] otherwise.
 * - **Stale calls.** After every unlock the vault's call list is read: every call the vault still holds live while
 *   this app has none is ended (by the C2 rule when the list says `v: 2`, else by this phone's clock). The same read
 *   says whether the vault is C2.
 * - **The microphone.** No call is placed or answered without the permission; [microphoneNeeded] asks the screen
 *   to ask for it.
 * - **Around a call.** The audio route, the ring-back tone and the ringtone, the foreground service, the end of a
 *   call when the vault locks and after 12 hours.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class CallsController(
    private val vault: CallVault,
    private val engines: MediaEngineFactory,
    private val scope: CoroutineScope,
    private val audio: CallAudio,
    private val tones: CallTones,
    private val microphoneGranted: () -> Boolean,
    private val startService: () -> Unit,
    config: MediaConfig = MediaConfig(),
    /**
     * Whether this build was made for the phone tests: the only kind that may ask for [MediaConfig.dtlsPqcTrial],
     * relay only, any of [MediaFaults] or any of the signalling faults ([MediaConfig.share]; owner decision
     * 2026-10-12: known-good algorithms only; and no build a member uses can break a rule on purpose). Necessary,
     * not sufficient: see [testsAllowed].
     */
    private val testBuild: Boolean = false,
    private val now: () -> Instant = Instant::now,
    timings: CallTimings = CallTimings(),
    /**
     * Call-test builds only (#18637): a line per tap on Mute or Speaker and per change of the route or of the call's
     * mute and microphone hold, so a phone run can tell what happened to an early tap. States and route names only:
     * no name, id or address. Ignored unless [testBuild].
     */
    private val testLog: (String) -> Unit = {},
    /** (C4) Whether the camera permission is granted: asked only when video is first used (ANDROID-PLAN 0.1.148). */
    private val cameraGranted: () -> Boolean = { false },
    /** (C3) [CallServiceHost.actsFromNotification]. */
    private val notificationActs: () -> Boolean = { true },
    /**
     * (C3) [CallServiceHost.cover]: the app lock's cover is up (no caller's name on the ringing notification), for the
     * re-posts when it changes. The flow may lag (its timer does not run in deep sleep): each post decides with
     * [coveredNow] too.
     */
    override val cover: StateFlow<Boolean> = MutableStateFlow(false),
    /** (C3) Whether opening the app would show the app lock now (`AppLock.wouldShowLock`), read at every post. */
    private val coveredNow: () -> Boolean = { false },
    /**
     * (C3) Whether the app is in front. The app plays the ringtone itself (when the notification cannot) only then:
     * the member silenced the Calls channel or turned notifications off, and nothing rings from the background
     * (owner decision a, Ground Control #30147).
     */
    private val appInFront: () -> Boolean = { true },
    /**
     * (C3) Whether a ringing call's notification can ring: notifications allowed and the Calls channel not turned off.
     * When it can, the notification plays the ringtone; when it cannot, the app rings itself, as before.
     */
    private val notificationRings: () -> Boolean = { false },
    /** (C5) Where a call-test build keeps each call's path ([callPathRecords]); used only when [testBuild]. */
    private val pathLog: CallPathLog? = null,
) : CallAccess, CallServiceHost, CallScreenCalls {
    init {
        // What the app starts with is never a test configuration: those are switched on by hand, after the checks.
        check(config.plain) { "no test configuration by default" }
    }

    @Volatile
    private var mediaConfigValue = config

    private val testsAllowedFlow = MutableStateFlow(false)

    /**
     * Whether this build may break a rule on purpose right now: it was built for the phone tests ([testBuild])
     * **and** the vault, asked since the last unlock, reports that this app is signed with a development key (the
     * automation key of the tests; never the key of a build members get). False until the vault has said so and
     * whenever it is not known.
     */
    val testsAllowed: StateFlow<Boolean> = testsAllowedFlow.asStateFlow()

    /** How the next call's media engine is set up: a test configuration only while [testsAllowed]. */
    val mediaConfig: MediaConfig get() = if (testsAllowedFlow.value) mediaConfigValue else MediaConfig()

    /** Changes how the next call's engine is set up. Throws unless [testsAllowed] (or [c] is the plain configuration). */
    fun setMediaConfig(c: MediaConfig) {
        val plain = c.plain
        check(plain || testsAllowedFlow.value) {
            "the DTLS trial, the media and signalling faults and relay only are for the phone tests only"
        }
        mediaConfigValue = c
    }

    private val signalling = VaultCallSignalling(
        // The signalling faults of the test screen, as the engine's: off unless the tests are allowed now.
        vault.gateway.withFaults { mediaConfig.share },
        vault::fingerprint,
        engines.suites,
        vault::refreshConnections,
        // An offer waits a moment for an unlock that is completing; it rings only once the vault is open on this phone.
        mayRing = { ringDecision() },
        peerKey = vault::identityKey,
        vaultIsC2 = { formTwo },
    )
    private val machine =
        CallMachine(
            signalling, engines, scope, now, timings = timings, config = { mediaConfig }, vaultOpen = { vault.unlockedNow },
            keepTapToRing = testBuild,
            pathLog = pathLog?.takeIf { testBuild },
        )

    /** The call, for the call screens. */
    override val state: StateFlow<CallState> = machine.state
    val callDiagnostics: StateFlow<CallDiagnostics> = machine.diagnostics

    /** (C5) Direct or relayed, per call that connected since the process started. */
    val callPaths: StateFlow<CallPaths> = machine.paths

    /**
     * (C5) Each connected call's path and why, kept on this phone across restarts, for the call test screen: a call-test
     * build only (empty in any other).
     */
    val callPathRecords: StateFlow<List<CallPathRecord>> = machine.pathRecords

    /** (C5) Forgets [callPathRecords] (the call test screen, before a measurement). */
    fun clearCallPathRecords() = machine.clearPathRecords()

    /** (C5) The wipe: forgets [callPathRecords] before the app's files go, so no later call writes them back. */
    suspend fun forgetCallPathRecords() = machine.forgetPathRecords()

    /** The last 20 outgoing calls' tap-to-ring times, for the call test screen (memory only; a call-test build only). */
    val tapToRing: StateFlow<List<Long>> = machine.tapToRing

    private val unansweredFlow = MutableStateFlow<Map<String, Int>?>(null)

    /**
     * In a test build whose tests are allowed (the development signer) only: the incoming calls never answered (no
     * `answered_at`), by `reason` ([unansweredByReason]), among the last [HISTORY_LIMIT] (200) calls of the last `call.list`
     * read; null until such a read. Counts only, memory only, for the call test screen.
     */
    val incomingUnanswered: StateFlow<Map<String, Int>?> = unansweredFlow.asStateFlow()

    /** In a test build whose tests are allowed: reads `call.list` again for [incomingUnanswered]. Nothing else of it applies. */
    fun recountUnanswered() {
        if (!testBuild) return
        // The tests' permission and the opening are taken together, under the lock's own monitor: a lock between the
        // two would let the read's answer land in the next opening.
        val epoch = synchronized(applyLock) { lockEpoch.takeIf { testsAllowedFlow.value && stillOpen(it) } } ?: return
        scope.launch {
            val records = runCatching { vault.gateway.list(HISTORY_LIMIT) }.getOrNull() ?: return@launch
            synchronized(applyLock) {
                if (stillOpen(epoch) && testsAllowedFlow.value) unansweredFlow.value = unansweredByReason(records.calls)
            }
        }
    }
    override val audioState: StateFlow<AudioState> = audio.state

    private val availabilityFlow = MutableStateFlow(CallAvailability.CLOSED)
    override val availability: StateFlow<CallAvailability> = availabilityFlow.asStateFlow()

    private val permissionsFlow = MutableStateFlow(CallPermissions())
    override val permissions: StateFlow<CallPermissions> = permissionsFlow.asStateFlow()

    /** Reads of `call.permission.list` asked for, one at a time; asks that come while one runs make one more. */
    private val permissionReads = Channel<Unit>(Channel.CONFLATED)

    /**
     * Bumped at every lock: a read or a change begun before it writes nothing after it. The bump with its clear, and each
     * check with its write, are made under [permissionLock], so no write lands between a lock's bump and its clear.
     */
    private var permissionEpoch = 0L
    private val permissionLock = Any()

    /**
     * Bumped by each change the member made here ([setAllowed]), under [permissionLock]: a read begun before it holds
     * the list as it was and is dropped (the read the change asks for follows it), so the switch never flips back.
     */
    private var ownChanges = 0L

    private fun permissionEpochNow(): Long = synchronized(permissionLock) { permissionEpoch }

    private val diagnosticsFlow = MutableStateFlow(CallsDiagnostics())
    val diagnostics: StateFlow<CallsDiagnostics> = diagnosticsFlow.asStateFlow()

    private val cameraFlow = MutableSharedFlow<CameraRequest>(extraBufferCapacity = 1)

    /** (C4) A use of the camera waits for its permission: ask for it (the rationale, then the system), then [cameraAnswered]. */
    override val cameraNeeded: SharedFlow<CameraRequest> = cameraFlow.asSharedFlow()

    private val noticeFlow = MutableSharedFlow<CallLine>(extraBufferCapacity = 4)

    /**
     * (C4) The call screen's one-time lines: what the other side did with video ([CallMachine.notices]), a change of the
     * member's own that failed ("Couldn't change the call. It's still going.", once per failed change), and a refused
     * camera.
     */
    override val notices: SharedFlow<CallLine> = noticeFlow.asSharedFlow()

    /** (C4, GC #21845 item 4) Whether this phone can make video calls (a usable camera): the video buttons show only then. */
    override val videoCalls: Boolean get() = engines.video

    private val microphoneFlow = MutableSharedFlow<MicrophoneRequest>(extraBufferCapacity = 1)

    /** A call or an answer was held back for the microphone permission: ask for it, then call [call] or [answer] again. */
    override val microphoneNeeded: SharedFlow<MicrophoneRequest> = microphoneFlow.asSharedFlow()

    /**
     * Whether an offer may ring: the vault is open on this phone, at once or within [UNLOCK_WAIT] (the vault's events
     * are listened to from before the unlock is complete, so an offer can arrive in the moments before the app shows the
     * open vault). The call events wait with it, on purpose: the offer's candidates and hang-up stay behind it. No call
     * is live on this phone while the vault is not open, so nothing else is held up; during a live call it does not
     * wait at all, so that call's events never wait (the phone drops such an offer, busy in another call, and the vault
     * rings the member's other devices). Nothing rings while the daily owner check is due or held (owner decision a,
     * 2026-11-17): it is looked at before the wait, and again with the vault and the update screen after it, so a lock,
     * an update screen or a check that came due during the wait is not rung over.
     */
    private suspend fun ringDecision(): RingDecision {
        if (vault.ownerCheckGated) return RingDecision.HOLD_BACK
        val opened = machine.state.value is CallState.Live ||
            withTimeoutOrNull(UNLOCK_WAIT.toMillis()) { openFlow.first { it } } != null
        return when {
            !opened || !open || vault.updateShowing -> RingDecision.REFUSE
            vault.ownerCheckGated -> RingDecision.HOLD_BACK
            else -> RingDecision.RING
        }
    }

    /**
     * (C2) Whether the vault is C2, as this opening's `call.list` read found it (`v: 2`); null until that read has gone
     * through since the last unlock (nothing is cached across one). Written only under [applyLock].
     */
    @Volatile
    private var vaultC2: Boolean? = null

    /**
     * Held while a read's result is applied and while [locked] resets: a read that finds the opening current applies all
     * of it before a lock can reset, and a lock that came first leaves it nothing to apply.
     */
    private val applyLock = Any()

    /**
     * (C2) Whether this device calls in form 2 and answers with keep-alives: unless the read found a vault before C2.
     * Before the read has gone through, form 2 (fail closed: it is the stricter form, the current vault is C2, and a
     * vault before C2 passes on form 1 alone), so a call placed at once after an unlock is never in form 1 only.
     */
    private val formTwo: Boolean get() = vaultC2 != false

    /** (C2) The keep-alives of the active call, one loop per call id. */
    private var keepalive: Pair<String, Job>? = null

    /** True while the vault is open on this phone, as the collector of [CallVault.unlocked] has seen it. */
    private val openFlow = MutableStateFlow(false)
    private val open: Boolean get() = openFlow.value

    /** One read at a time: the one an unlock starts and one a [CallVault.recheck] starts never run side by side. */
    private val reading = Mutex()
    private var longCall: Job? = null

    /** Tests: called under [applyLock] between a read's check and its writes, where a lock must not get in. */
    @Volatile
    internal var beforeApplyForTest: () -> Unit = {}

    /** Tests: the lock's resets alone, as a lock on another thread would make them. */
    internal fun locksResetForTest() = locked()

    /** Tests: as if the after-unlock read had not gone through yet. */
    internal fun forgetListReadForTest() {
        vaultC2 = null
    }

    // --- the member ---

    override fun call(connectionId: String) {
        // (GC #21900 item 1) Never over a live call: a prompt answered late places nothing.
        if (availabilityFlow.value != CallAvailability.READY || machine.state.value is CallState.Live) return
        if (microphoneGranted()) machine.call(connectionId) else microphoneFlow.tryEmit(MicrophoneRequest(connectionId))
    }

    /**
     * (C4) A video call to [connectionId]: the microphone, then the camera, are asked for if they are needed. Without the
     * camera it goes out as a voice call ([cameraAnswered]).
     */
    override fun callVideo(connectionId: String) {
        if (availabilityFlow.value != CallAvailability.READY || machine.state.value is CallState.Live) return
        when {
            // No usable camera here (the button is hidden then): a voice call, the camera never asked for.
            !engines.video -> call(connectionId)
            !microphoneGranted() -> microphoneFlow.tryEmit(MicrophoneRequest(connectionId, video = true))
            !cameraGranted() -> cameraFlow.tryEmit(CameraRequest(CameraUse.CALL, connectionId))
            else -> machine.call(connectionId, video = true)
        }
    }

    /**
     * Answers the ringing call; (C4) [withVideo] by the member's "Answer with video" only. The call notification's answer
     * has no room for the choice: voice only (ANDROID-PLAN 0.1.148), so the camera never starts from a notification.
     */
    override fun answer(withVideo: Boolean) {
        when {
            !microphoneGranted() ->
                microphoneFlow.tryEmit(MicrophoneRequest(null, video = withVideo && engines.video, callId = liveCallId()))
            withVideo && !engines.video -> machine.answer(withVideo = false)
            withVideo && !cameraGranted() -> cameraFlow.tryEmit(CameraRequest(CameraUse.ANSWER, callId = liveCallId()))
            else -> machine.answer(withVideo, liveCallId())
        }
    }

    /** (C4) "Video" ([on]) or "Voice only". Adding asks for the camera first if it is needed; dropping takes effect at once. */
    override fun setVideo(on: Boolean) {
        when {
            on && !engines.video -> Unit // no usable camera: the button is hidden
            on && !cameraGranted() -> cameraFlow.tryEmit(CameraRequest(CameraUse.ADD, callId = liveCallId()))
            else -> machine.setVideo(on)
        }
    }

    /** (C4) "Turn on video" ([accept]) or "Not now" to the other side's offer; turning on asks for the camera first. */
    override fun answerVideoOffer(accept: Boolean) {
        when {
            accept && !engines.video -> machine.answerVideoOffer(false) // no usable camera: answered audio
            accept && !cameraGranted() -> cameraFlow.tryEmit(CameraRequest(CameraUse.ACCEPT, callId = liveCallId()))
            else -> machine.answerVideoOffer(accept)
        }
    }

    /** (C4) "Camera": the member's own camera on or off, with no update (black frames while off). */
    override fun setCameraOn(on: Boolean) = machine.setCameraOn(on)

    /** (C4) "Switch camera". */
    override fun switchCamera() = machine.switchCamera()

    /**
     * (C4) The member answered the camera prompt and the system's. With the permission, what waited goes on with video;
     * without it (a refusal, "Not now"), a voice call: a call placed goes out as voice, an answer goes voice only, an
     * offer of video is answered audio, and an add sends nothing; the member sees "The camera isn't allowed. This is a
     * voice call." The permission is read again here, whatever the screen said.
     */
    override fun cameraAnswered(request: CameraRequest, granted: Boolean) {
        val camera = granted && cameraGranted()
        val live = machine.state.value as? CallState.Live
        // A request for a live call that has gone (or been replaced) does nothing; a call to place needs calls open.
        if (!stillThere(request, live)) return
        // The line belongs to its call: a call placed as voice says it once placed (the machine), the others now.
        if (!camera && request.use != CameraUse.CALL) noticeFlow.tryEmit(CallLine(CallNotice.CAMERA_REFUSED, request.callId))
        when (request.use) {
            CameraUse.CALL -> {
                val to = checkNotNull(request.call)
                if (camera) machine.call(to, video = true) else machine.callWithoutCamera(to)
            }
            CameraUse.ANSWER -> machine.answer(withVideo = camera)
            CameraUse.ADD -> if (camera) machine.setVideo(true)
            CameraUse.ACCEPT -> machine.answerVideoOffer(camera)
        }
    }

    /** Whether what [request] waited for is still there: a call to place, or the live call it was for. */
    private fun stillThere(request: CameraRequest, live: CallState.Live?): Boolean = when (request.use) {
        // (GC #21845 item 5) A call to place only while no call is live: a call that came meanwhile wins.
        CameraUse.CALL -> request.call != null && availabilityFlow.value == CallAvailability.READY && live == null
        else -> live != null && live.callId != null && live.callId == request.callId
    }

    private fun liveCallId(): String? = (machine.state.value as? CallState.Live)?.callId


    override fun decline() = machine.decline(liveCallId())

    override fun answerFromNotification(callId: String) {
        if (microphoneGranted()) machine.answer(withVideo = false, callId = callId)
    }

    override fun declineFromNotification(callId: String) = machine.decline(callId)

    override fun ringingName(connectionId: String): String? =
        if (coveredNow() || cover.value) null else displayName(connectionId)

    override fun microphoneAllowed(): Boolean = microphoneGranted()

    override fun actsFromNotification(): Boolean = notificationActs()

    /** (C3) The ringing call whose notification could not be posted: the app rings it. */
    @Volatile
    private var appRings: String? = null

    override fun ringingNotShown(callId: String?) {
        appRings = callId
        applyRingtone()
    }

    /** (C3) The app came to the front or went: the app's own ringtone follows it. */
    fun frontChanged() = applyRingtone()

    private val ringLock = Any()

    /**
     * (C3) Plays the app's own ringtone, or stops it, from the call as it is now (never a state read earlier): ringing,
     * the app in front, and its notification unable to ring (or not posted for this call). One at a time, so a ring
     * cannot start after the call that asked for it has ended.
     */
    private fun applyRingtone() = synchronized(ringLock) {
        val live = machine.state.value as? CallState.Live
        val ringing = live?.phase == CallPhase.INCOMING
        if (!ringing) appRings = null
        tones.ringtone(ringing && appInFront() && (!notificationRings() || appRings == live?.callId))
    }

    override fun hangUp() = machine.hangUp()

    /**
     * (C4, ANDROID-PLAN 0.1.148) The phone's default network changed (Wi-Fi to mobile data, or back): a live form 2
     * call sends an ICE-restart update after 2 s with no further change, with no action by the member.
     */
    fun networkChanged() = machine.networkChanged()

    /**
     * (C4, the lead's ruling GC #21334) The app went to the background or came back: a live call's camera stops in the
     * background only (not for a system dialog, Control Center or the app switcher) and comes back with the member's choice.
     */
    fun appInBackground(background: Boolean) = machine.appInBackground(background)

    override fun setMuted(muted: Boolean) {
        note("set mute=$muted")
        machine.setMuted(muted)
    }

    override fun setRoute(route: AudioRoute) {
        note("set route=$route")
        memberRouteChosen = true
        audio.memberChoseRoute() // (GC #22238) the member's choice alone clears the headsets just added
        audio.setRoute(route)
    }

    /** (GC #21938) The member chose a route during this video: a headset leaving does not move it. */
    @Volatile
    private var memberRouteChosen = false

    /** A tap on one of the call screen's toggles ([what]: mute or speaker), before anything is decided of it. */
    override fun tapped(what: String) = note("tap $what")

    private fun note(line: String) {
        if (testBuild) testLog(line)
    }

    override fun dismiss() = machine.dismiss()

    override fun displayName(connectionId: String): String? = vault.notificationName(connectionId)

    /** The connection's name for the call screens. */
    override fun screenName(connectionId: String): String? = vault.name(connectionId)

    /** The connection's first name for the call screens' lines that use it. */
    override fun screenFirstName(connectionId: String): String? = vault.firstName(connectionId)

    // --- the vault ---

    private suspend fun opened() {
        reading.withLock {
            // Asked while another read ran: it may have gone through already.
            if (open && vaultC2 == null) readList()
        }
    }

    /**
     * Ends a live call and waits until its `call.end` is with the relay, before the vault is locked: a locked vault
     * collects nothing, so a hang-up sent after the lock would wait in its mailbox while the other member listens
     * to silence. The caller bounds the wait; the lock happens whatever becomes of this.
     */
    @Suppress("ReturnCount") // one return per reason not to wait
    suspend fun endCallBeforeLock() {
        // "Lock it now" reads the vault's status before the hooks run, and an unlock here can overtake its lock meanwhile:
        // the vault is then open again and the lock does not happen, so this hook ends nothing. (The phase did close for a
        // moment: [locked], which follows every close, still ends a call and resets what calls know of the vault.)
        if (vault.unlockedNow) return
        // The lock set the phase before this hook ran, so from here the machine starts nothing of a call (it reads the phase
        // live). The hang-up ends a live call, also one the machine was starting at this very moment, before the state
        // below is read; with no call it ends nothing.
        machine.vaultLocking()
        val live = machine.state.value is CallState.Live
        // Nothing to end, no hang-up on its way and no `call.start` out: no wait. A hang-up still being sent, or a
        // `call.start` whose answer is still to come (the call it places is then ended at once), is waited for also when
        // the call itself is already over on this phone (the member hung up and locked at once).
        if (!live && machine.pendingEnds.value == 0 && machine.startsOut.value == 0) return
        combine(machine.state, machine.pendingEnds, machine.startsOut) { s, pending, starts ->
            s !is CallState.Live && pending == 0 && starts == 0
        }.first { it }
    }

    /**
     * The after-unlock read of `call.list`: whether the vault is C2, its permissions, the stale sweep and, in a test build,
     * the signer class. It decides nothing of whether calls are shown. A refusal (the daily check is due, …) leaves it
     * to be made again at the next [CallVault.recheck]; a failure is tried again a few times.
     */
    @Suppress("ReturnCount")
    private suspend fun readList() {
        // A read a recheck started is not cancelled by a lock: nothing of it applies after one (the C2 flag, the
        // permissions, the skipped entries, the sweep, the signer class), so the next opening reads again.
        val epoch = lockEpoch
        repeat(READ_ATTEMPTS) { attempt ->
            if (!stillOpen(epoch)) return
            val records = try {
                vault.gateway.list(HISTORY_LIMIT)
            } catch (_: VaultOpException) {
                return
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                delay(READ_RETRY.toMillis() * (attempt + 1))
                return@repeat
            }
            synchronized(applyLock) {
                if (!stillOpen(epoch)) return
                beforeApplyForTest()
                vaultC2 = records.formTwo
                // (C2) The permission is a C2 vault's: an older one has none, and no switch is shown for it.
                if (records.formTwo) permissionReads.trySend(Unit) else permissionsFlow.value = CallPermissions()
                noteSkipped(records)
            }
            // A list that says C2 (`v >= 2`) without a `now` that reads is neither form: the S10 sweep would end every
            // active record, another device's live call included, and the C2 one needs the vault's time. No sweep then.
            when {
                records.formTwo -> endStaleC2(records, epoch)
                (records.version ?: 0) >= 2 -> Unit
                else -> endStale(records.calls, epoch)
            }
            if (testBuild) {
                val signer = runCatching { vault.signerClass() }.getOrNull()
                synchronized(applyLock) {
                    if (stillOpen(epoch)) {
                        testsAllowedFlow.value = signer == SIGNER_DEVELOPMENT
                        // The count waits for the tests to be allowed, as the screen's Read calls does.
                        if (signer == SIGNER_DEVELOPMENT) unansweredFlow.value = unansweredByReason(records.calls)
                    }
                }
            }
            return
        }
    }

    /** Whether the vault is still open in the opening of [epoch] (no lock since it was taken). */
    private fun stillOpen(epoch: Long): Boolean = open && epoch == lockEpoch

    /** A read's skipped entries, in the diagnostics (this phone's own record of them). */
    private fun noteSkipped(list: CallList) {
        val ids = list.skipped.mapNotNull { it.callId }.take(SKIPPED_IDS_KEPT)
        diagnosticsFlow.update { it.copy(listSkipped = list.skipped.size, listSkippedIds = ids) }
    }

    /**
     * (C2, VAULT-MESSAGING §10.10 "Liveness") The call's device sends `call.keepalive` to its own vault as soon as the
     * call is active on it ([CallState.Live.answerThrough]: the callee once its `call.answer` is with its vault, the
     * caller once it took the answer; one sent before is answered `call.end{unavailable}`), then every 30 s until it
     * ends. Only to a C2 vault (an S10 vault answers an unknown type): [formTwo] (the vault not found older), or a call
     * in form 2, which proves it for that call.
     */
    private fun keepAlive(live: CallState.Live?) {
        val id = live?.callId?.takeIf { (formTwo || live.formTwo) && live.answerThrough }
        if (id == keepalive?.first) return
        keepalive?.second?.cancel()
        keepalive = id?.let {
            it to scope.launch {
                while (true) {
                    try {
                        signalling.keepalive(it)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") _: Exception) {
                        // One lost keep-alive is not an end: the next goes in 30 s, within the vault's window.
                    }
                    delay(CallLimits.KEEPALIVE_EVERY.toMillis())
                }
            }
        }
    }

    /**
     * (C2) The stale sweep against a C2 vault: by `device_id`, `exp` and the vault's `now`, never this phone's clock,
     * and only this device's own calls (other devices' are left alone). A live active call of this device ends
     * `failed`; its own outgoing call still ringing past `exp` ends `timeout`.
     */
    private suspend fun endStaleC2(list: CallList, epoch: Long) {
        val me = vault.deviceId()
        val vaultNow = list.now
        if (machine.state.value is CallState.Live || me == null || vaultNow == null) return
        for (r in list.calls) {
            if (!stillOpen(epoch) || machine.state.value is CallState.Live) return
            val reason = staleReasonC2(r, me, vaultNow) ?: continue
            runCatching { vault.gateway.end(r.callId, reason) }
                .onSuccess { diagnosticsFlow.update { it.copy(staleEnded = it.staleEnded + 1) } }
        }
    }

    /** The end of [r] by the C2 rule, or null when it is not this device's or not stale by the vault's [vaultNow]. */
    private fun staleReasonC2(r: CallRecord, me: String, vaultNow: Instant): String? {
        val pastExp = r.exp?.let(::time)?.let { !vaultNow.isBefore(it) } ?: false
        return when {
            r.deviceId != me -> null
            r.state == STATE_ACTIVE -> CallReason.FAILED
            r.state == STATE_RINGING && r.direction == DIRECTION_OUT && pastExp -> CallReason.TIMEOUT
            else -> null
        }
    }

    /**
     * Calls the vault still holds live while this app has none: left by a run of the app that ended during a call.
     * Ended there, or the vault answers every call `busy` for up to 12 hours (CALLS-PLAN §6.1 V3). A ringing call
     * is left alone while it could still be ringing.
     *
     * FOR C3 (a second device, the app closed): `call.list` at S10 gives neither the call's device nor its `exp`,
     * so "stale" is judged by this phone's clock against `started_at`, and a live record is taken to be this
     * device's. Both are right only while one app is the member's only call device; with the vault's V2 and V3
     * (CALLS-PLAN §6.1) this sweep goes away, or it must use a device id and a vault time from the list.
     */
    private suspend fun endStale(records: List<CallRecord>, epoch: Long) {
        if (machine.state.value is CallState.Live) return
        val t = now()
        val stale = records.filter { r ->
            when (r.state) {
                STATE_ACTIVE -> true
                STATE_RINGING -> time(r.startedAt)?.let { Duration.between(it, t) > RING_STALE } ?: true
                else -> false
            }
        }
        for (r in stale) {
            if (!stillOpen(epoch) || machine.state.value is CallState.Live) return
            val reason = if (r.state == STATE_RINGING && r.direction == DIRECTION_OUT) CallReason.TIMEOUT else CallReason.FAILED
            runCatching { vault.gateway.end(r.callId, reason) }
                .onSuccess { diagnosticsFlow.update { it.copy(staleEnded = it.staleEnded + 1) } }
        }
    }

    /**
     * (C2) Reads `call.permission.list` into [permissions]: what was read before stays while a read fails (it is tried
     * again a few times); a read begun before a lock writes nothing after it.
     */
    @Suppress("ReturnCount") // each way a read ends: locked meanwhile, refused, read
    private suspend fun readPermissions() {
        val epoch = permissionEpochNow()
        val changes = synchronized(permissionLock) { ownChanges }
        repeat(READ_ATTEMPTS) { attempt ->
            if (!open || vaultC2 != true || epoch != permissionEpochNow()) return
            val list = try {
                vault.gateway.permissions()
            } catch (e: CancellationException) {
                throw e
            } catch (_: VaultOpException) {
                // Any refusal leaves things as they are.
                return
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                delay(READ_RETRY.toMillis() * (attempt + 1))
                return@repeat
            }
            val read = CallPermissions(
                supported = true,
                known = true,
                differing = list.associate { it.connectionId to ConnectionCalls(it.allowed, it.limited) }
                    .filterValues { it != ConnectionCalls() },
            )
            synchronized(permissionLock) {
                if (epoch == permissionEpoch && changes == ownChanges && open) permissionsFlow.value = read
            }
            return
        }
    }

    override suspend fun setAllowed(connectionId: String, allowed: Boolean) {
        val epoch = permissionEpochNow()
        vaultGuard {
            if (!open || vaultC2 != true) throw VaultFailure(FailureKind.OTHER, CODE_NO_PERMISSION)
            vault.gateway.setPermission(connectionId, allowed)
        }
        synchronized(permissionLock) {
            ownChanges++
            if (epoch == permissionEpoch) {
                permissionsFlow.update { p ->
                    val now = p.of(connectionId).copy(allowed = allowed)
                    p.copy(differing = if (now == ConnectionCalls()) p.differing - connectionId else p.differing + (connectionId to now))
                }
            }
        }
        // The vault's own word follows (also its sync.event): turning calls on may not end a limit.
        permissionReads.trySend(Unit)
    }

    /**
     * Bumped by every lock (with [permissionEpoch]): a `call.list` read (the after-unlock one or history's) begun before
     * one applies nothing after it.
     */
    @Volatile
    private var lockEpoch = 0L

    private fun locked() {
        synchronized(applyLock) {
            lockEpoch++
            vaultC2 = null
            testsAllowedFlow.value = false
            unansweredFlow.value = null
            // (Review of 0470e984, L1) Nothing of the vault's call history is kept while it is locked: not the skipped
            // entries' call ids either (a sign-out to another vault in this process would keep the previous one's).
            diagnosticsFlow.update { it.copy(listSkipped = 0, listSkippedIds = emptyList()) }
        }
        synchronized(permissionLock) {
            permissionEpoch++
            permissionsFlow.value = CallPermissions()
        }
        machine.vaultLocking()
        // Nothing of a call is kept for the next unlock: an ended call's line (this one's "…your vault was locked"
        // included, which nobody can see behind the unlock screen) would show then, long after.
        machine.dismiss()
        publish()
    }

    private fun publish() {
        availabilityFlow.value = when {
            !open -> CallAvailability.CLOSED
            machine.state.value is CallState.Live -> CallAvailability.IN_CALL
            else -> CallAvailability.READY
        }
    }

    // --- around a call ---

    private fun around(s: CallState) {
        publish()
        val live = s as? CallState.Live
        val ringing = live?.phase == CallPhase.INCOMING
        // (C3) The call service rings a ringing call through its notification, from the background too; the app plays
        // the ringtone itself only when that notification cannot ring, and only in front.
        applyRingtone()
        tones.ringBack(live?.phase == CallPhase.RINGING)
        if (live != null && !ringing) audio.start() else audio.stop()
        if (live != null) startService()
        keepAlive(live)
        if (live?.phase == CallPhase.ACTIVE) {
            if (longCall == null) {
                // The vault stops counting a call as live 12 hours after its answer; the frame cipher's nonce must
                // not wrap either (CALL-MEDIA.md §6).
                longCall = scope.launch {
                    delay(MAX_CALL.toMillis())
                    machine.hangUp()
                }
            }
        } else {
            longCall?.cancel()
            longCall = null
        }
    }

    override suspend fun history(connectionId: String): CallHistory {
        // A vault that is not open has no history here; a list that does not read this time says so
        // ([CallHistory.failed]), so that a conversation keeps what it shows rather than emptying it.
        if (!open) return historyOf(null, connectionId, now())
        val epoch = lockEpoch
        return try {
            val list = vault.gateway.list(HISTORY_LIMIT)
            // Not after a lock that came while the list was out: nothing of the history is kept while locked.
            synchronized(applyLock) {
                if (stillOpen(epoch)) {
                    beforeApplyForTest()
                    noteSkipped(list)
                }
            }
            historyOf(list, connectionId, now())
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            diagnosticsFlow.update { it.copy(historyFailed = it.historyFailed + 1) }
            CallHistory(failed = true)
        }
    }

    // The flows are collected from here, the end of the class, once every property above is set: the app scope
    // runs on Dispatchers.Default, so a collector can run before the constructor returns, and a property declared
    // below this block would still be null or zero (or be reset by its own initializer after a collector set it).
    // Keep every property above this block. The machine starts last, for the same reason: its signalling's callbacks
    // ([ringDecision], [formTwo]) read this controller.
    init {
        if (testBuild) {
            scope.launch { audio.state.collect { note("route=${it.route} available=${it.available}") } }
            scope.launch {
                machine.state.map { (it as? CallState.Live)?.let { l -> "call ${l.phase} muted=${l.muted} micHeld=${l.microphoneHeld}" } }
                    .distinctUntilChanged().collect { it?.let(::note) }
            }
        }
        scope.launch {
            // collectLatest cancels an opening's read when a close comes; locked() never suspends, so a close is
            // never cut short by the opening after it.
            vault.unlocked.collectLatest { isOpen ->
                openFlow.value = isOpen
                if (isOpen) {
                    publish()
                    opened()
                } else {
                    locked()
                }
            }
        }
        scope.launch { machine.state.collect { around(it) } }
        // (Owner decision a, GC #21901) A video call, and video added to a call, goes to the speaker unless a wired or
        // Bluetooth headset is connected (decided by what is connected, not the route: Bluetooth's route reads the
        // earpiece while it comes up, GC #21938); dropping video leaves the route as it is. (The lead's ruling GC #21938)
        // When the last headset leaves during video, the call goes to the speaker, unless the member chose a route since.
        scope.launch {
            var moved: String? = null
            var hadHeadset = false
            combine(machine.state, audio.state) { s, a -> s to a }.collect { (s, a) ->
                val live = s as? CallState.Live
                val headset = AudioRoute.WIRED in a.available || AudioRoute.BLUETOOTH in a.available
                when {
                    live?.video != true -> moved = null
                    a.route == null -> Unit // no call audio yet
                    moved != live.callId -> {
                        moved = live.callId
                        memberRouteChosen = false
                        if (!headset && a.route != AudioRoute.SPEAKER) audio.setRoute(AudioRoute.SPEAKER)
                    }
                    hadHeadset && !headset && !memberRouteChosen && a.route != AudioRoute.SPEAKER -> audio.setRoute(AudioRoute.SPEAKER)
                }
                // (GC #21959 item 4) A report with no route says nothing of the headsets: the last known stands.
                if (a.route != null) hadHeadset = headset
            }
        }
        // Each line with its call, as the machine made it (a failed change of the member's own is one line each).
        scope.launch { machine.notices.collect { noticeFlow.emit(it) } }
        // The calls known to have ended are kept across a lock of the vault, never into another vault.
        scope.launch { vault.vaultLeft.collect { machine.vaultChanged() } }
        scope.launch { signalling.refused.collect { n -> diagnosticsFlow.update { it.copy(refused = n) } } }
        scope.launch { signalling.errors.collect { n -> diagnosticsFlow.update { it.copy(errors = n) } } }
        scope.launch { machine.listenRestarts.collect { n -> diagnosticsFlow.update { it.copy(listenRestarts = n) } } }
        scope.launch { vault.recheck.collect { if (open && vaultC2 == null) opened() } }
        // Owner decision a, 2026-11-17: a call ringing when the check comes due (or the hold begins) stops ringing here.
        scope.launch {
            combine(machine.state, vault.ownerCheckGatings) { s, gated -> gated && s is CallState.Live && s.phase == CallPhase.INCOMING }
                .collect { if (it) machine.stopRingingHere() }
        }
        scope.launch { vault.gateway.permissionChanges.collect { if (open && vaultC2 == true) permissionReads.trySend(Unit) } }
        scope.launch {
            while (true) {
                permissionReads.receive()
                readPermissions()
            }
        }
        scope.launch {
            vault.droppedForTime.collect { type ->
                if (type.startsWith("call.")) diagnosticsFlow.update { it.copy(droppedForTime = it.droppedForTime + 1) }
            }
        }
        machine.start()
    }

    companion object {
        const val HISTORY_LIMIT = 200

        /** (C2) The calls permission was asked for while the vault is locked or has none. */
        const val CODE_NO_PERMISSION = "calls_permission_unavailable"

        /** How many skipped call ids [CallsDiagnostics.listSkippedIds] keeps. */
        const val SKIPPED_IDS_KEPT = 20

        /**
         * (GC #7718) The conversation's calls of [list]: the entries that read, and whether some could not be shown (one
         * skipped for this connection, or whose connection did not read, or one of its own without a readable start).
         */
        internal fun historyOf(list: CallList?, connectionId: String, now: Instant): CallHistory {
            val mine = list?.calls.orEmpty().filter { it.connectionId == connectionId }
            val entries = mine.mapNotNull { entry(it, now) }
            val skipped = list?.skipped.orEmpty().any { it.connectionId == null || it.connectionId == connectionId }
            return CallHistory(entries, someNotShown = skipped || entries.size < mine.size)
        }
        val MAX_CALL: Duration = Duration.ofHours(12)

        /**
         * A `ringing` record older than this is not ringing any more. Two minutes: an offer lives 45 s (90 s is the
         * most a vault accepts), and the record's time is the vault's while "now" is this phone's, so the rest is
         * margin for their clocks and for a hang-up on its way. Erring long only shows a finished call as going on
         * for a moment; erring short would end a call that is still ringing.
         */
        val RING_STALE: Duration = Duration.ofMinutes(2)
        private val READ_RETRY: Duration = Duration.ofSeconds(2)
        private const val READ_ATTEMPTS = 3
        private const val SIGNER_DEVELOPMENT = "development"

        /** How long an offer waits for an unlock that is just completing before it is dropped. */
        val UNLOCK_WAIT: Duration = Duration.ofSeconds(10)
        private const val STATE_RINGING = "ringing"
        private const val STATE_ACTIVE = "active"
        private const val DIRECTION_OUT = "out"
        private const val DIRECTION_IN = "in"

        private fun time(s: String?): Instant? = s?.let { runCatching { Instant.parse(it) }.getOrNull() }

        /**
         * The incoming records never answered (no `answered_at`), counted by `reason` (a reason the app does not read as a
         * plain lower-case word is "other"; none yet, a call still ringing, is its state). Counts only, nothing of a record.
         */
        internal fun unansweredByReason(records: List<CallRecord>): Map<String, Int> =
            records.filter { it.direction == DIRECTION_IN && it.answeredAt == null }
                .groupingBy { r -> (r.reason ?: r.state).takeIf { PLAIN_WORD.matches(it) } ?: "other" }
                .eachCount().toSortedMap()

        private val PLAIN_WORD = Regex("[a-z_]{1,32}")

        /** One record of `call.list` as the conversation shows it; null for a record without a readable start. */
        internal fun entry(r: CallRecord, now: Instant): CallHistoryEntry? {
            val started = time(r.startedAt) ?: return null
            val outgoing = r.direction == DIRECTION_OUT
            val answered = time(r.answeredAt)
            val ended = time(r.endedAt)
            val duration = if (answered != null && ended != null) Duration.between(answered, ended) else null
            val outcome = when {
                duration != null -> CallOutcome.TALKED
                answered != null -> CallOutcome.ONGOING
                r.state == STATE_RINGING -> unanswered(outgoing, Duration.between(started, now))
                outgoing -> OUT[r.reason] ?: CallOutcome.FAILED
                else -> IN[r.reason] ?: CallOutcome.MISSED
            }
            return CallHistoryEntry(r.callId, r.connectionId, outgoing, outcome, started, duration)
        }

        /** A record still `ringing` (the vault of S10 never times one out by itself): ringing now, or long over. */
        private fun unanswered(outgoing: Boolean, age: Duration): CallOutcome = when {
            age <= RING_STALE -> CallOutcome.ONGOING
            outgoing -> CallOutcome.NOT_ANSWERED
            else -> CallOutcome.MISSED
        }

        private val OUT = mapOf(
            CallReason.DECLINE to CallOutcome.DECLINED,
            CallReason.BUSY to CallOutcome.BUSY,
            CallReason.TIMEOUT to CallOutcome.NOT_ANSWERED,
            CallReason.HANGUP to CallOutcome.NOT_ANSWERED,
        )
        private val IN = mapOf(
            CallReason.DECLINE to CallOutcome.DECLINED_HERE,
            CallReason.ANSWERED_ELSEWHERE to CallOutcome.ANSWERED_ELSEWHERE,
            CallReason.FAILED to CallOutcome.FAILED,
            CallReason.NOT_ENCRYPTED to CallOutcome.FAILED,
        )
    }
}
