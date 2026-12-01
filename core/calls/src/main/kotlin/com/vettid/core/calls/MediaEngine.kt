package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallCandidate
import com.vettid.core.vault.CallShareFaults
import kotlinx.coroutines.flow.Flow

/** Where the media connection of a call stands. */
enum class MediaConnection { NEW, CONNECTING, CONNECTED, DISCONNECTED, FAILED, CLOSED }

/** The frame encryption of one direction, as the media stack reports it. */
enum class CryptorState {
    NEW,

    /** Frames are being encrypted or decrypted under the call's key. */
    OK,

    /** No key is set: a sender sends nothing, a receiver plays nothing. */
    MISSING_KEY,

    /** The receiver could not decrypt: wrong key, or frames that were not encrypted. It plays nothing from now on. */
    DECRYPTION_FAILED,
    ENCRYPTION_FAILED,
    INTERNAL_ERROR,

    /** A state this build does not know: treated as a failure. */
    UNKNOWN,
}

enum class MediaDirection { SEND, RECEIVE }

/** What a [MediaEngine] tells the call. Nothing in an event is secret. */
sealed interface MediaEvent {
    /** One of this device's addresses, to be sent to the other device. */
    data class LocalCandidate(val candidate: CallCandidate) : MediaEvent

    /** Gathering has ended; [found] is how many addresses there were. None: this device cannot be reached. */
    data class GatheringDone(val found: Int) : MediaEvent

    data class Connection(val state: MediaConnection) : MediaEvent

    data class Cryptor(val direction: MediaDirection, val state: CryptorState) : MediaEvent

    /** The engine cannot go on ([what] is for diagnostics; never key material, never an address). */
    data class Failed(val what: String) : MediaEvent
}

/**
 * The engine found media that the call's frame encryption does not cover (a media section other than the one
 * audio section that carries the cryptors), or could not put the encryption in place. The call ends as not
 * encrypted; nothing is played.
 */
class MediaNotEncryptedException(what: String) : IllegalStateException("media not encrypted: $what")

/**
 * The media of one call, behind an interface so that the call state machine has no media stack in it (and its tests
 * run on a JVM). One engine is one call: it is created for it and [close]d with it.
 *
 * The rules an implementation keeps (docs/calls/CALL-MEDIA.md §7):
 * - frame encryption is in place and enabled on the sender and on the receiver before any SDP is applied, and is
 *   never switched off;
 * - no media exists outside that encryption: after the other side's SDP has been applied there is exactly one
 *   media section, the one that carries the cryptors, or [MediaNotEncryptedException]; and the other side's SDP
 *   reaches the stack without `a=ssrc` lines, so that the receiver's decryption covers every stream of the section;
 * - a sender without a key sends nothing; a frame that does not decrypt is never played;
 * - nothing of the stack's own logging is ever switched on ([MediaLogGuard]);
 * - [setKeys] takes the keys into the stack and wipes the arrays it was given.
 */
@Suppress("TooManyFunctions") // the call's media, and from C4 its updates
interface MediaEngine {
    /**
     * The suites this engine can encrypt with ([MediaSuite.PREFERENCE] order): what the device offers and accepts,
     * cut down by the call's form ([CallSignalling.offerable]; form 1: suite 1 only, `MediaSuite.formOne`).
     */
    val suites: List<MediaSuite>

    /** One collector (the call). Events from the moment the engine exists are kept for it. */
    val events: Flow<MediaEvent>

    /**
     * The caller's SDP offer, with the frame cryptors made for [suite]: the only suite the call can then use (the
     * first, and under form 1 the only, suite it offers). Nothing is gathered and nothing is sent yet.
     */
    suspend fun createOffer(suite: MediaSuite): String

    /** The caller, once its vault has answered `call.start`: start gathering addresses, with [servers] and no others. */
    suspend fun startGathering(servers: List<CallWire.IceServer>)

    /** The caller takes the answer. [setKeys] comes first. */
    suspend fun acceptAnswer(sdp: String)

    /**
     * The callee, when the member answers: takes the offer and returns the SDP answer, with the frame cryptors made
     * for [suite], the one chosen when the offer was checked. Gathering starts.
     */
    suspend fun acceptOffer(sdp: String, servers: List<CallWire.IceServer>, suite: MediaSuite): String

    /**
     * The call's two frame keys for [suite], which must be the suite the cryptors were made for ([createOffer],
     * [acceptOffer]): the cryptors are never remade, so keys for another suite are refused (the call ends). Both
     * arrays are wiped before this returns.
     */
    suspend fun setKeys(suite: MediaSuite, send: ByteArray, receive: ByteArray)

    /** The other device's addresses. Only after its SDP has been applied ([acceptAnswer], [acceptOffer]). */
    suspend fun addRemoteCandidates(candidates: List<CallCandidate>)

    fun setMuted(muted: Boolean)

    /**
     * (C2, VAULT-MESSAGING "Key confirmation") Holds this device's outgoing track back whatever the member's mute says:
     * the answering device sends no media until its receiver first decrypts a frame. The track sends only when it is
     * neither muted nor held.
     */
    fun setHeld(held: Boolean)

    /**
     * (C4, VAULT-MESSAGING 0.98.0 "Changing a call") An update offer in an active call, an ICE restart when
     * [iceRestart]; set as this device's local description at once (its candidates go as `call.ice`). Undone by
     * [rollbackUpdate] when it is refused, unanswered or answered in a way that cannot be used. The cryptors and keys
     * are those of the call: an update changes none.
     */
    suspend fun createUpdateOffer(iceRestart: Boolean): String = throw UnsupportedOperationException("call updates")

    /** (C4) The answer to this device's open update offer. */
    suspend fun acceptUpdateAnswer(sdp: String): Unit = throw UnsupportedOperationException("call updates")

    /**
     * (C4) The other device's update offer: applied as the remote description, and the answer made but **not set**:
     * the device sets it only after its vault has accepted it ([commitUpdateAnswer]), else [rollbackUpdate].
     */
    suspend fun prepareUpdateAnswer(sdp: String): String = throw UnsupportedOperationException("call updates")

    /** (C4) Sets the answer [prepareUpdateAnswer] made, once its vault has answered `{}`. */
    suspend fun commitUpdateAnswer(): Unit = throw UnsupportedOperationException("call updates")

    /** (C4) Back to the call as it was: this device's open offer, or the other's offer applied, rolled back. */
    suspend fun rollbackUpdate(): Unit = throw UnsupportedOperationException("call updates")

    /** A reading of the stack's statistics, or null while there are none. */
    suspend fun diagnostics(): MediaDiagnostics?

    /** Ends the media and frees everything. Safe to call twice. */
    fun close()
}

/**
 * FAULTS ON PURPOSE, for the two-phone tests only: each makes this device break one rule of
 * docs/calls/CALL-MEDIA.md §7, so that the other device can be seen to refuse it. All off in every build a member
 * uses; `CallsController` refuses a configuration with any of them on unless the build was made for those tests.
 */
data class MediaFaults(
    /** Receiving: leave the other side's `a=ssrc` lines in (the state before review N1's fix). */
    val keepRemoteSsrc: Boolean = false,
    /** Sending: announce other SSRCs than the ones used, so that this device's audio arrives unsignalled. */
    val misstateOwnSsrc: Boolean = false,
    /** Sending: switch this device's sender cryptor off (clear frames). */
    val sendUnencrypted: Boolean = false,
    /** Sending: encrypt under a key that is not the call's. */
    val wrongSendKey: Boolean = false,
) {
    val any: Boolean get() = keepRemoteSsrc || misstateOwnSsrc || sendUnencrypted || wrongSendKey
}

/** How an engine is set up. */
data class MediaConfig(
    /**
     * DEBUG BUILDS ONLY, for measurement: ask the stack for a post-quantum DTLS key exchange (its field trial
     * `WebRTC-EnableDtlsPqc`). Off everywhere else (owner decision 2026-10-12: known-good algorithms only). The
     * stack reads field trials once per process: the first engine of a process decides.
     */
    val dtlsPqcTrial: Boolean = false,
    /** Test builds only: [MediaFaults]. */
    val faults: MediaFaults = MediaFaults(),
    /**
     * Test builds only (CALLS-PLAN §3.1, C5: "a debug-only forced-relay switch to test the fallback"): gather and use
     * relayed candidates alone, so the call goes through the vault's TURN server or not at all.
     */
    val relayOnly: Boolean = false,
    /** Test builds only (CALLS-PLAN §13.4 step 8): signalling faults ([CallShareFaults]), applied by the gateway. */
    val share: CallShareFaults = CallShareFaults.NONE,
) {
    /** No test option on: the only configuration a build members use may make. */
    val plain: Boolean get() = !dtlsPqcTrial && !faults.any && !relayOnly && !share.any
}

interface MediaEngineFactory {
    /**
     * The suites every engine of this factory can encrypt with ([MediaSuite.PREFERENCE] order). Known without an
     * engine: an incoming offer is checked against it before the phone rings, when no engine exists yet.
     */
    val suites: List<MediaSuite>

    /** A new engine for one call. May load the media stack's native library (first call in the process). */
    fun create(config: MediaConfig): MediaEngine
}
