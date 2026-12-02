package com.vettid.core.calls

import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.AcceptedCall
import com.vettid.core.vault.CallCandidate
import com.vettid.core.vault.CallEvent
import com.vettid.core.vault.CallKeys
import com.vettid.core.vault.CallList
import com.vettid.core.vault.CallMessageException
import com.vettid.core.vault.CallShareFaults
import com.vettid.core.vault.CallUpdates
import com.vettid.core.vault.CallPermission
import com.vettid.core.vault.IncomingCall
import com.vettid.core.vault.OutgoingCall
import com.vettid.core.vault.ReceivedUpdate
import com.vettid.core.vault.UpdateWindow
import com.vettid.core.vault.VaultApi
import com.vettid.core.vault.VaultMessage
import com.vettid.core.vault.VaultOpException
import com.vettid.core.vault.callAccept
import com.vettid.core.vault.callAnswer
import com.vettid.core.vault.callEnd
import com.vettid.core.vault.callEventsIn
import com.vettid.core.vault.callIce
import com.vettid.core.vault.callIncoming
import com.vettid.core.vault.callKeepalive
import com.vettid.core.vault.callList
import com.vettid.core.vault.callPermissionChange
import com.vettid.core.vault.callUpdateAnswer
import com.vettid.core.vault.callUpdateIn
import com.vettid.core.vault.callUpdateOffer
import com.vettid.core.vault.callPermissionList
import com.vettid.core.vault.callPermissionSet
import com.vettid.core.vault.callRinging
import com.vettid.core.vault.callStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapNotNull

/**
 * `CallApi` as an interface, one function for one function, so that [VaultCallSignalling] can be tested without a
 * vault. [VaultCallGateway] is the only implementation outside tests and adds nothing but the test build's check of
 * the signalling faults ([withFaults]): every check of a call is in `CallApi` ([callIncoming], [callAccept]), and
 * which checks are asked for is decided in [VaultCallSignalling].
 */
@Suppress("TooManyFunctions") // one function per call message type of §10.10
interface CallGateway {
    /** Every call event, in the vault's order; offers and answers unchecked. */
    val events: Flow<CallEvent>

    /** [peerIk]: (C2) the connection's identity key, for a form 2 start with `keepalive`; null for form 1 only. */
    suspend fun start(connectionId: String, sdp: String, suites: Collection<MediaSuite>, peerIk: ByteArray? = null): OutgoingCall

    /**
     * [start], with [onCallId]: (0.97.0) told the call's `call_id` before `call.start` goes; and [wanted]: no copy of
     * it is sent again once the call is no longer wanted.
     */
    suspend fun start(
        connectionId: String,
        sdp: String,
        suites: Collection<MediaSuite>,
        peerIk: ByteArray?,
        onCallId: (String) -> Unit,
        wanted: () -> Boolean = { true },
    ): OutgoingCall = start(connectionId, sdp, suites, peerIk)

    /** Verifies an offer against the connection's identity and this device's suites, or throws. */
    suspend fun incoming(event: VaultMessage, pinnedFingerprint: String, suites: Collection<MediaSuite>): IncomingCall

    /** [keepalive]: (C2) the answer says this device sends `call.keepalive`. */
    suspend fun answer(call: IncomingCall, sdp: String, keepalive: Boolean = false): CallKeys

    /** (C2) `call.keepalive` for the active call [callId]. */
    suspend fun keepalive(callId: String) {}

    /** Verifies an answer against the connection's identity, or throws. */
    suspend fun accept(call: OutgoingCall, event: VaultMessage, pinnedFingerprint: String): AcceptedCall

    suspend fun ringing(callId: String)

    suspend fun ice(callId: String, candidates: List<CallCandidate>)

    suspend fun end(callId: String, reason: String)

    /** (C4) `call.update`'s offer ([callUpdateOffer]): the vault's `{exp, now}` once it has accepted it. */
    suspend fun updateOffer(u: CallUpdates, seq: Int, media: String, sdp: String): UpdateWindow =
        throw VaultOpException("call.update", "unsupported_type")

    /**
     * (C4) `call.update`'s answer ([callUpdateAnswer]): the vault's `{}` once it has accepted it; sent again once with
     * the same id after [window] (the offer's) with no response, and waited for a while after that.
     */
    suspend fun updateAnswer(u: CallUpdates, seq: Int, media: String, sdp: String, window: java.time.Duration): Unit =
        throw VaultOpException("call.update", "unsupported_type")

    /** (C4) Checks a received `call.update` ([callUpdateIn]), or throws. */
    suspend fun updateIn(event: VaultMessage, u: CallUpdates, pinnedFingerprint: String): ReceivedUpdate =
        throw CallMessageException("call updates")

    suspend fun list(limit: Int): CallList

    /** (C2) `call.permission.set`. */
    suspend fun setPermission(connectionId: String, allowed: Boolean) {}

    /** (C2) `call.permission.list`: the connections that differ from the default. */
    suspend fun permissions(): List<CallPermission> = emptyList()

    /** (C2) The connections a `sync.event{kind: "call.permission"}` names, as they come. */
    val permissionChanges: Flow<String> get() = emptyFlow()

    /**
     * (Test builds only) This gateway with [faults] applied to every start and answer from now on (CALLS-PLAN §13.4
     * step 8). A gateway that has no faults returns itself; [VaultCallGateway] refuses any fault outside a call-test
     * build, as `callStart` / `callAnswer` do.
     */
    fun withFaults(faults: () -> CallShareFaults): CallGateway = this
}

/**
 * [CallGateway] on the vault: nothing but the calls. [api] is asked each time, and refuses while the vault is
 * locked on this phone; [sendEnd] is the one way a `call.end` still goes out then (the hang-up of the call a lock
 * ends); [events] are the vault device's events (a new flow after the device was set up again).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("TooManyFunctions") // one function per call message type of §10.10
class VaultCallGateway internal constructor(
    private val api: suspend () -> VaultApi,
    events: Flow<Flow<VaultMessage>>,
    private val sendEnd: suspend (callId: String, reason: String) -> Unit,
    /** Whether this is a call-test build ([CallShareFaults] are refused otherwise). */
    private val testBuild: Boolean,
    private val faults: () -> CallShareFaults,
    /** The `CallApi` calls a start and an answer go to (tests record them). */
    private val ops: CallOps,
) : CallGateway {
    constructor(
        api: suspend () -> VaultApi,
        events: Flow<Flow<VaultMessage>>,
        sendEnd: suspend (callId: String, reason: String) -> Unit = { id, reason -> api().callEnd(id, reason) },
        testBuild: Boolean = false,
    ) : this(api, events, sendEnd, testBuild, { CallShareFaults.NONE }, CallOps)

    private val eventsIn = events

    override fun withFaults(faults: () -> CallShareFaults): CallGateway = VaultCallGateway(api, eventsIn, sendEnd, testBuild, faults, ops)

    /** The faults for one message, refused here outside a call-test build (the second check is `CallApi`'s). */
    private fun faultsNow(): CallShareFaults =
        faults().also { check(testBuild || !it.any) { "call signalling faults are for the call-test build only" } }

    override val events: Flow<CallEvent> = events.flatMapLatest { callEventsIn(it) }

    override val permissionChanges: Flow<String> = events.flatMapLatest { f -> f.mapNotNull { callPermissionChange(it) } }

    override suspend fun start(connectionId: String, sdp: String, suites: Collection<MediaSuite>, peerIk: ByteArray?): OutgoingCall =
        start(connectionId, sdp, suites, peerIk, {})

    override suspend fun start(
        connectionId: String,
        sdp: String,
        suites: Collection<MediaSuite>,
        peerIk: ByteArray?,
        onCallId: (String) -> Unit,
        wanted: () -> Boolean,
    ): OutgoingCall {
        val f = faultsNow() // before the vault is asked for anything
        return ops.start(api, connectionId, sdp, suites, peerIk, f, testBuild, onCallId, wanted)
    }

    override suspend fun incoming(event: VaultMessage, pinnedFingerprint: String, suites: Collection<MediaSuite>): IncomingCall =
        api().callIncoming(event, pinnedFingerprint, suites)

    override suspend fun answer(call: IncomingCall, sdp: String, keepalive: Boolean): CallKeys {
        val f = faultsNow() // before the vault is asked for anything
        return ops.answer(api, call, sdp, keepalive, f, testBuild)
    }

    override suspend fun keepalive(callId: String) = api().callKeepalive(callId)

    override suspend fun accept(call: OutgoingCall, event: VaultMessage, pinnedFingerprint: String): AcceptedCall =
        api().callAccept(call, event, pinnedFingerprint)

    override suspend fun ringing(callId: String) = api().callRinging(callId)

    override suspend fun ice(callId: String, candidates: List<CallCandidate>) = api().callIce(callId, candidates)

    override suspend fun end(callId: String, reason: String) = sendEnd(callId, reason)

    override suspend fun updateOffer(u: CallUpdates, seq: Int, media: String, sdp: String): UpdateWindow =
        api().callUpdateOffer(u, seq, media, sdp, UPDATE_RESENDS, UPDATE_TIMEOUT)

    override suspend fun updateAnswer(u: CallUpdates, seq: Int, media: String, sdp: String, window: java.time.Duration) =
        api().callUpdateAnswer(u, seq, media, sdp, listOf(window), window.plus(UPDATE_LATE))

    override suspend fun updateIn(event: VaultMessage, u: CallUpdates, pinnedFingerprint: String): ReceivedUpdate =
        api().callUpdateIn(event, u, pinnedFingerprint)

    override suspend fun list(limit: Int): CallList = api().callList(limit)

    override suspend fun setPermission(connectionId: String, allowed: Boolean) = api().callPermissionSet(connectionId, allowed)

    override suspend fun permissions(): List<CallPermission> = api().callPermissionList()
}

/** The two `CallApi` calls the signalling faults go into, as [VaultCallGateway] makes them (tests record them). */
internal open class CallOps {
    @Suppress("LongParameterList") // callStart's own parameters
    open suspend fun start(
        api: suspend () -> VaultApi,
        connectionId: String,
        sdp: String,
        suites: Collection<MediaSuite>,
        peerIk: ByteArray?,
        faults: CallShareFaults,
        testBuild: Boolean,
        onCallId: (String) -> Unit = {},
        wanted: () -> Boolean = { true },
    ): OutgoingCall = api().callStart(
        connectionId, sdp, suites,
        // (C4) The call's media is what its offer carries: video with an open video section (the engine's video offer).
        media = com.vettid.core.crypto.call.CallMedia.mediaOf(sdp),
        peerIk = peerIk, faults = faults, testBuild = testBuild, onCallId = onCallId, stillWanted = wanted,
    )

    @Suppress("LongParameterList") // callAnswer's own parameters
    open suspend fun answer(
        api: suspend () -> VaultApi,
        call: IncomingCall,
        sdp: String,
        keepalive: Boolean,
        faults: CallShareFaults,
        testBuild: Boolean,
    ): CallKeys = api().callAnswer(call, sdp, keepalive, faults = faults, testBuild = testBuild)

    companion object Default : CallOps()
}

/**
 * (C4) An update's request and its one resend with the same inner id ("What a device does": a request with no
 * response is sent again once, and gets the same answer), within the offer's 30 s window.
 */
private val UPDATE_RESENDS: List<java.time.Duration> = listOf(java.time.Duration.ofSeconds(10))
private val UPDATE_TIMEOUT: java.time.Duration = java.time.Duration.ofSeconds(25)

/** (C4) How long an update answer's one resend, after the offer's window, is waited for (chosen; not in the spec). */
private val UPDATE_LATE: java.time.Duration = java.time.Duration.ofSeconds(10)
