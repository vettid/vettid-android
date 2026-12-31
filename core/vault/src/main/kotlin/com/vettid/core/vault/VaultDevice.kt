package com.vettid.core.vault

import com.vettid.core.altchan.AltParty
import com.vettid.core.altchan.AltRequests
import com.vettid.core.altchan.AltResults
import com.vettid.core.altchan.AltState
import com.vettid.core.altchan.AltTrust
import com.vettid.core.altchan.AppIdentity
import com.vettid.core.altchan.Attester
import com.vettid.core.altchan.BuiltUnlock
import com.vettid.core.altchan.EnrollResult
import com.vettid.core.altchan.MovedFrom
import com.vettid.core.altchan.PendingUnlock
import com.vettid.core.altchan.RecoveryCode
import com.vettid.core.altchan.RecoveryResult
import com.vettid.core.altchan.SealedRequest
import com.vettid.core.altchan.UnlockIds
import com.vettid.core.altchan.UnlockOptions
import com.vettid.core.altchan.UnlockResult
import com.vettid.core.attestation.AttestationException
import com.vettid.core.attestation.EnclaveVerifier
import com.vettid.core.attestation.VerifiedEnclave
import com.vettid.core.attestation.manifest.ReleaseManifest
import com.vettid.core.attestation.nitro.Measurements
import com.vettid.core.attestation.nitro.NitroVerifier
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.Ed25519
import com.vettid.core.crypto.Ed25519PrivateKey
import com.vettid.core.crypto.altchan.AltChannel
import com.vettid.core.crypto.altchan.DeviceAttest
import com.vettid.core.crypto.envelope.Envelope
import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Mode
import com.vettid.core.crypto.envelope.Timestamps
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.crypto.hpke.KemPrivateKey
import com.vettid.core.crypto.hpke.KemPublicKey
import com.vettid.core.crypto.invite.InviteBundle
import com.vettid.core.crypto.invite.InviteKind
import com.vettid.core.crypto.invite.InviteQr
import com.vettid.core.crypto.json.JsonBuilder
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import com.vettid.core.crypto.session.DeviceFeatures
import com.vettid.core.crypto.session.Epoch
import com.vettid.core.crypto.session.HsInit
import com.vettid.core.crypto.session.HsTypes
import com.vettid.core.crypto.session.Initiator
import com.vettid.core.crypto.session.InitiatorConfig
import com.vettid.core.crypto.session.Keyring
import com.vettid.core.crypto.session.PendingInit
import com.vettid.core.crypto.session.Policy
import com.vettid.core.crypto.session.Principal
import com.vettid.core.crypto.session.Purpose
import com.vettid.core.crypto.session.RelayAddr
import com.vettid.core.crypto.session.Responder
import com.vettid.core.crypto.session.ResponderConfig
import com.vettid.core.crypto.session.Rotation
import com.vettid.core.relay.DepositTokens
import com.vettid.core.relay.LeaveUnacked
import com.vettid.core.relay.MailboxCollector
import com.vettid.core.relay.RelayAuth
import com.vettid.core.relay.RelayClient
import com.vettid.core.relay.RelayException
import com.vettid.core.relay.RelayLimits
import com.vettid.core.relay.RelayMessage
import com.vettid.core.relay.TokenException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/** The device's own keys (§3.2), unwrapped from the Keystore (`:core:keystore` DeviceKeys) for the device's lifetime. */
class DeviceSecrets(
    val identity: Ed25519PrivateKey,
    val kem: KemPrivateKey,
    val relay: Ed25519PrivateKey,
    /**
     * The public half of the app key (§11.12.2, 0.15.0), SPKI DER: `app.api_key` in the enrollment and a recovery's
     * register, `api_key` in a transfer's `hs.init`. Its private half stays in the Keystore (`:core:altchan`).
     */
    val apiKey: ByteArray? = null,
) {
    fun destroy() {
        identity.destroy()
        kem.destroy()
        relay.destroy()
    }

    companion object {
        fun generate() = DeviceSecrets(Ed25519PrivateKey.generate(), KemPrivateKey.generate(), Ed25519PrivateKey.generate())
    }
}

/** How a device is set up. */
class DeviceConfig(
    /** `app` (desktops and agents use other clients). */
    val role: String = ROLE_APP,
    /** The name the vault shows for this device (`profile.name`). */
    val name: String,
    /** The device's own relay base URL, as tokens name it (`aud`). */
    val relayUrl: String,
    val http: OkHttpClient,
    val store: DeviceStateStore,
    /**
     * Pins the Nitro root for vault.enrolled's attestation (§11.3). Null only
     * in in-process tests; the app and the dev stack always pass one.
     */
    val trust: AltTrust? = null,
    val clock: Clock = Clock.systemUTC(),
    val collectMode: MailboxCollector.Mode = MailboxCollector.Mode.LONG_POLL,
    val pollWait: Duration = Duration.ofSeconds(RelayClient.DEFAULT_WAIT_S),
    /** Interactive requests time out after 30 s (§8.1); a request is re-sent with the same inner id at most twice (§8.6). */
    val requestTimeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_S),
    /**
     * (VAULT-MESSAGING 0.44.0 §11.14.9) The phone's monotonic clock in milliseconds, which the vault's clock as last
     * seen is carried forward on ([VaultDevice.vaultNow]): `SystemClock.elapsedRealtime` in the app.
     */
    val elapsedMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    /** (VAULT-MESSAGING 0.45.0 §11.14.9 step 1) How long a change waits for earlier credential operations to settle. */
    val settleWait: Duration = Duration.ofSeconds(DEFAULT_SETTLE_WAIT_S),
    /**
     * (VAULT-MESSAGING §6.7.1, §11.14.10 rule 5: a dropped transfer "drops its handshake, its attested key and its epoch-1
     * secret and cannot use them") Deletes what the app holds for a transfer to this phone that was dropped while unpaired:
     * the phone key the epoch-1 secret is computed from, its record, and the attested keys [DroppedTransfer] names. Called
     * by the device under its lock, after the drop is saved, never for a device with a device id; see
     * [VaultDevice.dropPairing] for when; also at start ([VaultDevice.settleTransferKeysAtStart]: a record left over, and
     * the sweep of an epoch-1 transfer key with no transfer). Returns true once done; false, or a throw, keeps the drop
     * recorded and it is called again: at the next handled message, at the next start, and once more at the next scan
     * before its key is made (after which the record is let go: the app makes a new key at every scan, so the dropped
     * secret is never sent again whatever this answered). It must not suspend or take the device's lock. The default
     * deletes nothing (a device with no phone key: the dev stack, the tests of this module).
     */
    val transferDropped: (DroppedTransfer) -> Boolean = { true },
) {
    companion object {
        const val ROLE_APP = "app"
        const val DEFAULT_TIMEOUT_S = 30L
        const val DEFAULT_SETTLE_WAIT_S = 30L
        private const val NANOS_PER_MS = 1_000_000L
    }
}

/**
 * A transfer to this phone that was dropped while unpaired ([DeviceConfig.transferDropped]): [attestKeys], the Keystore
 * aliases of the device attestation keys its `hs.init` carried, as the app named them at the scan.
 */
class DroppedTransfer(val attestKeys: List<String>)

/** A message from the vault: an event (no `re`) or a response. */
class VaultMessage(val inner: Inner) {
    val type: String get() = inner.type
    val id: String get() = inner.id
    val ts: Instant get() = inner.ts

    /** The body (`{}` when empty). */
    val body: JsonObject by lazy { VaultJson.parseObject(inner.body) }

    override fun toString(): String = "VaultMessage($type)"
}

/**
 * A request answered with `status: error` (§10.1): [code] is the spec's code;
 * [body] is the error response's body, when the code carries one (`exists`
 * with `{connection_id}` for `connection.invite.accept`, 0.10.2).
 */
class VaultOpException(
    val type: String,
    val code: String,
    message: String = "",
    val body: JsonObject? = null,
    /**
     * (0.97.0) The request was deposited more than once ([VaultDevice.opOnceRetried]): the answer may be to a copy after
     * the first, so it says nothing sure of what the first copy did.
     */
    val resent: Boolean = false,
) : IOException("vault: $type: $code") {
    /**
     * The error's `message` ("" without one): `push.confirm` names the cause of a `gateway_error` there (§14.1).
     * Never in the exception's message, which logs and crash reports may carry: the vault's text may carry vault data
     * (the owner's rule, 2026-10-23).
     */
    val detail: String = message
}

/**
 * (ANDROID-PLAN 0.1.95) Added as a suppressed exception to an [IOException] of a request's send, so that the caller can tell
 * which operation it belonged to without the exception changing class ([opType]).
 */
class OpTypeTag(val type: String) : Exception("op $type")

/** The operation type a failed send was tagged with ([OpTypeTag]), or that a [VaultStateException] names; null if unknown. */
val Throwable.opType: String?
    get() = (this as? VaultStateException)?.type ?: suppressed.filterIsInstance<OpTypeTag>().firstOrNull()?.type

/**
 * (ANDROID-PLAN §4 "While pending") Whether this failure, or one it was caused by, is a send the device's lock gate held
 * ([VaultDevice.CODE_LOCK_PENDING]): a first send, so nothing of that request was sent.
 */
val Throwable.heldByLockGate: Boolean
    get() = generateSequence(this) { it.cause }.take(CAUSE_DEPTH)
        .any { it is VaultStateException && it.code == VaultDevice.CODE_LOCK_PENDING }

/**
 * Whether nothing of the request this failure ends was sent: the lock gate held it ([heldByLockGate]), or it was no longer
 * wanted before its first send ([VaultDevice.CODE_NOT_SENT]).
 */
val Throwable.nothingSent: Boolean
    get() = heldByLockGate || generateSequence(this) { it.cause }.take(CAUSE_DEPTH)
        .any { it is VaultStateException && it.code == VaultDevice.CODE_NOT_SENT }

private const val CAUSE_DEPTH = 8

/** Runs the send of a request of [type]; an I/O failure leaves it tagged (same exception, same class). */
private inline fun <T> tagged(type: String, block: () -> T): T = try {
    block()
} catch (e: IOException) {
    e.addSuppressed(OpTypeTag(type))
    throw e
}

/** The device is not (yet) paired with a vault, or the vault sent something it should not have. */
class VaultStateException(message: String, val type: String? = null, val code: String? = null) : IOException("vault client: $message")

/**
 * The owner rejected this device's pairing or transfer on their phone after its
 * `hs.fin` (`device.pair.rejected`, VAULT-MESSAGING §6.7, §6.7.1, 0.10.5). The
 * device has dropped the handshake's epoch and the request token; pairing again
 * needs a new code from the owner. An app or desktop says "Rejected on your phone".
 */
class PairingRejectedException : IOException("vault client: pairing rejected on the owner's phone")

/**
 * (VAULT-MESSAGING §6.7.1) A transfer's `device.paired` without a valid `user_guid` (1-128 printable ASCII), which every
 * vault release the app accepts sends and which this phone's unlocks need (§11.4): the transfer failed on this phone, and
 * the handler dropped it as any unpaired transfer is dropped ([VaultDevice.awaitTransfer]). Also a paired transfer stored
 * without one by an older app build.
 */
class TransferWithoutUserGuidException : IOException("vault client: the transfer's device.paired has no valid user_guid")

/** A scanned or pasted code is not a direct-transfer code (§6.7.1: a pairing QR of kind `p`, bundle kind `app`). */
class NotATransferCodeException(val expired: Boolean = false) :
    IOException(if (expired) "vault client: the transfer code has expired" else "vault client: not a transfer code")

/** (A6 audit N1) A transfer to this phone that is not finished ([VaultDevice.transferInPending]). */
data class TransferInState(
    val startedAt: Instant,
    val sas: String?,
    val paired: Boolean,
    /**
     * The member's `user_guid` from the transfer's `device.paired`: set whenever [paired] (a `device.paired` without a valid
     * one is never applied), null before. A paired record without one was stored by an older app build: never completed.
     */
    val userGuid: String?,
    /** The scanned code's relay `r` and claim id `c` (GC #6474), null in a record written before them. */
    val codeRelay: String? = null,
    val codeClaim: String? = null,
)

/**
 * One owner device of a vault (VAULT-MESSAGING §6.7, §9.1, §11.3), the
 * Kotlin counterpart of vettid-vault's reference `client.Device`.
 *
 * - [start] runs the collector on the device's own mailbox: every message is
 *   deduplicated by msg_id, classified only by sender and recipient kid
 *   (§13.6), decrypted, applied and persisted before the relay ack (§8.3).
 * - Responses complete the request that awaits them; events go to [events]
 *   and to an inbox that [awaitEvent] searches first.
 * - Outgoing messages are sealed in the current epoch. Fire-and-forget
 *   messages (token renewals and their answers, `call.end`: [OUTBOX_TYPES])
 *   are kept in a persisted outbox until the relay accepts them. A request
 *   ([request], [op]) is deposited from memory and never written to the
 *   outbox: one whose caller was told it failed is not delivered later by a
 *   flush (A6 audit N2). A request that gets no answer is re-sent with the
 *   same inner id at most twice (§8.6).
 * - Tokens are refreshed in both directions (§7.2), vault-initiated rekeys
 *   answered (§6.5) and identity rotations followed (§3.4).
 * - As an [AltParty] it builds and opens the alternate channel's sealed
 *   requests for `:core:altchan`'s [com.vettid.core.altchan.AltChannelFlow].
 *
 * Persisted with the device state: the keyring, the outbox and the vault's
 * rekeys awaiting their `hs.fin`. Not persisted: an in-flight first handshake
 * (a restart before device.paired repeats [completeEnrollment]).
 */
@Suppress("TooManyFunctions", "LargeClass")
class VaultDevice private constructor(
    private val cfg: DeviceConfig,
    private val secrets: DeviceSecrets,
    private val st: DeviceState,
) : AltParty {
    private val lock = Mutex()

    /**
     * Set under [lock] by [forget] and [dropKeysFromMemory]: from then on nothing is saved ([save] throws) and nothing is
     * sent to the vault ([checkLive]). A request that was waiting for [lock] when this device was forgotten (before an
     * erase) cannot write the state file, or make its file key again, after the erase.
     */
    @Volatile
    private var forgotten = false

    /**
     * (VAULT-MESSAGING 0.29.0 §10.2 "Locks", release L) The name of the vault's current opening as this device last
     * learned it: from the enroll, unlock or recovery-open result that opened it, and from every `vault.status`. In
     * memory only: a new process starts without it (until a status read), and the app then locks as for a vault before
     * L. Null from a vault before L, and for an `""` or another form (`UnlockIds`). Not a secret.
     */
    @Volatile
    var unlockId: String? = null
        private set

    /**
     * Bumped at every change of opening this device learns of (an unlock built, an enroll, unlock or recovery-open
     * result): a `vault.status` answer is applied only if none came between its request and its answer, so an answer
     * from the opening before never replaces the name of the one after ([noteUnlockId]).
     */
    private val openings = java.util.concurrent.atomic.AtomicLong()

    /** The mark a `vault.status` request takes before it is sent ([noteUnlockId]). */
    internal fun openingMark(): Long = openings.get()

    /**
     * (Release L) A lock bound to [dead] ended because the vault was opened again: the name is forgotten if it is still
     * the one held, and a status answer in flight is not applied (a later lock is then unconditional, never bound to a
     * dead name).
     */
    fun forgetUnlockId(dead: String?) {
        synchronized(openings) {
            if (dead != null && unlockId == dead) {
                openings.incrementAndGet()
                unlockId = null
            }
        }
    }

    private fun opened(id: String?) {
        synchronized(openings) {
            openings.incrementAndGet()
            unlockId = id
        }
    }
    private val clock = cfg.clock
    private val relays = ConcurrentHashMap<String, RelayClient>()
    private val own: RelayClient = relayFor(cfg.relayUrl)
    private var keyring: Keyring =
        st.vault?.sessions?.takeIf { it.isNotEmpty() }?.let { Keyring.import(Base64s.decodeStd(it)) } ?: Keyring()
    private var ini: Initiator? = null

    /**
     * A vault rekey this device answered (`hs.resp` sent), awaiting its `hs.fin` (§6.5): the `hs.init`'s inner id, and its
     * `hs.resp` bytes until the relay has accepted them (null after: a redelivered `hs.init` sends them again only
     * while unsent, §6.3, and is dropped otherwise, §6.5). Both null in a record written before.
     */
    private class Awaiting(
        val resp: Responder,
        val createdMs: Long,
        val initId: String? = null,
        var respBytes: ByteArray? = null,
        /**
         * Whether an earlier deposit of [respBytes] may have reached the relay (an attempt with no definite answer, or one
         * from before a restart): a later refusal for good then cannot tell that the vault never saw this `hs.resp`.
         * Memory only; a restored responder with kept bytes counts as one that may have.
         */
        var mayHaveArrived: Boolean = false,
    ) {
        /**
         * (RELAY-PROTOCOL §7.1, VAULT-MESSAGING 0.88.8 §8.6 for a device) Its re-send waits after a `quota_exceeded`, and
         * after a second attempt in a row with no definite answer: from [QUOTA_BACKOFF_MIN], doubling to
         * [QUOTA_BACKOFF_MAX], on [DeviceConfig.elapsedMs]; any deposit the relay accepts to the vault's mailbox ends the
         * wait ([quotaEnded]). Memory only.
         */
        var waitUntilMs = 0L
        var waitBackoffMs = 0L

        /**
         * Attempts in a row with no definite answer (a 5xx, a lost answer, a non-quota 429 the client's own retries did
         * not get past: counted as no answer, the safe side); the second and later start a wait.
         */
        var unanswered = 0

        /** A wait was set and no attempt has been made since: the flush at its end ([flushOutbox]) sends it. */
        var waited = false

        /** The token a `quota: token` refusal spent: no re-send under it (§8.6); another held token ends this. */
        var spentToken: String? = null
    }

    private val awaiting = ArrayList<Awaiting>(restoreAwaiting())

    /**
     * Responders added in memory that no successful [save] has written yet (a handling whose save failed): their `hs.resp`
     * is never deposited before a save holds them (§8.3; [resendRespsLocked], [handleRekey]). Memory only; under [lock].
     */
    private val unsavedAwaiting = HashSet<Awaiting>()

    /** How many saves succeeded: whether one held what a handling did, when it ends by a cancellation ([handle]). */
    private var saves = 0L

    /**
     * Outbox entries a handling queued (`hs.confirm`, `device.features`, §6.3.1, §10.2): stored by the save that ends the
     * handling and deposited after it, under the same lock ([deliverQueued]). Memory only; under [lock].
     */
    private val afterHandle = ArrayList<OutboxEntry>()

    /**
     * The ids of outbox entries queued in memory that no successful [save] has written yet (a handling whose save failed):
     * never deposited before a save holds them, as everything is written first and sent after (§8.3; [handleRekey]).
     * Memory only; under [lock].
     */
    private val unsaved = HashSet<String>()

    /**
     * When `hs.confirm` was last queued again for a message under the confirmed epoch (VAULT-MESSAGING §6.3.1 "Devices
     * and agents"): at most once a minute. Memory only, as vettid-vault's `client`; under [lock].
     */
    private var reconfirmedAt: Instant? = null
    private var pendingUnlock: PendingUnlock? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Inner>>()
    private val inbox = ArrayList<VaultMessage>()
    private val inboxVersion = MutableStateFlow(0L)
    private val eventFlow =
        MutableSharedFlow<VaultMessage>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val pairedState = MutableStateFlow(st.deviceId != null)
    private val sasState = MutableStateFlow<String?>(null)
    private val refusalCount = MutableStateFlow(0)
    private val keysFlow = MutableStateFlow(VaultKeys.FINE)

    private val openedElapsedMs = cfg.elapsedMs()

    /** What this device can say of its vault's keys (§3.4.1): [VaultKeys.FINE] unless the member has something to do. */
    enum class VaultKeys {
        FINE,

        /**
         * A second successor of one of the vault's keys was refused (rule C): two copies of the vault may be in use. The first
         * stays. Lasting, across restarts, until this phone follows the link of a replacement the member made
         * from it ([follow]).
         */
        CONFLICT,

        /**
         * Rekeys were refused for the vault's identity or its links for a day, with none established since: this device can't
         * confirm the vault's keys and may stop working. Said only once the mailbox was read to its end in this process: the
         * rekey that settles it may still be waiting there.
         */
        UNCONFIRMED,
    }

    val vaultKeys: StateFlow<VaultKeys> = keysFlow.asStateFlow()

    /**
     * How long the next collect waits: not at all when only a look at the whole mailbox is missing for saying that the vault's
     * keys can't be confirmed ([VaultKeys.UNCONFIRMED]), and no longer than until that look can be made. Asked before each
     * collect, so never held up by what holds [lock] (a slow deposit, an unlock): the usual wait then.
     */
    private fun collectWait(): Duration {
        if (!lock.tryLock()) return cfg.pollWait
        return try {
            noteKeysLocked() // a day may have passed
            if (!proofMissing()) return cfg.pollWait
            val left = hiddenUntil() - cfg.elapsedMs()
            if (left <= 0) Duration.ZERO else minOf(cfg.pollWait, Duration.ofSeconds((left + MS_PER_SECOND - 1) / MS_PER_SECOND))
        } finally {
            lock.unlock()
        }
    }

    private fun proofMissing(): Boolean = st.vault?.let { !it.refusedProved && unconfirmed(it) } == true

    /**
     * (RELAY-PROTOCOL §6.3 "A short batch") Until when a message may still be leased to a request of the run before, or to one
     * that was cut or lost: its wait and [LEASE_ENDS] after it ended, on [DeviceConfig.elapsedMs].
     */
    private fun hiddenUntil(): Long =
        maxOf(openedElapsedMs, lostAtElapsedMs.get()) + cfg.pollWait.toMillis() + LEASE_ENDS.toMillis()

    /**
     * A collect that waited for [wait] brought nothing. With `wait=0` that rests on a look made then, so once nothing can be
     * hidden any more (an attempt of this very collect may have been lost), nothing that settles the keys is there.
     */
    private suspend fun mailboxEmpty(wait: Duration) {
        if (!wait.isZero) return
        lock.withLock {
            if (forgotten || !proofMissing() || cfg.elapsedMs() < hiddenUntil()) return
            val v = st.vault ?: return
            v.refusedProved = true
            var stored = false
            try {
                save()
                stored = true
            } finally {
                if (!stored) v.refusedProved = false // not said before it is stored: the next collect looks again
            }
            noteKeysLocked()
        }
    }

    /**
     * A `credential.rotate` from this phone is about to go out: the conflict standing now is the one it deals with. It ends
     * once this phone follows the link the vault made for it ([follow]), whether the answer came or was lost. An `ok` alone ends
     * nothing: a phone that had followed the copy's key can't follow the vault that answered. An earlier request's mark for
     * the same conflict stays: it may have been carried out. True when this one made the mark. What this phone stores here
     * never makes a replacement fail.
     */
    internal suspend fun replacementSending(): Boolean {
        var marked = false
        quietly {
            setConflictAsked { v ->
                val standing = v.conflictsSaid.lastOrNull()?.takeIf { v.conflictMs != null }
                val at = vaultNowIfKnown() ?: now().minus(PRUNE_SKEW) // the vault takes a request from a phone that far ahead
                when {
                    standing == null -> null
                    askedOfStanding(v) -> v.conflictAsked
                    else -> ConflictAsked(standing, at.toEpochMilli(), v.seenLinks).also { marked = true }
                }
            }
        }
        return marked
    }

    /** That request was refused, or never sent: its mark goes, if it was its own ([marked]). */
    internal suspend fun replacementRefused(marked: Boolean) = quietly { if (marked) setConflictAsked { null } }

    /**
     * That request was answered `ok`. The conflict stays until this phone follows the new link, but the day of refused rekeys
     * begins anew: what was refused before says nothing of the new keys.
     */
    internal suspend fun replacementDone() = quietly {
        setConflictAsked { v ->
            v.conflictAsked?.takeIf { askedOfStanding(v) && !it.done }?.copy(done = true)?.also {
                v.refusedSinceMs = null
                v.refusedProved = false
            } ?: v.conflictAsked
        }
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        runCatching { block() }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun setConflictAsked(to: (VaultRecord) -> ConflictAsked?) = lock.withLock {
        val v = st.vault ?: return@withLock
        val asked = to(v)
        if (v.conflictAsked == asked) return@withLock
        v.conflictAsked = asked
        save()
        noteKeysLocked()
    }

    /** Ends the conflict the replacement was asked for; one said since then stays. */
    private fun endAskedConflict(v: VaultRecord) {
        if (askedOfStanding(v)) v.conflictMs = null
        v.conflictAsked = null
    }

    /** The vault said `ok` to the replacement, and rekeys refused since then were proved to be all it sent. */
    private fun replacedInVain(v: VaultRecord): Boolean = askedOfStanding(v) && v.conflictAsked?.done == true && v.refusedProved

    private fun askedOfStanding(v: VaultRecord): Boolean = v.conflictAsked.let { it != null && it.conflict == v.conflictsSaid.lastOrNull() }

    /**
     * Deposits to the vault's mailbox under the vault's current token that the relay refused with
     * `token_revoked` since the vault last spoke to this device (a message opened under the session, §5). A vault
     * that removed this device denylists its relay key (§7.4), so every deposit is refused; a token the vault
     * revoked by itself is replaced by a new one. Not authenticated (the relay says so): never proof of anything.
     */
    val vaultRefusals: StateFlow<Int> = refusalCount.asStateFlow()

    /**
     * (Show held as held, Android) A mailbox's quota backoff was set: its length in milliseconds. Whoever owns this device
     * flushes the outbox when it ends ([flushOutbox]), behind its own lock gate, so a held entry (a `call.end`) goes as soon
     * as the relay allows rather than at some later, unrelated flush. Nothing is shown to the member for it: messages and
     * actions are requests, never outbox entries (a refusal is the caller's and is shown), and the outbox's only
     * member-facing entry, `call.end`, waits at most the backoff, which the other side's ring timer bounds. A [start] while a
     * backoff runs (a restart after a [stop]) announces what is left of it again.
     */
    val quotaBackoffSet: SharedFlow<QuotaBackoff> get() = quotaBackoffs.asSharedFlow()

    /**
     * A quota backoff of [ms] announced at stop count [stopCount] ([quotaBackoffSet]): both taken together, under this device's
     * monitor (which [stop] and [start] hold), so the owner's flush when the backoff ends ([flushOutbox] with [stopCount])
     * deposits nothing after a stop since, and a [start] since has announced the rest under its own count.
     */
    data class QuotaBackoff(val ms: Long, val stopCount: Long)

    private val ownerCheckRefusals =
        MutableSharedFlow<OwnerCheckRefusal>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** A request of [type] the vault answered `owner_check_required`, in an answer whose `ts` (the vault's clock) is [ts]. */
    data class OwnerCheckRefusal(val type: String, val ts: java.time.Instant)

    /**
     * The requests the vault answered `owner_check_required` (§3.6.3, 0.13.0): the vault is past its owner-check deadline
     * and serves this app nothing but the check until it passes.
     */
    val ownerCheckRequired: SharedFlow<OwnerCheckRefusal> = ownerCheckRefusals.asSharedFlow()

    /** Starts [vaultRefusals] again (after a sealed unlock result: the enclave knows this device). */
    fun clearVaultRefusals() {
        refusalCount.value = 0
    }
    private var collector: Job? = null

    /** The scope of the last [start], until [stop]: where [ensureCollecting] starts the collection again. */
    private var collectScope: CoroutineScope? = null
    private val collectorEnd = MutableStateFlow<String?>(null)
    // replay = 1: the session's observer subscribes after the collection started, whose first flush may already have
    // been refused for a quota; the last backoff then still reaches it. A replay carries the full original length, not what
    // is left: its flush comes later than needed but under the count announced with it, so after a stop since it deposits
    // nothing, and otherwise it is one more gated flush (harmless).
    private val quotaBackoffs =
        MutableSharedFlow<QuotaBackoff>(replay = 1, extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The relay error code that ended the last collection ([start]), or null while it runs or never ended. Whoever
     * started the collection restarts it (the app's `CollectorSupervisor`): until then nothing from the vault arrives.
     */
    val collectionEnded: StateFlow<String?> = collectorEnd.asStateFlow()

    /** Whether the mailbox collector runs. */
    val collecting: Boolean get() = collector?.isActive == true

    /**
     * When the collection's current relay request went out ([System.nanoTime]), null while none is out (between
     * rounds, during a backoff, or not collecting). A request that has been out for a while found nothing waiting.
     */
    @Volatile
    var collectRequestSince: Long? = null
        private set

    /** The number of the latest [start] (and [stop]): only the current collection's rounds set [collectRequestSince]. */
    @Volatile
    private var collectGen = 0L

    private val cuts = java.util.concurrent.atomic.AtomicLong()

    /**
     * How many times the collection's in-flight relay request was cut, by [stop] (a restart, a reconnect, a lock) or by
     * the collection's scope ending with a request out, or lost (an I/O error, a status on an ack with messages behind it;
     * see `MailboxCollector`'s `onLost`). A cut request may have been handed a message that then stays
     * leased for a visibility timeout (RELAY-PROTOCOL §6.3).
     */
    val collectorCuts: Long get() = cuts.get()

    /** The latest cuts: (number, send on [DeviceConfig.elapsedMs], wait); the number is [collectorCuts] after it. */
    private val cutLeases = ArrayDeque<Triple<Long, Long, Long>>()

    /** When the last collect request was cut or found lost, on [DeviceConfig.elapsedMs]; long past before any. */
    private val lostAtElapsedMs = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE / 2)

    /** A cut of a request written at [sentElapsedMs] with a long-poll wait of [waitMs]. */
    private fun noteCut(sentElapsedMs: Long, waitMs: Long) {
        lostAtElapsedMs.set(cfg.elapsedMs())
        synchronized(cutLeases) {
            // Described before it is counted: whoever sees the new count finds its description.
            val n = cuts.get() + 1
            cutLeases.addLast(Triple(n, sentElapsedMs, waitMs))
            if (cutLeases.size > MAX_COLLECT_SENDS) cutLeases.removeFirst()
            cuts.set(n)
        }
    }

    /**
     * The latest cuts (the last 16, oldest first), each with its number (as [collectorCuts] counted it), how long ago its
     * request was written (the latest attempt's `requestHeadersStart`) and its long-poll wait: a request cut on our side may
     * still be parked at the relay, and be handed a message, up to its wait after the send.
     */
    val collectCutsMs: List<CollectorCut>
        get() = synchronized(cutLeases) { cutLeases.map { CollectorCut(it.first, cfg.elapsedMs() - it.second, it.third) } }

    /**
     * When the collection's latest request was written (its latest attempt's `requestHeadersStart`), on
     * [DeviceConfig.elapsedMs] (through sleep); kept after it ended.
     */
    @Volatile
    private var collectLastSendElapsedMs: Long? = null

    /**
     * How long ago the collection's latest request went out (ms), kept after it ended; null before any. On the elapsed clock,
     * not `System.nanoTime()` (which does not advance in a suspend): after a deep sleep the age still counts it. A request
     * that ended just before a freeze or on the wake still has a lease running.
     */
    val collectLastSendAgeMs: Long? get() = collectLastSendElapsedMs?.let { cfg.elapsedMs() - it }

    private val collectSends = ArrayDeque<Pair<Long, Long>>()

    private fun noteSend(waitMs: Long, at: Long = cfg.elapsedMs()) {
        synchronized(collectSends) {
            collectSends.addLast(at to waitMs)
            if (collectSends.size > MAX_COLLECT_SENDS) collectSends.removeFirst()
        }
    }

    /**
     * Each of the latest requests this device sent to its mailbox (the last 16, oldest first; every attempt of the
     * collection's rounds and of the settlement's collects, retries included, stamped as it is written: OkHttp's
     * `requestHeadersStart`, after any wait for the network and the connect): how long ago it went out and the long-poll
     * wait it carried (ms). A long poll's lease starts when the relay returns, up to that wait after the send.
     */
    val collectSendsMs: List<Pair<Long, Long>>
        get() = synchronized(collectSends) { collectSends.map { (cfg.elapsedMs() - it.first) to it.second } }

    /** Every event from the vault (no responses), as it arrives. */
    val events: SharedFlow<VaultMessage> = eventFlow.asSharedFlow()

    private val credentialKeys =
        MutableSharedFlow<String?>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The credential key (§10.6 `key`, base64) of every credential this device keeps from an answer that names one
     * (`credential.create`, `.rotate`, `.reset`, `.recover`, a fetch): what Vault status shows the fingerprint of. Null:
     * the credential was replaced by an answer that named no key, so the key is not known here. Not a secret
     * (VAULT-MESSAGING 0.83.8 §10.8), and never logged.
     */
    val credentialKeyChanges: SharedFlow<String?> = credentialKeys.asSharedFlow()

    /** A key-replacing answer was kept without a `key`: the credential changed and its key is not known. */
    internal fun signalKeyUnknown() {
        credentialKeys.tryEmit(null)
    }

    private val timeDrops = MutableSharedFlow<String>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The types of authenticated messages from the vault that were dropped for their time by this phone's clock
     * (expired, or from the future): nothing of a dropped message but its type.
     */
    val droppedForTime: SharedFlow<String> = timeDrops.asSharedFlow()

    /** True once device.paired arrived: the session with the vault is up. */
    val paired: StateFlow<Boolean> = pairedState.asStateFlow()

    val vaultId: String? get() = st.vaultId

    /** True while this app recovers a vault (§11.11): registered, until `credential.recover` or `credential.reset`. */
    val recovering: Boolean get() = st.recovery != null

    /** The registered recovery's id: the `ctx` of this identity's handshake (§11.14.6); null when none is registered. */
    val recoveryId: String? get() = st.recovery?.recoveryId

    /** The `request_id` of the last `vault.recovery.open` this device built and has no readable answer for yet. */
    val pendingOpenRequestId: String? get() = pendingRecoveryOpen

    /**
     * (Release R, §11.14.6) The vault is pinned from a recovery's result but the recovery is not finished (the first
     * handshake or `credential.get` has not completed): for a phone with a phone secret, the vault answered `ok` and
     * made this phone its app. Ends with [finishRecoveryOpen].
     */
    val recoveryOpenedNotFinished: Boolean get() = st.vault != null && st.recovery != null

    /**
     * While recovering: the vault's `credential_backup` from this app's unlock result (0.10.6, §11.11.5 step 1);
     * null before that unlock, or when the vault did not say (an older vault).
     */
    val recoveryCredentialBackup: Boolean? get() = st.recovery?.credentialBackup

    /**
     * The SAS of the pairing handshake in progress (§6.3, 0.10.3): set once the
     * vault's `hs.resp` checked out and this device sent `hs.fin`; null before.
     */
    val pairingSas: StateFlow<String?> = sasState.asStateFlow()
    val deviceId: String? get() = st.deviceId
    val name: String get() = st.name

    /** This device's relay address (§6.2). */
    val relayAddr: RelayAddr get() = RelayAddr(st.relayUrl, RelayAuth.mailboxId(secrets.relay.publicKey), secrets.relay.publicKey)

    /** The device's identity public key. */
    val identityKey: ByteArray get() = secrets.identity.publicKey

    val kemKey: KemPublicKey get() = secrets.kem.publicKey

    /** A copy of the alternate-channel state. */
    val altState: AltState get() = alt()

    /** Throws once this device was forgotten ([forgotten]): nothing more is saved or sent. */
    private fun checkLive() {
        if (forgotten) throw VaultStateException("forgotten")
    }

    private fun relayFor(url: String): RelayClient = relays.getOrPut(url.trimEnd('/')) { RelayClient(url, secrets.relay, cfg.http, clock) }

    private fun now(): Instant = Instant.now(clock)

    // --- persistence ---

    /**
     * Writes the state. Every failure of the store is an [IOException] (a Keystore error, a provider's), so that whatever
     * keeps a message unacked and its effects unsent until a save holds them (§8.3; [handle], [flushOutbox]) sees it.
     */
    @Suppress("TooGenericExceptionCaught") // any failure of the store
    private fun save() {
        checkLive()
        st.vault?.let { v ->
            v.sessions = Base64s.encodeStd(keyring.export())
            v.awaiting = awaiting.mapNotNull { a ->
                // A responder that is done (aborted) has nothing left to keep.
                runCatching {
                    AwaitingRekey(a.createdMs, Base64s.encodeStd(a.resp.export()), a.initId, a.respBytes?.let(Base64s::encodeStd))
                }.getOrNull()
            }.toMutableList()
        }
        try {
            cfg.store.save(stateJson.encodeToString(DeviceState.serializer(), st).toByteArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("state save", e)
        }
        saves++
        unsaved.clear() // every entry in memory is in the file now
        unsavedAwaiting.clear()
    }

    /** Puts [entry] in the outbox in memory: never deposited before a save that holds it has succeeded ([unsaved]). */
    private fun addToOutbox(entry: OutboxEntry) {
        st.outbox.add(entry)
        unsaved.add(entry.id) // cleared by the save that writes it
    }

    /**
     * The persisted rekeys awaiting `hs.fin`; one that does not restore is dropped. None is dropped by age here: the
     * vault's time is not known at load, and a clock jumped ahead would end them for good; [pruneAwaiting] ends them once
     * it is ([pruneTime]).
     */
    private fun restoreAwaiting(): List<Awaiting> {
        val v = st.vault ?: return emptyList()
        return v.awaiting.mapNotNull { a ->
            try {
                val bytes = a.resp?.let(Base64s::decodeStd)
                val resp = Responder.import(Base64s.decodeStd(a.state))
                // One kept by a version that did not end the answers to an earlier `ik` ([follow]).
                if (!resp.pins(Base64s.decodeStd(v.ik))) {
                    resp.abort()
                    return@mapNotNull null
                }
                Awaiting(resp, a.createdMs, a.initId, bytes, mayHaveArrived = bytes != null)
            } catch (_: CryptoException) {
                null
            }
        }
    }

    /** Ends the rekeys awaiting `hs.fin` for longer than [HANDSHAKE_TTL], and all but the newest [MAX_AWAITING]. */
    private fun pruneAwaiting(t: Instant) {
        // Judged by the vault's time too ([pruneTime]): a clock jumped ahead aborts no responder; none
        // ends by age before the vault's time is known.
        val cutoff = pruneTime(t)?.minus(HANDSHAKE_TTL)?.toEpochMilli() ?: Long.MIN_VALUE
        // The newest are the last answered, not those with the latest time: a clock set back must not end the one just made.
        val drop = awaiting.filter { it.createdMs < cutoff } + awaiting.dropLast(MAX_AWAITING)
        drop.forEach { it.resp.abort() }
        awaiting.removeAll(drop.toSet())
    }

    private fun alt(): AltState = st.alt?.let { AltState.parse(StrictJson.parseObject(it)) } ?: AltState()

    private fun setAlt(a: AltState) {
        st.alt = a.marshal()
    }

    // --- lifecycle ---

    /**
     * Starts collecting from the device's mailbox in [scope] and flushes the outbox; returns the running collection
     * if there is one. A terminal relay error ends the collection ([collectionEnded]); start it again to go on.
     */
    @Synchronized
    @Suppress("TooGenericExceptionCaught") // whatever ends the collection is reported in collectionEnded
    fun start(scope: CoroutineScope): Job {
        // (#335's re-check, Fable L5) A forgotten device collects nothing: its [handle] would ack every message unread.
        if (forgotten) return Job().apply { complete() }
        collectScope = scope
        collector?.let { if (it.isActive) return it }
        collectorEnd.value = null
        // (Show held as held) A quota backoff still running is announced again with what is left of it, under this start's stop
        // count and this monitor (as [quotaRefused]'s announcement): the owner's earlier flush, asked for under a count from
        // before a stop, deposits nothing, so this one replaces it. Nothing counts as announced before it; the collection
        // start's flush announces the `hs.resp` waits too ([flushOutbox], [announceWaitsLocked]).
        announcedEndMs = 0L
        quotaBackoff.values.maxOfOrNull { it.first }?.let { until -> announceEnd(until, stopSeq) }
        // This collection's number: a round of an older one that ends late (its `finally` runs after a stop() and a new
        // start()) must not clear the new round's request or count as the new collection's round ending.
        val gen = ++collectGen
        // This collection's latest attempt went out then (elapsed clock): a cut's lease starts by it + the wait.
        val attemptSent = java.util.concurrent.atomic.AtomicLong(cfg.elapsedMs())
        val job = scope.launch {
            launch { startChores() }
            try {
                MailboxCollector(
                    own, cfg.collectMode, cfg.pollWait, clock = clock,
                    onRequest = { out ->
                        if (out) attemptSent.set(cfg.elapsedMs()) // until it is written (onSent)
                        // Under the monitor stop() and start() hold: no stop() and start() can come between the check
                        // and the write (stop() only cancels, it never waits for this, so nothing deadlocks).
                        synchronized(this@VaultDevice) {
                            if (gen == collectGen) {
                                collectRequestSince = if (out) System.nanoTime() else null
                                if (!out) roundsEnded.incrementAndGet()
                            }
                        }
                    },
                    onReached = ::noteReached,
                    // A request lost (an I/O error, cut, a failed batch) may have been handed a message: by its send + wait.
                    onLost = { noteCut(attemptSent.get(), cfg.pollWait.toMillis()) },
                    // Each attempt as it is written (after any wait for the network and the connect): the time the relay
                    // can first see it. A send of an older collection is still a send.
                    onSent = {
                        val at = cfg.elapsedMs()
                        attemptSent.set(at)
                        collectLastSendElapsedMs = at
                        noteSend(cfg.pollWait.toMillis(), at)
                    },
                    waitNow = ::collectWait, onEmpty = ::mailboxEmpty,
                ).run { handle(it) }
            } catch (e: RelayException) {
                // A terminal relay error ends the collection (MailboxCollector); it must never end the process. The
                // next start() collects again.
                collectorEnd.value = e.code
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Anything else that ends it (a message the handler did not expect) is reported the same way, so
                // that the collection is started again rather than silently gone.
                collectorEnd.value = e.javaClass.simpleName.ifEmpty { "error" }
            }
        }
        collector = job
        return job
    }

    /**
     * A collection start's own work: (0.88.1) `hs.confirm` again 12 days after the last one, then the outbox. Nothing it
     * meets may end the collection (a failed child would cancel it): it is tried again at the next start or flush.
     */
    @Suppress("TooGenericExceptionCaught")
    internal suspend fun startChores(tick: suspend () -> Unit = { tickConfirm() }) {
        // Each on its own: a failed 12-day check does not hold back the entries the outbox already holds (Fable N2).
        // The flush takes the stop count as it runs: a stop cancels this collection start, so none comes between.
        for (chore in listOf(tick, { flushOutbox() })) {
            try {
                chore()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // the next start or flush tries again
            }
        }
    }

    /**
     * The limits this device's relay advertises (RELAY-PROTOCOL §6.1; register
     * is idempotent). Apps offer invite lifetimes within them (§6.4).
     */
    suspend fun relayLimits(): RelayLimits = own.register().limits

    /** A fresh inner id (a ULID by this device's clock), for a request the member may retry as the same one. */
    fun newRequestId(): String = Ulid.new(now())

    // --- blobs (RELAY-PROTOCOL §6.8, VAULT-MESSAGING 0.32.0 §10.5.1) ---

    /**
     * Uploads [blob] to the vault's mailbox under the standing token the vault issued this device (an
     * `owner_device` token since release A: the relay keeps one blob's room for the owner's devices). Once: the
     * caller never uploads the same photo again after a lost answer (every abandoned upload fills the mailbox's
     * shared storage). Returns the relay's `blob_id`.
     */
    suspend fun uploadBlobToVault(blob: ByteArray): String {
        // (ANDROID-PLAN §4 "While pending") Not while the lock gate holds it: nothing is uploaded.
        lock.withLock { if (!maySend(TYPE_BLOB_PUT)) throw heldByGate(TYPE_BLOB_PUT) }
        checkLive()
        val v = requireVault()
        if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
        val ref = try {
            relayFor(v.relayUrl).putBlob(v.mailbox, v.token, blob)
        } catch (x: RelayException) {
            countRefusal(x, v.mailbox, v.token)
            throw x
        }
        return ref.id
    }

    /** Fetches a blob the vault uploaded to this device's own mailbox (`blob_unknown` for any other). */
    suspend fun fetchOwnBlob(blobId: String): ByteArray = own.getBlob(blobId)

    /** Deletes a blob in this device's own mailbox (idempotent): every fetched blob is deleted, good or bad. */
    suspend fun deleteOwnBlob(blobId: String) = own.deleteBlob(blobId)

    /**
     * Starts the collection again in the scope of the last [start] if it is not running (it ended, or never ran),
     * and flushes the outbox; nothing after [stop]. Returns whether it started one. For the app's return to the
     * foreground and a request without an answer: a collection that ended is the usual reason for both.
     */
    @Synchronized
    fun ensureCollecting(): Boolean {
        val scope = collectScope ?: return false
        if (collecting) return false
        start(scope)
        return true
    }

    /**
     * (ANDROID-PLAN §4 "While pending") What the owner of this device lets out of the outbox now, by entry type: while a
     * lock is pending nothing is sent to the vault but the lock and a pending `call.end` ([UNGATED_TYPES]). Asked under the
     * device lock right before each deposit of an outbox entry, by every flush ([flushOutbox]: the manager's, the
     * foreground's, the collection start's) and by what a handling queued ([deliverQueued], the 12-day `hs.confirm`). A held
     * entry stays in the outbox for the next flush the gate admits. Not asked for a rekey's `hs.resp` (owner decision
     * 2026-11-12, a: it would hold the vault's rekeys until the handshake expires), nor for the handshakes' other deposits
     * (pairing, transfer, recovery). Asked too before every send of a request ([maySend]): its first send and its re-sends
     * ([request], [requestWithId], [requestOnce], [sendOnce]), a kept change's sends ([sendKept]) and the token renewal
     * ([renewIssuedToken]), unless the call runs under [LockTimeSend]: a client handed out before a lock began sends nothing
     * new after it. Everything by default. A lock that starts while an admitted entry is being deposited
     * follows that deposit (the lock's own request needs the device lock).
     */
    fun interface SendGate {
        fun admits(type: String): Boolean
    }

    @Volatile
    var sendGate: SendGate = SendGate { true }

    /**
     * Told the type of each request that got no answer although its deposit went out (the relay took it, retries
     * included): the vault may have gone away without `vault.locking` (a crash, a kill), which the app then probes for.
     * Not told of a relay refusal, a send the gate held, a request no longer wanted, or `call.start`'s own give-up.
     */
    @Volatile
    var onNoAnswer: ((type: String) -> Unit)? = null

    /**
     * (#19721 step 4) Told each time a message from the vault was taken in: an answer or an event that opened under its
     * session, passed its time check (a durable one may be up to 16 days old: a backlog the relay delivers late counts) and
     * the dedupe and was not left for later, a rekey's new `hs.init` (past its dedupe and time check), or a rekey's verified
     * `hs.fin`. Not for an expired or redelivered message. Called under the device's lock, so it must be quick and must not
     * call back into the device.
     */
    @Volatile
    var onHeard: (() -> Unit)? = null

    private fun heard() {
        runCatching { onHeard?.invoke() }
    }

    private fun noAnswer(type: String): VaultStateException {
        runCatching { onNoAnswer?.invoke(type) }
        return VaultStateException("$type: no response", type)
    }

    /**
     * (ANDROID-PLAN §4 "While pending") Marks a call made for the lock itself (the owner's lock-time uses: the lock and the one
     * `vault.status` of "Lock it now"): what the device would send again for it is not held by [sendGate].
     */
    object LockTimeSend : CoroutineContext.Element, CoroutineContext.Key<LockTimeSend> {
        override val key: CoroutineContext.Key<*> get() = this
    }

    /** Counts [stop]s: a flush asked for before a stop deposits nothing after it (the stop wins). */
    @Volatile
    private var stopSeq = 0L

    /** The count of [stop]s now: taken where a flush is asked for ([flushOutbox]), so that a stop after the ask wins. */
    val stopCount: Long get() = stopSeq

    /**
     * Whether [e] may be deposited now by a flush asked for at stop count [seq] (null: not a flush, no stop to compare). Under
     * [lock]. The gate is asked first: a stop that comes while it is being asked still wins.
     */
    private fun mayDeposit(e: OutboxEntry, seq: Long?): Boolean = !forgotten && sendGate.admits(e.type) && (seq == null || stopSeq == seq)

    /**
     * Whether the device may send a request of [type] now (a first send, a re-send, a repeat, a renewal): what the gate says,
     * or always for a lock-time call ([LockTimeSend]). Asked under [lock].
     */
    private suspend fun maySend(type: String): Boolean = currentCoroutineContext()[LockTimeSend] != null || sendGate.admits(type)

    /** A first send the gate holds ([maySend]): nothing was sent. Its code is the manager's for a pending lock. */
    private fun heldByGate(type: String) = VaultStateException("$type: held while a lock is pending", type, CODE_LOCK_PENDING)

    /** Stops collecting. */
    @Synchronized
    fun stop() {
        stopSeq++
        collectScope = null
        collectGen++ // what the stopped collection's rounds still report is theirs, not the next one's
        // A request that is out at the relay is cut by this; the cancelled round counts it (once) as lost.
        collector?.cancel()
        collector = null
        collectRequestSince = null
    }

    /** One long-poll round (tests and the foreground-service path). */
    suspend fun pollOnce(): Int {
        if (forgotten) return 0 // (#335, Opus Low-1) a forgotten device acks nothing unread, as [start]
        val started = System.nanoTime()
        return MailboxCollector(
            own, wait = cfg.pollWait, clock = clock, onLost = { noteCut(cfg.elapsedMs(), cfg.pollWait.toMillis()) },
            waitNow = ::collectWait, onEmpty = ::mailboxEmpty,
        )
            .pollOnce { handle(it) }.also { noteReached(started) }
    }

    /** (A6 audit N3) The latest start ([System.nanoTime]) of a collect request that reached the relay; null before any. */
    @Volatile
    private var reachedStartNs: Long? = null

    private fun noteReached(startedNs: Long) {
        synchronized(this) {
            val r = reachedStartNs
            if (r == null || startedNs - r > 0) reachedStartNs = startedNs
        }
    }

    /**
     * (A6 audit N3) Whether a collect request that went out at or after [sinceNs] ([System.nanoTime]) reached the relay
     * and handed on everything it brought: the mailbox was read after then. False while the relay is out of reach.
     */
    fun relayReadSince(sinceNs: Long): Boolean = reachedStartNs?.let { it - sinceNs >= 0 } ?: false

    // --- tokens (§7) ---

    private fun vaultRelayPk(): ByteArray = Base64s.decodeStd(requireVault().relayPk)

    private fun requireVault(): VaultRecord = st.vault ?: throw VaultStateException("not paired with a vault")

    /** A standing token for the vault (sub = the vault's relay key), 30 days. */
    private fun mintForVault(): String {
        val ttl = DepositTokens.STANDING_TTL
        val tok = own.mintToken(RelayAuth.encodeKey(vaultRelayPk()), st.relayUrl, ttl)
        st.issuedExpMs = now().plus(ttl).minusSeconds(SECONDS_PER_MINUTE).toEpochMilli()
        return tok
    }

    /** Checks a token the vault issued to this device; returns its expiry. */
    private fun heldFromVault(tok: String): Instant? {
        val v = st.vault ?: return null
        return try {
            val c = DepositTokens.verify(tok, Base64s.decodeStd(v.relayPk))
            if (c.iss != v.mailbox || c.sub != RelayAuth.encodeKey(secrets.relay.publicKey)) null else c.exp
        } catch (_: TokenException) {
            null
        }
    }

    private fun setVault(pr: Principal) {
        st.vault = VaultRecord(
            ik = Base64s.encodeStd(pr.ik()), kem = Base64s.encodeStd(pr.kem.bytes()), relayUrl = pr.relay.url,
            mailbox = pr.relay.mailbox, relayPk = Base64s.encodeStd(pr.relay.pk()),
        )
        keyring = Keyring()
        awaiting.forEach { it.resp.abort() }
        awaiting.clear()
        unsavedAwaiting.clear()
        noteKeysLocked()
    }

    // --- alternate channel (AltParty) ---

    override fun manifestSerialSeen(): Long = alt().manifestSerial

    override fun vaultId(): String? = st.vaultId

    override fun movedFrom(): MovedFrom? = alt().movedFrom

    /**
     * (ANDROID-PLAN 0.1.54 point 2) An unlock after the move failed on the new release for a reason not the member's:
     * the stored marker's `failed` is set, and the unlock screen offers "Return to release N". Nothing without a marker.
     */
    suspend fun markMoveFailed() = lock.withLock {
        val a = alt()
        if (a.movedFrom == null || a.moveFailed) return@withLock
        setAlt(a.copy(moveFailed = true))
        save()
    }

    /**
     * (ANDROID-PLAN 0.1.54 point 4) The way back is gone (the vault confirmed the move, or release N ended or left the
     * manifest): the marker goes. [from], when given, must be the marker's own (a notice about another move is ignored).
     */
    suspend fun clearMove(from: MovedFrom? = null) = lock.withLock {
        val a = alt()
        val m = a.movedFrom ?: return@withLock
        if (from != null && from != m) return@withLock
        setAlt(a.withoutMove())
        save()
    }

    private fun appIdentity() = AppIdentity(secrets.identity.publicKey, secrets.kem.publicKey, relayAddr, st.name, secrets.apiKey)

    override suspend fun prepareEnroll(
        userGuid: String,
        pin: String,
        enclave: VerifiedEnclave,
        manifest: ReleaseManifest,
        attester: Attester,
        unlockSecret: ByteArray?,
    ): SealedRequest =
        lock.withLock {
            // §7.1: the app's open token for the vault's first deposit, ≤ 10 min.
            val open = own.mintOpenToken(st.relayUrl, Duration.ofMinutes(OPEN_TOKEN_MINUTES))
            val b = AltRequests.buildEnroll(userGuid, pin, enclave, manifest, attester, appIdentity(), open, alt(), now(), unlockSecret)
            st.signerSeen = false // a new attestation is a new key (§11.7.1)
            setAlt(b.state)
            save()
            b.request
        }

    override suspend fun openEnrollResult(raw: ByteArray, requestId: String): EnrollResult =
        EnrollResult.parse(AltResults.open(raw, secrets.kem, AltResults.TYPE_ENROLL_RESULT, requestId)).also {
            if (it.ok) opened(it.unlockId)
        }

    /**
     * An unlock result's name of the opening ([unlockId]): none when the vault did not resume (a move, §11.10.6) or is
     * before L. A failed unlock sets none: building it already cleared the name ([prepareUnlock]), and the next
     * `vault.status` says what runs.
     */
    private fun noteOpened(r: UnlockResult) {
        if (r.ok) opened(r.unlockId.takeIf { r.token != null })
    }

    /** A `vault.status`'s `unlock_id` ([unlockId]); absent or of another form: none. */
    internal fun noteUnlockId(id: String?, mark: Long) {
        // An opening came between the request and its answer: the answer may name the one before.
        synchronized(openings) { if (openings.get() == mark) unlockId = UnlockIds.of(id) }
    }

    override suspend fun prepareUnlock(
        userGuid: String,
        pin: String,
        enclave: VerifiedEnclave,
        manifest: ReleaseManifest,
        attester: Attester,
        options: UnlockOptions,
    ): BuiltUnlock = lock.withLock {
        val vid = st.vaultId ?: throw VaultStateException("no vault id")
        val recovering = st.vault == null && st.recovery != null
        if (st.vault == null && !recovering) throw VaultStateException("not paired with a vault")
        // A recovering app does not know the vault's relay key yet: an open token for its mailbox (§11.11.5).
        val issuedBefore = st.issuedExpMs
        val tok = if (recovering) own.mintOpenToken(st.relayUrl, Duration.ofMinutes(OPEN_TOKEN_MINUTES)) else mintForVault()
        // §11.7.1 (0.27.0): the device key's chain goes with every unlock until the vault has shown this app its
        // signer in device.list ([signerSeen]); a vault that has recorded one ignores it.
        val opts = options.copy(sendChain = !st.signerSeen)
        // (Release L) Whatever opening was known is over or about to be: a lock asked for meanwhile names none (the
        // unlock's result names the new one); a status answer in flight no longer applies.
        opened(null)
        val b = AltRequests.buildUnlock(userGuid, vid, pin, enclave, manifest, attester, secrets.identity, tok, alt(), opts, now())
        pendingUnlock = b.pending
        discardable = Discardable(b, issuedBefore, st.issuedExpMs)
        save()
        b
    }

    /** The unlock last built, the standing token's issue before it, and the issue the build recorded ([discardUnlock]). */
    private class Discardable(val built: BuiltUnlock, val issuedBefore: Long, val issuedByBuild: Long)

    private var discardable: Discardable? = null

    override suspend fun discardUnlock(built: BuiltUnlock) = lock.withLock {
        val d = discardable?.takeIf { it.built === built } ?: return@withLock
        discardable = null
        if (pendingUnlock === built.pending) pendingUnlock = null
        // Only the build's own issue goes back: a token minted since (a `relay.token.refresh`, maintain()) did reach the
        // vault, and its expiry stays (restoring an older one, or 0, would delay or stop the next re-issue).
        if (st.issuedExpMs == d.issuedByBuild) st.issuedExpMs = d.issuedBefore
        save()
    }

    /** (Tests) When the standing token this device last issued to the vault expires, as recorded; 0 for none. */
    internal val issuedTokenExpMs: Long get() = st.issuedExpMs

    override suspend fun openUnlockResult(raw: ByteArray): UnlockResult = lock.withLock {
        val p = pendingUnlock ?: throw VaultStateException("no pending unlock")
        val inner = AltResults.openInner(raw, secrets.kem, AltResults.TYPE_UNLOCK_RESULT, p.requestId)
        val r = UnlockResult.parse(inner.body).copy(at = inner.ts)
        noteVaultTime(inner.ts)
        pendingUnlock = null
        run {
            setAlt(AltRequests.applyUnlock(alt(), p, r))
            // §11.7.1: a refusal for the signer means the vault that answered holds no (pinned) signer for this
            // key, whatever device.list showed earlier (a host can serve an older header, from before the
            // binding): the next unlock carries the chain again, until device.list shows a signer once more.
            st.signerSeen = st.signerSeen && r.code != CODE_SIGNER_REFUSED
            noteOpened(r)
            if (r.ok) {
                val bundle = r.vaultBundle
                if (bundle != null && st.vault == null && st.recovery != null) adoptBundle(bundle)
                // §11.11.5 step 1 (0.10.6): whether the password can recover the credential; kept across a restart.
                val rec = st.recovery
                if (rec != null && r.credentialBackup != null) st.recovery = rec.copy(credentialBackup = r.credentialBackup)
                r.token?.let { t ->
                    val exp = heldFromVault(t)
                    val v = st.vault
                    if (exp != null && v != null && exp.toEpochMilli() > v.tokenExpMs) {
                        v.token = t
                        v.tokenExpMs = exp.toEpochMilli()
                    }
                }
            }
            save()
        }
        r
    }

    /** vault.recovery.register (§11.11.3): builds the request and records the recovery. */
    suspend fun prepareRecoveryRegister(userGuid: String, code: RecoveryCode, enclave: VerifiedEnclave, attester: Attester): SealedRequest =
        lock.withLock {
            if (st.vault != null) throw VaultStateException("already paired with a vault")
            val req = AltRequests.buildRecoveryRegister(userGuid, code, enclave, attester, appIdentity(), now())
            st.signerSeen = false // a new attestation is a new key (§11.7.1)
            st.vaultId = code.vaultId
            // A re-register (the second identity, for a later recovery) keeps what was accepted until this one is.
            RegistrationState(st.recovery, st.priorRecovery).begin(RecoveryRecord(code.recoveryId, req.requestId)).let {
                st.recovery = it.recovery
                st.priorRecovery = it.prior
            }
            save()
            req
        }

    /** Forgets a registration the enclave refused (§11.11.3), so that a new code can be tried. */
    suspend fun dropRecoveryRegistration() = lock.withLock {
        if (st.deviceId != null || st.vault != null) return@withLock
        // The registration accepted before this attempt, if any, is the one the handshake's `ctx` names.
        RegistrationState(st.recovery, st.priorRecovery).drop().let {
            st.recovery = it.recovery
            st.priorRecovery = it.prior
        }
        if (st.recovery == null) st.vaultId = null
        save()
    }

    /** The register was accepted: it is this identity's registration now (the one before it is no longer needed). */
    suspend fun confirmRecoveryRegistration() = lock.withLock {
        if (st.priorRecovery == null) return@withLock
        st.priorRecovery = RegistrationState(st.recovery, st.priorRecovery).confirm().prior
        save()
    }

    /** True when the device has pinned a vault (enrolled, recovering after its unlock, or pairing). */
    val hasVault: Boolean get() = st.vault != null

    fun openRecoveryResult(raw: ByteArray, requestId: String): RecoveryResult =
        RecoveryResult.parse(AltResults.open(raw, secrets.kem, AltResults.TYPE_RECOVERY_RESULT, requestId))

    private fun adoptBundle(bundle: ByteArray) {
        val bo = StrictJson.parseObject(bundle)
        if (bo.uint("v", 1, 1) != 1L || bo.uint("suite", 2, 2) != 2L) throw VaultStateException("vault bundle")
        setVault(Principal.parse(bo))
    }

    // --- enrollment and pairing (§11.3, §6.7) ---

    /**
     * (A6 audit N3) The enrollment request this device built and whose `vault.enrolled` has not been applied: stored
     * (with its nonce) before the request is posted, so that it outlives a lost answer, a crash and a restart.
     */
    val pendingEnroll: com.vettid.core.altchan.PendingEnroll? get() = alt().pendingEnroll

    /** (N3) The pending enrollment's result was `ok`: its vault exists, only `vault.enrolled` is awaited. */
    suspend fun markEnrollAnswered() = lock.withLock {
        val a = alt()
        if (a.pendingEnroll == null || a.enrollAnswered) return@withLock
        setAlt(a.copy(enrollAnswered = true))
        save()
    }

    /** (N3) The pending enrollment made no vault (refused, or never processed): it and its nonce go. */
    suspend fun dropPendingEnroll() = lock.withLock {
        val a = alt()
        if (a.pendingEnroll == null) return@withLock
        setAlt(a.withoutEnroll())
        save()
    }

    /** Waits for vault.enrolled (§11.3), which pins the vault and gives this device its first token. */
    suspend fun awaitEnrolled(timeout: Duration = Duration.ofSeconds(AWAIT_DEFAULT_S)) {
        awaitEvent("vault.enrolled", timeout)
    }

    /**
     * Runs the first app's handshake (purpose app, ctx = vault id; since 0.10.3 it
     * carries the SAS commitment, but the vault answers it without approval, so no
     * code is shown) and waits for device.paired.
     */
    suspend fun completeEnrollment(timeout: Duration = Duration.ofSeconds(AWAIT_DEFAULT_S)) {
        lock.withLock {
            val v = requireVault()
            val ctx = st.recovery?.recoveryId ?: st.vaultId ?: throw VaultStateException("no vault id")
            if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
            startInit(Purpose.APP, ctx, v.token, null)
            save()
        }
        awaitPaired(timeout)
    }

    /**
     * Waits for `device.paired`, or (0.10.5) `device.pair.rejected`, which ends the
     * wait with [PairingRejectedException] (§6.7: the owner rejected the pairing or
     * transfer after this device's `hs.fin`; [process] has already dropped its state).
     * Returns a transfer's `user_guid` (§6.7.1), or null for an enrollment's or a recovery's.
     *
     * [transfer]: the wait of a transfer to this phone. It ends with [TransferWithoutUserGuidException] once the handler
     * dropped the transfer for a `device.paired` without a valid `user_guid`, and nothing of such a `device.paired` is
     * applied here either (fail closed).
     */
    private suspend fun awaitPaired(timeout: Duration, transfer: Boolean = false): String? {
        val ev = awaitEventOf(setOf("device.paired", TYPE_PAIR_REJECTED), timeout) {
            if (transfer && droppedNoUserGuid) TransferWithoutUserGuidException() else null
        }
        if (ev.type == TYPE_PAIR_REJECTED) throw PairingRejectedException()
        if (transfer && transferUserGuid(ev.body) == null) throw TransferWithoutUserGuidException()
        val guid = lock.withLock {
            val o = ev.body
            st.deviceId = VaultJson.str(o, "device_id")
            applyPaired(o)
            save()
            transferUserGuid(o)
        }
        pairedState.value = true
        return guid
    }

    @Suppress("LongParameterList")
    private suspend fun startInit(
        purpose: Purpose,
        ctx: String,
        depositToken: String,
        profile: ByteArray?,
        deviceAttest: DeviceAttest? = null,
        id: String? = null,
        at: Instant = now(),
        apiKey: ByteArray? = null,
        unlockSecret: ByteArray? = null,
    ) {
        val v = requireVault()
        val tok = mintForVault()
        val i = Initiator.create(
            InitiatorConfig(
                purpose = purpose, ctx = ctx, identity = secrets.identity, staticKem = secrets.kem.publicKey, relay = relayAddr,
                token = tok, profile = profile, deviceAttest = deviceAttest, apiKey = apiKey, unlockSecret = unlockSecret,
                responderIk = Base64s.decodeStd(v.ik),
                responderEk = KemPublicKey.parse(Base64s.decodeStd(v.kem)),
                responderRelayKey = Base64s.decodeStd(v.relayPk), policy = Policy.VAULT_TO_DEVICE, id = id, now = at,
                features = DeviceFeatures.ALL, // §5.3, §10.8: the pairing's hs.init and hs.fin
            ),
        )
        checkLive()
        relayFor(v.relayUrl).deposit(v.mailbox, depositToken, i.envelope())
        ini?.abort()
        ini = i
    }

    // --- direct transfer, the new app's side (§6.7.1) ---

    /**
     * Starts a direct transfer to this phone from the old app's QR or link
     * (§6.7.1), as vettid-vault's `PairAttested`: fetches the claim from the
     * link's relay, checks it against the QR, pins the vault from the bundle and
     * sends `hs.init` (purpose app, ctx = the bundle's invite id) with the device
     * attestation over the §11.7 challenge (the `hs.init` id, an empty vault id
     * and its `ts`). The vault answers with `hs.resp` at once; this device sends
     * `hs.fin`, and the SAS appears in [pairingSas]. Returns when `hs.init` is sent.
     */
    suspend fun startTransfer(
        link: String,
        attester: Attester,
        /**
         * The Keystore alias of the device attestation key [attester] made for this `hs.init`, asked once it attested
         * (null: none to name). Kept with the transfer, so that a drop deletes that key too ([DeviceConfig.transferDropped]).
         */
        attestedKey: () -> String? = { null },
        /**
         * (0.34.0, release R §11.14.10, §11.10.9) Given the bundle's capabilities (empty when it has none) and time scale
         * (1 when it has none), the new phone key's secret of epoch 1 for release R's `hs.init`, null for the earlier one;
         * it may throw, and then nothing is sent. The secret is zeroed once the `hs.init` is sealed. A bundle whose time
         * scale this build does not accept (STAGING-TIME-SCALE §4 item 4) is refused before it is asked.
         *
         * Asked under the device's lock, after any earlier dropped transfer's keys were deleted ([settleDroppedTransfer]):
         * the app's phone key for this secret is reused only for a retry of this same attempt (a key made and stored, and
         * an `hs.init` that may or may not have gone out), never across a drop.
         */
        unlockSecretFor: suspend (traits: com.vettid.core.crypto.altchan.ReleaseTraits) -> ByteArray? = { null },
    ) {
        val q = try {
            InviteQr.parseLink(link)
        } catch (_: CryptoException) {
            throw NotATransferCodeException()
        } catch (_: IllegalArgumentException) {
            throw NotATransferCodeException()
        }
        if (q.kind != InviteKind.APP) throw NotATransferCodeException()
        if (!now().isBefore(Instant.ofEpochSecond(q.exp))) throw NotATransferCodeException(expired = true)
        // (0.88.3 §11.14.10 rule 5) The scan is open from its claim fetch: its code is stored first, so that a scan of the
        // same code meanwhile is refused; any failure before its transfer is recorded ends it at once.
        val code = TransferCodeRecord(q.relay.trimEnd('/'), q.claimId) // stored as compared ([isOpenTransferCodeLocked])
        lock.withLock {
            if (st.deviceId != null) throw VaultStateException("already paired with a vault")
            checkLive()
            val before = st.scanCode
            st.scanCode = code
            var saved = false
            try {
                save()
                saved = true
            } finally {
                if (!saved) st.scanCode = before // nothing changed: memory stays as the file is
            }
        }
        var recorded = false
        try {
            val blob = relayFor(q.relay).getClaim(q.claimId)
            transferAfterClaim(q, code, blob, attester, attestedKey, unlockSecretFor)
            recorded = true
        } finally {
            if (!recorded) endScan(code)
        }
    }

    /** A scan that failed before its transfer was recorded: its code goes, so the same code can be scanned again. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // a save that fails leaves the code to the next load
    private suspend fun endScan(code: TransferCodeRecord) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        lock.withLock {
            if (st.scanCode != code) return@withLock
            st.scanCode = null
            if (!forgotten) {
                try {
                    save()
                } catch (_: Exception) {
                    // Cleared at the next load in any case ([DeviceState.scanCode]).
                }
            }
        }
    }

    /** Whether [link] is the code of the transfer to this phone that is open (recorded, or its scan under way). */
    suspend fun isOpenTransferCode(link: String): Boolean = lock.withLock { isOpenTransferCodeLocked(link) }

    private fun isOpenTransferCodeLocked(link: String): Boolean {
        val q = runCatching { InviteQr.parseLink(link) }.getOrNull() ?: return false
        val scanned = TransferCodeRecord(q.relay.trimEnd('/'), q.claimId)
        val open = listOfNotNull(
            st.scanCode,
            st.transferIn?.let { r -> r.codeClaim?.let { TransferCodeRecord(r.codeRelay.orEmpty(), it) } },
        )
        return open.any { it.claim == scanned.claim && it.relay.trimEnd('/') == scanned.relay }
    }

    private suspend fun transferAfterClaim(
        q: InviteQr,
        code: TransferCodeRecord,
        blob: ByteArray,
        attester: Attester,
        attestedKey: () -> String?,
        unlockSecretFor: suspend (traits: com.vettid.core.crypto.altchan.ReleaseTraits) -> ByteArray?,
    ) {
        lock.withLock {
            if (st.deviceId != null) throw VaultStateException("already paired with a vault")
            // (The re-check of fd8f055d, Nit-3) A device forgotten during the claim fetch makes no key and no attestation.
            checkLive()
            val t = now()
            val b = try {
                InviteBundle.open(blob, q, t)
            } catch (e: CryptoException.Time) {
                throw NotATransferCodeException(expired = true).also { it.initCause(e) }
            }
            if (b.kind != InviteKind.APP) throw NotATransferCodeException()
            val traits = b.traits
            (cfg.trust ?: AltTrust(emptyList(), emptyList(), releaseLog = null)).checkTimeScale(traits.timeScale)
            // A pending transfer this scan replaces is dropped as any other (the app forgets the whole device before a new
            // scan anyway: this keeps the device's own rule). Then what any dropped transfer left is deleted, BEFORE this
            // scan's key is made: a record still there afterwards (its delete failed) is let go here, never kept past this
            // point, so that no later settle can delete the key this scan is about to make. The app makes a new key at
            // every scan, so the dropped secret cannot be sent again either way; only an attested key may stay listed.
            if (st.transferIn != null) dropTransferOrStop()
            settleDroppedTransfer()
            if (st.droppedTransfer != null) {
                st.droppedTransfer = null
                save() // let go durably: a later start must not delete the key this scan makes
            }
            val unlockSecret = unlockSecretFor(traits)
            // (The blind reviews of #334, Fable L3) What this scan pins is put back if its hs.init is not sent, so that the
            // save at the scan's end ([endScan]) writes the device as it was, not a vault with no transfer.
            val vaultBefore = st.vault
            val vaultIdBefore = st.vaultId
            val signerBefore = st.signerSeen
            val issuedBefore = st.issuedExpMs // set by the hs.init's token when its deposit then fails (review L4)
            val at = t.truncatedTo(ChronoUnit.MILLIS)
            val id = Ulid.new(at)
            var sent = false
            try {
                setVault(b.vault)
                st.vaultId = null
                sasState.value = null
                val attest = attester.attest(AltChannel.devattChallenge(id, "", Timestamps.formatMillis(at)))
                st.signerSeen = false // a new attestation is a new key (§11.7.1)
                val profile = JsonBuilder().string("name", st.name).bytes()
                // §6.2, §6.7.1 (0.15.0): a transfer's hs.init carries the new app's app key.
                startInit(Purpose.APP, b.inviteId, b.token, profile, attest, id, at, apiKey = secrets.apiKey, unlockSecret = unlockSecret)
                sent = true
            } finally {
                unlockSecret?.fill(0)
                if (!sent) {
                    st.vault = vaultBefore
                    st.vaultId = vaultIdBefore
                    st.signerSeen = signerBefore
                    st.issuedExpMs = issuedBefore
                }
            }
            st.transferIn = TransferInRecord(at.toEpochMilli(), attestKey = attestedKey(), codeRelay = code.relay, codeClaim = code.claim)
            st.noUserGuidDrop = false // a new transfer: an earlier one's failure is not this one's (saved with its record)
            st.scanCode = null // the code is the transfer's from here on
            save()
        }
    }

    // --- the recovery open (VAULT-MESSAGING 0.33.0 §11.14.6, release R) ---

    private var pendingRecoveryOpen: String? = null

    /**
     * `vault.recovery.open`: the registered phone's PIN, password and unlock secret, with an open token for its own
     * mailbox (the vault's relay key is not known yet), signed by its identity key.
     */
    suspend fun prepareRecoveryOpen(
        userGuid: String,
        pin: String,
        password: String,
        unlockSecret: ByteArray,
        enclave: VerifiedEnclave,
        manifest: ReleaseManifest,
        attester: Attester,
    ): SealedRequest = lock.withLock {
        val vid = st.vaultId ?: throw VaultStateException("no vault id")
        val rec = st.recovery ?: throw VaultStateException("no recovery registered")
        val tok = own.mintOpenToken(st.relayUrl, Duration.ofMinutes(OPEN_TOKEN_MINUTES))
        val req = AltRequests.buildRecoveryOpen(
            userGuid, vid, rec.recoveryId, pin, password, unlockSecret, enclave, manifest, attester, secrets.identity, tok, now(),
        )
        pendingRecoveryOpen = req.requestId
        req
    }

    /**
     * Opens `vault.recovery.open.result`; on `ok` pins the vault from the bundle and keeps the token, so that the
     * phone's first handshake follows (`hs.init` with `ctx` = `recovery_id`, then `credential.get`).
     */
    suspend fun openRecoveryOpenResult(raw: ByteArray, requestId: String): com.vettid.core.crypto.altchan.RecoveryOpen.Result =
        lock.withLock {
            val body = AltResults.open(raw, secrets.kem, com.vettid.core.crypto.altchan.RecoveryOpen.TYPE_RESULT, requestId)
            // A body that does not read (`attempt_used` missing, …) throws before anything is kept: an unreadable answer.
            val r = AltResults.recoveryOpen(body)
            pendingRecoveryOpen = null
            if (r.ok) {
                // (0.56.1) A recovery open is an opening: its `unlock_id` ("" from a release before L: none).
                opened(UnlockIds.of(r.unlockId))
                r.vaultBundle()?.let { adoptBundle(it) }
                st.vault?.let { v ->
                    v.token = r.token
                    v.tokenExpMs = heldFromVault(r.token)?.toEpochMilli() ?: 0
                }
                // As after an unlock: the state floor, and the release with its header_seq for the next unlock's
                // rollback check (min_header_seq).
                setAlt(AltRequests.applyRecoveryOpen(alt(), r.stateSeq, r.headerSeq, r.release, r.releaseNumber))
                save()
            }
            r
        }

    /**
     * After an `ok` open: `hs.init` with purpose `app` and `ctx` = `recovery_id` (accepted without approval, as the
     * first app's), deposited with the token from the result. [ctx]: the `recovery_id` to pair with (VAULT-MESSAGING
     * §11.14.6 "Pairing": the app tries each one the identity registered for, newest first); null: the one registered last.
     * Each call starts a new initiator and aborts the one before: an `hs.resp` is taken only when it is sealed to the current
     * initiator's ephemeral key ([process]), so a late `hs.resp` to an earlier `ctx` is dropped, and the `ctx` that
     * completed is always the one of the last call that returned.
     */
    suspend fun completeRecoveryOpen(timeout: Duration = Duration.ofSeconds(AWAIT_DEFAULT_S), ctx: String? = null) {
        lock.withLock {
            val v = requireVault()
            val rec = st.recovery ?: throw VaultStateException("no recovery registered")
            if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
            startInit(Purpose.APP, ctx ?: rec.recoveryId, v.token, null)
            save()
        }
        // The recovery stays registered until the credential is here too (finishRecoveryOpen).
        awaitPaired(timeout)
    }

    /** (Release R) The recovered phone holds the credential: the recovery is over ([recoveryOpenedNotFinished] false). */
    suspend fun finishRecoveryOpen() = lock.withLock {
        if (st.deviceId == null) throw VaultStateException("not paired")
        st.recovery = null
        save()
    }

    /**
     * Waits for the transfer's `device.paired` (the old app's approval completes
     * the transfer, §6.7.1) or `device.pair.rejected` ([PairingRejectedException]).
     * Returns the member's `user_guid` from it, which this phone's unlocks need (§11.4).
     * A `device.paired` without a valid one is a failed transfer, dropped by the handler
     * before anything of it is stored ([TransferWithoutUserGuidException]); so is a paired
     * transfer an older app build stored without one.
     */
    suspend fun awaitTransfer(timeout: Duration): String {
        // (A6 audit N1) Applied by the handler already (a restart, or after the screen stopped waiting): nothing to wait for.
        lock.withLock { st.transferIn?.takeIf { it.paired && st.deviceId != null } }
            ?.let { return it.userGuid?.takeIf { g -> validUserGuid(g) } ?: throw TransferWithoutUserGuidException() }
        // A transfer already dropped for its user_guid ends the wait at once (its mark, before the inbox is searched).
        return awaitPaired(timeout, transfer = true) ?: throw TransferWithoutUserGuidException()
    }

    /**
     * The last transfer to this phone was dropped for a `device.paired` without a valid `user_guid` ([dropNoUserGuid]),
     * and the member has not been told yet ([DeviceState.noUserGuidDrop], saved with the drop, so it outlives a restart).
     * Cleared when a new transfer starts and once told ([takeNoUserGuidDrop]). Read by the
     * transfer's wait and by the settlement, whose own drop may find the transfer already dropped by the handler.
     */
    val droppedNoUserGuid: Boolean get() = st.noUserGuidDrop

    /**
     * The member is told now that the move stopped ([droppedNoUserGuid]): true once, and the mark is cleared and saved.
     * False when there is nothing to tell.
     */
    suspend fun takeNoUserGuidDrop(): Boolean = lock.withLock {
        if (!st.noUserGuidDrop) return@withLock false
        st.noUserGuidDrop = false
        save()
        true
    }

    /**
     * Drops a transfer this device started and has not completed: on the member's confirmed cancel, when its `hs.init`
     * was never answered, or at the transfer's 11-minute deadline after its settlement window of collects
     * (A6 audit N1; VAULT-MESSAGING 0.56.2 §11.14.10 rule 5).
     * With [onlyStartedAt], only the transfer that started then. Under the device's lock, and never once
     * `device.paired` was applied: a paired device keeps everything.
     */
    suspend fun abandonTransfer(onlyStartedAt: Instant? = null) = lock.withLock {
        if (st.deviceId != null) return@withLock
        // The settlement drops only the transfer it settles: not one the member started again meanwhile.
        if (onlyStartedAt != null && st.transferIn?.startedMs != onlyStartedAt.toEpochMilli()) return@withLock
        dropTransferLocked()
    }

    /**
     * The drop of an unpaired transfer to this phone, under [lock]: the handshake, the session and the SAS ([dropPairing],
     * which also records what the app must delete), saved; then the app deletes the transfer's phone key and attested
     * key ([settleDroppedTransfer]). Any new caller that drops a transfer uses this, or calls [dropPairing] and then
     * [save] and [settleDroppedTransfer] itself (as [handle] does after a message), in that order.
     */
    private fun dropTransferLocked() {
        dropPairing()
        st.vault = null
        st.transferIn = null
        sasState.value = null
        saveDropOrStop()
        settleDroppedTransfer()
    }

    /**
     * (The blind reviews of #335, Opus M1) The save of a transfer's drop, under [lock]. If it fails, memory no longer
     * holds the open transfer while the file still does: nothing more is saved, sent or collected from this device
     * ([forgotten], as [dropTransferOrStop] does), so that nothing (a forget's guard above all) is decided against memory,
     * and the next session loads the file, open transfer included.
     */
    @Suppress("TooGenericExceptionCaught") // any failure of the drop's save
    private fun saveDropOrStop() {
        try {
            save()
        } catch (e: Exception) {
            forgotten = true
            dropNotSaved = true // the file still holds the transfer: a forget is guarded ([forgetIfTransferOpen])
            stop()
            throw VaultStateException("the open transfer could not be dropped: this device was stopped").also { it.initCause(e) }
        }
    }

    /**
     * (#335's re-check) This device was stopped (forgotten, or a drop it could not save): it saves, sends and collects
     * nothing more, so a new scan starts from a fresh device ([forgetIfTransferOpen] guarding the file it leaves).
     */
    val stopped: Boolean get() = forgotten

    /** A transfer's drop could not be saved ([saveDropOrStop]): the file still holds it, whatever memory says. */
    @Volatile private var dropNotSaved = false

    /**
     * The drop of the open transfer a new scan replaces, or the end of the scan (iOS #233's review, Medium, GC #6473):
     * if the drop cannot be saved, the file still holds the open transfer while memory no longer does. The scan then
     * stops before any key, record or deposit is made (nothing is sent), and this device saves and sends nothing more
     * ([forgotten]): the next session loads the file, open transfer included, and the old phone's approval of it still
     * finds this phone's key.
     */
    private fun dropTransferOrStop() {
        dropPairing()
        st.vault = null
        st.transferIn = null
        sasState.value = null
        // Memory no longer matches the file if this fails, and the file still holds the open transfer: nothing more is
        // saved, sent or collected from this device (a message collected now would be handled against the wrong state).
        saveDropOrStop()
        settleDroppedTransfer() // the drop is on disk: a failure here is the delete's, retried as any other
    }

    /**
     * (VAULT-MESSAGING §6.7.1, §11.14.10 rule 5; the failure table: a dropped transfer's phone "drops its handshake,
     * attested key and epoch-1 secret and cannot use them") Has the app delete what a dropped transfer left
     * ([DeviceState.droppedTransfer], recorded by [dropPairing]), under [lock], after the drop was saved.
     *
     * Why here and in this order:
     * - **Under the lock.** The app makes a new scan's key and secret inside [startTransfer]'s lock (its
     *   `unlockSecretFor`), so a delete can never land after a new scan made its key and delete the key whose secret the
     *   new `hs.init` carries (the vault would then pair a phone that cannot unlock). A delete run later outside the lock
     *   (by the app after it saw a drop, an end or a rejection) could.
     * - **The drop's save first, the key after.** The drop and the record of what to delete are one write: a process
     *   killed after it still has the record, and the delete runs again at the next start
     *   ([settleTransferKeysAtStart]), at the next handled message, or before the next scan's key is made. Deleting first
     *   would instead leave, on a kill, a transfer still pending whose secret is gone: the same unlock-less pairing.
     *   Correctness does not rest on the delete alone: the app makes a NEW key at every transfer scan, so even a key left
     *   behind is never used for a secret again.
     * - **Never with a device id.** A paired device keeps everything (rule 4 of the fix: a paired transfer's key is the
     *   phone's key for life); the record is just dropped.
     *
     * The app's answer decides: true, the secret can no longer be sent again, and the record goes; false or a throw,
     * the record stays for the next try. Nothing of the failure is kept or logged here: the app logs what it could not
     * delete.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // any failure of the app's delete: kept, tried again
    private fun settleDroppedTransfer() {
        val drop = st.droppedTransfer ?: return
        val done = st.deviceId != null || try {
            cfg.transferDropped(DroppedTransfer(drop.attestKeys))
        } catch (e: Exception) {
            false
        }
        if (!done) return
        st.droppedTransfer = null
        save()
    }

    /** (The review of c58c8fc3, L3) A scan to this phone is under way: its code is stored and its transfer not yet recorded. */
    internal val transferScanOpen: Boolean get() = st.scanCode != null

    /**
     * (A6 audit N1) The transfer to this phone that is not finished: started (its `hs.init` sent), with its SAS once
     * `hs.fin` was sent, and paired once `device.paired{transfer: true}` was applied. Null when there is none.
     */
    val transferInPending: TransferInState?
        get() = st.transferIn?.let {
            TransferInState(Instant.ofEpochMilli(it.startedMs), it.sas, it.paired, it.userGuid, it.codeRelay, it.codeClaim)
        }

    /** Collect rounds of the running collection that ended, their messages handled (A6 audit N1). */
    private val roundsEnded = java.util.concurrent.atomic.AtomicLong()

    /**
     * (A6 audit N1) Waits until the collection's round that is out now (if any) has ended, its messages handled: a message
     * it leased from the relay (a `device.paired`) is invisible to any other collect until then. The caller bounds it.
     */
    suspend fun awaitCollectorRound() {
        if (!collecting || collectRequestSince == null) return
        val before = roundsEnded.get()
        while (collecting && roundsEnded.get() == before) kotlinx.coroutines.delay(ROUND_POLL_MS)
    }

    /**
     * (A6 audit N1; VAULT-MESSAGING 0.56.2 §11.14.10 rule 5) One collect of this device's mailbox, `wait=0` by
     * default (the settlement passes a long poll) and `max` at its cap, each message handled (a transfer's
     * `device.paired` applied) and acked. A failed collect is thrown; a failed ack is not: the message is handled
     * already, it comes again after its lease and is dropped by the `seenInner` check, and the rest of the batch
     * (a `device.paired` behind it) must still be handled. The settlement window's caller bounds it by its wait plus a
     * transport bound, and waits for the collection's round ([awaitCollectorRound]) outside that bound: a message the
     * round leased is invisible to this collect until the round ended. [callTimeout] bounds each attempt, the body read
     * included (a coroutine timeout cannot cut a read that is blocked: #336 review, item 4). [deadline]: the whole request's
     * bound, the relay client's retries and their waits included (none by default).
     */
    suspend fun collectOnce(
        wait: Duration = Duration.ZERO,
        callTimeout: Duration? = null,
        max: Int = Int.MAX_VALUE,
        deadline: Duration? = null,
    ): Int {
        if (forgotten) return 0 // (#335, Opus Low-1) a forgotten device acks nothing unread, as [start]
        val attemptSent = java.util.concurrent.atomic.AtomicLong(cfg.elapsedMs())
        var ended = false
        try {
            return collectAndHandle(wait, max, callTimeout, deadline, attemptSent).also { ended = true }
        } finally {
            if (!ended) lostAtElapsedMs.set(cfg.elapsedMs()) // cancelled or failed: what it was handed stays leased
        }
    }

    private suspend fun collectAndHandle(
        wait: Duration,
        max: Int,
        callTimeout: Duration?,
        deadline: Duration?,
        attemptSent: java.util.concurrent.atomic.AtomicLong,
    ): Int {
        val msgs = own.collect(
            wait, max,
            onLostAttempt = { noteCut(attemptSent.get(), wait.toMillis()) },
            onSent = {
                val at = cfg.elapsedMs()
                attemptSent.set(at)
                noteSend(wait.toMillis(), at)
            },
            callTimeout = callTimeout,
            deadline = deadline,
        )
        for (m in msgs) {
            try {
                handle(m)
                ackBestEffort(m.msgId)
            } catch (_: LeaveUnacked) {
                // redelivered after its lease
            }
        }
        return msgs.size
    }

    /**
     * The transfer's settlement window's collect ([collectOnce]): a batch of at most [SETTLE_COLLECT_MAX] (so a backlog on a
     * slow link still arrives within the bound; the rest is left for the next look), within its wait + [transport] (a
     * coroutine timeout cannot cut a blocked body read: #336 review, item 4).
     *
     * (GC #6847, #336's Opus L1 and the review of 4de9019c, High 1) The relay client's retries are kept (the window counts on
     * them: a 429 or a stale 401 reaches it only after them, and its final look has one extra for a refusal), under a
     * deadline for the whole request: the attempts and their backoff and `retry_after` waits together never run past the
     * same bound, so a first attempt that failed fast cannot stretch the request by one more bound.
     */
    suspend fun settleCollect(wait: Duration, transport: Duration = SETTLE_TRANSPORT): Int {
        val bound = wait.plus(transport)
        return collectOnce(wait, callTimeout = bound, max = SETTLE_COLLECT_MAX, deadline = bound)
    }

    @Suppress("TooGenericExceptionCaught") // whatever the ack hits, the batch goes on
    private suspend fun ackBestEffort(msgId: String) {
        try {
            own.ack(msgId)
        } catch (_: java.io.IOException) {
            // A refused or lost ack (RelayException is an IOException): the message is handled already, and a redelivery
            // after its lease is dropped as seen. Anything else (a programming error) still surfaces.
        }
    }

    /** (N1) The app has taken the transferred vault's credential over: the transfer to this phone is finished. */
    suspend fun finishTransferIn() = lock.withLock {
        if (st.deviceId == null || st.transferIn == null) return@withLock
        st.transferIn = null
        save()
    }

    /**
     * (N1) Applies a transfer's `device.paired` (§6.7.1 step 4) in the message handler, whether or not a screen waits for
     * it: the device record, the vault id, the release and the member's `user_guid`, kept until [finishTransferIn]. Only
     * for a transfer this device started and is still waiting for.
     */
    private fun applyTransferPaired(body: ByteArray) {
        val tr = st.transferIn ?: return
        if (st.deviceId != null || tr.paired) return
        val o = VaultJson.parseObject(body)
        // Checked first by the handler ([lacksUserGuid]): a device.paired that gets here carries a valid user_guid.
        val guid = transferUserGuid(o) ?: return
        applyPaired(o)
        st.transferIn = tr.copy(paired = true, userGuid = guid)
        pairedState.value = true
    }

    /**
     * (VAULT-MESSAGING §6.7.1) Whether [body], a `device.paired` that arrived for the transfer this device started and is
     * still waiting for, lacks what every vault release the app accepts sends to a transferred app: `transfer: true` and a
     * valid `user_guid` ([transferUserGuid]). Such an answer is a failed transfer ([dropNoUserGuid]).
     */
    private fun lacksUserGuid(body: ByteArray): Boolean {
        val tr = st.transferIn ?: return false
        if (st.deviceId != null || tr.paired) return false
        return transferUserGuid(VaultJson.parseObject(body)) == null
    }

    /**
     * The transfer's `device.paired` had no valid `user_guid` ([lacksUserGuid]): the transfer failed on this phone. Nothing
     * of that `device.paired` is stored (no device id, vault id, release or token); the transfer is dropped as every unpaired
     * transfer is ([dropTransferLocked]: the handshake, the session and the SAS, with [DeviceState.droppedTransfer] naming
     * the keys the app then deletes), and the transfer's wait ends ([awaitTransfer]). The handler saves the drop and settles
     * the keys after the message ([handleLocked]).
     */
    private fun dropNoUserGuid() {
        dropPairing()
        st.vault = null
        st.noUserGuidDrop = true // saved with the drop and the seen mark, by the handler
        inboxVersion.value++ // wakes the transfer's wait, which reads the mark
    }

    /**
     * A `device.paired` in the handler. A transfer's without a valid user_guid is a failed transfer ([lacksUserGuid]),
     * checked before anything of it is stored or sent (its token, its `device.features`): dropped ([dropNoUserGuid]), and
     * false. Otherwise its token, the transfer's pairing ([applyTransferPaired]) and the epoch's `device.features`; true.
     */
    private fun devicePairedLocked(body: ByteArray): Boolean {
        if (lacksUserGuid(body)) {
            dropNoUserGuid()
            return false
        }
        storeVaultToken(VaultJson.parseObject(body))
        applyTransferPaired(body)
        // §10.2 (0.87.0): device.features after each epoch this device activates; the pairing's is this one.
        queueFeaturesLocked()
        return true
    }

    private fun applyPaired(o: JsonObject) {
        VaultJson.str(o, "device_id")?.let { st.deviceId = it }
        // An empty id is no id (it would hide the record's from whoever takes the device's first).
        VaultJson.str(o, "vault_id")?.ifEmpty { null }?.let { st.vaultId = it }
        val rel = VaultJson.str(o, "release")
        val num = VaultJson.long(o, "release_number")
        if (rel != null && rel.length == PCR_HEX && num != null && num > 0) setAlt(alt().copy(release = rel, releaseNumber = num))
    }

    // --- sending (§8) ---

    /** Seals a message in the current epoch and deposits it (through the outbox). Returns the inner id. */
    suspend fun send(
        type: String,
        body: JsonObject = EMPTY,
        id: String? = null,
    ): String = lock.withLock {
        checkLive() // a forgotten device sends nothing: said, not kept silently
        sendLocked(id, type, body, null, null, null)
    }

    /**
     * Seals a message and hands it to the relay client **once**: it is never written to the outbox, so it is not
     * sent again by a later flush or after a restart, and a relay failure is the caller's to handle. (Within that
     * one hand-over the relay client may repeat the same envelope on 429, 5xx or a transport error, as for any
     * deposit, waiting `retry_after` where the relay gives one (RELAY-PROTOCOL 0.7.0); the vault drops a second
     * copy by its inner id.) For messages that mean nothing later (call signalling, §10.10: a
     * `call.start` or `call.answer` re-sent after a restart would place or answer a call nobody is in; `call.ice`
     * and `call.ringing` are ephemeral and carry [exp]). Returns the inner id.
     */
    suspend fun sendOnce(type: String, body: JsonObject = EMPTY, exp: Instant? = null): String = lock.withLock {
        if (!maySend(type)) throw heldByGate(type) // (ANDROID-PLAN §4 "While pending")
        sendOnceLocked(Ulid.new(now()), type, body, exp)
    }

    private suspend fun sendOnceLocked(id: String, type: String, body: JsonObject, exp: Instant?): String {
        val v = requireVault()
        val ep = keyring.current() ?: throw VaultStateException("no session with the vault")
        if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
        val env = ep.seal(Inner(id = id, type = type, ts = now(), exp = exp, body = VaultJson.bytes(body), features = DeviceFeatures.ALL))
        save() // the epoch's send counter
        depositToVault(v, env)
        return id
    }

    /**
     * A request deposited once ([sendOnce]) and awaited for [timeout]: no second deposit, unlike [request]. Throws
     * [VaultStateException] without an answer.
     */
    suspend fun requestOnce(
        type: String,
        body: JsonObject = EMPTY,
        timeout: Duration = cfg.requestTimeout,
        /** The vault drops the request after this (§5.3 `exp`): for a request that must not be acted on late. */
        exp: Instant? = null,
    ): VaultMessage {
        val id = Ulid.new(now())
        val d = CompletableDeferred<Inner>()
        pending[id] = d
        noteOpeningRequest(id)
        try {
            tagged(type) {
                lock.withLock {
                    if (!maySend(type)) throw heldByGate(type) // (ANDROID-PLAN §4 "While pending")
                    sendOnceLocked(id, type, body, exp)
                }
            }
            noteOpeningSent(id)
            withTimeoutOrNull(timeout.toMillis()) { d.await() }?.let { return VaultMessage(it) }
            ensureCollecting() // the collection may have ended: the answer would then wait in the mailbox unread
            throw noAnswer(type)
        } finally {
            pending.remove(id)
        }
    }

    /**
     * (VAULT-MESSAGING 0.97.0 §10.10 "Placing a call") A request deposited once ([sendOnce]) and, with no answer,
     * deposited again with the same inner id (an application retry, §8.6) at each time in [resendAfter] after the first
     * send, until [timeout] after it; never through the outbox. The times are on [DeviceConfig.elapsedMs] from just before
     * the first send (the device lock's wait counts), and every deposit, the first included, is bounded by [timeout]:
     * - a first deposit not done by then is no answer (the caller treats it as one: the request may have reached the vault);
     * - resend times that passed while the first deposit was being made are skipped (that copy has just gone);
     * - after a first deposit that took most of the time, the answer is still waited for [minAnswerWait] from when it was
     *   made, so a request that has just landed is not given up at once (chosen; a departure from §10.10's 30 s, which the
     *   spec is to carry as an erratum).
     * A resend time at or before the end of the last deposit (the first or a re-send) is skipped, so copies never go back
     * to back. The first answer to the id is taken, also one that came while a deposit was being made or at the deadline;
     * a later one finds nothing waiting and is dropped. No copy goes again once the answer is in, or while the gate holds
     * sends back; one the relay refuses is skipped and the wait goes on. Once [stillWanted] says no (a hang-up, a lock),
     * nothing more is sent and the wait ends with [VaultStateException] of code [CODE_NOT_WANTED]; before the first copy,
     * nothing is sent at all and the code is [CODE_NOT_SENT] (as a send the gate held, [nothingSent]). [stillWanted] is
     * asked under the device lock before each send, and outside it, every [WANTED_POLL], while waiting. The times are
     * [ResendTimes]'. Throws [VaultStateException] without an answer.
     */
    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
    suspend fun requestOnceRetried(
        type: String,
        body: JsonObject,
        resendAfter: List<Duration>,
        timeout: Duration,
        stillWanted: () -> Boolean = { true },
        minAnswerWait: Duration = MIN_ANSWER_WAIT,
        onCopy: () -> Unit = {},
    ): VaultMessage {
        val schedule = ResendTimes(resendAfter, timeout, minAnswerWait)
        val id = Ulid.new(now())
        val d = CompletableDeferred<Inner>()
        pending[id] = d
        noteOpeningRequest(id)
        val noAnswer = { VaultStateException("$type: no response", type) }
        val notWanted = { VaultStateException("$type: no longer wanted", type, CODE_NOT_WANTED) }

        // The answer within [ms], looking at [stillWanted] every [WANTED_POLL]: null at the end, [notWanted] once unwanted.
        // Bounded by the slices waited too, so a clock that does not move cannot make it wait for ever.
        suspend fun answerWithin(ms: Long): VaultMessage? {
            val end = cfg.elapsedMs() + ms
            var budget = ms
            while (true) {
                if (d.isCompleted) return VaultMessage(d.await())
                if (!stillWanted()) throw notWanted()
                val rest = minOf(end - cfg.elapsedMs(), budget)
                if (rest <= 0) return null
                val slice = minOf(rest, WANTED_POLL.toMillis())
                withTimeoutOrNull(slice) { d.await() }?.let { return VaultMessage(it) }
                budget -= slice
            }
        }
        try {
            return schedule.run(
                elapsed = cfg.elapsedMs,
                first = { bound ->
                    val sent = withTimeoutOrNull(bound) {
                        tagged(type) {
                            lock.withLock {
                                if (!maySend(type)) throw heldByGate(type) // (ANDROID-PLAN §4 "While pending")
                                // A hang-up or a lock between the call id told and this send: nothing of it goes.
                                if (!stillWanted()) throw VaultStateException("$type: no longer wanted, not sent", type, CODE_NOT_SENT)
                                sendOnceLocked(id, type, body, null).also { onCopy() }
                            }
                        }
                    }
                    if (sent != null) noteOpeningSent(id)
                    sent != null
                },
                again = { bound ->
                    withTimeoutOrNull(bound) {
                        try {
                            tagged(type) {
                                lock.withLock {
                                    if (!d.isCompleted && maySend(type) && stillWanted()) {
                                        sendOnceLocked(id, type, body, null)
                                        onCopy()
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                            // Not re-sent this time (the relay, no session): the answer to the earlier copy may still come.
                        }
                    }
                },
                answerWithin = ::answerWithin,
            ) ?: throw noAnswer()
        } finally {
            pending.remove(id)
        }
    }

    /** [requestOnceRetried], returning the body of an ok response or throwing [VaultOpException]. */
    suspend fun opOnceRetried(
        type: String,
        body: JsonObject,
        resendAfter: List<Duration>,
        timeout: Duration,
        stillWanted: () -> Boolean = { true },
    ): JsonObject {
        val copies = java.util.concurrent.atomic.AtomicInteger()
        val r = requestOnceRetried(type, body, resendAfter, timeout, stillWanted, onCopy = { copies.incrementAndGet() })
        if (r.inner.status != Inner.STATUS_OK) {
            throw VaultOpException(
                type, r.inner.error?.code ?: "error", r.inner.error?.message ?: "", r.body.takeIf { it.isNotEmpty() },
                resent = copies.get() > 1,
            )
        }
        return r.body
    }

    /** [requestOnce], returning the body of an ok response or throwing [VaultOpException]. */
    suspend fun opOnce(type: String, body: JsonObject = EMPTY, timeout: Duration = cfg.requestTimeout, exp: Instant? = null): JsonObject {
        val r = requestOnce(type, body, timeout, exp)
        if (r.inner.status != Inner.STATUS_OK) {
            throw VaultOpException(type, r.inner.error?.code ?: "error", r.inner.error?.message ?: "", r.body.takeIf { it.isNotEmpty() })
        }
        return r.body
    }

    /** This device's signature over a call's key-exchange share (§10.10; [CallWire.signShare]). */
    internal fun signCallShare(message: ByteArray): ByteArray = CallWire.signShare(secrets.identity, message)

    /** The vault's current identity key (followed through `identity.rotate`). */
    internal fun vaultIdentityKey(): ByteArray = Base64s.decodeStd(requireVault().ik)

    internal fun clockNow(): Instant = now()

    private suspend fun sendLocked(id: String?, type: String, body: JsonObject, re: String?, status: String?, exp: Instant?): String {
        val v = requireVault()
        val ep = keyring.current() ?: throw VaultStateException("no session with the vault")
        if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
        val t = now()
        val iid = id ?: Ulid.new(t)
        // §10.8 (0.86.0) "On every message": the list of this device's `device.features` in the inner `features`.
        val inner = Inner(
            id = iid, type = type, ts = t, re = re, status = status, exp = exp, body = VaultJson.bytes(body), features = DeviceFeatures.ALL,
        )
        val env = ep.seal(inner)
        val entry = OutboxEntry(iid, type, v.relayUrl, v.mailbox, v.token, Base64s.encodeStd(env), re = re)
        addToOutbox(entry)
        save()
        deliverInOrder(entry)
        return iid
    }

    /**
     * (The review of 4de9019c, Low 1; its re-check, Low 2; #345's blind reviews, item 1) [entry], new, after every older entry
     * of its mailbox still in the outbox while the mailbox waits for a quota: they are tried first, in order; one still there
     * after its try holds [entry] for the next flush ([awaitQuota], which [deliver] checks for every entry: a flush, the
     * deposits queued by a handling and a re-queued `hs.confirm` alike), so a new entry never overtakes one queued before it,
     * marked or not. [entry]'s own failure (or wait) is thrown, as [deliver]'s.
     */
    private suspend fun deliverInOrder(entry: OutboxEntry) {
        val waiting = quotaWaiting(entry.mailbox)
        val earlier = if (waiting) st.outbox.takeWhile { it !== entry }.filter { it.mailbox == entry.mailbox } else emptyList()
        val seq = stopSeq
        for (e in earlier) {
            if (!mayDeposit(e, seq)) continue // held by the gate: it stays for the next flush the gate admits
            try {
                if (e.type == HsTypes.CONFIRM) deliverConfirm(e, seq) else deliver(e, seq)
            } catch (_: IOException) {
                // still waiting: it stays, and [entry] waits behind it ([awaitQuota])
            }
        }
        // Held by the gate: it stays in the outbox (saved), and the next flush the gate admits sends it. Not held by the stop
        // count: the send's own entry (a `call.end`) must not be kept silently while the send reports success. Its deposit carries
        // the send's count all the same, so a quota refusal after a stop with no start is announced under it.
        if (mayDeposit(entry, null)) deliver(entry, seq)
    }

    /**
     * (A6 audit N2) One deposit of a request ([request], [requestWithId]): sealed in the current epoch, the epoch's send
     * counter saved, and handed to the relay client from memory, **never written to the outbox**. A relay failure is
     * the caller's (the request fails, and the member is told so); nothing of it is kept, so no later flush, start or
     * unlock delivers a request the member was told had failed (a second message, a PIN change or an owner check
     * carried out later, a credential operation with an old blob replayed after a successful retry). The relay client
     * may still repeat the same envelope within this one hand-over (429, 5xx, a transport error); the vault drops a
     * second copy by its inner id (§8.2).
     */
    private suspend fun sendRequestLocked(id: String, type: String, body: JsonObject, exp: Instant?) {
        val v = requireVault()
        val ep = keyring.current() ?: throw VaultStateException("no session with the vault")
        if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
        val env = ep.seal(Inner(id = id, type = type, ts = now(), exp = exp, body = VaultJson.bytes(body), features = DeviceFeatures.ALL))
        save() // the epoch's send counter
        depositToVault(v, env)
    }

    /**
     * Deposits an outbox entry; removes it once the relay accepted it, or on a terminal relay error (rethrown). A
     * transport failure, 429, 5xx and a stale or replayed signature (`timestamp_stale`, `replay_detected`: the relay
     * applied nothing, and every attempt is signed afresh, [RelayException.staleSignature]) keep it for the next flush.
     */
    private suspend fun deliver(e: OutboxEntry, seq: Long? = null, onRefused: (RelayException) -> Unit = {}) {
        checkLive()
        awaitQuota(e)
        try {
            relayFor(e.relayUrl).deposit(e.mailbox, e.token, Base64s.decodeStd(e.envelope))
            quotaEnded(e.mailbox)
            st.outbox.remove(e)
            // (M1) An entry an earlier app version queued (no exp): sent now, the vault acts on it in its next batch; from
            // here it is settled like a request with an exp of now + 10 minutes, unless it is answered first.
            if (st.unsettled[e.id] == LEGACY_UNSENT) st.unsettled[e.id] = vaultNow().plus(LEGACY_SENT_WINDOW).toEpochMilli()
            save()
        } catch (x: RelayException) {
            if (x.retryable) {
                e.attempts++
                save()
                throw x
            }
            if (x.code == RelayException.QUOTA_EXCEEDED) {
                quotaRefused(e, x, seq)
                throw x
            }
            countRefusal(x, e.mailbox, e.token)
            st.outbox.remove(e)
            // (P3) Only a request no copy of which was ever accepted (an earlier version's, never sent) is dropped here;
            // a tracked one stays until it is answered or past its exp: an earlier copy may have reached the vault.
            if (st.unsettled[e.id] == LEGACY_UNSENT) st.unsettled.remove(e.id)
            onRefused(x) // in the same write as the removal
            save()
            throw x
        }
    }

    /**
     * (GC #6847; VAULT-MESSAGING 0.88.6 §8.6 `quota_exceeded`, RELAY-PROTOCOL §7.1) An outbox entry refused for a quota is
     * kept and never sent again unchanged:
     * - the **token**'s (`quota: token`): it waits, and so does every entry under that token, the refresh too (nothing is
     *   sent under a token known to be spent), until the device holds another standing token for the vault (the vault's
     *   re-mint: `relay.token.issued`, an unlock result), and is then sent once under it. The device asks for no fresh
     *   token and reconnects to nothing: §7.2 lets a
     *   **peer vault** refresh after `quota_exceeded`, a device's standing token carries no quota (§7.1's table), a
     *   refresh would go under the spent token itself, and a device does not reconnect (its way back is the unlock
     *   exchange, or pairing again, §7.2);
     * - the **mailbox**'s (`quota: mailbox`, and (the review of 4de9019c, Medium 1) a `quota_exceeded` without `quota`, from a
     *   relay before 0.9.2: §8.6 reads that as the token's the first time, but a device's token has none, so for a device it
     *   is the mailbox's; read as the token's it would hold every entry, the device's own refresh included): retried with
     *   backoff (§8.6), from
     *   [QUOTA_BACKOFF_MIN] doubling to [QUOTA_BACKOFF_MAX], in memory; a deposit the relay takes ends it.
     */
    private fun quotaRefused(e: OutboxEntry, x: RelayException, seq: Long?) {
        e.attempts++
        if (x.quota == RelayException.QUOTA_TOKEN) {
            e.quotaToken = e.token
        } else {
            val prev = quotaBackoff[e.mailbox]?.second ?: 0L
            val next = if (prev == 0L) QUOTA_BACKOFF_MIN.toMillis() else minOf(prev * 2, QUOTA_BACKOFF_MAX.toMillis())
            // The backoff and the stop count it is announced at, taken together under the monitor [stop] and [start] hold: a
            // start either sees this backoff (and announces its rest under its own count) or comes after this announcement. A
            // refusal of a flush asked for at [seq] that lands after a stop with no start since is announced under [seq]: the
            // owner's flush when it ends then deposits nothing (nothing goes after a stop no flush was asked for since), and a
            // later start announces the rest under its own count. After a stop and a start, under the current count. What is
            // announced is the soonest wait still running ([announceWaitsLocked]).
            synchronized(this) {
                quotaBackoff[e.mailbox] = (cfg.elapsedMs() + next) to next
                announceWaitsLocked(seq)
            }
        }
        save()
    }

    /**
     * Before [deliver]'s deposit: an entry under a token whose quota is spent ([OutboxEntry.quotaToken], its own or an
     * earlier entry's) waits for another standing token for its mailbox, and is re-addressed to it; a mailbox in its quota
     * backoff waits. Waiting is [QuotaWait] (an [IOException], kept for the next flush).
     */
    private fun awaitQuota(e: OutboxEntry) {
        // (#345's blind reviews, item 2) Never a deposit under a token known to be spent (one an entry waits on): an entry
        // under one waits with it, `relay.token.refresh` included, and one is re-addressed only to a held token not known
        // to be spent. So a `relay.token.refresh` under a spent token waits for the vault's own re-mint (`relay.token.issued`,
        // which the vault sends once the held token has under 10 days left). That is fine: a device's vault token has no quota
        // (VAULT-MESSAGING §7.1), so a device token is never spent by its quota and this wait never holds a device's refresh.
        val spentTokens = st.outbox.mapNotNullTo(HashSet()) { it.quotaToken }
        if (e.quotaToken == null && e.token in spentTokens) {
            e.quotaToken = e.token
            save()
        }
        val spent = e.quotaToken
        if (spent != null) {
            val v = st.vault
            val held = v?.token?.takeIf { it.isNotEmpty() && v.mailbox == e.mailbox && v.relayUrl == e.relayUrl }
            if (held == null || held in spentTokens) throw QuotaWait()
            e.token = held
            e.quotaToken = null
            save()
        }
        // (Item 1) While its mailbox waits for a quota, an entry goes only after every earlier entry of that mailbox has
        // gone: one still in the outbox holds it for the next flush (which takes them in order). The refresh is never held
        // behind another entry this way (the review of 4de9019c, Medium 1): it asks for the token the others may need.
        // An earlier entry the lock gate holds is not "earlier" here: it is not being sent, and a pending `call.end` must not
        // wait behind it.
        val behindEarlier = st.outbox.takeWhile { it !== e }.any { it.mailbox == e.mailbox && sendGate.admits(it.type) }
        if (e.type != TYPE_TOKEN_REFRESH && behindEarlier && quotaWaiting(e.mailbox)) throw QuotaWait()
        val until = quotaBackoff[e.mailbox]?.first
        if (until != null && cfg.elapsedMs() < until) throw QuotaWait()
    }

    /** [mailbox] waits for a quota: an entry to it waits for a fresh token, or its backoff has not ended with a deposit. */
    private fun quotaWaiting(mailbox: String): Boolean =
        quotaBackoff.containsKey(mailbox) || st.outbox.any { it.mailbox == mailbox && it.quotaToken != null }

    /** An outbox entry waits for a quota (a fresh token, or the mailbox's backoff): nothing was sent. */
    internal class QuotaWait : IOException("waiting for a relay quota")

    /** Per mailbox: the elapsed time before which nothing is deposited, and the last backoff (ms), after `quota: mailbox`. */
    private val quotaBackoff = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

    /**
     * A deposit to this device's vault under the vault's current token that the relay refused with `token_revoked`
     * counts towards [vaultRefusals] (§7.4: a vault that removed this device denylists it). A refusal by any other
     * mailbox, or under another token, does not.
     */
    private fun countRefusal(x: RelayException, mailbox: String, token: String) {
        val v = st.vault
        if (x.code == RelayException.TOKEN_REVOKED && v != null && mailbox == v.mailbox && token == v.token) refusalCount.value++
    }

    /**
     * (VAULT-MESSAGING §8.6) A deposit the relay accepted to [mailbox] ends its quota backoff, and, for the vault's mailbox,
     * the waits of the `hs.resp`s to it ([Awaiting.waitUntilMs]).
     */
    private fun quotaEnded(mailbox: String) {
        quotaBackoff.remove(mailbox)
        if (mailbox == st.vault?.mailbox) awaiting.forEach { it.waitUntilMs = 0L }
    }

    /** A deposit straight to the vault (handshake messages, outside the outbox), its refusal counted as [deliver]'s. */
    private suspend fun depositToVault(v: VaultRecord, payload: ByteArray, resendAfterSent: Boolean = true) {
        checkLive()
        try {
            relayFor(v.relayUrl).deposit(v.mailbox, v.token, payload, resendAfterSent)
            quotaEnded(v.mailbox) // the mailbox takes deposits again
        } catch (x: RelayException) {
            countRefusal(x, v.mailbox, v.token)
            throw x
        }
    }

    /**
     * Removes undelivered messages of [type] from the outbox; returns how many. For a message that must not be
     * delivered late: a `vault.lock` kept by an earlier version of the app (which sent it through the outbox) would
     * otherwise lock the vault at the first flush after the member's next unlock.
     */
    suspend fun dropFromOutbox(type: String): Int = lock.withLock {
        val before = st.outbox.size
        st.outbox.removeAll { it.type == type }
        if (st.outbox.size != before) save()
        before - st.outbox.size
    }

    /**
     * Re-deposits what the outbox still holds (after a restart or a transport failure). [seq]: the stop count when the flush
     * was asked for ([stopCount], taken by the caller before it launches the flush): nothing is deposited after a stop since.
     */
    suspend fun flushOutbox(seq: Long = stopSeq) {
        // The `hs.resp`s whose wait has ended go too (never held by the gate: [SendGate]); not after a stop since.
        lock.withLock { if (!forgotten && seq == stopSeq) resendRespsLocked(afterWait = true) }
        val entries = lock.withLock { st.outbox.toList() }
        for (e in entries) {
            try {
                lock.withLock {
                    if (!st.outbox.contains(e)) return@withLock
                    // The gate (a lock pending) and a stop since this flush was asked for: asked again for each entry, so a
                    // lock or a stop that comes while the flush runs holds what is left.
                    if (!mayDeposit(e, seq)) return@withLock
                    if (e.id in unsaved) save() // written first, sent after; a failed save leaves it for the next flush
                    // hs.confirm's time follows a refusal for good
                    if (e.type == HsTypes.CONFIRM) deliverConfirm(e, seq) else deliver(e, seq)
                }
            } catch (_: IOException) {
                // retried at the next flush
            }
        }
        // What still waits after it is announced again, so its end has a flush of its own ([announceWaitsLocked]).
        lock.withLock { if (!forgotten) announceWaitsLocked(seq) }
    }

    /**
     * Sends a request and waits for its response (§8.1). Without an answer
     * within the request timeout, the same envelope id is re-sent at most
     * twice (§8.6); the vault answers a duplicate from its response cache.
     */
    suspend fun request(
        type: String,
        body: JsonObject = EMPTY,
        timeout: Duration = cfg.requestTimeout,
        /**
         * The inner id, for a request the member retries as the same request (§8.2: the vault answers it from its
         * cache or handles it once; a photo's `message.send`, §10.5.1 "Retry"). A fresh one by default.
         */
        innerId: String? = null,
    ): VaultMessage {
        val id = innerId ?: Ulid.new(now())
        val d = CompletableDeferred<Inner>()
        pending[id] = d
        // Only a request first made now (not one retried under an id it already had) can give the opening its time.
        if (innerId == null) noteOpeningRequest(id)
        try {
            firstRequest(id, type, body, null)
            noteOpeningSent(id)
            repeat(APP_RETRIES + 1) { attempt ->
                withTimeoutOrNull(timeout.toMillis()) { d.await() }?.let { return VaultMessage(it) }
                // No answer: the collection may have ended (the answer would then wait in the mailbox unread).
                ensureCollecting()
                if (attempt < APP_RETRIES) resendRequest(id, type, body, null)
            }
            throw noAnswer(type)
        } finally {
            pending.remove(id)
        }
    }

    /**
     * (ANDROID-PLAN §4 "While pending") A request's re-send ([request], [requestWithId]): only while the gate admits it
     * ([maySend], asked under the device lock). A held one is not sent and the request goes on waiting for an answer to
     * the copy already out, as after a re-send the relay could not take (its id stays in [pending]); no answer by the end of
     * the last wait fails it as before.
     */
    private suspend fun resendRequest(id: String, type: String, body: JsonObject, exp: Instant?) {
        tagged(type) { lock.withLock { if (maySend(type)) sendRequestLocked(id, type, body, exp) } }
    }

    /** A request's first send ([request], [requestWithId]): held by the gate, nothing is sent and it fails ([heldByGate]). */
    private suspend fun firstRequest(id: String, type: String, body: JsonObject, exp: Instant?) {
        tagged(type) {
            lock.withLock {
                if (!maySend(type)) throw heldByGate(type)
                sendRequestLocked(id, type, body, exp)
            }
        }
    }

    /** [request], returning the body of an ok response or throwing [VaultOpException]. */
    suspend fun op(type: String, body: JsonObject = EMPTY, timeout: Duration = cfg.requestTimeout, innerId: String? = null): JsonObject {
        val r = request(type, body, timeout, innerId)
        if (r.inner.status != Inner.STATUS_OK) {
            throw VaultOpException(type, r.inner.error?.code ?: "error", r.inner.error?.message ?: "", r.body.takeIf { it.isNotEmpty() })
        }
        return r.body
    }

    /**
     * [op], returning the ok response's body as its exact bytes (`{}` when empty), for a caller that reads it with the
     * strict parser (`:core:crypto` StrictJson: duplicate members refused, ANDROID-PLAN 0.1.137 AA7 "Fail closed").
     */
    suspend fun opRaw(type: String, body: JsonObject = EMPTY, timeout: Duration = cfg.requestTimeout): ByteArray {
        val r = request(type, body, timeout)
        if (r.inner.status != Inner.STATUS_OK) {
            throw VaultOpException(type, r.inner.error?.code ?: "error", r.inner.error?.message ?: "", r.body.takeIf { it.isNotEmpty() })
        }
        return r.inner.body.takeIf { it.isNotEmpty() } ?: "{}".toByteArray(Charsets.UTF_8)
    }

    // --- receiving ---

    /**
     * Waits for an event of [type] (matching [match]); events that arrived
     * earlier are searched first and the match is taken out of the inbox.
     */
    suspend fun awaitEvent(
        type: String,
        timeout: Duration = Duration.ofSeconds(AWAIT_DEFAULT_S),
        match: (JsonObject) -> Boolean = { true },
    ): VaultMessage = awaitEventOf(setOf(type), timeout, match)

    private suspend fun awaitEventOf(
        types: Set<String>,
        timeout: Duration,
        match: (JsonObject) -> Boolean = { true },
        /** Looked at before each search of the inbox (it moves [inboxVersion]): a failure that ends the wait. */
        abort: () -> Throwable? = { null },
    ): VaultMessage =
        withTimeout(timeout.toMillis()) {
            var found: VaultMessage? = null
            while (found == null) {
                val v = inboxVersion.value
                abort()?.let { throw it }
                found = synchronized(inbox) {
                    val i = inbox.indexOfFirst { it.type in types && match(it.body) }
                    if (i >= 0) inbox.removeAt(i) else null
                }
                if (found == null) inboxVersion.first { it != v }
            }
            found
        }

    /**
     * State events ([HELD_TYPES]) collected while [holdEvents] is in force, oldest first; handed on or given back by
     * [endHold]. Every other event is left on the relay meanwhile ([leaveForLater]).
     */
    private val held = ArrayDeque<VaultMessage>()

    /** How many [holdEvents] are in force (guarded by [inbox]). */
    private var holds = 0

    /** Events left on the relay during the current hold (guarded by [inbox]); for the caller's log. */
    private var leftCount = 0

    /** Whether events are being held back now ([holdEvents]). */
    val holdingEvents: Boolean get() = synchronized(inbox) { holds > 0 }

    /**
     * How many events the last hold to end left on the relay (redelivered after the relay's visibility timeout, and
     * handled then as any event).
     */
    @Volatile
    var leftOnRelay: Int = 0
        private set

    /**
     * Holds back every event the collection brings from now on: none reaches [events] or the inbox until [endHold].
     * Answers to requests ([request], [op]) and the session's own messages (tokens, rekeys, `device.paired`) are handled
     * as always. The vault's state events ([HELD_TYPES], at most [HELD_MAX]) are kept here; every other event (messages,
     * feed items, requests, grants, `sync.event`) is not acked and stays on the relay, unseen, so that it is handled when
     * the relay delivers it again, after the hold, whatever happens to this process. For the app's opening of a vault
     * that is still locked on this phone: the requests sent before the app opens get their answers, nothing else the
     * vault sent is handed on while it is locked here, and nothing is lost.
     */
    fun holdEvents() {
        synchronized(inbox) {
            if (holds == 0) leftCount = 0
            holds++
        }
    }

    /**
     * Whether an event of [type] is left on the relay now: during a hold, every type but the state types, and those too
     * once [HELD_MAX] are held (none is ever evicted).
     */
    private fun leaveForLater(type: String): Boolean = synchronized(inbox) {
        if (holds == 0) return@synchronized false
        val leave = type !in HELD_TYPES || held.size >= HELD_MAX
        if (leave) leftCount++
        leave
    }

    /**
     * Ends one [holdEvents]. When it was the last one: with [deliver], the held state events are handed on in the order
     * they came, ahead of anything collected after them, and nothing is returned; without it, they are handed on to
     * nobody and returned to the caller (which takes the vault's state from them). While another hold is in force,
     * nothing changes and nothing is returned. At most [HELD_MAX] (the events flow's buffer) are held, so none is dropped
     * on its way out.
     */
    suspend fun endHold(deliver: Boolean): List<VaultMessage> = lock.withLock {
        // Under the device's lock, which every collected message is handled under: no message can come between the
        // held ones and those that follow.
        val out = synchronized(inbox) {
            if (holds == 0) return@withLock emptyList()
            holds--
            if (holds > 0) return@withLock emptyList()
            leftOnRelay = leftCount
            val all = held.toList()
            held.clear()
            if (deliver) all.forEach { addToInbox(it) }
            all
        }
        if (!deliver) return@withLock out
        if (out.isNotEmpty()) inboxVersion.value++
        out.forEach { eventFlow.tryEmit(it) }
        emptyList()
    }

    private fun addToInbox(m: VaultMessage) {
        inbox.add(m)
        while (inbox.size > INBOX_MAX) inbox.removeAt(0)
    }

    private fun publish(m: VaultMessage) {
        synchronized(inbox) {
            // During a hold only what [leaveForLater] let through reaches here (and a sealed `vault.enrolled`): kept.
            if (holds > 0) {
                held.addLast(m)
                return
            }
            addToInbox(m)
        }
        inboxVersion.value++
        eventFlow.tryEmit(m)
    }

    /**
     * Processes one collected message. Classification is by sender and recipient kid only (§13.6). A message of a
     * rekey's new epoch that arrived before the rekey's `hs.fin` is neither recorded as seen nor acked
     * ([LeaveUnacked]): the relay delivers it again, and it is opened once `hs.fin` has arrived (§6.3, §8.4).
     */
    internal suspend fun handle(m: RelayMessage) = lock.withLock {
        // Collected before this device was forgotten: nothing of it is kept, and nothing is answered.
        if (forgotten) return@withLock
        val t = now()
        val open = st.transferIn != null
        if (st.seen.containsKey(m.msgId)) return@withLock
        st.seen[m.msgId] = t.toEpochMilli()
        prune(st.seen, t)
        val before = saves
        try {
            handleLocked(m, t, open)
        } catch (e: CancellationException) {
            // Cancelled before a save held its effects: as after a failed one, its redelivery is handled again. Cancelled
            // after it (at a deposit), it stays seen.
            if (saves == before) st.seen.remove(m.msgId)
            throw e
        } catch (e: IOException) {
            // The save of this handling's effects failed: the message is not acked (the collector acks only a handler that
            // returned) and is no longer taken for seen, so its redelivery is handled again, until a save of its effects
            // holds. Without this a redelivered hs.fin would be acked while the file still holds the old epoch.
            st.seen.remove(m.msgId)
            throw e
        } finally {
            // What the handling queued (hs.confirm, device.features) goes now, but only once a save holds it: after a failed
            // save it waits in memory for the next one that succeeds ([unsaved]).
            deliverQueued()
        }
    }

    private suspend fun handleLocked(m: RelayMessage, t: Instant, open: Boolean) {
        try {
            process(m, t)
        } catch (e: CryptoException.Early) {
            st.seen.remove(m.msgId)
            save()
            throw LeaveUnacked(e.message ?: "early").apply { initCause(e) }
        } catch (e: ForRedelivery) {
            // An event during a hold ([holdEvents]), or a message under an epoch the clock alone hides: neither seen nor
            // acked, so the relay delivers it again.
            st.seen.remove(m.msgId)
            save()
            throw LeaveUnacked(e.why).apply { initCause(e) }
        } catch (_: CryptoException) {
            // dropped (§13.6: a message that does not verify changes nothing)
        } catch (_: AttestationException) {
            // dropped
        } catch (_: TokenException) {
            // dropped
        } catch (_: IOException) {
            // A reply to the vault that the relay refused or could not take (a token refresh, a rekey's answer, a
            // handshake's fin). The message itself was handled; it is acked and never handled again. A refusal with
            // `token_revoked` is counted ([vaultRefusals]); a retryable one of an outbox deposit stays there. Letting it out
            // would end the collector, and without the ack the same message would fail again at every start, so the
            // device.unlinked queued behind it would never be read.
        }
        // (0.88.1) hs.confirm again 12 days after the last one while the current epoch is unconfirmed: checked after each
        // handled message (and at each collection start, [start]).
        if (!forgotten) tickConfirmLocked(t, save = false)?.let { afterHandle.add(it) }
        // Keys past their life (a kept confirmed epoch after 48 days, a released one after 16) leave memory and the file now,
        // not at the next rekey: the save below writes the keyring without them. Judged against the vault's time ([pruneTime]).
        pruneKeys(t)
        // A drop by the message (a rejection, [dropPairing]) is saved as every drop is ([saveDropOrStop]); what it left
        // goes now, under the same lock.
        if (open && st.transferIn == null) saveDropOrStop() else save()
        settleDroppedTransfer()
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private suspend fun process(m: RelayMessage, t: Instant) {
        val sender = m.senderKey() ?: return
        val raw = m.payload()
        val env = Envelope.parse(raw)
        if (env.mode == Mode.SEALED) {
            when {
                env.recipientKid == secrets.kem.publicKey.kid -> handleEnrolled(env, sender, t)
                ini != null && env.recipientKid == ini!!.ephKid -> handleResp(raw, sender, t)
            }
            return
        }
        val v = st.vault ?: return
        if (!Ed25519.equalPublic(sender, Base64s.decodeStd(v.relayPk))) return // §6.3: only the vault's relay key sends to a device
        // Opened against the same time keys are destroyed by ([pruneTime]): a wall clock ahead does
        // not hide a retained epoch the vault's time still keeps. Before the vault's time is known in this process, a
        // message under a retained epoch hidden by this phone's clock alone shows the vault's time itself ([openHidden]). The
        // keys' clock is the newest stamp seen: a stale message the relay delivers first (up to 16 days old) holds it back
        // until a fresher one arrives, so keys are then kept longer, never destroyed earlier.
        val keyTime = pruneTime(t)
        val opened = try {
            keyring.open(env, keyTime ?: t)
        } catch (_: CryptoException) {
            null
        } ?: if (keyTime == null && keyring.hiddenAt(env.recipientKid, t)) openHidden(env, t) else null
        if (opened == null) {
            pruneAwaiting(t)
            val r = awaiting.firstOrNull { it.resp.kids.first == env.recipientKid && it.resp.kids.second == env.senderKid } ?: return
            // CryptoException.Early: a message of the new epoch ahead of its hs.fin (handle leaves it for redelivery).
            val fr = r.resp.handleFin(raw, sender, t)
            noteKeyTime(fr.inner.ts) // its ts passed checkTime; the keys' clock only
            // §6.3.1 "Responder": activated at the verified hs.fin; hs.confirm and device.features queued in the same write.
            activateRekeyLocked(fr.epoch, t)
            heard()
            awaiting.remove(r)
            queueConfirmedLocked(t)
            return
        }
        val (inner, ep) = opened
        refusalCount.value = 0 // the vault spoke to this device under its session
        // §6.3.1: any message but hs.fin tells which epoch the vault uses (a redelivered hs.fin of an active epoch opens here,
        // and confirms nothing: the initiator may abandon an epoch right after its hs.fin).
        if (inner.type != HsTypes.FIN) noteConfirmedLocked(ep, t, inner.ts)
        if (inner.type == TYPE_HS_INIT) {
            handleRekey(raw, ep, sender, t, inner)
            return
        }
        // Not a request, so never answered; a device starts no rekey, so one from the vault confirms nothing here (§6.3.1).
        if (inner.type == HsTypes.CONFIRM) return
        // (Fable N1) A redelivered hs.fin of the active epoch: its handshake is done; it is not an event.
        if (inner.type == HsTypes.FIN) return
        try {
            inner.checkTime(t, inner.exp == null)
        } catch (e: CryptoException.Time) {
            // Dropped, as any message that fails a check; but said, so that a phone whose clock is wrong can be
            // told why it never rings (an offer lives 45 s).
            timeDrops.tryEmit(inner.type)
            throw e
        }
        noteVaultTime(inner.ts)
        if (st.seenInner.containsKey(inner.id)) return
        // During a hold, an event (not an answer, not the session's own messages) is left on the relay: nothing of it is
        // recorded, so it is handled in full when it comes again.
        if (inner.re == null && inner.type !in SESSION_TYPES && leaveForLater(inner.type)) throw LeftForLater()
        // Past its time check, the dedupe and the hold: a redelivered message, or one left for later, is not told.
        heard()
        // Kept from the later of this phone's time and the message's own (checked) ts: a clock behind when it was handled does
        // not let the mark go while the message would still pass its time check ([prune]).
        st.seenInner[inner.id] = maxOf(t, inner.ts).toEpochMilli()
        prune(st.seenInner, t)
        when (inner.type) {
            // §10.3 (0.10.3, 0.10.4): every device.paired carries the device's standing token (after enrollment
            // or recovery a fresh one); it replaces the token of hs.resp before maintain() looks at it.
            // §6.7.1: a transfer's answer without a valid user_guid is a failed transfer, not handed on as an event either.
            "device.paired" -> if (!devicePairedLocked(inner.body)) return
            // §6.7 (0.10.5): only a device still waiting for device.paired acts on it; a paired one drops it.
            TYPE_PAIR_REJECTED -> if (pairedState.value) return else dropPairing()
            "relay.token.issued" -> storeVaultToken(VaultJson.parseObject(inner.body))
            "relay.token.refresh" -> if (inner.re == null) {
                answerRefreshLocked(inner)
            } else {
                storeVaultToken(VaultJson.parseObject(inner.body))
            }
            "identity.rotate" -> followRotation(inner.body, inner.ts)
        }
        val re = inner.re
        // (0.44.0, §11.14.9) An answer to a credential operation settles it, also one that comes after its wait ended.
        if (re != null) noteAnswerTime(inner.ts)
        if (re != null && st.unsettled.remove(re) != null) save()
        if (re != null) {
            if (inner.status != Inner.STATUS_OK && inner.error?.code == CODE_OWNER_CHECK_REQUIRED) {
                ownerCheckRefusals.tryEmit(OwnerCheckRefusal(inner.type, inner.ts))
            }
            // Past the dedupe above, and only while its request still waits for it ([noteOpeningAnswer]).
            pending[re]?.let { w ->
                noteOpeningAnswer(re, inner.ts)
                w.complete(inner)
            }
        } else {
            publish(VaultMessage(inner))
        }
        maintain(t)
        resendRespsLocked()
    }

    /**
     * Answers the vault's `relay.token.refresh` [inner] with a fresh standing token (§7.2). (ANDROID-PLAN §4 "While pending")
     * While the gate holds the answers, only the newest waits: its token is the latest minted, and the older ones would all
     * go at once when the gate opens. They go only once the new one is queued (a failure to queue it leaves them); the
     * handling's save writes the removal.
     */
    private suspend fun answerRefreshLocked(inner: Inner) {
        val tok = mintForVault()
        val older = if (sendGate.admits(TYPE_TOKEN_REFRESH)) {
            emptyList()
        } else {
            st.outbox.filter { it.type == TYPE_TOKEN_REFRESH && it.re != null }
        }
        sendLocked(null, inner.type, standing(tok), inner.id, Inner.STATUS_OK, null)
        if (older.isNotEmpty()) st.outbox.removeAll { e -> older.any { it === e } }
    }

    /**
     * A message under a retained epoch that only this phone's clock hides, before the vault's time is known in this process:
     * opened with that epoch's key whatever its life, its own authenticated `ts` (within the time window this phone's clock
     * allows it, [Inner.checkTime]) is noted as the keys' clock ([noteKeyTime]), and the message is judged again by that
     * time. So a phone whose clock stays ahead is not left waiting for a message from the vault under another epoch: the
     * vault may send nothing else. A time this phone's clock would refuse: left for redelivery ([HiddenEpoch]). Still hidden
     * by its own time (the key is past its life): left for redelivery too, which then finds the keys' clock known, and the
     * key destroyed, and drops it as any message under a key past its life.
     *
     * This cannot tell a clock ahead from a right clock and a key really past its life that no vault time in this process
     * has destroyed yet: a message stamped before that life ended is then taken if it comes first, as it would have been
     * before the end, and dropped if it comes after any message that shows the vault's time.
     */
    private fun openHidden(env: Envelope, t: Instant): Pair<Inner, Epoch>? {
        // An envelope that does not open under that epoch's key is dropped, as any that does not open.
        val any = try {
            keyring.open(env, Instant.EPOCH)
        } catch (_: CryptoException) {
            return null
        }
        // Only a message this phone's clock would take: one it would drop for its time (the clock that far ahead) waits.
        try {
            any.first.checkTime(t, any.first.exp == null)
        } catch (_: CryptoException.Time) {
            throw HiddenEpoch()
        }
        noteKeyTime(any.first.ts)
        val at = pruneTime(t) ?: throw HiddenEpoch()
        // Judged again by the keys' clock: the epoch is looked up, the envelope not opened again.
        if (keyring.find(any.second.id, at) == null) throw HiddenEpoch()
        return any
    }

    /** A message neither seen nor acked: the relay delivers it again ([handleLocked]). */
    private open class ForRedelivery(val why: String) : Exception(why)

    /** An event left on the relay during a hold ([leaveForLater]): delivered again after the hold. */
    private class LeftForLater : ForRedelivery("held")

    /**
     * A message under a retained epoch that only this phone's clock hides, and that does not show the vault's time
     * itself ([openHidden]): delivered again, once the clock is back or the vault's time is known.
     */
    private class HiddenEpoch : ForRedelivery("hidden")

    /**
     * `device.pair.rejected` (§6.7, 0.10.5): stop waiting, drop the handshake's epoch
     * and the request token of its `hs.resp`. Nothing is sent back (the vault has
     * denylisted that token); a redelivery finds no epoch to open it and is dropped.
     *
     * **Every device-level drop of a transfer to this phone passes here** (a rejection, [abandonTransfer]: the confirmed
     * cancel, the 60-second wait for `hs.resp`, the DROP at start, the settlement's drop and the dead mailbox's; a scan
     * that replaces a pending transfer; and any later drop, such as the vault's end of a transfer). So this is where the
     * transfer's keys are marked to go: an unpaired transfer leaves [DeviceState.droppedTransfer], naming its attested key,
     * for the app to delete with the epoch-1 secret's phone key. A caller MUST then [save] and call
     * [settleDroppedTransfer] under the same lock ([dropTransferLocked] does both; [handle] does both after a message); a
     * caller that forgets still leaves the record, which the next handled message or the next scan settles.
     */
    private fun dropPairing() {
        noteDroppedTransfer()
        sasState.value = null
        st.transferIn = null
        ini?.abort()
        ini = null
        awaiting.forEach { it.resp.abort() }
        awaiting.clear()
        keyring.destroy()
        keyring = Keyring()
        st.vault?.let {
            it.token = ""
            it.tokenExpMs = 0
            it.confirmed = null
            it.confirmAtMs = null
        }
        // Belt and braces: any later confirmed epoch comes with a new pairing, whose [handleResp] resets it too.
        reconfirmedAt = null
    }

    /**
     * At start, before anything can scan (the app calls it once its device is loaded): a dropped transfer's record that
     * is still there runs again ([settleDroppedTransfer]: its delete failed, or the process died between the drop's save
     * and the delete). Then the sweep: a device with no device id and no transfer record holds no transfer that a phone
     * key of epoch 1 for "" could belong to, so the app is asked to delete such a key ([DeviceConfig.transferDropped] with
     * no attested key; the app touches only a ("", 1) record, or ("", 0)). Under [lock], as every drop.
     *
     * Note for a rebase on the transfer outcome (`device.transfer.ended`'s tombstone): "no transfer record" there is "no
     * LIVE transfer" (`liveTransferIn() == null`).
     */
    suspend fun settleTransferKeysAtStart(sweep: Boolean = true) = lock.withLock {
        if (forgotten) return@withLock
        settleDroppedTransfer()
        // [sweep] false: the phone holds a vault (the review of #334, Fable M2): the ("", 1) key may be its only unlock key,
        // and this device-local look cannot tell; only a recorded drop is settled then.
        if (sweep && st.deviceId == null && st.transferIn == null && st.droppedTransfer == null) {
            st.droppedTransfer = DroppedTransferRecord()
            settleDroppedTransfer()
            st.droppedTransfer = null // a sweep that did not hold is not kept: it runs again at the next start
        }
    }

    /** Tests: the confirmed epoch's id ([VaultRecord.confirmed]) and the time of the last `hs.confirm`, in memory. */
    internal val confirmState: Pair<String?, Long?> get() = st.vault?.let { it.confirmed to it.confirmAtMs } ?: (null to null)

    /** Tests: sets the confirmed epoch and the time of the last `hs.confirm` in memory (a state left from before). */
    internal fun setConfirmState(confirmed: String?, atMs: Long?) {
        st.vault?.confirmed = confirmed
        st.vault?.confirmAtMs = atMs
    }

    /** Tests: the current or retained epoch [id] while its receive key is kept at [at], and the current one's id. */
    internal fun keptEpoch(id: ByteArray, at: Instant): Epoch? = keyring.find(id, at)

    internal val currentEpochId: ByteArray? get() = keyring.current()?.id

    /** Tests: the outbox in memory. */
    internal val outboxEntries: List<OutboxEntry> get() = st.outbox.toList()

    /** Tests: the vault's token as held, and taken away (a device that has none to deposit with). */
    internal val vaultToken: String? get() = st.vault?.token

    internal fun dropVaultToken() {
        st.vault?.token = ""
        st.vault?.tokenExpMs = 0
    }

    /** Tests: a dropped transfer's keys are still to be deleted ([DeviceState.droppedTransfer]), as saved. */
    internal val droppedTransferPending: Boolean get() = st.droppedTransfer != null

    /** [dropPairing]'s record of an unpaired transfer's keys to delete, added to any not deleted yet. */
    private fun noteDroppedTransfer() {
        val tr = st.transferIn ?: return
        if (st.deviceId != null || tr.paired) return
        val keys = (st.droppedTransfer?.attestKeys.orEmpty() + listOfNotNull(tr.attestKey)).distinct()
        st.droppedTransfer = DroppedTransferRecord(keys)
    }

    /**
     * Drops the marks of [m] (the relay's message ids, the vault's inner ids) older than [SEEN_RETENTION], judged by the time
     * keys are destroyed by ([pruneTime]), not this phone's clock alone: a clock set far ahead and then back forgets no
     * mark early, so a message handled before (an `hs.init` answered before) is not handled again once the clock is back
     * and its own time passes again. Nothing goes before the vault's time is known in this process. An inner id's mark is
     * written at the later of this phone's time and the message's own ts, so it goes only once that ts is older than a
     * durable message's time check allows (a clock behind when it was handled does not shorten it; one ahead keeps it that
     * much longer). A relay msg id's mark has no ts: a message the vault deposits again has a new one anyway.
     */
    private fun prune(m: MutableMap<String, Long>, t: Instant) {
        val at = pruneTime(t) ?: return
        val cutoff = at.minus(SEEN_RETENTION).toEpochMilli()
        m.entries.removeAll { it.value < cutoff }
    }

    private fun handleEnrolled(env: Envelope, sender: ByteArray, t: Instant) {
        val (padded, _) = Envelope.openSealed(env, secrets.kem)
        val inner = Inner.decode(padded, Mode.SEALED)
        if (inner.type != "vault.enrolled") return
        val o = StrictJson.parseObject(inner.body)
        val bundle = o.base64("vault_bundle")
        val bo = StrictJson.parseObject(bundle)
        if (bo.uint("v", 1, 1) != 1L || bo.uint("suite", 2, 2) != 2L) return
        val pr = Principal.parse(bo)
        if (!Ed25519.equalPublic(sender, pr.relay.pk())) return
        if (!checkEnrolledAttestation(o.optString("attestation"), bundle, t)) return
        val vid = o.string("vault_id")
        // An enrolment that names no vault is refused whole: nothing of it is taken (no half-accepted vault).
        if (vid.isEmpty()) return
        val tok = o.string("token")
        setVault(pr)
        val exp = heldFromVault(tok)
        if (exp == null) {
            st.vault = null
            return
        }
        st.vault!!.token = tok
        st.vault!!.tokenExpMs = exp.toEpochMilli()
        st.vaultId = vid
        val a = alt()
        if (a.enrollNonce != null) setAlt(AltRequests.applyEnrolled(a, o.optUint("state_seq", 0, StrictJson.MAX_SAFE_INTEGER)))
        publish(VaultMessage(inner))
    }

    /** §11.3: nonce = the app's, user_data over the vault bundle, the PCRs the request was sealed to, fresh. */
    private fun checkEnrolledAttestation(attestationB64: String?, bundle: ByteArray, t: Instant): Boolean {
        val trust = cfg.trust ?: return true
        val a = alt()
        val nonce = a.enrollNonce ?: return false
        if (attestationB64 == null || a.enrollPcrs.length != PCR_HEX * 3) return false
        val doc = Base64s.decodeStd(attestationB64)
        val p = a.enrollPcrs
        val ms = Measurements(p.substring(0, PCR_HEX), p.substring(PCR_HEX, 2 * PCR_HEX), p.substring(2 * PCR_HEX))
        return try {
            EnclaveVerifier(NitroVerifier(trust.nitroRoots)).verifyEnrolled(doc, bundle, nonce, ms, t)
            true
        } catch (_: AttestationException) {
            false
        }
    }

    private suspend fun handleResp(raw: ByteArray, sender: ByteArray, t: Instant) {
        val i = ini ?: return
        val res = try {
            i.handleResp(raw, sender, t)
        } catch (e: CryptoException.Used) {
            ini = null
            throw e
        }
        ini = null
        noteKeyTime(res.inner.ts) // its ts passed checkTime; the keys' clock only
        val v = requireVault()
        res.resp.token?.let { tok ->
            heldFromVault(tok)?.let { exp ->
                v.token = tok
                v.tokenExpMs = exp.toEpochMilli()
            }
        }
        if (res.epoch.suite > v.suite) v.suite = res.epoch.suite
        // A new pairing (enrollment, transfer, recovery) starts with its own epoch confirmed (§6.3.1), as [dropPairing]: a
        // kept confirmed epoch of the pairing before loses its rk and keeps its receive key 16 days, as any previous epoch.
        v.confirmed?.let { c -> runCatching { Base64s.decodeStd(c) }.getOrNull() }
            ?.let { keyring.release(it, releaseUntil(t, res.inner.ts)) }
        v.confirmed = null
        v.confirmAtMs = null
        reconfirmedAt = null
        keyring.activate(res.epoch, keyBase(t), pruneTime(t))
        // (A6 audit N1) The SAS of a transfer to this phone is stored with the session before hs.fin goes out: a transfer
        // whose hs.fin may have reached the vault always has it, and is shown again (and resumed) after a restart.
        st.transferIn?.let { tr -> if (res.sas != null) st.transferIn = tr.copy(sas = res.sas) }
        save()
        depositToVault(v, res.fin)
        res.sas?.let { sasState.value = it }
    }

    /**
     * Answers a vault-initiated rekey (§6.5). The responder is persisted before `hs.resp` goes out (as the vault
     * persists before it deposits, §8.3): the vault switches to the new epoch on `hs.resp`, so a restart that lost
     * it would leave this device unable to read anything the vault sends from then on.
     */
    private suspend fun handleRekey(raw: ByteArray, ep: Epoch, sender: ByteArray, t: Instant, init: Inner) {
        val initId = init.id
        val ts = init.ts
        // An hs.init answered before: the vault deposited it again (a new msg_id, §6.5; the relay's own
        // redelivery of the same msg_id is dropped by `seen`, saved with the responder). §6.5: acked and dropped, never a
        // second responder. Only while its hs.resp may not have reached the relay is that hs.resp deposited again, the same
        // bytes (§6.3), and only once a save holds its responder (§8.3). [resendRespsLocked] does the same by itself. The
        // mark is keyed on the inner id: it is inside the epoch's AEAD, and a vault that deposits the hs.init again sends the
        // same bytes, so the same inner id (and th1).
        pruneAwaiting(t)
        if (st.seenInner.containsKey(initId)) {
            val a = awaiting.firstOrNull { it.initId == initId } ?: return
            val again = a.respBytes ?: return
            // During its quota wait it is not sent at once either: the wait's end sends it ([resendRespsLocked]).
            if (respHeld(a)) return
            if (a in unsavedAwaiting) save()
            depositResp(requireVault(), a, again)
            return
        }
        // §6.3.1: a rekey under the confirmed epoch while it is not current is accepted as if it were current.
        if (keyring.current() !== ep && !isConfirmedLocked(ep)) {
            // (§3.4.1 rule C) Not answered, but a second successor that arrives under such an epoch is still seen.
            val links = HsInit.parse(init.body).rotations
            st.vault?.let { keepJudged(it, judge(it, links, follow = false), t) }
            return
        }
        val pi = try {
            PendingInit.openRekey(raw, ep, t)
        } catch (e: CryptoException.Format) {
            // The vault's own (it opened under the session), but not one this device can read, its links maybe: it can't be
            // answered, so the day after which the member is told starts.
            st.vault?.let { noteRekeyRefusedLocked(it, t) }
            throw e
        }
        noteKeyTime(pi.inner.ts) // its ts passed checkTime; the keys' clock only
        heard() // a new rekey from the vault, past its dedupe and its time check
        val v = requireVault()
        val links = pi.body.rotations
        val judged = judge(v, links)
        val (resp, env) = try {
            judged.refusal?.let { throw it }
            pi.respond(
                ResponderConfig(
                    identity = secrets.identity, policy = Policy.VAULT_TO_DEVICE, pinnedSuite = v.suite, collectSender = sender,
                    recordRelayKey = Base64s.decodeStd(v.relayPk), knownInitiatorIk = Base64s.decodeStd(v.ik),
                    followedLinks = followedLinks(v), now = t, features = DeviceFeatures.ALL,
                ),
            )
        } catch (e: CryptoException) {
            rekeyRefused(v, pi, judged, t)
            throw e
        }
        // (§3.4.1 "A device or agent and its vault's links") The links are followed at the answer, in the write that stores it.
        follow(v, judged, ts)
        val a = awaitFin(v, resp, t, initId, env)
        // Answered: written with the responder, before hs.resp goes out, so that a redelivery after a restart is known. Kept
        // from the later of this phone's time and the hs.init's ts, so that it outlives the hs.init's own window.
        st.seenInner[initId] = maxOf(t, ts).toEpochMilli()
        prune(st.seenInner, t)
        save()
        if (a != null) depositResp(v, a, env)
    }

    /**
     * The answer [resp], to deposit as [env], waits for its `hs.fin`. (§6.3.1 rule J) Null without a valid token of the
     * vault's: no answer can be deposited then, so it ends here with no attempt, and what its links moved stays; the vault's
     * rekey runs out and it starts another. The token is judged by the vault's time, which the `hs.init` has just shown
     * ([keyClock]), so that a phone whose clock is ahead still answers.
     */
    private fun awaitFin(v: VaultRecord, resp: Responder, t: Instant, initId: String, env: ByteArray): Awaiting? {
        val vaultTime = synchronized(vaultClockLock) { keyClock() } ?: t
        if (v.tokenExpMs <= vaultTime.toEpochMilli()) {
            resp.abort()
            return null
        }
        val a = Awaiting(resp, t.toEpochMilli(), initId, env)
        awaiting.add(a)
        unsavedAwaiting.add(a)
        pruneAwaiting(t)
        v.refusedProved = false // its hs.fin may come: read the mailbox again before saying that nothing settles the keys
        return a
    }

    /**
     * Deposits [a]'s `hs.resp` [bytes], in one attempt the client does not send again after it went out (so a refusal is the
     * relay's word on that one attempt). Accepted: the bytes are no longer kept (a later redelivery of its `hs.init` is
     * dropped). Otherwise (a lost answer, a retryable error) it may have arrived: the responder stays for its `hs.fin`,
     * expires if none comes, and keeps the bytes for a redelivery.
     *
     * Refused for good: [respRefused] (the responder ends unless an earlier copy may have arrived). A responder restored
     * with its bytes kept counts as one that may have (a stop between the save and the deposit, or after a lost answer):
     * its refusal leaves the responder until [HANDSHAKE_TTL], the intended trade-off.
     */
    private suspend fun depositResp(v: VaultRecord, a: Awaiting, bytes: ByteArray) {
        // Counted as possibly arrived from before the request goes out, and put back only on a definite answer: any other
        // end of the attempt (a cancellation while it is in flight among them) leaves it possibly arrived.
        val before = a.mayHaveArrived
        a.mayHaveArrived = true
        a.waited = false
        try {
            depositToVault(v, bytes, resendAfterSent = false)
            a.respBytes = null
            a.unanswered = 0
        } catch (e: RelayException) {
            when {
                // Not a refusal of this hs.resp: the mailbox (a device's token has no quota, §7.1) is full. It waits, then goes
                // again, the same bytes (never at every message: [respHeld]). Matched before the refusal below: the relay client
                // counts `quota_exceeded` as not retryable, and it must not end the responder whose bytes are kept. Nothing of
                // it was stored, so it says nothing of whether an earlier copy arrived.
                e.code == RelayException.QUOTA_EXCEEDED -> {
                    a.mayHaveArrived = before
                    if (e.quota == RelayException.QUOTA_TOKEN) a.spentToken = v.token
                    respWait(a)
                }
                !e.retryable -> {
                    a.mayHaveArrived = before
                    respRefused(a)
                }
                else -> respUnanswered(a)
            }
            throw e
        } catch (e: IOException) {
            respUnanswered(a)
            throw e
        }
    }

    /**
     * Re-deposits, by itself, every `hs.resp` whose deposit may not have reached
     * the relay ([Awaiting.respBytes] kept: a retryable failure or a lost answer, a stop before the deposit), the same bytes,
     * as an outbox would: at each collection start and after each handled message. Never before a save holds the responder
     * (§8.3); a failure leaves it for the next time. Under [lock].
     */
    private suspend fun resendRespsLocked(afterWait: Boolean = false) {
        // Nothing past HANDSHAKE_TTL goes again. With no inbound traffic and no collection start nothing is re-sent: the
        // vault then sends nothing either, and its own rekey ends at its bound, as one this device never answered.
        pruneAwaiting(now())
        val due = awaiting.filter { it.respBytes != null && !respHeld(it) && (!afterWait || it.waited) }
        if (due.isEmpty()) return
        val v = st.vault ?: return
        if (due.any { it in unsavedAwaiting }) {
            try {
                save()
            } catch (_: IOException) {
                return // not held by a save: nothing goes out
            }
        }
        var changed = false
        for (a in due) changed = resendOne(v, a) || changed
        if (!changed) return
        try {
            save()
        } catch (_: IOException) {
            // in memory; the next save writes it
        }
    }

    /** One re-send for [resendRespsLocked]: true when its state changed (accepted, or refused for good). */
    private suspend fun resendOne(v: VaultRecord, a: Awaiting): Boolean {
        val bytes = a.respBytes ?: return false
        return try {
            depositResp(v, a, bytes)
            true // accepted: its bytes are no longer kept
        } catch (e: RelayException) {
            !e.retryable && e.code != RelayException.QUOTA_EXCEEDED // refused for good; else tried again later
        } catch (_: IOException) {
            false // tried again at the next collection start or handled message
        }
    }

    /**
     * [a]'s re-send waits, doubling up to [QUOTA_BACKOFF_MAX]. The wait is announced with the mailboxes' quota backoffs
     * ([announceWaitsLocked]), so the owner's flush at its end ([flushOutbox]) sends it, not the next message an hour later.
     */
    private fun respWait(a: Awaiting) {
        a.waitBackoffMs = (a.waitBackoffMs * 2).coerceIn(QUOTA_BACKOFF_MIN.toMillis(), QUOTA_BACKOFF_MAX.toMillis())
        a.waitUntilMs = cfg.elapsedMs() + a.waitBackoffMs
        a.waited = true
        announceWaitsLocked()
    }

    /**
     * Announces on [quotaBackoffSet] what is left of the soonest wait still running: a mailbox's quota backoff or an
     * `hs.resp`'s wait. The owner keeps one flush, for the last length announced, so the soonest is announced, and
     * [flushOutbox] announces again what is left after it: no wait's end is left without a flush. Under [lock].
     */
    private fun announceWaitsLocked(seq: Long? = null) = synchronized(this) {
        val now = cfg.elapsedMs()
        val ends = quotaBackoff.values.map { it.first } + awaiting.map { it.waitUntilMs }
        ends.filter { it > now }.minOrNull()?.let { end ->
            // The stop count as [quotaRefused] takes it: a flush's [seq] after a stop with no start since, else the current one.
            if (end != announcedEndMs) announceEnd(end, if (seq != null && seq != stopSeq && collector == null) seq else stopSeq)
        }
    }

    /** The end (elapsed clock) last announced on [quotaBackoffSet]: the one the owner's flush is set for. */
    @Volatile
    private var announcedEndMs = 0L

    private fun announceEnd(end: Long, at: Long) {
        announcedEndMs = end
        quotaBackoffs.tryEmit(QuotaBackoff((end - cfg.elapsedMs()).coerceAtLeast(0), at))
    }

    /**
     * No definite answer: it may have arrived. After the first such attempt it goes again at the next collection start or
     * handled message; from the second in a row it waits.
     */
    private fun respUnanswered(a: Awaiting) {
        a.mayHaveArrived = true
        if (++a.unanswered >= 2) respWait(a)
    }

    /** Whether [a]'s re-send waits now: its wait runs, or the token a `quota: token` refusal spent is still the one held. */
    private fun respHeld(a: Awaiting): Boolean =
        cfg.elapsedMs() < a.waitUntilMs || (a.spentToken != null && a.spentToken == st.vault?.token)

    /**
     * [depositResp]'s refusal for good. When no earlier copy may have reached the relay ([Awaiting.mayHaveArrived]: only
     * refusals and quota answers before, whose outcome is known) the vault never saw this `hs.resp`: the responder and its
     * mark end, so the `hs.init` may be answered afresh (not a second `hs.resp`). Otherwise the vault may hold that copy:
     * the responder and the mark stay, and only the re-sending stops (no second, different `hs.resp`; at worst the
     * responder waits out [HANDSHAKE_TTL]).
     */
    private fun respRefused(a: Awaiting) {
        if (a.mayHaveArrived) {
            a.respBytes = null
            return
        }
        awaiting.remove(a)
        a.resp.abort()
        a.initId?.let { st.seenInner.remove(it) }
    }

    private fun storeVaultToken(o: JsonObject) {
        val tok = VaultJson.str(o, "token") ?: return
        val kind = VaultJson.str(o, "kind")
        if (kind != null && kind != "standing") return
        val v = st.vault ?: return
        val exp = heldFromVault(tok) ?: return
        if (exp.toEpochMilli() > v.tokenExpMs) {
            v.token = tok
            v.tokenExpMs = exp.toEpochMilli()
        }
    }

    private fun followRotation(body: ByteArray, ts: Instant) {
        val o = StrictJson.parseObject(body)
        val r = Rotation.parse(o.obj("rotation"))
        // (§3.4.1 S8) `rotations`: every link since the signer of the epoch it travels in, `rotation` the last of them, so an
        // earlier `identity.rotate` that was lost leaves no gap.
        val links = o.optArray("rotations")?.also { if (it.size > Rotation.MAX_LINKS) throw CryptoException.Format("rotations") }
            ?.map { Rotation.parse(it.asObject()) }?.takeIf { it.isNotEmpty() } ?: listOf(r)
        if (links.last().marshal() != r.marshal()) throw CryptoException.Format("rotations")
        val v = st.vault ?: return
        val judged = judge(v, links)
        judged.refusal?.let {
            keepJudged(v, judged, now())
            throw it
        }
        follow(v, judged, ts)
    }

    private fun followedLinks(v: VaultRecord): List<Rotation> = parsed(v.links)

    private fun parsed(links: List<String>): List<Rotation> = links.map { Rotation.parse(StrictJson.parseObject(it)) }

    private fun judge(v: VaultRecord, links: List<Rotation>, follow: Boolean = true): Rotation.Judged =
        Rotation.judge(Base64s.decodeStd(v.ik), followedLinks(v), parsed(v.seenLinks), links, follow)

    /** Keeps what rule C found (§3.4.1), in memory: the links seen, and a conflict not said before, whose first time stays. */
    private fun keepJudged(v: VaultRecord, judged: Rotation.Judged, t: Instant) {
        v.seenLinks = judged.seen.map { it.marshal() }
        val new = judged.conflicts.map { Base64s.encodeStd(it.oldIk()) + "|" + Base64s.encodeStd(it.newIk()) } - v.conflictsSaid.toSet()
        if (new.isNotEmpty()) {
            v.conflictsSaid = (v.conflictsSaid + new.distinct()).takeLast(Rotation.MAX_SEEN)
            if (v.conflictMs == null) v.conflictMs = t.toEpochMilli()
        }
        noteKeysLocked()
    }

    /**
     * Follows the vault's links [judged] (none refused), in memory: the caller's save holds them with what brought them, a
     * message with [ts]. (§3.4.1 "A device or agent and its vault's links") Every answer awaiting `hs.fin` that pins another
     * `ik` ends in the same write, its `hs.resp` not yet deposited with it: an old copy of the vault could otherwise finish
     * one and take this device to its own epoch.
     */
    private fun follow(v: VaultRecord, judged: Rotation.Judged, ts: Instant) {
        keepJudged(v, judged, now())
        val last = judged.follow.lastOrNull() ?: return
        val ik = last.newIk()
        v.ik = Base64s.encodeStd(ik)
        v.kem = Base64s.encodeStd(last.newKem.bytes())
        v.links += judged.follow.map { it.marshal() }
        // The new link of the replacement asked from this phone: no copy with an older key can sign one from the key this phone
        // holds. A link seen, or in a message made, before the request says nothing of it.
        v.conflictAsked?.let { asked ->
            val new = judged.follow.any { it.marshal() !in asked.seen }
            if (new && ts.toEpochMilli() >= asked.atMs - ASKED_MARGIN_MS) endAskedConflict(v)
        }
        noteKeysLocked()
        v.movedTsMs = ts.toEpochMilli()
        val old = awaiting.filterNot { it.resp.pins(ik) }
        old.forEach { it.resp.abort() }
        awaiting.removeAll(old.toSet())
        unsavedAwaiting.removeAll(old.toSet())
    }

    /**
     * A rekey that was refused: nothing of it is followed. What rule C found in its links stays recorded, and a refusal for
     * the vault's identity or its links starts the day after which the member is told ([VaultKeys.UNCONFIRMED]). A late
     * `hs.init` under a key the vault left, made before the message that moved the keys and leading nowhere new, doesn't.
     */
    private fun rekeyRefused(v: VaultRecord, pi: PendingInit, judged: Rotation.Judged, t: Instant) {
        val links = pi.body.rotations
        keepJudged(v, if (judged.refusal == null) judge(v, links, follow = false) else judged, t)
        val ik = Base64s.decodeStd(v.ik)
        val from = pi.body.from.ik()
        val last = judged.follow.lastOrNull()
        val sameIk = Ed25519.equalPublic(last?.newIk() ?: ik, from)
        // (§3.4) The KEM key is compared only when there are links.
        val sameKem = links.isEmpty() ||
            (last?.newKem?.bytes() ?: Base64s.decodeStd(v.kem)).contentEquals(pi.body.from.kem.bytes())
        if (judged.refusal == null && sameIk && sameKem) return // not refused for its identity
        val left = followedLinks(v).any { Ed25519.equalPublic(it.oldIk(), from) }
        val before = v.movedTsMs?.let { pi.inner.ts.toEpochMilli() <= it } == true
        if (judged.refusal == null && judged.follow.isEmpty() && left && before) return
        noteRekeyRefusedLocked(v, t)
    }

    /** A rekey was refused for the vault's keys at [t]: the first such time stays, and a clock set back moves it back. */
    private fun noteRekeyRefusedLocked(v: VaultRecord, t: Instant) {
        v.refusedSinceMs = minOf(v.refusedSinceMs ?: Long.MAX_VALUE, (pruneTime(t) ?: t).toEpochMilli())
        noteKeysLocked()
    }

    /**
     * Announces [vaultKeys] from the record: under [lock]. Not [VaultKeys.UNCONFIRMED] while the repair is under way: an
     * answer to a rekey under the vault's current `ik`, less than a day old, waits for its `hs.fin`.
     */
    private fun noteKeysLocked() {
        val v = st.vault
        keysFlow.value = when {
            v == null -> VaultKeys.FINE
            // Replaced, and a day later still not followed: replacing them again can't help, a recovery does.
            v.conflictMs != null && !(replacedInVain(v) && unconfirmed(v)) -> VaultKeys.CONFLICT
            v.refusedProved && unconfirmed(v) -> VaultKeys.UNCONFIRMED
            else -> VaultKeys.FINE
        }
    }

    private fun unconfirmed(v: VaultRecord): Boolean {
        val t = now()
        val dayAgoMs = (pruneTime(t) ?: t).minus(KEYS_UNCONFIRMED_AFTER).toEpochMilli() // a clock set ahead makes no day pass
        val ik = Base64s.decodeStd(v.ik)
        return (v.refusedSinceMs ?: return false) <= dayAgoMs && awaiting.none { it.resp.pins(ik) && it.createdMs > dayAgoMs }
    }

    private fun standing(tok: String) = buildJsonObject {
        put("kind", "standing")
        put("token", tok)
    }

    /**
     * (VAULT-MESSAGING §11.14.10; owner decision 2026-10-23) A fresh standing token for this device's mailbox, with its
     * full 30 days, sent to the vault (`relay.token.issued{kind: "standing", token}`, §7.1, §7.2): the old phone does
     * this while it is still the vault's app, right before each approval of a transfer it sends, so that the vault can
     * deliver `device.unlinked{transferred}` for as long as possible. Deposited once, outside the outbox, and returns
     * only once the relay accepted it (201), so that the approval deposited after it reaches the vault's mailbox after
     * it. The earlier token is not revoked. Throws when it could not be deposited (and this phone's record of the token
     * the vault holds stays as it was).
     */
    suspend fun renewIssuedToken() {
        lock.withLock {
            // (ANDROID-PLAN §4 "While pending") Not while the gate holds it: nothing is minted, dropped or sent.
            if (!maySend(TYPE_TOKEN_ISSUED)) throw heldByGate(TYPE_TOKEN_ISSUED)
            // An older token still queued (a maintain() whose deposit failed) must not flush after this one and replace
            // the fresh 30 days at the vault: dropped first, under the same lock.
            if (st.outbox.removeAll { it.type == TYPE_TOKEN_ISSUED }) save()
            val before = st.issuedExpMs
            val tok = mintForVault()
            var sent = false
            try {
                sendOnceLocked(Ulid.new(now()), TYPE_TOKEN_ISSUED, standing(tok), null)
                sent = true
            } finally {
                if (!sent) {
                    st.issuedExpMs = before
                    save()
                }
            }
        }
    }

    /** Refreshes tokens in both directions (§7.2). */
    private suspend fun maintain(t: Instant) {
        val v = st.vault ?: return
        keyring.current() ?: return
        try {
            if (st.issuedExpMs != 0L && Duration.between(t, Instant.ofEpochMilli(st.issuedExpMs)) < ISSUE_BEFORE) {
                val tok = mintForVault()
                sendLocked(null, TYPE_TOKEN_ISSUED, standing(tok), null, null, null)
            }
            val exp = Instant.ofEpochMilli(v.tokenExpMs)
            // Not while an own refresh is still in the outbox (held by the lock gate, or waiting for the next flush): it asks for
            // the same, and one per handled message would pile up and all go at once.
            val ownQueued = st.outbox.firstOrNull { it.type == TYPE_TOKEN_REFRESH && it.re == null }
            if (Duration.between(t, exp) < REFRESH_BEFORE && t.isBefore(exp)) {
                if (ownQueued == null) {
                    sendLocked(null, TYPE_TOKEN_REFRESH, EMPTY, null, null, null)
                } else if (sendGate.admits(TYPE_TOKEN_REFRESH) && ownQueued !in afterHandle) {
                    // The one still queued (a deposit that failed) is tried again after this handling, as a new one was
                    // before: once per handled message, never a second entry.
                    afterHandle.add(ownQueued)
                }
            }
        } catch (_: IOException) {
            // retried at the next message
        }
    }

    // --- activation on confirmation, the responder half (VAULT-MESSAGING 0.87.0–0.88.1 §6.3.1) ---
    //
    // For the vault's rekeys of this device. The device activates at a verified `hs.fin` and queues `hs.confirm` under the new
    // epoch in the same write. Its confirmed epoch (the newest the vault sent it anything but `hs.fin` under) keeps its rk
    // and receive key while not current, up to 48 days; a rekey under it is accepted as if it were current, and a message
    // under it while it is not current brings `hs.confirm` again (at most once a minute, unless one is still in the
    // outbox). While the current epoch is unconfirmed, `hs.confirm` goes again 12 days after the last one, checked at each
    // collection start and after each handled message (not on a timer). After each epoch it activates the device sends
    // `device.features` (§10.2). Mirrors vettid-vault `client/confirm.go` and vettid-ios #238.
    //
    // Not here: rule E and §3.4.1's demotion (a device applies neither, §15 item 51), and the initiator half (a device
    // starts no rekey with its vault). Everything below runs under [lock].

    /** The confirmed epoch's id: the recorded one, else the current epoch's. */
    private fun confirmedId(): ByteArray? {
        st.vault?.confirmed?.let { c -> return runCatching { Base64s.decodeStd(c) }.getOrNull() }
        return keyring.current()?.id
    }

    /** Whether [ep] is the confirmed epoch and still holds its rk (a rekey under it is accepted). */
    private fun isConfirmedLocked(ep: Epoch): Boolean = st.vault != null && ep.id.contentEquals(confirmedId()) && ep.hasRk()

    private fun confirmQueued(): Boolean = st.outbox.any { it.type == HsTypes.CONFIRM }

    /**
     * Activates the vault's rekey epoch at its verified `hs.fin`. When the current epoch is the confirmed one, it stays the
     * confirmed epoch with its rk and receive key for [CONFIRMED_KEYS_FOR]; otherwise the current one is retired as before
     * (an unconfirmed epoch is not kept).
     */
    private fun activateRekeyLocked(e: Epoch, t: Instant) {
        val cur = keyring.current()
        val v = st.vault
        if (cur != null && v != null && cur.id.contentEquals(confirmedId())) {
            // Always null here (the current epoch is the confirmed one only while none is recorded); kept as vettid-vault's
            // establishRekey has it.
            if (v.confirmed == null) v.confirmed = cur.ctx
            val base = keyBase(t)
            keyring.activateKeeping(e, base, base.plus(CONFIRMED_KEYS_FOR), pruneTime(t))
        } else {
            keyring.activate(e, keyBase(t), pruneTime(t))
        }
        // The vault's keys are confirmed again ([VaultKeys.UNCONFIRMED]).
        v?.refusedSinceMs = null
        v?.refusedProved = false
        noteKeysLocked()
    }

    /**
     * After an activation: `hs.confirm` and `device.features` into the outbox, stored by the save that ends the handling and
     * deposited after it ([deliverQueued]). A failure to queue (no token) is left to the 12-day re-send ([tickConfirmLocked]).
     */
    private fun queueConfirmedLocked(t: Instant) {
        try {
            afterHandle.add(queueConfirmLocked(t, save = false))
        } catch (_: IOException) {
            // no token or no session: the 12-day re-send tries again
        } catch (_: CryptoException) {
            // likewise
        }
        queueFeaturesLocked()
    }

    /**
     * A message other than `hs.fin` opened under [ep]. Under the current epoch it confirms it: the previous confirmed epoch
     * loses its rk and keeps its receive key for 16 days (§6.3.1 table). Under the confirmed epoch while it is not current,
     * `hs.confirm` goes again, at most once a minute and not while one is still in the outbox.
     */
    private fun noteConfirmedLocked(ep: Epoch, t: Instant, ts: Instant) {
        val v = st.vault ?: return
        if (keyring.current() === ep) {
            val previous = v.confirmed?.let { c -> runCatching { Base64s.decodeStd(c) }.getOrNull() }
            // Counted from the later of the keys' clock (this phone's time while it is not known) and this message's own
            // authenticated ts (the vault's stamp, even when the message then fails its checkTime): a clock behind does not
            // shorten the 16 days (a message under the released epoch may still be in the mailbox), and once the keys'
            // clock is known a clock ahead does not lengthen them ([releaseUntil]).
            if (previous != null && !previous.contentEquals(ep.id)) keyring.release(previous, releaseUntil(t, ts))
            v.confirmed = null
            return
        }
        if (!ep.id.contentEquals(confirmedId()) || confirmQueued()) return
        // A time ahead of t (the clock was set back) does not limit.
        reconfirmedAt?.let { if (!it.isAfter(t) && Duration.between(it, t) < RECONFIRM_EVERY) return }
        // The minute counts from a confirmation actually queued: a failed one (no token) does not hold the next back.
        try {
            afterHandle.add(queueConfirmLocked(t, save = false))
            reconfirmedAt = t
        } catch (_: IOException) {
            // not queued
        } catch (_: CryptoException) {
            // not queued
        }
    }

    /**
     * (0.88.1) `hs.confirm` again [CONFIRM_RESEND] after the last one queued while the current epoch is unconfirmed, unless
     * one is still in the outbox; in gap F (§3.4.1, the vault no longer opens the epoch) it goes on until the device is
     * paired again. [save]: false while a message is being handled (the caller adds the entry to [afterHandle]), true
     * otherwise (the caller deposits the entry returned). Null when nothing was queued.
     */
    private fun tickConfirmLocked(t: Instant, save: Boolean): OutboxEntry? {
        val v = st.vault ?: return null
        // Without a current epoch the queue would fail anyway ("no session", the time restored): an early way out.
        if (v.confirmed == null || keyring.current() == null || confirmQueued()) return null
        // A time ahead of now (a wall clock that was ahead and was set back) does not hold the re-send back: it is due.
        val last = v.confirmAtMs ?: 0L
        if (last <= t.toEpochMilli() && t.toEpochMilli() - last < CONFIRM_RESEND.toMillis()) return null
        return try {
            queueConfirmLocked(t, save)
        } catch (_: IOException) {
            null
        } catch (_: CryptoException) {
            null
        }
    }

    /** [tickConfirmLocked] under the device lock at a collection start, and the deposit of what it queued. */
    internal suspend fun tickConfirm() = lock.withLock {
        if (forgotten) return@withLock
        val t = now()
        // Keys past their life go at a collection start too (a phone that hears nothing for weeks).
        if (pruneKeys(t)) {
            try {
                save()
            } catch (_: IOException) {
                // pruned in memory; the next save writes it
            }
        }
        // Not asked of the gate: a rekey's hs.resp is never held (owner decision 2026-11-12, a; [SendGate]).
        resendRespsLocked()
        // Queued whatever the gate says (its time is kept); deposited only while the gate admits it. The stop count is compared
        // with itself: a stop during it cancels the collection start that runs this (it relies on that cancellation).
        val seq = stopSeq
        tickConfirmLocked(t, save = true)?.let { if (mayDeposit(it, seq)) deliverConfirm(it, seq) }
    }

    /**
     * Deposits an `hs.confirm` (also from [flushOutbox] and [deliverQueued]). One the relay refuses for good ([isTerminal]) is
     * gone from the outbox: the next is due a minute later, not 12 days later (chosen; not in the spec), so a refusal is
     * retried at most once a minute and never on every message; and never over the time of a newer `hs.confirm` still
     * waiting in the outbox. A retryable refusal and `quota_exceeded` keep the entry, and so its time.
     */
    internal suspend fun deliverConfirm(e: OutboxEntry, seq: Long? = null) {
        var readdressed = false
        try {
            // The floor goes into the same write as the entry's removal: a crash between two writes would leave no
            // hs.confirm and the old time, 12 days away.
            deliver(e, seq) { x ->
                if (isTerminal(x) && !confirmQueued()) {
                    st.vault?.confirmAtMs = now().toEpochMilli() - CONFIRM_RESEND.minus(RECONFIRM_EVERY).toMillis()
                    // (Fable L1) Queued under a token the vault has since replaced (a `relay.token.issued` handled after it,
                    // in the same batch): the same confirmation goes again at once under the held one.
                    val held = st.vault?.token
                    readdressed = x.code == RelayException.TOKEN_EXPIRED && !held.isNullOrEmpty() && held != e.token
                }
            }
        } catch (_: IOException) {
            // a transport failure or a refusal: a kept entry stays for the next flush
        }
        if (!readdressed) return
        // Not a new confirmation but the refused one under the held token: the minute's limit (which bounds confirmations
        // brought by messages) is not consulted, and "not while one is waiting" holds (only when none was left, above). Its
        // own refusal under the same token re-addresses nothing, so this happens at most once per token. A failure to
        // queue leaves the floor.
        try {
            // Queued again whatever the gate says; deposited only while it admits it (else it waits in the outbox). No stop
            // count is threaded through here: the entry is gated, and after a stop it is only an entry kept in the outbox for
            // the next flush, which compares its own count (harmless).
            queueConfirmLocked(now(), save = true).let { if (mayDeposit(it, null)) deliverConfirm(it) }
        } catch (_: IOException) {
            // not queued: the floor stands
        } catch (_: CryptoException) {
            // likewise
        }
    }

    /** Deposits what the handling queued ([afterHandle]) that is still in the outbox; a failure leaves it for the next flush. */
    private suspend fun deliverQueued() {
        if (afterHandle.isEmpty()) return
        val queued = afterHandle.filter { st.outbox.contains(it) }
        afterHandle.clear()
        // Not written yet: it goes after the next save that succeeds.
        val (waiting, ready) = queued.partition { it.id in unsaved }
        afterHandle.addAll(waiting)
        for (e in ready) {
            // What a vault message brought (the refresh answer, `device.features`, an `hs.confirm`) waits in the outbox while
            // the gate is shut (a lock pending): the next flush it admits sends it. The stop count is compared with itself: this
            // runs at the end of a handling, which a stop cancels with the collection (it relies on that cancellation).
            val seq = stopSeq
            if (!mayDeposit(e, seq)) continue
            if (e.type == HsTypes.CONFIRM) {
                deliverConfirm(e, seq)
            } else {
                try {
                    deliver(e, seq)
                } catch (_: IOException) {
                    // retried at the next flush
                }
            }
        }
    }

    /**
     * Queues `hs.confirm` (body `{}`, durable, not a request) and records when, in the same write. [save]: true outside a
     * handling (it is written at once); false inside one (the save that ends the handling writes it). A failure to queue
     * restores the time of the last one.
     */
    private fun queueConfirmLocked(t: Instant, save: Boolean): OutboxEntry {
        val v = requireVault()
        val before = v.confirmAtMs
        v.confirmAtMs = t.toEpochMilli()
        var queued = false
        try {
            return enqueueLocked(HsTypes.CONFIRM, EMPTY, save).also { queued = true }
        } finally {
            if (!queued) v.confirmAtMs = before
        }
    }

    /** Queues `device.features` with this app's list (§10.2) while a message is being handled; a failure is left (no token). */
    private fun queueFeaturesLocked() {
        val body = buildJsonObject { put("features", kotlinx.serialization.json.JsonArray(DeviceFeatures.ALL.map { JsonPrimitive(it) })) }
        try {
            afterHandle.add(enqueueLocked(TYPE_DEVICE_FEATURES, body, save = false))
        } catch (_: IOException) {
            // not queued: no token, or no session
        } catch (_: CryptoException) {
            // not queued
        }
    }

    /**
     * Seals a message of [OUTBOX_TYPES] in the current epoch into the outbox, not deposited. [save]: written at once (the entry
     * is taken out again if that fails); false: the caller's save writes it.
     */
    private fun enqueueLocked(type: String, body: JsonObject, save: Boolean): OutboxEntry {
        val v = requireVault()
        val ep = keyring.current() ?: throw VaultStateException("no session with the vault")
        if (v.token.isEmpty()) throw VaultStateException("no token for the vault")
        val t = now()
        val iid = Ulid.new(t)
        val env = ep.seal(Inner(id = iid, type = type, ts = t, body = VaultJson.bytes(body), features = DeviceFeatures.ALL))
        val entry = OutboxEntry(iid, type, v.relayUrl, v.mailbox, v.token, Base64s.encodeStd(env))
        addToOutbox(entry)
        if (save) {
            var saved = false
            try {
                save()
                saved = true
            } finally {
                if (!saved) st.outbox.remove(entry)
            }
        }
        return entry
    }

    // --- the Protean Credential (§3.5) ---

    internal val credentialLock = Mutex()

    internal fun credentialBlob(): String? = st.credential?.blob

    internal fun hasCredential(): Boolean = st.credential != null

    internal suspend fun keepUtks(utks: List<UtkRecord>) = lock.withLock {
        val have = st.utks.mapTo(HashSet()) { it.id }
        st.utks.addAll(utks.filter { have.add(it.id) })
        save()
    }

    internal suspend fun keepCredential(blob: String, version: Long, key: String? = null) = lock.withLock {
        // (#256 review) Memory never runs ahead of the disk: a save that fails puts the held copy back, so a caller that checks
        // [credentialBlob] after a failed keep sees what the disk holds.
        val prev = st.credential
        st.credential = CredentialCopy(blob, version, key)
        try {
            save()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Any failure (an I/O error, a Keystore error): put the copy back and rethrow it unchanged.
            st.credential = prev
            throw e
        }
        // Only a key that differs from the one held before: a key-keeping operation says nothing (a stale held key must not
        // replace a fresher `credential.version` answer on screen).
        if (key != null && key != prev?.key) credentialKeys.tryEmit(key)
    }

    internal suspend fun endRecovery() = lock.withLock {
        st.recovery = null
        save()
    }

    /**
     * Puts back a UTK that never left the phone (the request that would have presented it was not sent), first in the
     * pool. A UTK that was sent is spent whatever the answer (VAULT-MESSAGING 0.52.0, ANDROID-PLAN 0.1.58) and never
     * comes back here.
     */
    internal suspend fun returnUtk(u: UtkRecord) = lock.withLock {
        if (st.utks.none { it.id == u.id }) st.utks.add(0, u)
        save()
    }

    /**
     * Whether the vault has shown this app its signer (`device.list`, §11.7.1) and no unlock was answered
     * `signer_refused` since; while false, unlocks carry the device key's certificate chain.
     */
    val signerSeen: Boolean get() = st.signerSeen

    /** Records what this app's own `device.list` entry said about its signer ([seen]: it carries `signer`). */
    suspend fun markSignerSeen(seen: Boolean) = lock.withLock {
        if (st.signerSeen != seen) {
            st.signerSeen = seen
            save()
        }
    }

    /** Takes an unexpired UTK from the pool, or null when it is empty. */
    internal suspend fun takeUtkOrNull(): UtkRecord? = lock.withLock {
        val t = now().toEpochMilli()
        while (st.utks.isNotEmpty()) {
            val u = st.utks.removeAt(0)
            if (u.expiresAtMs > t) {
                save()
                return@withLock u
            }
        }
        save()
        null
    }

    /** UTKs held (tests, diagnostics). */
    val utkCount: Int get() = st.utks.size

    /** The credential version this app holds, or null. */
    val credentialVersion: Long? get() = st.credential?.version

    /** The credential key (§10.6 `key`) of the held blob, when an answer named it; null: not known. */
    val credentialKey: String? get() = st.credential?.key

    /** Sends [type] with a caller-chosen inner id and awaits the response (sealed credential payloads bind the id). */
    internal suspend fun requestWithId(
        id: String,
        type: String,
        body: JsonObject,
        timeout: Duration = cfg.requestTimeout,
        exp: Instant? = null,
    ): VaultMessage {
        val d = CompletableDeferred<Inner>()
        pending[id] = d
        noteOpeningRequest(id) // its callers make the id fresh for each request ([newId])
        try {
            firstRequest(id, type, body, exp)
            noteOpeningSent(id)
            repeat(APP_RETRIES + 1) { attempt ->
                withTimeoutOrNull(timeout.toMillis()) { d.await() }?.let { return VaultMessage(it) }
                // No answer: the collection may have ended (the answer would then wait in the mailbox unread).
                ensureCollecting()
                if (attempt < APP_RETRIES) resendRequest(id, type, body, exp)
            }
            throw noAnswer(type)
        } finally {
            pending.remove(id)
        }
    }

    internal fun newId(): String = Ulid.new(now())

    // --- (Rule 3, ANDROID-PLAN 0.1.134 Notification modes 7) the opening's moment on the vault's clock ---

    /**
     * An opening of the vault being marked: when it began on the monotonic clock, its requests (each with when it was first
     * sent, on the same clock), and who is told.
     */
    private class Opening(val atMs: Long, val tell: (Instant) -> Unit) {
        val sentAt = HashMap<String, Long>()
    }

    private val openingLock = Any()
    private var opening: Opening? = null

    /**
     * The vault opened on this phone now: the first answer to a request this device first sends from now on, while that
     * request still waits for it, gives the opening's moment on the vault's clock, told once to [tell]. The vault stamped
     * its `ts` between the request's first send and the answer's arrival; the moment is taken at the later bound, its `ts`
     * less the monotonic time from now to that first send (fail-silent: a cached answer to a re-send that comes late,
     * with the first send's `ts`, does not move it back). No other message counts: not an event, not an answer to a
     * request sent before (by this process or an earlier one; the unlock's own answer comes before the opening, so the
     * first answer after it is the one), a retry under an id the request already had, a kept change re-sent
     * ([sendKept]), a copy delivered again or an answer that came after its request stopped waiting. A later call
     * replaces it, and the earlier opening is never told.
     */
    fun beginOpening(tell: (Instant) -> Unit) {
        synchronized(openingLock) { opening = Opening(cfg.elapsedMs(), tell) }
    }

    private fun noteOpeningRequest(id: String) {
        synchronized(openingLock) {
            val o = opening ?: return
            if (o.sentAt.size < OPENING_IDS) o.sentAt.putIfAbsent(id, cfg.elapsedMs())
        }
    }

    /** The first send of a noted request was deposited: its time is taken from here, the closer bound. */
    private fun noteOpeningSent(id: String) {
        val at = cfg.elapsedMs()
        synchronized(openingLock) { opening?.sentAt?.let { m -> if (id in m) m[id] = at } }
    }

    /**
     * An answer to [re], past the dedupe, its request still waiting: the opening's first such one is told and ends it. One
     * that comes more than [OPENING_ANSWER_MS] after its first send (a lost first copy answered on a re-send, a slow
     * network) is not used, since the vault may have stamped it that much later: the opening waits for the next.
     */
    private fun noteOpeningAnswer(re: String, ts: Instant) {
        val arrived = cfg.elapsedMs()
        val (o, sent) = synchronized(openingLock) {
            val o = opening ?: return
            val sent = o.sentAt[re] ?: return
            if (arrived - sent > OPENING_ANSWER_MS) {
                o.sentAt.remove(re)
                return
            }
            opening = null
            o to sent
        }
        o.tell(ts.minusMillis((sent - o.atMs).coerceAtLeast(0)))
    }

    // --- the vault's clock, and a change request kept for resending (VAULT-MESSAGING 0.44.0 §11.14.9) ---

    /** The `ts` of the newest message from the vault, and [DeviceConfig.elapsedMs] when it arrived; in memory only. */
    private var vaultTs: Instant? = null
    private var vaultTsAtMs = 0L
    private val vaultClockLock = Any()

    /**
     * (0.45.0 §11.14.9, N4) The newest `ts` the vault stamped on an **answer**: the batch property of §11.14.9 ("one clock
     * reading per batch, the `ts` of every answer from it") is stated for answers, so only they settle a request.
     */
    private var answerTs: Instant? = null

    private fun noteAnswerTime(ts: Instant) {
        synchronized(vaultClockLock) {
            if (answerTs?.isBefore(ts) != false) answerTs = ts
        }
    }

    private fun noteVaultTime(ts: Instant) {
        val at = cfg.elapsedMs()
        synchronized(vaultClockLock) {
            val last = vaultTs
            // The newest answer, carried forward: an older message delivered late does not move the clock back.
            if (last == null || ts.isAfter(last.plusMillis(at - vaultTsAtMs))) {
                vaultTs = ts
                vaultTsAtMs = at
            }
        }
    }

    /**
     * The time the keyring's retained epochs are destroyed by: this phone's [t], but never later than the vault's
     * clock ([vaultNow]) plus [PRUNE_SKEW]; null (nothing destroyed now) while no message from the vault in this process has
     * shown its time. A wall clock set ahead, even briefly, so postpones a destruction and never makes one early: until a
     * key is destroyed, [Keyring.open] still only hides it while the clock says it is past its life, and it is usable again
     * once the clock is back. A vault that sends nothing in this process destroys nothing (by design: keys past their life
     * stay hidden, not destroyed, until it speaks), and the first message after a restart may be up to 16 days old (the
     * durable `ts` window), so its time is the vault's of then. The keys' life is counted from [keyBase].
     */
    private fun pruneTime(t: Instant): Instant? = synchronized(vaultClockLock) {
        keyClock()?.let { minOf(t, it.plus(PRUNE_SKEW)) }
    }

    /**
     * The time a key's life is counted from at an activation: the vault's time
     * once it is known in this process (at a rekey, hs.fin's ts was just noted), so a clock ahead does not lengthen the
     * kept epoch's 48 days or a receive key's 16; this phone's [t] before.
     */
    private fun keyBase(t: Instant): Instant = synchronized(vaultClockLock) { keyClock() ?: t }

    /**
     * A released epoch's receive key: kept 16 days from the later of the keys' clock ([keyClock]; this phone's time while it
     * is not known) and the message's own authenticated [ts] (a clock behind does not shorten them, and once the vault's
     * time is known a clock ahead does not lengthen them), but never counted from later than that clock plus
     * MAX_DURABLE_AGE + MAX_CLOCK_SKEW_FUTURE (a stamp far in the future does not keep it to that date). Known limit: before
     * the vault's time is known, a phone more than that far behind has the stamp capped too.
     */
    private fun releaseUntil(t: Instant, ts: Instant): Instant {
        val known = keyBase(t)
        val cap = known.plus(Inner.MAX_DURABLE_AGE).plus(Inner.MAX_CLOCK_SKEW_FUTURE)
        return minOf(maxOf(known, ts), cap).plus(Epoch.RECEIVE_KEY_RETENTION)
    }

    /** Destroys the retained epochs past their life as of [pruneTime]; true when one was. */
    private fun pruneKeys(t: Instant): Boolean {
        // The responders awaiting hs.fin too: one whose hs.fin never comes ends at
        // HANDSHAKE_TTL by the vault's time, not never (restoreAwaiting drops none by age).
        val before = awaiting.size
        pruneAwaiting(t)
        val dropped = pruneTime(t)?.let { keyring.prune(it) } ?: false
        return dropped || awaiting.size != before
    }

    /**
     * The verified ts of a handshake's hs.init, hs.resp or hs.fin: a second anchor
     * the keys' clock ([keyClock]) reads, never [vaultNow] (the settlement clock of §11.14.9 stays as it was).
     */
    private fun noteKeyTime(ts: Instant) {
        val at = cfg.elapsedMs()
        synchronized(vaultClockLock) {
            val last = keyTs
            if (last == null || ts.isAfter(last.plusMillis(at - keyTsAtMs))) {
                keyTs = ts
                keyTsAtMs = at
            }
        }
    }

    private var keyTs: Instant? = null
    private var keyTsAtMs = 0L

    /**
     * The keys' clock: the later of the vault's clock as messages showed it ([vaultNow], when one did in this process) and
     * the handshakes' stamps ([noteKeyTime]), each carried forward on the monotonic clock; null while neither is known.
     * Under [vaultClockLock].
     */
    private fun keyClock(): Instant? {
        val e = cfg.elapsedMs()
        val fromVault = vaultTs?.plusMillis((e - vaultTsAtMs).coerceAtLeast(0))
        val fromKeys = keyTs?.plusMillis((e - keyTsAtMs).coerceAtLeast(0))
        return listOfNotNull(fromVault, fromKeys).maxOrNull()
    }

    /** [vaultNow], or null while no message from the vault in this process has shown its clock. */
    fun vaultNowIfKnown(): Instant? = synchronized(vaultClockLock) {
        vaultTs?.plusMillis((cfg.elapsedMs() - vaultTsAtMs).coerceAtLeast(0))
    }

    /**
     * The vault's clock as this phone last saw it (§11.14.9 step 1): the `ts` of the newest message from the vault plus
     * the time elapsed since on the phone's monotonic clock, or the phone's own clock before any message.
     */
    fun vaultNow(): Instant = synchronized(vaultClockLock) {
        vaultTs?.plusMillis((cfg.elapsedMs() - vaultTsAtMs).coerceAtLeast(0)) ?: now()
    }

    /**
     * Sends [k] (the same inner id, body and `exp`, each time in a new envelope) at most [sends] times while its `exp`
     * has not passed by [vaultNow], waiting [timeout] after each; its answer, or null. Deposited directly, never through
     * the outbox, so the request is never written to the phone's storage; a relay failure counts as no answer. The
     * answer is awaited until [dropKept], so an answer that comes late, to any of the sends, is not lost.
     */
    internal suspend fun sendKept(k: KeptChange, sends: Int, timeout: Duration = cfg.requestTimeout): VaultMessage? {
        pending.putIfAbsent(k.innerId, k.answer)
        k.release = { pending.remove(k.innerId, k.answer) }
        repeat(sends) {
            k.answered()?.let { return it }
            // The vault drops a copy whose exp has passed, unanswered: nothing more to send.
            if (!vaultNow().isBefore(k.exp)) return k.answered()
            var heldFirst = false
            try {
                lock.withLock {
                    // (ANDROID-PLAN §4 "While pending") Only while the gate admits it. A held first send (the change never went)
                    // fails: nothing was sent. A held repeat (the request went before, in this call or an earlier one) is not
                    // sent and counts as a send that was not delivered: the wait below still runs, and the answer stays
                    // awaited until [dropKept] ([pending] keeps [KeptChange.answer]).
                    if (!maySend(k.type)) {
                        heldFirst = !k.sent
                        return@withLock
                    }
                    k.sent = true
                    sendOnceLocked(k.innerId, k.type, k.body, k.exp)
                }
            } catch (_: IOException) {
                // Not delivered (a relay error, no session): no answer from this send.
            }
            if (heldFirst) throw heldByGate(k.type)
            withTimeoutOrNull(timeout.toMillis()) { k.answer.await() }?.let { return VaultMessage(it) }
            ensureCollecting()
        }
        return k.answered()
    }

    /**
     * (§11.14.9, M1) A credential operation [id] with [exp] is about to be sent: unsettled until its answer arrives
     * ([handle]) or the vault's clock is past [exp] plus [SETTLE_MARGIN].
     */
    internal suspend fun trackCredential(id: String, exp: Instant, sign: SignMark? = null) = lock.withLock {
        st.unsettled[id] = exp.toEpochMilli()
        if (sign != null) st.unsettledSigns[id] = sign
        save()
    }

    /**
     * (W2-1) The wallets with a `wallet.sign` that may still apply: sent, not answered, and the vault's clock not past its `exp`
     * plus the margin. Durable (a restart keeps it).
     */
    internal suspend fun unsettledSigns(): Set<String> = lock.withLock {
        val seen = synchronized(vaultClockLock) { answerTs }?.toEpochMilli()
        if (pruneSettled(st.unsettled, seen)) save()
        if (st.unsettledSigns.keys.retainAll(st.unsettled.keys)) save()
        st.unsettledSigns.values.map { it.walletId }.toSet()
    }

    /**
     * (W2-1) The credential is at [version]: a `wallet.sign` sent at an earlier version has applied or never will (a later
     * request would be `stale_credential`), so it is no longer outstanding.
     */
    internal suspend fun settleSignsBefore(version: Long) = lock.withLock {
        val done = st.unsettledSigns.filterValues { it.version < version }.keys
        if (done.isNotEmpty()) {
            st.unsettledSigns.keys.removeAll(done)
            st.unsettled.keys.removeAll(done)
            save()
        }
    }

    /** [id] got its answer. */
    internal suspend fun settleCredential(id: String) = lock.withLock {
        if (st.unsettled.remove(id) != null) save()
    }

    /**
     * (ANDROID-PLAN §4 "While pending") [id] was never sent (its first send was held by the lock gate): neither unsettled nor a
     * `wallet.sign` outstanding ([SignMark]).
     */
    internal suspend fun dropUnsent(id: String) = lock.withLock {
        val a = st.unsettled.remove(id) != null
        val b = st.unsettledSigns.remove(id) != null
        if (a || b) save()
    }

    /**
     * No credential operation of this phone can still reach the vault: each was answered, or the newest `ts` the vault
     * stamped (never the phone's estimate) is more than [SETTLE_MARGIN] past its `exp`.
     */
    internal suspend fun credentialSettled(): Boolean = lock.withLock {
        val seen = synchronized(vaultClockLock) { answerTs }?.toEpochMilli()
        if (pruneSettled(st.unsettled, seen)) save()
        st.unsettled.isEmpty()
    }

    /**
     * (0.45.0 §11.14.9 step 1) Flushes the outbox and waits, at most [DeviceConfig.settleWait], until no credential
     * operation of this phone can still reach the vault ([credentialSettled]). False: some did not settle in time.
     */
    internal suspend fun awaitCredentialSettled(): Boolean {
        if (credentialSettled()) return true
        runCatching { flushOutbox() }
        return withTimeoutOrNull(cfg.settleWait.toMillis()) {
            var probed = false
            while (!credentialSettled()) {
                // (N3) In a quiet session no answer may come to move the vault's clock: once every entry should have
                // expired by the phone's estimate, one request that is not a credential operation fetches a stamped one.
                if (!probed && expiredByEstimate()) {
                    probed = true
                    // (ANDROID-PLAN §4 "While pending") A probe the lock gate held is said as such, not as "unsettled".
                    runCatching { requestOnce("credential.version", timeout = cfg.requestTimeout) }
                        .onFailure { if (it.heldByLockGate) throw it }
                    continue
                }
                kotlinx.coroutines.delay(SETTLE_POLL_MS)
            }
            true
        } ?: false
    }

    /** Every unsettled entry is past its `exp` plus the margin by [vaultNow] (an estimate: it only triggers a probe). */
    private suspend fun expiredByEstimate(): Boolean = lock.withLock {
        val now = vaultNow().toEpochMilli()
        st.unsettled.isNotEmpty() && st.unsettled.values.all { exp -> exp != LEGACY_UNSENT && now > exp + SETTLE_MARGIN.toMillis() }
    }

    /** Stops awaiting [k]'s answer: the change is decided. */
    internal fun dropKept(k: KeptChange) {
        pending.remove(k.innerId, k.answer)
        k.release = null
    }

    /**
     * (ANDROID-PLAN 0.1.54) The vault is being deleted: collection stops and the session keys leave memory now; the stored
     * state goes with [forget] once the vault is gone. Nothing is saved after it.
     */
    suspend fun dropKeysFromMemory() = lock.withLock {
        forgotten = true
        stop()
        keyring.destroy()
    }

    /**
     * Forgets the vault and every key's state on this device (a wipe, a deletion, a start-over, a new redeem). Taken under
     * [lock], so it waits for a send in progress; after it, saves are refused and sends fail ([forgotten]).
     */
    suspend fun forget() = lock.withLock { forgetLocked() }

    private fun forgetLocked() {
        forgotten = true
        opened(null)
        stop()
        keyring.destroy()
        cfg.store.clear()
    }

    /**
     * (The blind reviews of #335, Fable L1, Opus N1) [forget], but only when this device, unpaired, holds a transfer to
     * this phone that is open (recorded, or its scan under way): decided and done under [lock], so the answer cannot be
     * stale. True when it forgot; a failure of the forget is thrown. A device that holds nothing open is left as it is.
     */
    suspend fun forgetIfTransferOpen(): Boolean = lock.withLock {
        val open = st.transferIn != null || st.scanCode != null || dropNotSaved
        if (st.deviceId != null || !open) return@withLock false
        forgetLocked()
        true
    }

    /**
     * Stops collecting and deletes the device's own mailbox at its relay with everything in it (RELAY-PROTOCOL
     * §6.10; idempotent): a replaced app erasing itself (owner decision, 2026-10-05).
     */
    suspend fun deleteMailbox() {
        stop()
        own.deleteMailbox()
    }

    init {
        noteKeysLocked() // what a run before stored, before anyone else sees this device
    }

    companion object {
        /**
         * [requestOnceRetried]: how long the answer is still waited for after a first deposit that took most of the time,
         * so that a request that has just landed is not given up (and hung up) at once.
         */
        val MIN_ANSWER_WAIT: Duration = Duration.ofSeconds(2)

        /** [requestOnceRetried]: how often its waits look at whether the request is still wanted. */
        val WANTED_POLL: Duration = Duration.ofMillis(200)

        /** [requestOnceRetried]'s code for a wait ended because the request is no longer wanted. */
        const val CODE_NOT_WANTED = "not_wanted"

        /**
         * [requestOnceRetried]'s code for a request no longer wanted before its first send: nothing of it was sent, so
         * there is nothing for the vault to end ([nothingSent]).
         */
        const val CODE_NOT_SENT = "not_sent"

        /** [settleCollect]'s batch: RELAY-PROTOCOL's default `max`. */
        const val SETTLE_COLLECT_MAX = 32

        /** [settleCollect]'s bound over the wait: the settlement window's own (`TransferInResume.DEADLINE_COLLECT_MS`). */
        val SETTLE_TRANSPORT: Duration = Duration.ofSeconds(30)
        private const val TYPE_HS_INIT = "hs.init"
        private const val TYPE_PAIR_REJECTED = "device.pair.rejected"
        private const val TYPE_TOKEN_ISSUED = "relay.token.issued"
        private const val TYPE_TOKEN_REFRESH = "relay.token.refresh"
        internal const val TYPE_DEVICE_FEATURES = "device.features"

        /** How long the confirmed epoch keeps its rk and receive key while not current (§6.3.1 table). */
        internal val CONFIRMED_KEYS_FOR: Duration = Duration.ofDays(48)

        /** `hs.confirm` again for messages under the confirmed epoch while it is not current: at most once a minute. */
        internal val RECONFIRM_EVERY: Duration = Duration.ofMinutes(1)

        /** (0.88.1) `hs.confirm` again 12 days after the last one while the current epoch is unconfirmed. Not scaled (§11.10.8). */
        internal val CONFIRM_RESEND: Duration = Duration.ofDays(12)

        /** (GC #6847) The first wait after `quota_exceeded` for the mailbox's quota, doubled at each refusal up to [QUOTA_BACKOFF_MAX]. */
        internal val QUOTA_BACKOFF_MIN: Duration = Duration.ofMinutes(1)

        /**
         * Whether [e], thrown by a durable [send], left its entry in the outbox for a later flush: a quota wait or refusal, a
         * relay error that keeps it (429, 5xx, a stale signature), or a transport failure. Not a terminal refusal (the entry
         * was removed) nor a state failure from before anything was queued.
         */
        fun keptInOutbox(e: Throwable): Boolean = when (e) {
            is QuotaWait -> true
            is RelayException -> e.retryable || e.code == RelayException.QUOTA_EXCEEDED
            is VaultStateException -> false
            else -> e is java.io.IOException
        }
        internal val QUOTA_BACKOFF_MAX: Duration = Duration.ofHours(1)

        /** A relay answer that trying again will not cure (`quota_exceeded` and a retryable one are kept for a later flush). */
        internal fun isTerminal(x: RelayException): Boolean = !(x.retryable || x.code == RelayException.QUOTA_EXCEEDED)
        private const val EVENT_BUFFER = 256
        /** §10.1 (0.13.0): the vault is past its owner-check deadline (§3.6.3). */
        const val CODE_OWNER_CHECK_REQUIRED = "owner_check_required"
        private const val INBOX_MAX = 500

        /**
         * At most this many state events are kept during a hold ([holdEvents]), the events flow's buffer, so that handing
         * them on drops none; beyond it they too stay on the relay. None is ever evicted.
         */
        private const val HELD_MAX = EVENT_BUFFER

        /**
         * The vault's state events, kept during a hold: their whole handling is the app's state (the lock notice, the
         * owner check's hold, a replacement, the credential alarm), taken even while the phone stays locked. Everything
         * else, `sync.event` included (it also feeds the lists), stays on the relay until the hold ends.
         */
        val HELD_TYPES = setOf("vault.locking", "vault.held", "device.unlinked", "credential.alarm")

        /** The session's own messages, handled as they come whatever is held. */
        private val SESSION_TYPES =
            setOf("device.paired", TYPE_PAIR_REJECTED, "relay.token.issued", "relay.token.refresh", "identity.rotate")
        private const val PCR_HEX = 96
        private const val APP_RETRIES = 2

        /** At most this many requests of one opening are noted ([beginOpening]); the first answer usually comes long before. */
        private const val OPENING_IDS = 256

        /** An answer arriving later than this after its request's first send gives no opening mark ([noteOpeningAnswer]). */
        private const val OPENING_ANSWER_MS = 5_000L
        private const val ROUND_POLL_MS = 50L

        /** (§11.14.9) How long after its `exp`, by the vault's clock, an unanswered request can no longer apply. */
        val SETTLE_MARGIN: Duration = Duration.ofMinutes(1)
        private const val SETTLE_POLL_MS = 250L

        /** (M1) An outbox entry of an earlier app version, not sent yet: unsettled until it is answered or sent. */
        internal const val LEGACY_UNSENT = Long.MAX_VALUE / 2
        private val LEGACY_SENT_WINDOW: Duration = Duration.ofMinutes(10)

        /**
         * Drops from [unsettled] (inner id to `exp`, epoch ms) every request the vault can no longer act on: the newest
         * `ts` it stamped ([seenMs]; null: none seen yet, nothing dropped) is more than [SETTLE_MARGIN] past its `exp`.
         */
        internal fun pruneSettled(unsettled: MutableMap<String, Long>, seenMs: Long?): Boolean =
            seenMs != null && unsettled.values.removeAll { exp -> seenMs > exp + SETTLE_MARGIN.toMillis() }
        private const val OPEN_TOKEN_MINUTES = 10L
        private const val AWAIT_DEFAULT_S = 90L
        private const val SECONDS_PER_MINUTE = 60L
        private const val MAX_COLLECT_SENDS = 16
        private val SEEN_RETENTION: Duration = Duration.ofDays(16)

        /** How long a rekey waits for its hs.fin (vettid-vault `HandshakeTTL`). */
        private val HANDSHAKE_TTL: Duration = Duration.ofDays(16)

        /** How far past the vault's clock a key's destruction may be judged ([pruneTime]): the allowed clock skew. */
        private val PRUNE_SKEW: Duration = Duration.ofMinutes(5)
        internal const val MAX_AWAITING = 8

        /** How long rekeys may be refused for the vault's keys before the member is told ([VaultKeys.UNCONFIRMED]). */
        val KEYS_UNCONFIRMED_AFTER: Duration = Duration.ofHours(24)

        const val MS_PER_SECOND = 1_000L

        /** How far this phone's estimate of the vault's time may be ahead of the vault's own stamp. */
        const val ASKED_MARGIN_MS = 60_000L

        /** The visibility timeout (60 s at vettid-relay) and 5 s: with its wait, how long a request that ended may hide a message. */
        val LEASE_ENDS: Duration = Duration.ofSeconds(65)
        private val ISSUE_BEFORE: Duration = Duration.ofDays(10)
        private val REFRESH_BEFORE: Duration = Duration.ofDays(3)
        internal val EMPTY = JsonObject(emptyMap())

        /** The unlock result of §11.7.1 (0.27.0): the release does not accept the signer recorded for this key. */
        const val CODE_SIGNER_REFUSED = "signer_refused"

        /**
         * The member's `user_guid` from a transfer's `device.paired` (`transfer: true`, VAULT-MESSAGING 0.17.0
         * §6.7.1): 1–128 printable ASCII characters, so that it fits the unlock's signing string (§11.4). Null for a
         * plain pairing, or when it is absent or fails the check.
         */
        internal fun transferUserGuid(o: JsonObject): String? {
            if ((o["transfer"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull != true) return null
            return VaultJson.str(o, "user_guid")?.takeIf(::validUserGuid)
        }

        /**
         * A `user_guid` this phone may use (VAULT-MESSAGING §6.7.1, §11.4): [com.vettid.core.altchan.UserGuids.valid], the
         * one check for every `user_guid` that enters the app and every stored value read back (fail closed).
         */
        fun validUserGuid(g: String): Boolean = com.vettid.core.altchan.UserGuids.valid(g)

        /**
         * (A6 audit N2) The only types the outbox keeps: messages that are not requests the member waits for, and that
         * mean the same whenever they arrive (a standing token for the vault, a token renewal and its answer, the end
         * of a call). Every request is deposited from memory ([sendRequestLocked]). (0.87.0) `hs.confirm` and
         * `device.features` too: durable, never answered, and the same whenever they arrive (VAULT-MESSAGING §6.3.1
         * "Responder": "queues `hs.confirm` … durable"; §10.2).
         */
        internal val OUTBOX_TYPES = setOf("relay.token.issued", "relay.token.refresh", "call.end", HsTypes.CONFIRM, TYPE_DEVICE_FEATURES)

        /** (ANDROID-PLAN §4 "While pending") The outbox types the lock gate lets out while a lock is pending. */
        val UNGATED_TYPES: Set<String> = setOf("call.end")

        /** [VaultStateException.code] of a send the lock gate held: the same as the manager's `lock_pending`. */
        const val CODE_LOCK_PENDING = "lock_pending"

        /** The lock gate's name for a blob upload to the vault's mailbox ([uploadBlobToVault]). */
        const val TYPE_BLOB_PUT = "blob.put"

        /**
         * (A6 audit N2) A state written by an app version that put requests in the outbox: every entry that is not of
         * [OUTBOX_TYPES] is a request whose caller was told it failed (or never heard, the app having ended), and is
         * dropped unsent. A credential operation among them that had never been sent ([LEGACY_UNSENT]) stays unsettled
         * for [LEGACY_SENT_WINDOW] from now, as one sent now would: an earlier copy of it may have reached the vault.
         */
        internal fun dropLegacyRequests(st: DeviceState, now: Instant) {
            if (st.requestsOutOfOutbox) return
            val dropped = st.outbox.filter { it.type !in OUTBOX_TYPES }
            st.outbox.removeAll(dropped.toSet())
            val until = now.plus(LEGACY_SENT_WINDOW).toEpochMilli()
            for (e in dropped) if (st.unsettled[e.id] == LEGACY_UNSENT) st.unsettled[e.id] = until
            st.requestsOutOfOutbox = true
        }

        /** A new device with fresh state; registers its mailbox on its relay. */
        suspend fun create(cfg: DeviceConfig, secrets: DeviceSecrets): VaultDevice {
            val d = VaultDevice(
                cfg, secrets, DeviceState(cfg.role, cfg.name, cfg.relayUrl.trimEnd('/'), outboxTracked = true, requestsOutOfOutbox = true),
            )
            d.own.register()
            d.save()
            return d
        }

        /** Restores a device from its store; null if the store is empty. */
        fun load(cfg: DeviceConfig, secrets: DeviceSecrets): VaultDevice? {
            val b = cfg.store.load() ?: return null
            val st = stateJson.decodeFromString(DeviceState.serializer(), String(b))
            // (M1) A state of an app version before 0.45.0: what its outbox holds may be a credential operation without an
            // exp, so it counts as unsettled until it is answered or sent.
            if (!st.outboxTracked) {
                for (e in st.outbox) st.unsettled.putIfAbsent(e.id, LEGACY_UNSENT)
                st.outboxTracked = true
            }
            dropLegacyRequests(st, Instant.now(cfg.clock))
            st.scanCode = null // a scan the process's end cut off recorded no transfer ([DeviceState.scanCode])
            return VaultDevice(cfg, secrets, st)
        }
    }
}

/**
 * A cut collector request, for the transfer's settlement window: its [number] (as `collectorCuts` counted it), how long ago
 * it was written ([sentAgoMs], on the elapsed clock) and its long-poll wait ([waitMs]).
 */
data class CollectorCut(val number: Long, val sentAgoMs: Long, val waitMs: Long)
