package com.vettid.core.vault

import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.IkFingerprint
import com.vettid.core.crypto.Suite
import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.crypto.envelope.Timestamps
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.crypto.hpke.KemPrivateKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Duration
import java.time.Instant

// Calls (VAULT-MESSAGING §10.10; CALLS-PLAN 0.1.1 phase C1): the seven `call.*` types as an app sends and receives
// them. Signalling goes device → its vault → the peer's vault → the peer's devices. The media key is agreed between
// the two devices (CallWire); this file signs and checks the key-exchange shares, checks the vault-signed ICE
// configuration, negotiates the media suite inside the SDP and derives the two direction keys (CallMedia).
//
// Sending: `call.start`, `call.answer`, `call.ice` and `call.ringing` are deposited once and never kept or re-sent
// (VaultDevice.sendOnce): none of them means anything later. `call.end` is an ordinary durable send, so that a hang-up
// that could not be delivered at once still reaches the vault and frees it.

/**
 * (Test builds only: CALLS-PLAN §13.4 step 8) Signalling that breaks a rule of VAULT-MESSAGING's call shares on
 * purpose, to show that the other side refuses it. All off in every build a member uses: the gateway refuses any of
 * them unless the build is a call-test build (`VaultCallGateway`), and the calls controller unless the vault reports
 * this app's signer class as `development`. `callStart` and `callAnswer` refuse them too unless told the build is a
 * call-test build ([checkFaults]), next to the code that breaks the rule.
 */
data class CallShareFaults(
    /** Answering (form 2): a `confirm` that is not the one over this call, so the caller refuses the answer. */
    val wrongConfirm: Boolean = false,
    /** Calling (form 2): `suites` other than the list `ek_sig2` signs, so the vault refuses the start. */
    val suitesAfterSigning: Boolean = false,
) {
    val any: Boolean get() = wrongConfirm || suitesAfterSigning

    companion object {
        val NONE = CallShareFaults()
    }
}

/** Limits and times of §10.10, as vettid-vault's `features/calls` enforces them. */
object CallLimits {
    const val MAX_SDP = 32 * 1024
    const val MAX_CANDIDATE = 1024
    const val MAX_SDP_MID = 64
    const val MAX_MLINE_INDEX = 1023

    /** Candidates in one `call.ice`. */
    const val MAX_CANDIDATES = 16

    /** `call.ice` messages a vault forwards for one call, both directions counted together. */
    const val MAX_ICE_MESSAGES = 256

    /** A callee's vault drops an offer whose `exp` is further ahead than this. */
    val MAX_OFFER_AHEAD: Duration = Duration.ofSeconds(90)

    /** `exp` of the ephemeral types (`call.ice`, `call.ringing`). */
    val EPHEMERAL_TTL: Duration = Duration.ofSeconds(30)

    /**
     * How long the app waits for the answer to `call.start` before it gives the call up: (VAULT-MESSAGING 0.97.0 §10.10
     * "Placing a call") 30 s from the first send, the request sent again with the same inner id at [START_RESEND].
     */
    val START_TIMEOUT: Duration = Duration.ofSeconds(30)

    /** (0.97.0) When `call.start`, still unanswered, is sent again (the same request, the same inner id). */
    val START_RESEND: List<Duration> = listOf(Duration.ofSeconds(10), Duration.ofSeconds(20))

    /** (C2) `call.keepalive` from the call's device while the call is active (§10.10 "Liveness"). */
    val KEEPALIVE_EVERY: Duration = Duration.ofSeconds(30)
}

/** `call.end` reasons (§10.10). */
object CallReason {
    const val HANGUP = "hangup"
    const val DECLINE = "decline"
    const val BUSY = "busy"
    const val TIMEOUT = "timeout"
    const val ANSWERED_ELSEWHERE = "answered_elsewhere"
    const val UNAVAILABLE = "unavailable"
    const val FAILED = "failed"

    /** (VAULT-MESSAGING 0.100.26) A call that could not be encrypted, sent by either device; [FAILED] is any other failure. */
    const val NOT_ENCRYPTED = "not_encrypted"
    val ALL = setOf(HANGUP, DECLINE, BUSY, TIMEOUT, ANSWERED_ELSEWHERE, UNAVAILABLE, FAILED, NOT_ENCRYPTED)
}

/**
 * Marks the constructors of the objects that only this file's functions should make: an [IncomingCall] or an
 * [AcceptedCall] says "every signature was checked", and nothing but [callIncoming] and [callAccept] can say that.
 * The constructors are reachable so that code built on these types can be tested with fakes; a test opts in.
 * No production source outside `:core:vault` may (`VaultCallSignallingTest` in `:core:calls` reads the sources for it).
 */
@RequiresOptIn(message = "Only CallApi makes these: a hand-made one has had nothing verified.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CONSTRUCTOR)
annotation class MadeByCallApi

/** A call message the device cannot use: a share or an ICE configuration that does not verify, or a malformed body. */
class CallMessageException(message: String, cause: Throwable? = null) : java.io.IOException("call: $message", cause)

/**
 * The two frame keys of a call on this device (CallMedia): [send] encrypts the frames this device sends, [receive]
 * decrypts the other device's. They exist only on the two devices of the call. [destroy] wipes them.
 */
class CallKeys @MadeByCallApi constructor(
    val suite: MediaSuite,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    /** (C4, "Video frames") The video direction keys (`k_dir_video`), this device's sender's and receiver's. */
    private val sendVideoKey: ByteArray? = null,
    private val receiveVideoKey: ByteArray? = null,
) {
    @Volatile
    private var live = true

    /** A copy of the key for this device's sender; the caller wipes it after handing it to the media stack. */
    fun send(): ByteArray {
        check(live) { "call keys destroyed" }
        return sendKey.copyOf()
    }

    /** A copy of the key for this device's receiver. */
    fun receive(): ByteArray {
        check(live) { "call keys destroyed" }
        return receiveKey.copyOf()
    }

    /** (C4) A copy of this device's video sender's key, or null when none was derived. */
    fun sendVideo(): ByteArray? {
        check(live) { "call keys destroyed" }
        return sendVideoKey?.copyOf()
    }

    /** (C4) A copy of this device's video receiver's key, or null. */
    fun receiveVideo(): ByteArray? {
        check(live) { "call keys destroyed" }
        return receiveVideoKey?.copyOf()
    }

    fun destroy() {
        live = false
        Bytes.wipe(sendKey, receiveKey)
        sendVideoKey?.fill(0)
        receiveVideoKey?.fill(0)
    }

    override fun toString(): String = "CallKeys(suite=${suite.id}, [redacted])"

    internal companion object {
        /**
         * Derives the four direction keys from [kCall], audio's and (C4, "Video frames": each device derives all four
         * before it wipes `k_call`) video's, and wipes it.
         */
        @OptIn(MadeByCallApi::class)
        fun derive(kCall: ByteArray, n: CallMedia.Negotiated, callId: String, caller: Boolean): CallKeys {
            // (GC #21795) Whatever fails, every key made so far is wiped with k_call: none outlives a failed derive.
            val made = mutableListOf<ByteArray>()
            fun keep(k: ByteArray) = k.also { made += it }
            var done = false
            try {
                val fromCaller = keep(CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLER, callId))
                val fromCallee = keep(CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLEE, callId))
                val videoFromCaller = keep(CallMedia.videoDirectionKey(kCall, n, CallMedia.DIRECTION_CALLER, callId))
                val videoFromCallee = keep(CallMedia.videoDirectionKey(kCall, n, CallMedia.DIRECTION_CALLEE, callId))
                val keys = if (caller) {
                    CallKeys(n.chosen, fromCaller, fromCallee, videoFromCaller, videoFromCallee)
                } else {
                    CallKeys(n.chosen, fromCallee, fromCaller, videoFromCallee, videoFromCaller)
                }
                done = true
                return keys
            } finally {
                Bytes.wipe(kCall)
                if (!done) made.forEach { it.fill(0) }
            }
        }
    }
}

/** A call this device placed, while it waits for the answer. Holds the ephemeral KEM key: [destroy] when the call is over. */
class OutgoingCall @MadeByCallApi constructor(
    val callId: String,
    val connectionId: String,
    val media: String,
    /** When the offer expires (the vault's clock): the caller sends `call.end{timeout}` then. */
    val exp: Instant,
    /** The servers this device may use, and no others (empty until a calling service exists). */
    val ice: CallWire.IceConfig,
    internal val offered: List<Int>,
    private val offerKey: KemPrivateKey,
    /**
     * (C2) The call's two members as this device named them in its form 2 offer, fixed when it placed the call: the
     * answer is checked, and `k_call` derived, with these (an answer naming another callee fails, VAULT-MESSAGING
     * 0.88.16). Null for a form 1 call.
     */
    internal val parties: CallWire.Parties? = null,
) {
    internal fun key(): KemPrivateKey = offerKey

    /** (C2) Whether the offer carried form 2. */
    val formTwo: Boolean get() = parties != null

    fun destroy() = offerKey.destroy()

    override fun toString(): String = "OutgoingCall($callId)"
}

/** A verified `call.offer`: a connection is calling. Nothing of it is used before every signature has checked out. */
class IncomingCall @MadeByCallApi constructor(
    val callId: String,
    val connectionId: String,
    val media: String,
    /** The caller's SDP offer, without the media-suite attribute: ready for the media stack. */
    val sdp: String,
    /** When the offer expires, by the vault's clock. */
    val exp: Instant,
    /**
     * How long the offer had to live when the vault sent it (`exp` minus the event's `ts`, both the vault's clock):
     * how long the device rings, whatever its own clock says.
     */
    val ringFor: Duration,
    val ice: CallWire.IceConfig,
    /** The suite this device will answer with, and the caller's list as sent: fixed before the phone rings. */
    val negotiated: CallMedia.Negotiated,
    internal val ek: ByteArray,
    /** (C2) The members as this device names them when the offer carried form 2 (it then answers in form 2); else null. */
    internal val parties: CallWire.Parties? = null,
    /** (C4) What this call's `call.update`s are checked against: form 2 only (a form 1 call cannot be updated). */
    val updates: CallUpdates? = null,
) {
    /** (C2) Whether this device answers in form 2. */
    val formTwo: Boolean get() = parties != null

    /** The caller's media suites, as sent (numbers this build does not know included). */
    val offered: List<Int> get() = negotiated.offered

    override fun toString(): String = "IncomingCall($callId)"
}

/** The callee's verified answer on the calling device: its SDP (without the media-suite attribute) and the call's keys. */
class AcceptedCall @MadeByCallApi constructor(
    val callId: String,
    val sdp: String,
    val keys: CallKeys,
    /** (C4) What this call's `call.update`s are checked against: form 2 only (a form 1 call cannot be updated). */
    val updates: CallUpdates? = null,
)

/** One ICE candidate of `call.ice`. It holds a network address: [toString] does not print it. */
@Serializable
data class CallCandidate(
    val candidate: String,
    @SerialName("sdp_mid") val sdpMid: String? = null,
    @SerialName("sdp_mline_index") val sdpMLineIndex: Int? = null,
) {
    override fun toString(): String = "CallCandidate([redacted])"
}

/** `call.ice` as received. */
data class CallIce(val callId: String, val candidates: List<CallCandidate>)

/**
 * `call.end` as received. [supersededBy] (C2, VAULT-MESSAGING §10.10 "Glare"): this device's own outgoing call lost a
 * glare to the connection's call with that id, which the vault rings next; null when absent or not a call id.
 */
data class CallEnded(val callId: String, val reason: String, val supersededBy: String? = null)

/** One entry of `call.list` (the vault keeps the latest 200 calls; no SDP, no keys). */
@Serializable
data class CallRecord(
    @SerialName("call_id") val callId: String,
    @SerialName("connection_id") val connectionId: String,
    /** `in` or `out`. */
    val direction: String,
    val media: String,
    /** `ringing`, `active` or `ended`. */
    val state: String,
    val reason: String? = null,
    @SerialName("started_at") val startedAt: String,
    @SerialName("answered_at") val answeredAt: String? = null,
    @SerialName("ended_at") val endedAt: String? = null,
    /** (C2, `v: 2`) The offer's `exp`. */
    val exp: String? = null,
    /** (C2, `v: 2`) The call's device; absent while an incoming call rings. */
    @SerialName("device_id") val deviceId: String? = null,
)

internal fun JsonObject.need(k: String): String = VaultJson.str(this, k) ?: throw CallMessageException("missing $k")

internal fun JsonObject.b64(k: String, n: Int = -1): ByteArray = try {
    Base64s.decodeStd(need(k), n)
} catch (e: CryptoException) {
    throw CallMessageException("malformed $k", e)
}

internal fun JsonObject.callId(): String = need("call_id").also { if (!Ulid.isValid(it)) throw CallMessageException("call_id") }

internal fun <T> checked(what: String, block: () -> T): T = try {
    block()
} catch (e: CryptoException) {
    throw CallMessageException(what, e)
} catch (e: java.time.DateTimeException) {
    throw CallMessageException(what, e)
}

/** `withheld: true` in an answer (a JSON true; anything else is not withheld). */
private fun JsonObject.isWithheld(): Boolean =
    (this["withheld"] as? JsonPrimitive)?.takeUnless { it.isString }?.content == "true"

private fun VaultApi.iceOf(o: JsonObject, callId: String): CallWire.IceConfig = checked("ice configuration") {
    val sig = o.b64("ice_sig", Suite.ED25519_SIGNATURE_SIZE)
    CallWire.verifyIce(device.vaultIdentityKey(), o.b64("ice_config"), sig, callId, device.clockNow())
}

/**
 * The other side's share: its device's signature and its vault's, under the connection's identity key (`peer_ik`),
 * which must be the key the app already knows the connection by: [pinnedFingerprint] is the fingerprint the
 * connection's details show the member (VAULT-MESSAGING §10.8). A call is thereby bound to the identity the member
 * can see, not only to what the event says.
 */
private fun verifyPeerShare(o: JsonObject, message: ByteArray, pinnedFingerprint: String): ByteArray = checked("key-exchange share") {
    val peerIk = peerIkOf(o, pinnedFingerprint)
    CallWire.verifyShare(
        vaultIk = peerIk,
        deviceIk = o.b64("device_ik", Suite.ED25519_PUBLIC_SIZE),
        message = message,
        deviceSig = o.b64("device_sig", Suite.ED25519_SIGNATURE_SIZE),
        vaultSig = o.b64("vault_sig", Suite.ED25519_SIGNATURE_SIZE),
    )
    peerIk
}

/** `peer_ik`, which must be the key whose fingerprint the connection's details show (rule 6). */
internal fun peerIkOf(o: JsonObject, pinnedFingerprint: String): ByteArray {
    val peerIk = o.b64("peer_ik", Suite.ED25519_PUBLIC_SIZE)
    val shown = IkFingerprint.format(peerIk)
    if (pinnedFingerprint.isEmpty() || !Bytes.constantTimeEquals(shown.toByteArray(), pinnedFingerprint.toByteArray())) {
        throw CryptoException.Signature("peer_ik is not the connection's identity key")
    }
    return peerIk
}

/**
 * (C2) A suites or offered list exactly as §10.10 allows it: 1 to 8 integers 1–65,535, none repeated, each a plain
 * JSON integer (no sign, fraction, exponent or string). Anything else does not read.
 */
private fun JsonObject.suiteListOf(k: String): List<Int> {
    val a = this[k] as? JsonArray ?: throw CallMessageException("malformed $k")
    if (a.size !in 1..CallMedia.MAX_SUITES) throw CallMessageException("malformed $k")
    val out = a.map { e ->
        val p = e as? JsonPrimitive
        val c = p?.takeUnless { it.isString }?.content
        if (c == null || !DECIMAL.matches(c) || c.length > 5) throw CallMessageException("malformed $k")
        c.toInt().also { if (it > MAX_SUITE_ID) throw CallMessageException("malformed $k") }
    }
    if (out.distinct().size != out.size) throw CallMessageException("malformed $k")
    return out
}

private val DECIMAL = Regex("[1-9][0-9]*")
private const val MAX_SUITE_ID = 65535

/** (C2) `suite` of an answer: a plain JSON integer 1–65,535. */
private fun JsonObject.suiteOf(): Int {
    val c = (this["suite"] as? JsonPrimitive)?.takeUnless { it.isString }?.content
    if (c == null || !DECIMAL.matches(c) || c.length > 5) throw CallMessageException("malformed suite")
    return c.toInt().also { if (it > MAX_SUITE_ID) throw CallMessageException("malformed suite") }
}

private fun sdpOf(o: JsonObject, media: String): String = o.need("sdp").also { checkSdp(it, media) }

/**
 * (C4) An update's SDP, checked against its signed [media] ("Sections"); whether the call has had video is not known
 * here (the engine checks that against the call's history).
 */
internal fun updateSdpOf(o: JsonObject, media: String): String = o.need("sdp").also { checkSdp(it, media, videoExisted = null) }

/** (C4) Checks this device's own update SDP against its [media] before it is signed and sent. */
internal fun checkUpdateSdp(sdp: String, media: String) = checkSdp(sdp, media, videoExisted = null)

/**
 * (C4) An answer's SDP to a call of [callMedia]: an audio call's is audio, with no video section; a video call's is what
 * its SDP carries, and its video section is there either way (open, or rejected with `port 0` when answered without).
 */
internal fun checkAnswerSdp(callMedia: String, sdp: String) {
    val video = callMedia == CallWire.MEDIA_VIDEO
    checkSdp(sdp, if (video) CallMedia.mediaOf(sdp) else CallWire.MEDIA_AUDIO, videoExisted = video)
}

/**
 * The size of §10.10 and the shapes a VettID call has ("Sections", VAULT-MESSAGING 0.98.0): an Opus audio section and,
 * with video, one video section, tied to the signed [media]. Anything else would be media outside the frame encryption
 * (CALL-MEDIA.md §7), so it never reaches the media stack.
 */
private fun checkSdp(sdp: String, media: String, videoExisted: Boolean? = false) {
    if (sdp.isEmpty() || sdp.toByteArray(Charsets.UTF_8).size > CallLimits.MAX_SDP) throw CallMessageException("sdp size")
    checked("sdp") { CallMedia.requireSections(sdp, media, videoExisted) }
}

/**
 * `call.start`: places a call to [connectionId] with this device's SDP offer [sdp]; of [suites], what this device's
 * media engine can do, those form 1 may offer ([MediaSuite.formOne]: suite 1) are added to it here, the preferred
 * one first. This start carries a form 1 signature, so rule 3 applies to it; it applies equally to a later (C2)
 * start that carries form 2 as well: no second suite while any `call.start` carries form 1, i.e. until form 1 is
 * retired (VAULT-MESSAGING "Mixed releases"). A fresh `call_id` and ephemeral KEM key, the
 * share signed with the device's identity key. Deposited once and, unanswered, again with the same inner id at
 * [resendAfter] (VAULT-MESSAGING 0.97.0: 10 s and 20 s), never through the outbox; given up at [timeout] (30 s). An answer
 * that is the vault's cached copy (`withheld: true`, the STUN entry alone) is the call as it is: kept, never placed again.
 * Errors
 * ([VaultOpException]): `busy` (this vault is already in a call), `not_found`, `connection_unavailable`,
 * `owner_check_required`, `exists`, `bad_request`, `internal`. When it fails in any other way after the request may
 * have left (no answer in time, a lost response, an answer that does not verify), a durable `call.end{hangup}` for the
 * same `call_id` follows, so that a call the vault did place does not ring on for nobody.
 */
@OptIn(MadeByCallApi::class)
@Suppress("CyclomaticComplexMethod") // one path per way a start ends
suspend fun VaultApi.callStart(
    connectionId: String,
    sdp: String,
    suites: Collection<MediaSuite> = MediaSuite.DEFAULT,
    media: String = CallWire.MEDIA_AUDIO,
    timeout: Duration = CallLimits.START_TIMEOUT,
    /** (0.97.0) Sent again, unanswered, at these times after the first send (each before [timeout]). */
    resendAfter: List<Duration> = CallLimits.START_RESEND.filter { it < timeout },
    /**
     * (C2) The connection's identity key as this device's vault gives it (`connection.get`): with it the start also
     * carries form 2, naming this vault and the connection's (VAULT-MESSAGING 0.88.16), and `keepalive: true`; a
     * device sends it only when its vault is C2 (`call.list` `v: 2`). Null: form 1 only, as to an S10 vault.
     */
    peerIk: ByteArray? = null,
    /** (Test builds only) [CallShareFaults.suitesAfterSigning]. */
    faults: CallShareFaults = CallShareFaults.NONE,
    /** Whether this is a call-test build: without it any [faults] is refused before anything is signed or sent. */
    testBuild: Boolean = false,
    /**
     * (0.97.0) Told the call's `call_id` before `call.start` goes, so that a `call.end` for it that comes before the
     * answer ends the pending call at once (§10.10 "Order").
     */
    onCallId: (String) -> Unit = {},
    /** (0.97.0) Whether the call is still wanted (not hung up, the vault not locking): no copy is sent again once not. */
    stillWanted: () -> Boolean = { true },
): OutgoingCall {
    checkFaults(faults, testBuild)
    // A fault of form 2 on a form 1 start would do nothing, and a test run could pass for the wrong reason.
    check(!faults.suitesAfterSigning || peerIk != null) { "suitesAfterSigning not applied: a form 1 start" }
    val callId = device.newId()
    val offered = checked("media suites") { CallMedia.offerOf(MediaSuite.formOne(suites)) }
    val parties = peerIk?.let { checked("call parties") { CallWire.Parties(device.vaultIdentityKey(), it) } }
    // Form 1's SDP attribute is kept in a form 2 start too: an S10 peer reads it (VAULT-MESSAGING "Call forms").
    val offer = CallMedia.sdpWithOffer(sdp, offered)
    checkSdp(offer, media)
    val key = CallWire.newOfferKey()
    var attempted = false
    try {
        val ek = key.publicKey.bytes()
        val share = device.signCallShare(CallWire.shareMessage(CallWire.ROLE_OFFER, callId, media, ek))
        val share2 = parties?.let { device.signCallShare(CallWire.offerMessage2(callId, media, offered, it, ek)) }
        onCallId(callId)
        attempted = true
        val o = device.opOnceRetried(
            "call.start",
            buildJsonObject {
                put("connection_id", connectionId)
                put("call_id", callId)
                put("media", media)
                put("sdp", offer)
                put("ek", Base64s.encodeStd(ek))
                put("ek_sig", Base64s.encodeStd(share))
                if (share2 != null) {
                    putJsonArray("suites") { sentSuites(offered, faults).forEach { add(JsonPrimitive(it)) } }
                    put("ek_sig2", Base64s.encodeStd(share2))
                    put("keepalive", true)
                }
            },
            resendAfter,
            timeout,
            stillWanted,
        )
        if (o.need("call_id") != callId) throw CallMessageException("call.start answered for another call")
        val exp = checked("exp") { Timestamps.parseMillis(o.need("exp")) }
        // (0.97.0 §8.2, §10.10) The vault's cached copy (`withheld: true`) is the call without a TURN server: should it carry
        // an entry with a credential all the same, that entry is not used.
        val ice = iceOf(o, callId).let { c ->
            if (o.isWithheld()) c.copy(servers = c.servers.filter { it.username == null && it.credential == null }) else c
        }
        return OutgoingCall(callId, connectionId, media, exp, ice, offered, key, parties)
    } catch (e: VaultOpException) {
        // The vault's own refusal: there is no call.
        key.destroy()
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        key.destroy()
        // No answer in time, an HTTP response that was lost, or an answer that does not verify: the vault may have
        // taken the call and sent the offer on, and nothing here could end it later. The durable hang-up does (a
        // vault that never saw the call ignores it). Also when the wait ended because the call is no longer wanted: the
        // caller's own hang-up may already be on its way, and a second is ignored. Not when nothing of it was sent (the
        // lock gate held it, or it was unwanted before its first send): there is no call to end.
        if (attempted && !e.nothingSent) runCatching { callEnd(callId, CallReason.HANGUP) }
        throw e
    }
}

/**
 * Checks a `call.offer` event, in this order: the shape and sizes; that the offer has not expired; the vault-signed
 * ICE configuration; `peer_ik` against [pinnedFingerprint] (the connection's identity as the app shows it); the
 * caller's share under `peer_ik`; the SDP's one Opus audio section; the media suites, of which one must be among
 * [suites] (what this device's media engine can do) as form 1 allows ([MediaSuite.formOne]: suite 1, so a form 1
 * offer without suite 1 does not ring). Throws [CallMessageException] for an offer that must not
 * ring: nothing of it is used, and nothing is sent.
 */
@OptIn(MadeByCallApi::class)
fun VaultApi.callIncoming(
    event: VaultMessage,
    pinnedFingerprint: String,
    suites: Collection<MediaSuite> = MediaSuite.DEFAULT,
): IncomingCall {
    val o = event.body
    val callId = o.callId()
    val media = o.need("media")
    if (media != CallWire.MEDIA_AUDIO && media != CallWire.MEDIA_VIDEO) throw CallMessageException("media")
    val sdp = sdpOf(o, media)
    val ek = o.b64("ek", Suite.EK_SIZE)
    val exp = checked("exp") { Timestamps.parseMillis(o.need("exp")) }
    // Both times are the vault's: a phone whose clock is behind still rings for the right time. (An offer that
    // has expired by the phone's clock never gets here: the session layer drops it, VaultDevice.droppedForTime.)
    val ringFor = Duration.between(event.ts, exp)
    if (ringFor <= Duration.ZERO || ringFor > CallLimits.MAX_OFFER_AHEAD || !device.clockNow().isBefore(exp)) {
        throw CallMessageException("offer expired or too far ahead")
    }
    val ice = iceOf(o, callId)
    val peerIk = verifyPeerShare(o, CallWire.shareMessage(CallWire.ROLE_OFFER, callId, media, ek), pinnedFingerprint)
    // (C2) Every form an offer carries is checked; one with part of form 2 is not used (VAULT-MESSAGING "Call forms").
    val form2 = listOf("suites", "device_sig2", "vault_sig2").count { o.containsKey(it) }
    if (form2 in 1..2) throw CallMessageException("part of form 2")
    if (form2 == 3) {
        val signed = o.suiteListOf("suites")
        val parties = checked("call parties") { CallWire.Parties(peerIk, device.vaultIdentityKey()) }
        val callerDevice = o.b64("device_ik", Suite.ED25519_PUBLIC_SIZE)
        checked("key-exchange share (form 2)") {
            CallWire.verifyShare(
                vaultIk = peerIk,
                deviceIk = callerDevice,
                message = CallWire.offerMessage2(callId, media, signed, parties, ek),
                deviceSig = o.b64("device_sig2", Suite.ED25519_SIGNATURE_SIZE),
                vaultSig = o.b64("vault_sig2", Suite.ED25519_SIGNATURE_SIZE),
            )
        }
        // In form 2 the choice is from the signed list; the SDP attribute is ignored and removed.
        val negotiated = checked("media suites") { CallMedia.choose(signed, suites) }
        val updates = CallUpdates(callId, parties, callerDevice, caller = false)
        return IncomingCall(
            callId, o.need("connection_id"), media, CallMedia.sdpWithout(sdp), exp, ringFor, ice, negotiated, ek, parties, updates,
        )
    }
    val negotiated = checked("media suites") { CallMedia.choose(CallMedia.offeredIn(sdp), MediaSuite.formOne(suites)) }
    return IncomingCall(callId, o.need("connection_id"), media, CallMedia.sdpWithout(sdp), exp, ringFor, ice, negotiated, ek)
}

/**
 * `call.answer`: answers [call] with this device's SDP answer [sdp]; the media suite chosen when the offer was
 * checked ([IncomingCall.negotiated]) is added to it here.
 * Encapsulates to the caller's key, signs the share, deposits once, and returns the call's keys, which never leave
 * this device. The vault does not answer: a call that was no longer ringing comes back as `call.end{unavailable}`.
 */
suspend fun VaultApi.callAnswer(
    call: IncomingCall,
    sdp: String,
    keepalive: Boolean = false,
    /** (Test builds only) [CallShareFaults.wrongConfirm]. */
    faults: CallShareFaults = CallShareFaults.NONE,
    /** Whether this is a call-test build: without it any [faults] is refused before anything is derived or sent. */
    testBuild: Boolean = false,
): CallKeys {
    checkFaults(faults, testBuild)
    // A fault of form 2 on a form 1 answer would do nothing, and a test run could pass for the wrong reason.
    check(!faults.wrongConfirm || call.parties != null) { "wrongConfirm not applied: a form 1 answer" }
    val chosen = call.negotiated
    val parties = call.parties
    // (C2) A form 2 answer's SDP carries no VettID attribute: the choice is the signed `suite`.
    val answer = if (parties != null) sdp else CallMedia.sdpWithChoice(sdp, chosen.chosen)
    checkAnswerSdp(call.media, answer)
    val a = checked("key agreement") {
        if (parties != null) CallWire.answer2(call.ek, call.callId, parties) else CallWire.answer(call.ek, call.callId)
    }
    // (C2) confirm, from k_confirm, before k_call is wiped by the key derivation.
    val confirm = try {
        parties?.let { p ->
            val kc = checked("key confirmation") { CallWire.confirmKey(a.kCall, call.callId) }
            try {
                CallWire.confirm(kc, chosen.chosen.id, chosen.offered, call.callId, p)
            } finally {
                Bytes.wipe(kc)
            }
        }
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        Bytes.wipe(a.kCall)
        throw e
    }
    val keys = CallKeys.derive(a.kCall, chosen, call.callId, caller = false)
    try {
        val m = if (parties != null) {
            CallWire.answerMessage2(call.callId, chosen.chosen.id, chosen.offered, parties, a.enc)
        } else {
            CallWire.shareMessage(CallWire.ROLE_ANSWER, call.callId, "", a.enc)
        }
        device.sendOnce(
            "call.answer",
            buildJsonObject {
                put("call_id", call.callId)
                put("sdp", answer)
                put("enc", Base64s.encodeStd(a.enc))
                put("enc_sig", Base64s.encodeStd(device.signCallShare(m)))
                if (parties != null && confirm != null) {
                    put("suite", chosen.chosen.id)
                    putJsonArray("offered") { chosen.offered.forEach { add(JsonPrimitive(it)) } }
                    put("confirm", Base64s.encodeStd(sentConfirm(confirm, faults)))
                }
                if (keepalive) put("keepalive", true)
            },
        )
        return keys
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        keys.destroy()
        throw e
    }
}

/**
 * Checks the `call.answer` event for [call] on the calling device: `peer_ik` against [pinnedFingerprint], the
 * answerer's share under it, the SDP's one Opus audio section and the choice of media suite; then derives the
 * call's keys. The ephemeral KEM key is destroyed when the answer is accepted; after a [CallMessageException] the
 * caller of this function destroys [call] (the call is over).
 */
@OptIn(MadeByCallApi::class)
fun VaultApi.callAccept(call: OutgoingCall, event: VaultMessage, pinnedFingerprint: String): AcceptedCall {
    val o = event.body
    if (o.callId() != call.callId) throw CallMessageException("answer for another call")
    val sdp = o.need("sdp").also { checkAnswerSdp(call.media, it) }
    val enc = o.b64("enc", Suite.ENC_SIZE)
    val form2 = listOf("suite", "offered", "confirm").count { o.containsKey(it) }
    if (form2 in 1..2) throw CallMessageException("part of form 2")
    if (form2 == 3) return acceptForm2(call, o, sdp, enc, pinnedFingerprint)
    verifyPeerShare(o, CallWire.shareMessage(CallWire.ROLE_ANSWER, call.callId, "", enc), pinnedFingerprint)
    val chosen = checked("media suites") { CallMedia.chosenIn(sdp, call.offered) }
    val kCall = checked("key agreement") { CallWire.accept(call.key(), enc, call.callId) }
    call.destroy()
    return AcceptedCall(call.callId, CallMedia.sdpWithout(sdp), CallKeys.derive(kCall, chosen, call.callId, caller = true))
}

/**
 * (C2) A form 2 answer (VAULT-MESSAGING 0.88.16 "Call forms", "Key confirmation"): only to an offer that carried form
 * 2; `peer_ik` must be the callee this device named when it placed the call; the signatures over `m2` with the parties
 * fixed then; `offered` exactly the list sent and `suite` in it and in the registry; and `confirm`, checked in constant
 * time **before any key is set** (and before the SDP is used: nothing of the answer leaves here unless it verified).
 */
@OptIn(MadeByCallApi::class)
private fun VaultApi.acceptForm2(call: OutgoingCall, o: JsonObject, sdp: String, enc: ByteArray, pinnedFingerprint: String): AcceptedCall {
    val parties = call.parties ?: throw CallMessageException("form 2 answer to a form 1 offer")
    val offered = o.suiteListOf("offered")
    val chosen = o.suiteOf()
    val confirm = o.b64("confirm", CallWire.CONFIRM_SIZE)
    val calleeDevice = o.b64("device_ik", Suite.ED25519_PUBLIC_SIZE)
    checked("key-exchange share (form 2)") {
        val peerIk = peerIkOf(o, pinnedFingerprint)
        if (!Bytes.constantTimeEquals(peerIk, parties.callee)) throw CryptoException.Signature("the answer names another callee")
        CallWire.verifyShare(
            vaultIk = peerIk,
            deviceIk = calleeDevice,
            message = CallWire.answerMessage2(call.callId, chosen, offered, parties, enc),
            deviceSig = o.b64("device_sig", Suite.ED25519_SIGNATURE_SIZE),
            vaultSig = o.b64("vault_sig", Suite.ED25519_SIGNATURE_SIZE),
        )
    }
    if (offered != call.offered) throw CallMessageException("offered is not the list sent")
    val suite = MediaSuite.byId(chosen)?.takeIf { chosen in offered } ?: throw CallMessageException("suite")
    val negotiated = checked("media suites") { CallMedia.Negotiated(suite, offered) }
    val kCall = checked("key agreement") { CallWire.accept2(call.key(), enc, call.callId, parties) }
    // k_call is wiped on every path out (derive wipes it too; a second wipe is harmless).
    try {
        val ok = try {
            val kc = CallWire.confirmKey(kCall, call.callId)
            try {
                CallWire.verifyConfirm(kc, chosen, offered, call.callId, parties, confirm)
            } finally {
                Bytes.wipe(kc)
            }
        } catch (e: CryptoException) {
            throw CallMessageException("key confirmation", e)
        }
        if (!ok) throw CallMessageException("key confirmation")
        call.destroy()
        val updates = CallUpdates(call.callId, parties, calleeDevice, caller = true)
        return AcceptedCall(call.callId, CallMedia.sdpWithout(sdp), CallKeys.derive(kCall, negotiated, call.callId, caller = true), updates)
    } finally {
        Bytes.wipe(kCall)
    }
}

/**
 * (C2) `call.keepalive{call_id}` (ephemeral, `exp` now + 30 s) from the call's device to its own vault, the first as
 * soon as the call is active here, then every [CallLimits.KEEPALIVE_EVERY] (VAULT-MESSAGING §10.10 "Liveness").
 */
suspend fun VaultApi.callKeepalive(callId: String) {
    device.sendOnce("call.keepalive", buildJsonObject { put("call_id", callId) }, device.clockNow().plus(CallLimits.KEEPALIVE_EVERY))
}

/** `call.ringing` (ephemeral): this device is ringing; the caller hears a ring-back tone. Forwarded once per call. */
suspend fun VaultApi.callRinging(callId: String) {
    device.sendOnce("call.ringing", buildJsonObject { put("call_id", callId) }, device.clockNow().plus(CallLimits.EPHEMERAL_TTL))
}

/**
 * `call.ice` (ephemeral): 1 to [CallLimits.MAX_CANDIDATES] candidates of the call's device. The caller of this
 * function batches: a vault forwards at most [CallLimits.MAX_ICE_MESSAGES] per call, and the relay takes 5 deposits
 * a second from one sender.
 */
suspend fun VaultApi.callIce(callId: String, candidates: List<CallCandidate>) {
    val ok = candidates.size in 1..CallLimits.MAX_CANDIDATES && candidates.all {
        it.candidate.toByteArray(Charsets.UTF_8).size <= CallLimits.MAX_CANDIDATE &&
            (it.sdpMid?.toByteArray(Charsets.UTF_8)?.size ?: 0) <= CallLimits.MAX_SDP_MID &&
            (it.sdpMLineIndex ?: 0) in 0..CallLimits.MAX_MLINE_INDEX
    }
    if (!ok) throw CallMessageException("candidates")
    device.sendOnce(
        "call.ice",
        buildJsonObject {
            put("call_id", callId)
            putJsonArray("candidates") {
                for (c in candidates) {
                    add(
                        buildJsonObject {
                            put("candidate", c.candidate)
                            c.sdpMid?.let { put("sdp_mid", it) }
                            c.sdpMLineIndex?.let { put("sdp_mline_index", it) }
                        },
                    )
                }
            }
        },
        device.clockNow().plus(CallLimits.EPHEMERAL_TTL),
    )
}

/**
 * `call.end`: hang up ([CallReason.HANGUP]), decline a ringing call, give up an unanswered one
 * ([CallReason.TIMEOUT], sent by the **caller** only: the callee's vault records the missed call when it arrives)
 * or report a failure. Durable: kept until the relay has it.
 */
suspend fun VaultApi.callEnd(callId: String, reason: String) {
    require(reason in CallReason.ALL) { "reason" }
    device.send(
        "call.end",
        buildJsonObject {
            put("call_id", callId)
            put("reason", reason)
        },
    )
}

/**
 * `call.list`: the vault's call history, newest first ([limit] 1–200).
 */
suspend fun VaultApi.callList(limit: Int = 50): CallList {
    val o = device.op("call.list", buildJsonObject { put("limit", limit) })
    return callListOf(o)
}

/**
 * (C2, VAULT-MESSAGING §10.10 "Permission and limits") A connection whose calls differ from the default: [allowed] false
 * (the member turned them off, both ways), or [limited] (too many unanswered calls from it lately: its calls ring no
 * device for a while). A connection not listed is allowed and not limited.
 */
data class CallPermission(val connectionId: String, val allowed: Boolean, val limited: Boolean)

/**
 * `call.permission.set{connection_id, allowed}` (C2): calls with [connectionId] allowed, or off both ways. Throws
 * [VaultOpException] (`not_found` for a connection the vault does not have, …).
 */
suspend fun VaultApi.callPermissionSet(connectionId: String, allowed: Boolean) {
    require(connectionId.isNotEmpty()) { "connection_id" }
    device.op("call.permission.set", buildJsonObject {
        put("connection_id", connectionId)
        put("allowed", allowed)
    })
}

/** `call.permission.list` (C2): the connections that differ from the default. */
suspend fun VaultApi.callPermissionList(): List<CallPermission> = callPermissionsOf(device.op("call.permission.list", buildJsonObject {}))

/**
 * `call.permission.list`'s answer, read strictly: an entry that does not read makes the whole answer unreadable
 * ([CallMessageException]), since a missing "off" would show calls as allowed.
 */
internal fun callPermissionsOf(o: JsonObject): List<CallPermission> {
    val list = o["connections"] as? JsonArray ?: throw CallMessageException("connections")
    val read = list.map { e ->
        val obj = e as? JsonObject ?: throw CallMessageException("connections")
        val id = VaultJson.str(obj, "connection_id")?.takeIf { it.isNotEmpty() } ?: throw CallMessageException("connection_id")
        CallPermission(id, obj.bool("allowed"), obj.bool("limited"))
    }
    // A connection named twice is not a list the app can trust: one of the two could be an "off" that the other hides.
    if (read.map { it.connectionId }.toSet().size != read.size) throw CallMessageException("connection_id repeated")
    return read
}

private fun JsonObject.bool(name: String): Boolean =
    (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull() ?: throw CallMessageException(name)

/** The connection a `sync.event{kind: "call.permission"}` names, or null for any other message. */
fun callPermissionChange(m: VaultMessage): String? =
    if (m.type == "sync.event" && VaultJson.str(m.body, "kind") == "call.permission") VaultJson.str(m.body, "connection_id") else null

/**
 * (GC #7718, the lead's decision #7715, as vettid-ios) `call.list`'s answer: an entry that does not read is skipped, never
 * the whole answer (the member would see no calls at all), and counted in [CallList.skipped]; a `calls` member that is not
 * an array does not read.
 */
internal fun callListOf(o: JsonObject): CallList {
    // (C2) `v: 2` and the vault's `now`: a C2 vault ("Mixed releases"). Read leniently: anything else is "not C2".
    val v = (o["v"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
    val now = VaultJson.str(o, "now")?.let { runCatching { Timestamps.parseMillis(it) }.getOrNull() }
    val calls = o["calls"] ?: return CallList(emptyList(), emptyList(), v, now)
    val entries = calls as? JsonArray ?: throw CallMessageException("calls")
    val read = mutableListOf<CallRecord>()
    val skipped = mutableListOf<SkippedCall>()
    for (e in entries) {
        val obj = e as? JsonObject
        val r = obj?.let { runCatching { VaultJson.decode(CallRecord.serializer(), it) }.getOrNull() }?.takeIf { it.reads() }
        if (r != null) read += r else skipped += SkippedCall.of(obj)
    }
    return CallList(read, skipped, v, now)
}

/**
 * (Review of 0470e984, M1: as vettid-ios's `CallRecord.init`) A record that decodes still does not read with a
 * `direction` other than `in`/`out`, a `state` other than `ringing`/`active`/`ended`, or a `started_at` (or a present
 * `answered_at`/`ended_at`) that is not a time: it would be shown as a call with an outcome made up for it.
 */
private fun CallRecord.reads(): Boolean =
    direction in CALL_DIRECTIONS && state in CALL_STATES && isTime(startedAt) &&
        (answeredAt == null || isTime(answeredAt)) && (endedAt == null || isTime(endedAt)) && (exp == null || isTime(exp))

private val CALL_DIRECTIONS = setOf("in", "out")
private val CALL_STATES = setOf("ringing", "active", "ended")

private fun isTime(s: String): Boolean = runCatching { java.time.Instant.parse(s) }.isSuccess

/** `call.list` read: the entries that read, newest first, and the ones skipped. Prints its counts only. */
class CallList(
    val calls: List<CallRecord>,
    val skipped: List<SkippedCall>,
    /** (C2) The vault's `v`: 2 for a C2 vault, null for an S10 one. */
    val version: Int? = null,
    /** (C2) The vault's clock when it answered. */
    val now: Instant? = null,
) {
    /** (C2) The vault is C2: form 2, keep-alives, and the stale sweep by `device_id`, `exp` and `now`. */
    val formTwo: Boolean get() = (version ?: 0) >= 2 && now != null

    override fun toString(): String = "CallList(${calls.size} calls, ${skipped.size} skipped)"
}

/**
 * A `call.list` entry that did not read: only its call id (when it reads as one) and its connection id, never anything
 * else of it. Prints its type name only.
 */
class SkippedCall(val callId: String?, val connectionId: String?) {
    override fun toString(): String = "SkippedCall"

    companion object {
        internal fun of(o: JsonObject?): SkippedCall = SkippedCall(
            o?.let { VaultJson.str(it, "call_id") }?.takeIf { Ulid.isValid(it) },
            o?.let { VaultJson.str(it, "connection_id") }?.takeIf { it.isNotEmpty() && it.length <= MAX_ID },
        )

        private const val MAX_ID = 128
    }
}

/** One call event from the vault, in the order the vault's events arrived. */
sealed interface CallEvent {
    /** `call.offer`, **unchecked**: pass [message] to [callIncoming]. */
    class Offer(val message: VaultMessage) : CallEvent {
        /** The connection the event names, to look its identity up before the check; not yet verified. */
        val connectionId: String? get() = VaultJson.str(message.body, "connection_id")
    }

    /** `call.answer`, **unchecked**: pass [message] to [callAccept] with the call it is for. */
    class Answer(val message: VaultMessage) : CallEvent {
        val callId: String? get() = VaultJson.str(message.body, "call_id")
    }

    data class Ringing(val callId: String) : CallEvent

    data class Ended(val callId: String, val reason: String, val supersededBy: String? = null) : CallEvent

    data class Ice(val ice: CallIce) : CallEvent

    /** (C4) A `call.update` from the other device, checked later against the call ([callUpdateIn]). */
    class Update(val message: VaultMessage) : CallEvent {
        override fun toString(): String = "Update"
    }
}

private val CALL_EVENT_TYPES = setOf("call.offer", "call.answer", "call.ringing", "call.end", "call.ice", "call.update")

private fun parseIce(m: VaultMessage): CallIce? {
    val id = VaultJson.str(m.body, "call_id") ?: return null
    val list = (m.body["candidates"] as? JsonArray)?.mapNotNull { e ->
        runCatching { VaultJson.decode(CallCandidate.serializer(), e.jsonObject) }.getOrNull()
    }.orEmpty().filter { it.candidate.length <= CallLimits.MAX_CANDIDATE }.take(CallLimits.MAX_CANDIDATES)
    return if (list.isEmpty()) null else CallIce(id, list)
}

private fun parseEnd(m: VaultMessage): CallEnded? {
    val id = VaultJson.str(m.body, "call_id")
    val reason = VaultJson.str(m.body, "reason")
    val by = VaultJson.str(m.body, "superseded_by")?.takeIf { Ulid.isValid(it) && it != id }
    return if (id == null || reason == null) null else CallEnded(id, reason, by)
}

/** Every `call.*` event, one flow, so that their order is the vault's (an answer before the candidates after it). */
val VaultApi.callEvents: Flow<CallEvent>
    get() = callEventsIn(device.events)

/** [callEvents] of a flow of the vault device's events (for a listener that holds the events and not the client). */
fun callEventsIn(events: Flow<VaultMessage>): Flow<CallEvent> =
    events.mapNotNull { m ->
        when (m.type.takeIf { it in CALL_EVENT_TYPES }) {
            "call.offer" -> CallEvent.Offer(m)
            "call.answer" -> CallEvent.Answer(m)
            "call.ringing" -> VaultJson.str(m.body, "call_id")?.let { CallEvent.Ringing(it) }
            "call.end" -> parseEnd(m)?.let { CallEvent.Ended(it.callId, it.reason, it.supersededBy) }
            "call.ice" -> parseIce(m)?.let { CallEvent.Ice(it) }
            "call.update" -> CallEvent.Update(m)
            else -> null
        }
    }

/** Refuses any test fault outside a call-test build. */
internal fun checkFaults(faults: CallShareFaults, testBuild: Boolean) {
    check(testBuild || !faults.any) { "call signalling faults are for the call-test build only" }
}

/**
 * The `suites` a start sends: [offered], the list `ek_sig2` signs, unless the test fault adds a suite after signing
 * (still a valid list, so only the signature check refuses it).
 */
internal fun sentSuites(offered: List<Int>, faults: CallShareFaults): List<Int> {
    if (!faults.suitesAfterSigning) return offered
    val extra = (1..MAX_SUITE_ID).first { it !in offered }
    // At most 8 suites (§10.10): a full list has its last one replaced, so it stays one the vault parses.
    return if (offered.size < CallMedia.MAX_SUITES) offered + extra else offered.dropLast(1) + extra
}

/** The `confirm` an answer sends: [confirm], unless the test fault changes one bit of it. */
internal fun sentConfirm(confirm: ByteArray, faults: CallShareFaults): ByteArray =
    if (faults.wrongConfirm) confirm.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() } else confirm

