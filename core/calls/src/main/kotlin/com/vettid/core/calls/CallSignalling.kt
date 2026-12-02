package com.vettid.core.calls

import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallCandidate
import com.vettid.core.vault.ReceivedUpdate
import com.vettid.core.vault.UpdateWindow
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.time.Duration
import java.time.Instant

/** The two frame keys of a call on their way from the signalling to the media engine, which wipes them. */
class MediaKeys(
    val suite: MediaSuite,
    val send: ByteArray,
    val receive: ByteArray,
    /** (C4) The video direction keys: handed to the engine with audio's in one `setKeys`, always (GC #21779). */
    val sendVideo: ByteArray,
    val receiveVideo: ByteArray,
) {
    fun wipe() {
        Bytes.wipe(send, receive, sendVideo, receiveVideo)
    }

    override fun toString(): String = "MediaKeys(suite=${suite.id}, [redacted])"
}

/** The vault's answer to `call.start`. */
data class PlacedCall(
    val callId: String,
    /** When the offer expires, by the vault's clock. */
    val exp: Instant,
    /** The servers the vault signed for this call, and the only ones the device may use. */
    val servers: List<CallWire.IceServer>,
    /** (C2) Placed in form 2. */
    val formTwo: Boolean = false,
)

/** The vault refused `call.start` with [code] (`busy`, `not_found`, `owner_check_required`, …). */
class CallRefusedException(val code: String, cause: Throwable? = null) : IOException("call refused: $code", cause)

/**
 * The call cannot be made secure: a key-exchange share, an ICE configuration or a media suite that does not check
 * out, or no suite in common. The call ends; nothing of the message is used.
 */
class CallSecurityException(what: String, cause: Throwable? = null) : IOException("call not secure: $what", cause)

/**
 * (C4, GC #21889 item 4) The call cannot be updated: it has gone (a hang-up race) or is in form 1. Nothing was sent; not a
 * security failure.
 */
class CallNotUpdatableException(callId: String) : IllegalStateException("this call cannot be updated: $callId")

/** What reaches the call from the vault. Offers and answers arrive here **already verified** (signatures, suites). */
sealed interface SignalEvent {
    class Offer(
        val callId: String,
        val connectionId: String,
        /** The caller's SDP offer, ready for the media engine. */
        val sdp: String,
        val exp: Instant,
        /** How long to ring: the offer's lifetime by the vault's clock, not this phone's. */
        val ringFor: Duration,
        val servers: List<CallWire.IceServer>,
        /** The suite this device will answer with, chosen when the offer was checked: the engine is made for it. */
        val suite: MediaSuite,
        /** (C2) The offer carried form 2, so this device answers in form 2 (and holds its media until a frame decrypts). */
        val formTwo: Boolean = false,
        /** (C4) The offer's signed `media`: a video call may be answered with or without video (the member's choice). */
        val media: String = CallWire.MEDIA_AUDIO,
    ) : SignalEvent {
        /** No SDP (it holds addresses) and no server credentials. */
        override fun toString(): String = "Offer($callId)"
    }

    /** The callee's device is ringing. */
    data class Ringing(val callId: String) : SignalEvent

    /** The callee answered: its SDP and this call's keys. */
    /** [formTwo]: (C4, the lead's note GC #21468) the answer was in form 2, so the call can be updated. */
    class Answer(val callId: String, val sdp: String, val keys: MediaKeys, val formTwo: Boolean = false) : SignalEvent

    /** An answer arrived that does not verify: the call must not go on. */
    data class AnswerRejected(val callId: String) : SignalEvent

    data class Ice(val callId: String, val candidates: List<CallCandidate>) : SignalEvent

    /** (C4) A checked `call.update` from the other device ([ReceivedUpdate]). */
    class Update(val update: ReceivedUpdate) : SignalEvent {
        val callId: String get() = update.callId

        override fun toString(): String = "Update($update)"
    }

    /** [supersededBy] (C2, "Glare"): the call that won over this device's own outgoing call to the same connection. */
    data class End(val callId: String, val reason: String, val supersededBy: String? = null) : SignalEvent
}

/**
 * What the call state machine needs of the vault (VAULT-MESSAGING §10.10), so that it can be tested without one.
 * The implementation over `VaultApi` keeps each call's key material, verifies everything before it reaches
 * [events], and negotiates the media suite from the engine's [MediaEngine.suites].
 *
 * Internal: [CallMachine] trusts what this gives it, so there is one implementation outside tests,
 * [VaultCallSignalling], and no other module can add a second.
 */
@Suppress("TooManyFunctions") // one function per call message
internal interface CallSignalling {
    val events: Flow<SignalEvent>

    /**
     * What a `call.start` offers of [suites], the preferred one first: the caller's engine is made for the first.
     * Form 1 only: suite 1 ([MediaSuite.formOne]). That holds for **every** `call.start` that carries a form 1
     * signature, a C2 start that also carries form 2 included: no second suite is offered while any `call.start`
     * carries form 1, i.e. until form 1 is retired (VAULT-MESSAGING §10.10 "Call forms" rule 3, "Mixed releases").
     */
    fun offerable(suites: List<MediaSuite>): List<MediaSuite> = MediaSuite.formOne(suites)

    /** `call.start`. Throws [CallRefusedException] with the vault's code, [CallSecurityException], or an [IOException]. */
    suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>): PlacedCall

    /**
     * [start], with [wanted]: whether the call is still wanted (not hung up, the vault not closing). A start that may
     * place the call a second time (VaultCallSignalling's form 2 retry) does so only while it is.
     */
    suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>, wanted: () -> Boolean): PlacedCall =
        start(connectionId, sdp, suites)

    /**
     * [start], with [onCallId]: (VAULT-MESSAGING 0.97.0) told each `call_id` a `call.start` goes with, before it goes, so
     * that the caller can end the pending call on the vault's `call.end` for it before the answer; and [notPlaced]: told
     * each of those ids that is no call after all (the vault refused its `call.start`, or nothing of it was sent), so
     * that the caller has nothing to end for it.
     */
    suspend fun start(
        connectionId: String,
        sdp: String,
        suites: List<MediaSuite>,
        wanted: () -> Boolean,
        onCallId: (String) -> Unit,
        notPlaced: (String) -> Unit = {},
    ): PlacedCall = start(connectionId, sdp, suites, wanted)

    /** `call.answer` for a verified offer: returns the call's keys. Throws [CallSecurityException] or an [IOException]. */
    suspend fun answer(callId: String, sdp: String, suites: List<MediaSuite>): MediaKeys

    /** `call.ringing`. */
    suspend fun ringing(callId: String)

    /** `call.ice`: at most 16 candidates. */
    suspend fun ice(callId: String, candidates: List<CallCandidate>)

    /** `call.end` (durable). */
    suspend fun end(callId: String, reason: String)

    /**
     * The machine has let the call [callId] go, however it ended (also by the vault's word, which may have reached the
     * machine only after the signalling saw it): whatever the signalling still keeps of it, its key above all, goes now.
     * Sends nothing; for an id it does not know, does nothing.
     */
    fun drop(callId: String)

    /** (C2) `call.keepalive` for the active call [callId], while the vault is C2 ([formTwo]). */
    suspend fun keepalive(callId: String) {}

    /**
     * (C4) This device's `call.update` offer for an active form 2 call: the vault's window once it has accepted it,
     * or [VaultOpException] (`not_found`, `bad_request` with `highest`, `busy`, `limit`, `unsupported_type`). A call
     * that cannot be updated (gone, or form 1) throws [CallNotUpdatableException]; this device's SDP failing its own
     * check against [media], [CallSecurityException].
     */
    suspend fun updateOffer(callId: String, seq: Int, media: String, sdp: String): UpdateWindow =
        throw VaultOpException("call.update", "unsupported_type")

    /**
     * (C4) This device's `call.update` answer to the offer with [seq]: returns once the vault has accepted it. Sent
     * again once, with the same id, if there is no response within [window] (the offer's), and waited for a while after.
     */
    suspend fun updateAnswer(callId: String, seq: Int, media: String, sdp: String, window: Duration): Unit =
        throw VaultOpException("call.update", "unsupported_type")

    /** (C2) Whether this device's vault is C2 (`call.list` `v: 2`): form 2, keep-alives. */
    val formTwo: Boolean get() = false
}
