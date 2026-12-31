package com.vettid.core.data.vault

import com.vettid.core.data.policy.PinPolicy
import com.vettid.core.vault.FeedItem
import com.vettid.core.vault.HeldNotice
import com.vettid.core.vault.OwnerCheckPassed
import com.vettid.core.vault.OwnerCheckStatus
import com.vettid.core.vault.RecoveryStatus
import com.vettid.core.vault.Settings
import com.vettid.core.vault.VaultDevice
import com.vettid.core.vault.VaultJson
import com.vettid.core.vault.VaultMessage
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.temporal.ChronoUnit

/** The vault operations the owner check needs (VaultApi in the app; a fake in tests). */
interface OwnerCheckOps {
    /** `vault.status`'s `owner_check`, or null from a vault older than 0.13.0. */
    suspend fun status(): OwnerCheckStatus?

    suspend fun check(pin: String, password: String, hold: Boolean?, holdOffUntil: String?): OwnerCheckPassed

    /** `vault.status`'s `owner_check` and (release R) `recovery`, from one read. */
    suspend fun statusAndRecovery(): Pair<OwnerCheckStatus?, RecoveryStatus?> = status() to null

    /** `vault.status`'s `owner_check`, (release R) `recovery` and (0.43.0) `time_scale`, from one read. */
    suspend fun statusRead(): StatusRead = statusAndRecovery().let { (o, r) -> StatusRead(o, r) }

    suspend fun settingsGet(): Settings

    suspend fun settingsSet(version: Long, set: Map<String, JsonElement>)
}

/**
 * One `vault.status` read for the owner check: [ownerCheck], [recovery], and [timeScale] (null when absent);
 * [relayRefused] (0.84.0): `relay` is `"refused"`.
 */
data class StatusRead(
    val ownerCheck: OwnerCheckStatus?,
    val recovery: RecoveryStatus?,
    val timeScale: Long? = null,
    val relayRefused: Boolean = false,
)

/**
 * The app's side of the daily owner check (VAULT-MESSAGING 0.13.0 §3.6): follows the vault's deadline and hold,
 * sends the check, changes the interval and the hold, and keeps what it learnt in [persist] (a Keystore-encrypted
 * file in the app) so that a locked vault past its deadline asks for the PIN and the password together.
 *
 * Gating the screens (when to show the check, never over an action in progress) is the UI's part (§3.6.5).
 */
// LargeClass: the check, the idle lock and their notices share one lock and one file; the rules that stand alone are in
// StatusOrder and SavedOwnerCheck.
@Suppress("TooManyFunctions", "LargeClass")
class OwnerCheckManager(
    private val scope: CoroutineScope,
    private val ops: suspend () -> OwnerCheckOps,
    private val load: () -> ByteArray?,
    private val persist: (ByteArray) -> Unit,
    /** After a passed check: catch up on what the vault held back (§3.6.3: `sync.since`, `feed.list`, `message.list`). */
    private val onPassed: () -> Unit,
    /** Marks feed items read (the feed's `FeedManager`, the one source of the notices, ANDROID-PLAN 0.1.23). */
    private val readNotices: suspend (List<String>) -> Unit = {},
    /**
     * (Release R) Each `vault.status`'s `recovery`, for the clock of a counter that stays unavailable (§11.14.5), with
     * the [mark] read before the status was asked for (the account record it belongs to).
     */
    private val onRecoveryStatus: suspend (RecoveryStatus?, mark: Int) -> Unit = { _, _ -> },
    /**
     * (STAGING-TIME-SCALE §5.2, VAULT-MESSAGING 0.43.0 §11.10.8) Each `vault.status`'s `time_scale` (null when absent),
     * with the [mark] read before the status was asked for, before the deadline it came with is taken in: the early
     * warning (S2) is reckoned with the scale of the vault that set the deadline.
     */
    private val onTimeScale: suspend (Long?, mark: Int) -> Unit = { _, _ -> },
    /**
     * Whether this build accepts a `time_scale` (the rule the descriptor is checked against: a production build 1 only).
     * A value it does not accept is taken as real time ([TimeScales.inForce]).
     */
    private val acceptsTimeScale: (Long) -> Boolean = { it == com.vettid.core.crypto.altchan.TimeScale.REAL },
    /**
     * The vault's scale as this phone stored it (checked against the descriptor at the unlock, or taken from a status):
     * for the presence notice's check time before this process has read a status ([presenceScale]).
     */
    private val storedTimeScale: () -> Long? = { null },
    private val now: () -> Instant = Instant::now,
    private val mark: () -> Int = { 0 },
    /** (ANDROID-PLAN 0.1.95) The member API's `GET /api/vault/status` `state` (`locked`, `unlocked`, ...); null: no answer. */
    private val memberState: suspend () -> String? = { null },
    /** (ANDROID-PLAN 0.1.95) A read found the vault locked: the app moves to its locked screen, as for a `vault.locking`. */
    private val onFoundLocked: () -> Unit = {},
    /**
     * (ANDROID-PLAN 0.1.134) The due or held state ends with the value about to be published: told before it is, in the
     * same step, so nothing that follows the value can come before. [at]: when the check passed, on the vault's clock
     * (null: not known). A due state the clock alone began counts.
     */
    private val onLift: (at: Instant?) -> Unit = {},
) : OwnerCheckRepository {
    private val saved = restore()
    private val view = MutableStateFlow(saved?.toView())
    private val locked = MutableStateFlow(false)
    private val causeUnknown = MutableStateFlow(false)
    private val reconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val unlockOutcome = MutableStateFlow<OwnerCheckOutcome?>(null)
    private val noticeFlow = MutableStateFlow<List<OwnerCheckNotice>>(emptyList())
    private val presenceFlow = MutableStateFlow(saved?.presenceUnrecorded == true)
    private val checkAfterCancelFlow = MutableStateFlow(false)

    /** (0.84.0) The latest `vault.status` had `relay: "refused"`; memory only, so that a restart shows nothing until a read. */
    private val relayFlow = MutableStateFlow(false)
    private val relayLock = Any()
    private val readSeq = java.util.concurrent.atomic.AtomicLong()
    private var relayAppliedSeq = 0L

    /**
     * (0.84.0) Counts the clears of the relay notice ([clearRelay]: every lock, sign-out, wipe and unlock attempt) that a
     * status read must not span; the relay's own, as vettid-ios #221's `relayEpoch`, so that clearing the notice never
     * moves the shared [epoch] a probe or an unlock's count depends on.
     */
    private val relayEpoch = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Feed items of `identity.rotation_failed` already acted on (memory only); forgotten at every lock, sign-out and wipe
     * ([clearRelay]), as vettid-ios #221: a later unlock's update of the same item (the vault audits it at most once per
     * unlock, §3.4) reads the status again.
     */
    private val rotationFailedSeen = HashSet<String>()

    /** The one re-read after a status found the relay refused, and whether it was made since the last lock; cancelled at lock. */
    private var relayRecheck: kotlinx.coroutines.Job? = null
    private var relayRechecked = false

    /**
     * Takes the relay notice away at a lock, sign-out or wipe: reads that began before are dropped, the re-read is cancelled,
     * and the `identity.rotation_failed` items seen are forgotten.
     */
    private fun clearRelay() {
        relayEpoch.incrementAndGet()
        synchronized(relayLock) {
            relayFlow.value = false
            relayRecheck?.cancel()
            relayRecheck = null
            relayRechecked = false
        }
        synchronized(rotationFailedSeen) { rotationFailedSeen.clear() }
    }

    /**
     * (0.84.0) A `vault.status` read about to be sent, for [noteRelay]: its number and the count of relay clears
     * ([relayEpoch]) when it began. Every status read of the open vault takes one (the owner check's here, the Settings
     * overview's in `VaultManager.overview`), as vettid-ios #221 hears every status.
     */
    class StatusStamp internal constructor(internal val seq: Long, internal val epoch: Int)

    /** Takes the stamp of a `vault.status` read about to be sent. */
    fun beginStatusRead(): StatusStamp {
        val e = relayEpoch.get()
        return StatusStamp(readSeq.incrementAndGet(), e)
    }

    /**
     * (0.84.0) The answer of the read [stamp] began: `relay` absent (or any value but `"refused"`) takes the notice away. The
     * latest answer decides: applied under the lock only if no relay clear (a lock, sign-out, wipe or unlock attempt) came
     * since the read began and no newer read was applied already. A status that says refused schedules the one re-read of
     * this unlock.
     *
     * Why the epoch and not a phase check, as iOS's `phase == .unlocked`: this manager has no phase of its own, and every
     * way the open vault closes reaches [clearRelay] before anything else can read (the lock signals here, and
     * [unlockStarting] for a lock it never heard of), so a read that spans a close is dropped by [relayEpoch]. The one
     * reader that has the phase, the Settings overview, also checks it before applying (`RelayReads.read`).
     */
    fun noteRelay(stamp: StatusStamp, refused: Boolean) {
        synchronized(relayLock) {
            if (relayEpoch.get() != stamp.epoch || stamp.seq <= relayAppliedSeq) return
            relayAppliedSeq = stamp.seq
            relayFlow.value = refused
            if (refused) scheduleRelayRecheck()
        }
    }

    /**
     * (0.84.0) The vault tries the relay once per unlock, after the unlock's own `vault.status`: when a status found the
     * relay refused, read once more a minute later (divided by the vault's time scale), once until the next lock and only
     * while the vault is open (vettid-ios #221's rule).
     */
    private fun scheduleRelayRecheck() {
        synchronized(relayLock) {
            if (!relayFlow.value || relayRechecked) return
            relayRechecked = true
            val wait = TimeScales.divideMs(RELAY_RECHECK_MS, lastTimeScale)
            relayRecheck = scope.launch {
                kotlinx.coroutines.delay(wait)
                if (!locked.value) runCatching { refreshOwnerCheck() }
            }
        }
    }

    /** (Release L) The vault locked itself; kept on the phone until it opens again. */
    private val idleFlow = MutableStateFlow(saved?.takeIf { it.idleLocked }?.let { IdleLocked(it.idleAfter) })

    /** (Release L) The lowest idle-lock value set since the last check, when one was set; null: the set value is in force. */
    private var idleInForce: Long? = saved?.idleInForce

    /**
     * (Release L) How long past the deadline the vault locks itself, as read while the check was not yet due (then
     * `idle_lock_at` − `deadline` is the value in force; past the deadline an unlock's extra hour or a call can move
     * `idle_lock_at`, and the difference no longer says how long the member was away). Null: never read.
     */
    private var idleAfterKnown: Long? = saved?.idleAfterKnown

    /**
     * The time scale of the last `vault.status` read, as this build accepts it ([TimeScales.inForce]; 1 without one or
     * after [clear]): an interval or idle-lock value as it runs.
     */
    @Volatile
    private var lastTimeScale: Long = 1

    /**
     * [lastTimeScale] is written under this, against [epoch]: [clear] and a lock ([onLockedHere], `vault.locking`) move
     * the epoch and reset the scale to 1 in one step under this ([newEpoch]); a read begun before them never sets it after.
     */
    private val scaleLock = Any()

    /**
     * A new epoch (a lock, a clear) and real time until the next status read, in one step under [scaleLock], the lock a
     * read checks its epoch and writes the scale under: no read begun before it sets the scale after it, in any order.
     */
    private fun newEpoch() = synchronized(scaleLock) {
        epoch.incrementAndGet()
        lastTimeScale = 1
    }

    /**
     * The scale for the presence notice's check time, where an earlier time is the unsafe way: the larger of the last
     * status's and the stored one (an accepted scale), so a check sent before this process read a status (after a
     * cancelled recovery, or typed before the opening read lands) is not put up to 23 hours early on staging.
     */
    private fun presenceScale(): Long = maxOf(lastTimeScale, TimeScales.inForce(storedTimeScale(), acceptsTimeScale))

    /** (Release L) The member locked the vault on this phone since it last opened. */
    private var lockedHere: Boolean = saved?.lockedHere == true
    private val idleSettingFlow = MutableStateFlow<IdleLockSetting?>(null)

    /**
     * (Release R) When the check whose presence was not recorded passed, on the vault's clock (its answer's deadline less
     * its interval), so that only a presence recorded since then ends the notice; null when the answer did not say.
     */
    private var presenceCheckAt: Instant? = instant(saved?.presenceCheckAt)

    /** The `ts` of the newest `vault.held` applied (kept with the view: an older one never overwrites newer counts). */
    private var heldTs: Instant? = instant(saved?.heldTs)

    /** When the newest `owner_check_required` was answered, on the vault's clock (null: none known). Set under [setLock]. */
    @Volatile
    private var requiredAt: Instant? = null

    override val ownerCheck: StateFlow<OwnerCheckView?> = view.asStateFlow()
    override val lockedByOwnerCheck: StateFlow<Boolean> = locked.asStateFlow()
    override val lockCauseUnknown: StateFlow<Boolean> = causeUnknown.asStateFlow()
    override val relayReconnects: Flow<Unit> = reconnects.asSharedFlow()
    override val unlockCheckOutcome: StateFlow<OwnerCheckOutcome?> = unlockOutcome.asStateFlow()
    override val notices: StateFlow<List<OwnerCheckNotice>> = noticeFlow.asStateFlow()
    override val presenceUnrecorded: StateFlow<Boolean> = presenceFlow.asStateFlow()
    override val relayRefused: StateFlow<Boolean> = relayFlow.asStateFlow()
    private val keysFlow = MutableStateFlow(VaultDevice.VaultKeys.FINE)
    override val vaultKeys: StateFlow<VaultDevice.VaultKeys> = keysFlow.asStateFlow()

    /** Follows the session's device for as long as the caller's scope lives; without a session nothing is said. */
    suspend fun followKeys(device: StateFlow<VaultDevice.VaultKeys>) {
        try {
            device.collect { keysFlow.value = it }
        } finally {
            keysFlow.value = VaultDevice.VaultKeys.FINE
        }
    }
    override val checkAfterCancel: StateFlow<Boolean> = checkAfterCancelFlow.asStateFlow()
    override val idleLocked: StateFlow<IdleLocked?> = idleFlow.asStateFlow()
    override val idleLockSetting: StateFlow<IdleLockSetting?> = idleSettingFlow.asStateFlow()

    override fun consumeCheckAfterCancel() {
        checkAfterCancelFlow.value = false
    }

    // --- what the vault tells ---

    /** Events the manager follows: `vault.held`, `sync.event{owner_check}`, `vault.locking` (the notices come from [onFeed]). */
    fun onEvent(m: VaultMessage) {
        if (m.type == "vault.locking") {
            unlockPin = null // a lock of any reason ends the kept PIN (ANDROID-PLAN 0.1.93)
            // Drops a probe that finishes after it, whatever the reason (ANDROID-PLAN 0.1.96), and resets the scale: a check
            // sent before the next status read (a cancelled recovery's) is at real time.
            newEpoch()
            clearRelay() // a locked app shows no vault notice (0.84.0); the next `vault.status` after an unlock says again
            if (VaultJson.str(m.body, "reason") != REASON_OWNER_CHECK) lockedOther = true
        }
        when (m.type) {
            "vault.held" -> onHeld(m)
            "sync.event" -> when (VaultJson.str(m.body, "kind")) {
                // Another device saw a check pass (§3.6.3); the holder learns it from its own answer.
                "owner_check" -> {
                    // A passed check: the idle lock's time moved with the deadline (the vault says it again), and a
                    // longer idle-lock value set before it is in force now (§3.6.8).
                    checkPassedForIdleLock()
                    // The event's deadline as it is, none included: the passed one is never kept, or a due state known only
                    // from the clock would not end (and the replay would not come). The status then says the next one.
                    val deadline = instant(VaultJson.str(m.body, "deadline"))
                    passedElsewhere(m.ts, deadline)
                    // The event may be older than what was read since (messages come in no order): the status says the state
                    // and the count after it (the view keeps the lower one until then), and the next deadline when it has none.
                    readSoon()
                }
                "settings.changed" -> readSoon()
            }
            "vault.locking" -> when (VaultJson.str(m.body, "reason")) {
                REASON_OWNER_CHECK -> markLocked(causeKnown = true)
                // (Release L, §3.6.8) It locked itself: said on the unlock screen and in the notification, with how
                // long past the deadline that was, as the vault last said.
                REASON_IDLE -> {
                    idleFlow.value = IdleLocked(idleAfterKnown)
                    update()
                }
            }
        }
    }

    /**
     * (ANDROID-PLAN 0.1.97) A `vault.locking` whose reason is not the owner check (idle, the member, an update, another
     * device) came since the vault last opened: a read that finds the vault locked after it never names the owner check as
     * the cause, whatever the caller assumed (never claim a lock from a guess).
     */
    @Volatile
    private var lockedOther = false

    /** The vault is known locked; [causeKnown]: by ten wrong checks (`vault.locking{owner_check}`, or an estimate of 0). */
    private fun markLocked(causeKnown: Boolean) {
        // A lock however it is learnt (a probe, the tenth failed check, `vault.locking`): a new epoch and real time.
        newEpoch()
        // A cause already known is never downgraded while the vault stays locked (a probe may finish after `vault.locking`).
        causeUnknown.value = !causeKnown && (!locked.value || causeUnknown.value)
        locked.value = true
        // Also bumps the relay epoch, so a status read that began before this lock does not bring the notice back.
        clearRelay() // a lock found by a probe or by ten failed checks
    }

    /** Nothing says the vault is locked (an unlock, a passed check, a forgotten state). */
    private fun markOpen() {
        locked.value = false
        causeUnknown.value = false
        lockedOther = false
    }

    /**
     * (ANDROID-PLAN 0.1.95, VAULT-MESSAGING 0.73.0) The tries left as the app counts them: the count of the last
     * `vault.status` read, less one for each failed check answered since and for each check sent since that got no answer. With
     * no count read since the unlock or since the app started it is 0 (fail secure: it never assumes tries it did not read).
     */
    @Volatile
    private var estimate = 0

    /**
     * (ANDROID-PLAN 0.1.96, VAULT-MESSAGING 0.73.2) [afterUnlock] read the count: the [onOpened] that ends this unlock keeps it
     * (one count read "since the unlock" is a count read). Every unlock attempt clears it at its start ([beginUnlock]); a late
     * `vault.locking` leaves it alone.
     */
    @Volatile
    private var keepCount = false

    /** Counts the lock, wipe and unlock events a read must not outlive: a result is dropped if it changed during the read. */
    private val epoch = java.util.concurrent.atomic.AtomicInteger()

    /**
     * One try less in the estimate (never below 0), at once with [order] knowing of it: one failure is one try, whatever comes
     * between. The view shown says one less too, and its own count stays. The new estimate.
     */
    private fun spendEstimate(): Int = synchronized(setLock) {
        order.spent()
        estimate = (estimate - 1).coerceAtLeast(0)
        view.value = view.value?.let { it.copy(spentSince = it.spentSince + 1) }
        estimate
    }

    /** No count is known: none was read since. */
    private fun forgetEstimate() = synchronized(setLock) {
        order.spent(began = true) // an answer asked for before says no count since
        estimate = 0
    }

    /** The relay connection came back (called by the vault manager). */
    fun onRelayReconnected() {
        reconnects.tryEmit(Unit)
    }

    override suspend fun probeVault(lockCauseKnown: Boolean): VaultProbe {
        screenProbes.incrementAndGet()
        try {
            return probeVault(lockCauseKnown) { true }
        } finally {
            screenProbes.decrementAndGet()
        }
    }

    private val screenProbes = java.util.concurrent.atomic.AtomicInteger()

    /** Whether the owner check's screens run a probe of their own ([probeVault] without a guard), knowing the lock's cause. */
    val screenProbing: Boolean get() = screenProbes.get() > 0

    override suspend fun probeVault(lockCauseKnown: Boolean, mayLock: () -> Boolean): VaultProbe =
        probeVaultFacts(lockCauseKnown, mayLock).found

    /**
     * (#19721 step 4) [probeVault] with what it learnt: whether the member API answered, whether a lock it found could not
     * be applied ([mayLock] said no), and whether a lock, a wipe or an unlock during it made it stale. The vault-gone watch
     * decides from these alone ([VaultGoneGate.counted]).
     */
    suspend fun probeVaultFacts(lockCauseKnown: Boolean, mayLock: () -> Boolean): ProbeFacts {
        val started = epoch.get()
        // An answer to vault.status, whatever it says of the check, means the vault is open (the relay is the vault's own voice).
        // The first answer says so, though it may be dropped and a further read be slow or fail.
        var answered = false
        withTimeoutOrNull(STATUS_AFTER_FAILURE_MS) { attempt { readFresh(heard = { answered = true }) } }
        // The member API's `unlocked` is not an answer (the host saw a lease, not the enclave); only `locked` is taken.
        val api = if (answered) null else attempt { memberState() }.getOrNull()
        // Cancelled during a read (a reader may have taken the cancellation for no answer): no result, and no lock applied.
        currentCoroutineContext().ensureActive()
        val apiAnswered = api != null
        return when {
            // The member locked the vault, or it was wiped or unlocked, during the read: the result is stale and dropped.
            epoch.get() != started -> ProbeFacts(VaultProbe.NO_ANSWER, apiAnswered, stale = true)
            answered -> ProbeFacts(VaultProbe.OPEN, apiAnswered)
            api != STATE_LOCKED -> ProbeFacts(VaultProbe.NO_ANSWER, apiAnswered)
            // E.g. an unlock under way: its result is newer than the API's word.
            !mayLock() -> ProbeFacts(VaultProbe.NO_ANSWER, apiAnswered, refused = true)
            else -> {
                markLocked(lockCauseKnown && !lockedOther)
                onFoundLocked()
                ProbeFacts(VaultProbe.LOCKED, apiAnswered)
            }
        }
    }

    /** [runCatching] that lets a cancellation through (a cancelled read ends, it is not an answer). */
    @Suppress("TooGenericExceptionCaught") // a read that fails for any reason is simply no answer
    private inline fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun onHeld(m: VaultMessage) {
        val n = runCatching { VaultJson.decode(HeldNotice.serializer(), m.body) }.getOrNull() ?: return
        val save = synchronized(setLock) {
            // A device keeps the newest by ts (§3.6.3); one from before the latest pass (here or on another device) is over.
            val prev = heldTs
            if (prev != null && m.ts.isBefore(prev) || before(m.ts)) return
            heldTs = m.ts
            order.gated()
            val base = view.value ?: unknownHeld()
            decide(
                base.copy(
                    state = if (base.holdOff(now())) OwnerCheckState.DUE else OwnerCheckState.HELD,
                    deadline = instant(n.deadline) ?: base.deadline,
                    waiting = n.waiting.toCounts(),
                    // (Release L) A vault.held from a release before L says nothing of the idle lock: what was read stays.
                    idleLockAt = instant(n.idleLockAt) ?: base.idleLockAt,
                ),
            )
        }
        save?.let(file::write)
    }

    /**
     * A request was answered `owner_check_required` (§3.6.3): the vault is past its deadline. [answeredAt]: the answer's `ts`,
     * on the vault's clock; an answer from before the latest pass (a request the vault refused before it) changes no state.
     */
    fun onRequired(answeredAt: Instant? = null) {
        val save = synchronized(setLock) {
            if (answeredAt != null && before(answeredAt)) {
                null
            } else {
                order.gated()
                answeredAt?.let { at -> requiredAt = requiredAt?.let { maxOf(it, at) } ?: at }
                val base = view.value ?: unknownHeld().copy(state = OwnerCheckState.OK)
                val state = if (base.holdOff(now())) OwnerCheckState.DUE else OwnerCheckState.HELD
                if (base.state == OwnerCheckState.OK) decide(base.copy(state = state)) else null
            }
        }
        save?.let(file::write)
        readSoon()
    }

    /**
     * A check passed on another device at [ts]. One from before the newest `vault.held` or `owner_check_required` (messages come
     * in no order) ended an earlier hold: the pass is known, and what is shown stays until the status is read.
     */
    private fun passedElsewhere(ts: Instant, deadline: Instant?) {
        val pass = Pass(counts = true, at = ts)
        val save = synchronized(setLock) {
            val v = view.value
            if (v == null || listOfNotNull(heldTs, requiredAt).any { it.isAfter(ts) }) {
                notePass(pass)
                null
            } else {
                decide(v.copy(state = OwnerCheckState.OK, deadline = deadline, waiting = null, idleLockAt = null), pass)
            }
        }
        save?.let(file::write)
    }

    /** [ts], on the vault's clock, is before the latest pass known ([passedAt]). */
    private fun before(ts: Instant): Boolean = passedAt?.let { ts.isBefore(it) } == true

    /** The vault opened (an unlock, or the app started with it unlocked): re-read the check (the notices come with the feed). */
    fun onOpened(afterUnlock: Boolean = true) {
        if (afterUnlock) {
            // An unlock or a start: a count is read next; until then none is known. A return to the foreground keeps the estimate,
            // and so does the unlock whose own count [afterUnlock] just read (ANDROID-PLAN 0.1.96, VAULT-MESSAGING 0.73.2).
            if (!keepCount) forgetEstimate()
            keepCount = false
            lockedOther = false // a lock before this open names no cause for one after it
            epoch.incrementAndGet()
        }
        endIdleLocked()
        readSoon()
    }

    /** The vault is open again: it no longer is locked by itself. */
    private fun endIdleLocked() {
        if (idleFlow.value == null && !lockedHere) return
        idleFlow.value = null
        lockedHere = false
        update()
    }

    /**
     * The unlock of a vault that may be past its deadline (§3.6.5): reads `vault.status` and, if the vault is
     * held or due, sends the check with the same entries; the answer waits in [unlockCheckOutcome]. After a wrong password
     * or a backoff the held screen shows it and asks for the password only (ANDROID-PLAN 0.1.93): the accepted [pin] is
     * kept in memory for it ([takeUnlockPin]), and not at all if the app is not in front, or left the front since
     * [generation] ([foregroundGeneration] read before the unlock request) and came back before this answer.
     */
    suspend fun afterUnlock(pin: String, password: String, generation: Int) {
        unlockPin = null
        markOpen()
        forgetEstimate()
        keepCount = false
        epoch.incrementAndGet()
        endIdleLocked()
        val session = sending()
        val v = try {
            readStatus().also { keepCount = true } // the count is read: the open that follows keeps it (ANDROID-PLAN 0.1.96)
        } catch (_: VaultFailure) {
            null
        }
        if (v == null || !v.gated(now())) return
        // The phone forgot the vault during the read: these entries are not for whatever vault is known now.
        val sent = unlessForgotten(session) { order.send() } ?: return
        val r = checkWith(pin, password, null, unlocksOwn = true, session = sent)
        val retry = (r is OwnerCheckOutcome.BadPassword && (r.checksLeft ?: 0) > 0) || r is OwnerCheckOutcome.Backoff
        unlessForgotten(sent) {
            unlockOutcome.value = r
            unlockPin = pin.takeIf { retry && foregroundFlow.value && generation == foregroundGeneration }
        }
        // Closes the race with setForeground(false) on the main thread between the test above and the assignment.
        if (!foregroundFlow.value || generation != foregroundGeneration) unlockPin = null
    }

    /** An unlock attempt starts (ANDROID-PLAN 0.1.96): a count kept for an earlier one is not carried into this one. */
    fun beginUnlock() {
        keepCount = false
    }

    /**
     * (0.84.0) An unlock attempt starts: the relay notice and its one re-read begin again, whatever lock came before, also
     * one this manager never heard of (`VaultManager.refresh` finding the vault locked through the member API after the
     * `vault.locking` expired). Not part of [beginUnlock]: `openAfterUnlock`'s `finally` calls that too, after the unlock's
     * own read applied, and would wipe it.
     */
    fun unlockStarting() {
        clearRelay()
    }

    /** The PIN the unlock just had accepted, kept only for the password-only retry of a check that failed on the password. */
    @Volatile
    private var unlockPin: String? = null

    override fun takeUnlockPin(): String? = unlockPin.also { unlockPin = null }

    override fun setForeground(inFront: Boolean) {
        if (!inFront) {
            foregroundGen.incrementAndGet()
            unlockPin = null
        }
        foregroundFlow.value = inFront
    }

    private val foregroundGen = java.util.concurrent.atomic.AtomicInteger()
    override val foregroundGeneration: Int get() = foregroundGen.get()

    private val foregroundFlow = MutableStateFlow(true)
    override val inFront: StateFlow<Boolean> = foregroundFlow.asStateFlow()

    /**
     * (Release R, ANDROID-PLAN "Other screens") Right after an unlock that cancelled a recovery: the owner check at once,
     * with the same entries, whatever the deadline, because it records that the member is present (§11.14.5). A check
     * that does not pass waits in [unlockCheckOutcome], and [checkAfterCancel] asks for the check screen.
     */
    suspend fun afterCancelledRecovery(pin: String, password: String) {
        markOpen()
        // No count was read in this session: the check does not go out with the previous session's estimate (ANDROID-PLAN 0.1.96).
        forgetEstimate()
        keepCount = false
        val sent = sending()
        val r = checkWith(pin, password, null, unlocksOwn = true, session = sent)
        if (r != OwnerCheckOutcome.Passed) {
            unlessForgotten(sent) {
                unlockOutcome.value = r
                checkAfterCancelFlow.value = true
            }
        }
    }

    // --- OwnerCheckRepository ---

    override suspend fun refreshOwnerCheck() {
        readStatus()
    }

    /** The status is read soon, for the session known now: nothing is sent once the phone forgot the vault. */
    private fun readSoon() {
        val session = sending()
        scope.launch { runCatching { readFresh(session) } }
    }

    /** The checks left as an answer asked for now says them; null when none could be shown (never a count from before). */
    suspend fun freshChecksLeft(): Int? = readFresh()?.checksLeft

    /** [readFresh], or the view as it is when no answer could be shown; a first read that fails throws. */
    private suspend fun readStatus(): OwnerCheckView? = readFresh() ?: view.value

    /**
     * `vault.status`, read and shown: the view of an answer asked for since the call, or null when there is none. An answer
     * asked for before a check that passed since is dropped, whatever it says, and so is an open one asked for before the
     * vault said it is held; the status is asked for again at once, unless a later read already said the state since, or
     * the vault was locked, wiped or unlocked meanwhile. (Each further turn takes a further pass or `vault.held`.) A further
     * read that fails is no failure of the call: the vault did answer. Every read is of the session known at [session]: once
     * the vault was forgotten since, none is sent. [heard]: the vault answered a read, whatever became of the answer.
     */
    private suspend fun readFresh(session: StatusOrder.Sent = sending(), heard: () -> Unit = {}): OwnerCheckView? {
        val epochAtStart = epoch.get()
        var r = readStatusOnce(session, heard)
        while (r.again && epoch.get() == epochAtStart) r = attempt { readStatusOnce(session, heard) }.getOrNull() ?: return null
        return r.view
    }

    /** What one read gave: the view shown ([view], null: none), or [again]: dropped, and nothing newer is known. */
    private class StatusRound(val view: OwnerCheckView?, val again: Boolean = false)

    private suspend fun readStatusOnce(session: StatusOrder.Sent, heard: () -> Unit): StatusRound {
        val (sent, notice) = unlessForgotten(session) { order.send() to heldTs } ?: return StatusRound(null)
        val since = mark()
        val epochAtSend = epoch.get()
        val stamp = beginStatusRead()
        val read = vaultGuard(resend = true) { opsFor(sent).statusRead() }
        heard()
        // The answer of a vault forgotten since is not for the one known now: nothing of it is taken, shown or kept.
        val recorded = unlessForgotten(sent) { presenceFromStatus(read.recovery) }
        if (recorded == true) update()
        if (recorded != null) {
            runCatching { onTimeScale(read.timeScale, since) }
            synchronized(scaleLock) {
                if (epoch.get() == epochAtSend) lastTimeScale = TimeScales.inForce(read.timeScale, acceptsTimeScale)
            }
            noteRelay(stamp, read.relayRefused) // (0.84.0) after the time scale, which the one re-read divides by
            runCatching { onRecoveryStatus(read.recovery, since) }
        }
        val st = read.ownerCheck
        return if (st == null || recorded == null) StatusRound(null) else publish(st.toView(view.value?.waiting), sent, notice)
    }

    /**
     * Shows [v], the answer to the read [sent], if [order] takes it: decided, counted and published in one step. [notice]:
     * the `ts` of the newest `vault.held` when it was sent.
     */
    private fun publish(v: OwnerCheckView, sent: StatusOrder.Sent, notice: Instant?): StatusRound {
        var verdict = StatusOrder.Verdict.FORGOTTEN
        var known: OwnerCheckView? = null
        val shown = set(
            v,
            // A `vault.held` that came since the read was sent is newer in all it says.
            keep = { now ->
                val told = if (heldTs != notice && now != null) v.withNotice(now, now()) else v
                if (verdict == StatusOrder.Verdict.STATE_ONLY) told.lessSpent(sent, now) else told
            },
            stale = {
                // By what the vault said, not by this phone's clock: a hold begins at the deadline, so an open answer that
                // crosses a `vault.held` mostly comes after it.
                verdict = order.answered(sent, v.state != OwnerCheckState.OK)
                if (verdict == StatusOrder.Verdict.TAKE) estimate = v.checksLeft
                known = view.value
                verdict != StatusOrder.Verdict.TAKE && verdict != StatusOrder.Verdict.STATE_ONLY
            },
        )
        return when {
            shown && verdict == StatusOrder.Verdict.TAKE -> StatusRound(v)
            verdict == StatusOrder.Verdict.SUPERSEDED -> StatusRound(known)
            else -> StatusRound(null, again = verdict != StatusOrder.Verdict.FORGOTTEN)
        }
    }

    /**
     * This answer to the read [sent] says the vault is held or due, but its count may be from before a try spent since: with
     * those tries taken off, and never a higher count than the one [shown] until now. The read that follows says the count.
     */
    private fun OwnerCheckView.lessSpent(sent: StatusOrder.Sent, shown: OwnerCheckView?): OwnerCheckView =
        copy(spentSince = maxOf(order.spentSince(sent), shown?.let { it.failures + it.spentSince - failures } ?: 0))

    override suspend fun check(pin: String, password: String, holdOff: HoldOff?): OwnerCheckOutcome =
        checkWith(pin, password, holdOff, unlocksOwn = false)

    /**
     * The check; [unlocksOwn]: the one an unlock makes ([afterUnlock], [afterCancelledRecovery]), whose pass does not count
     * in [OwnerCheckView.passes]. Said per call, so an unlock running beside it never changes how another check counts. The
     * entries go only to the vault known at [session].
     */
    private suspend fun checkWith(
        pin: String,
        password: String,
        holdOff: HoldOff?,
        unlocksOwn: Boolean,
        session: StatusOrder.Sent = sending(),
    ): OwnerCheckOutcome {
        unlockPin = null
        // (#17934) A PIN not of the vault's form is not sent: nothing counts toward the checks that lock the vault.
        val refused = PinPolicy.CODE_NOT_WELL_FORMED.takeIf { !PinPolicy.wellFormed(pin) }
        val sent = if (refused == null) unlessForgotten(session) { order.send() } else null
        if (sent == null) return OwnerCheckOutcome.Failed(FailureKind.OTHER, refused)
        val until = holdOff?.until?.let { clampHoldOff(it) }
        val outcome = try {
            val r = vaultGuard { opsFor(sent).check(pin, password, if (holdOff != null) false else null, until?.toString()) }
            val save = unlessForgotten(sent) { passedHere(r, unlocksOwn, order.spentSince(sent)) }
            if (save == null) {
                // The vault it passed at is forgotten: no success to tell on whatever screen is shown now.
                OwnerCheckOutcome.Failed(FailureKind.OTHER, code = null)
            } else {
                file.write(save)
                onPassed()
                // A try spent while it was out may have counted after it: the vault says.
                if (synchronized(setLock) { order.spentSince(sent) } > 0) readSoon()
                OwnerCheckOutcome.Passed
            }
        } catch (e: VaultFailure) {
            // A failure told after the vault was forgotten spends and reads nothing.
            failed(e, sent) ?: OwnerCheckOutcome.Failed(e.kind, e.code, e.shownCode)
        }
        return outcome
    }

    /**
     * This phone's check passed with the answer [r]; [spent]: the tries spent since it was sent, which may be after it at the
     * vault. Under [setLock]; the caller writes what it returns.
     */
    private fun passedHere(r: OwnerCheckPassed, unlocksOwn: Boolean, spent: Int): OrderedFile.Save? {
        markOpen()
        heldTs = null
        requiredAt = null
        presenceFromCheck(r)
        idleFlow.value = null
        lockedHere = false
        checkPassedForIdleLock()
        val deadline = instant(r.deadline)
        return decide(
            OwnerCheckView(
                state = OwnerCheckState.OK,
                deadline = deadline,
                intervalSeconds = r.intervalSeconds ?: view.value?.intervalSeconds ?: OwnerCheckView.MAX_INTERVAL_S,
                failures = 0,
                hold = r.hold,
                holdOffUntil = instant(r.holdOffUntil),
                spentSince = spent,
            ),
            // When it passed, on the vault's clock: its deadline less its interval as it runs on this vault (a staging time
            // scale divides it; unknown without both).
            Pass(
                here = true,
                counts = !unlocksOwn,
                spent = spent,
                at = r.intervalSeconds?.let { deadline?.minusSeconds(TimeScales.divide(it, lastTimeScale)) },
            ),
        )
    }

    /** What is known now, for a request about to be sent ([StatusOrder]). */
    private fun sending(): StatusOrder.Sent = synchronized(setLock) { order.send() }

    /** Runs [f] under [setLock] unless the phone forgot the vault after [sent]; null then. */
    private inline fun <T> unlessForgotten(sent: StatusOrder.Sent, f: () -> T): T? =
        synchronized(setLock) { if (order.forgotten(sent)) null else f() }

    /**
     * The vault a request of the session [sent] goes to: taken first, then the session is looked at, so that a sign-out between
     * the two sends nothing to the vault known after it.
     */
    private suspend fun opsFor(sent: StatusOrder.Sent): OwnerCheckOps = ops().also { stillKnown(sent) }

    private fun stillKnown(sent: StatusOrder.Sent) {
        unlessForgotten(sent) { } ?: throw VaultFailure(FailureKind.OTHER)
    }

    private suspend fun failed(e: VaultFailure, sent: StatusOrder.Sent): OwnerCheckOutcome? = when (e.code) {
        CODE_BAD_PIN -> checksLeftAfterFailure(sent)?.let { (n, est) -> OwnerCheckOutcome.BadPin(n, est) }
        CODE_BAD_PASSWORD -> checksLeftAfterFailure(sent)?.let { (n, est) -> OwnerCheckOutcome.BadPassword(n, est) }
        CODE_BACKOFF -> unlessForgotten(sent) { OwnerCheckOutcome.Backoff(retryAfter(e)) }
        else -> unspecified(e, sent)
    }

    /** (ANDROID-PLAN 0.1.95) Any other failure: a check sent that got no answer may have counted at the vault. */
    private fun unspecified(e: VaultFailure, sent: StatusOrder.Sent): OwnerCheckOutcome {
        val f = OwnerCheckOutcome.Failed(e.kind, e.code, e.shownCode)
        return if (f.unanswered) f.copy(estimatedLeft = unlessForgotten(sent) { spendEstimate() }) else f
    }

    /**
     * A failed check counts (§3.6.4): re-read `failures` (the tenth locks the vault, and then nothing answers). The count and
     * whether it is only the app's estimate ([estimate], ANDROID-PLAN 0.1.95): the read after the failure did not come, or it
     * says none is left of a run of failures that may have ended.
     */
    private suspend fun checksLeftAfterFailure(sent: StatusOrder.Sent): Pair<Int?, Boolean>? {
        // The failure is a change of the count: an answer asked for before it may not know of it.
        val failed = unlessForgotten(sent) {
            spendEstimate()
            order.send()
        } ?: return null
        val epochThen = epoch.get()
        val after = withTimeoutOrNull(STATUS_AFTER_FAILURE_MS) { runCatching { readFresh(sent) }.getOrNull() }
        // The tenth failure locks the vault (§3.6.4), whether or not `vault.locking` has arrived yet (ANDROID-PLAN 0.1.93):
        // marked only from a fresh `vault.status`, never from the estimate below.
        return unlessForgotten(sent) {
            val left = when {
                after != null -> after.checksLeft
                // The read did not come in time, but one asked for after this failure did: its count has it already.
                order.countAfter(failed) -> view.value?.checksLeft
                else -> null
            }
            // Only a count the vault gave is kept in the view and on disk; the estimate lives in [estimate] alone.
            when {
                left == null -> estimate to true
                left > 0 -> left to false
                // The vault opened, or a check passed (maybe an older one, known only now), since: the count may be of a run
                // of failures that ended. Not marked locked, but told as not known: the screen reads the vault's state.
                epoch.get() != epochThen || order.passedSince(failed) -> 0 to true
                else -> {
                    markLocked(causeKnown = true)
                    0 to false
                }
            }
        }
    }

    /** A backoff's wait: the error body's `retry_after` (VAULT-MESSAGING 0.17.0 §3.6.1, §10.1); 0 from older vaults. */
    private fun retryAfter(e: VaultFailure): Long =
        e.retryAfterSeconds.takeIf { it > 0 } ?: (e.cause as? VaultOpException)?.let { retryAfterOf(it) } ?: 0

    private fun clampHoldOff(until: Instant): Instant {
        // At most 30 days ahead at the vault (§3.6.7): a small margin for the clocks of the phone and the enclave.
        val max = now().plus(OwnerCheckView.MAX_HOLD_OFF).minus(HOLD_OFF_MARGIN_MIN, ChronoUnit.MINUTES)
        return (if (until.isAfter(max)) max else until).truncatedTo(ChronoUnit.SECONDS)
    }

    override suspend fun setCheckInterval(seconds: Long) {
        require(seconds in OwnerCheckView.MIN_INTERVAL_S..OwnerCheckView.MAX_INTERVAL_S)
        val sent = sending()
        setSetting(KEY_INTERVAL, JsonPrimitive(seconds), sent)
        // Shortening may move the deadline at once, and may hold the vault (§3.6.2).
        runCatching { readFresh(sent) }
    }

    override suspend fun turnHoldOn() {
        val sent = sending()
        setSetting(KEY_HOLD, JsonPrimitive(true), sent)
        val save = synchronized(setLock) {
            if (order.forgotten(sent)) return
            view.value?.let { decide(it.copy(hold = true, holdOffUntil = null)) }
        }
        save?.let(file::write)
        runCatching { readFresh(sent) }
    }

    /** Sets [key] at the vault known at [sent], and at no other: the member meant that one. */
    private suspend fun setSetting(key: String, value: JsonPrimitive, sent: StatusOrder.Sent) = vaultGuard {
        val o = opsFor(sent)
        val current = o.settingsGet()
        stillKnown(sent)
        if (current.settings[key] != value) o.settingsSet(current.version, mapOf(key to value))
    }

    override fun idleLockedNow(now: Instant): IdleLocked? = idleFlow.value
        ?: view.value?.idleLockAt?.takeIf { !lockedHere && !now.isBefore(it) }?.let { IdleLocked(idleAfterKnown) }

    override fun onLockedHere() {
        unlockPin = null
        newEpoch() // a read that finishes after the member's own lock does not mark it (nor set the scale)
        clearRelay()
        lockedHere = true
        lockedOther = true
        update()
    }

    // --- the idle lock's setting (release L, §3.6.8) ---

    override suspend fun refreshIdleLockSetting() {
        val sent = sending()
        val st = vaultGuard { ops().settingsGet() }
        val seconds = (st.settings[KEY_IDLE] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
        unlessForgotten(sent) { idleSettingFlow.value = seconds?.let { settingOf(it) } }
    }

    override suspend fun setIdleLockAfter(seconds: Long) {
        require(seconds in IdleLockSetting.CHOICES_S)
        val sent = sending()
        if (idleSettingFlow.value == null) runCatching { refreshIdleLockSetting() }
        val before = idleSettingFlow.value ?: throw VaultFailure(FailureKind.NOT_SUPPORTED)
        setSetting(KEY_IDLE, JsonPrimitive(seconds), sent)
        unlessForgotten(sent) {
            // The vault keeps the lowest value since the last check (owner decision 2026-10-23): a longer one waits for it. A
            // check that passed during the write put a longer one in force, so what is in force is read now.
            val inForce = minOf((idleSettingFlow.value ?: before).inForceSeconds, seconds)
            idleInForce = inForce.takeIf { it < seconds }
            idleSettingFlow.value = IdleLockSetting(seconds, inForce)
        } ?: return
        update()
        // A shorter value moves the idle lock's time at once.
        runCatching { readFresh(sent) }
    }

    private fun settingOf(seconds: Long): IdleLockSetting = IdleLockSetting(seconds, minOf(seconds, idleInForce ?: seconds))

    /** A check passed: the value set is the one in force from now on. */
    private fun checkPassedForIdleLock() {
        // The value set is in force from now on (a longer one set before the check included): the time said at an idle
        // lock is that value as it runs on this vault (second review of #191, G1).
        val setting = idleSettingFlow.value
        if (setting != null) {
            idleAfterKnown = TimeScales.divide(setting.seconds, lastTimeScale)
        } else if (idleInForce != null) {
            // A longer value waited for this check, but its value is not loaded (a new process that has not read the
            // setting): the time is not known, so the notice says so rather than the shorter value read before.
            idleAfterKnown = null
        }
        idleInForce = null
        idleSettingFlow.value?.let { idleSettingFlow.value = IdleLockSetting(it.seconds) }
    }

    override fun consumeUnlockCheckOutcome() {
        unlockOutcome.value = null
    }

    override suspend fun dismissNotices() {
        val items = noticeFlow.value
        noticeFlow.value = emptyList()
        readNotices(items.map { it.itemId })
    }

    /**
     * The feed as `FeedManager` holds it (one source, ANDROID-PLAN 0.1.23, 6): the banner shows its unread
     * `owner_check.*` items, so reading one in the Notifications list closes the banner, and closing the banner reads
     * them there.
     */
    fun onFeed(items: List<FeedItem>) {
        noticeFlow.value = items.mapNotNull { notice(it) }.sortedByDescending { it.at }
        // (0.84.0) The vault tries the relay once per unlock, after the unlock's read: a new rotation_failed says it did.
        val fresh = items.filter { it.kind == KIND_ROTATION_FAILED && it.status == STATUS_ACTIVE }
            .count { synchronized(rotationFailedSeen) { rotationFailedSeen.add(it.itemId) } }
        if (fresh > 0) readSoon()
    }

    private fun notice(item: FeedItem): OwnerCheckNotice? {
        if (item.kind !in NOTICE_KINDS || item.status != STATUS_ACTIVE) return null
        return OwnerCheckNotice(item.itemId, item.kind, item.ref, instant(item.at), urgent = item.priority == PRIORITY_URGENT)
    }

    /** §11.14.5: `present_recorded` false starts the notice; true ends it; absent (before release R) changes nothing. */
    private fun presenceFromCheck(r: OwnerCheckPassed) {
        when (r.recovery?.presentRecorded) {
            false -> {
                val deadline = instant(r.deadline)
                val interval = r.intervalSeconds
                // When the check passed: the deadline less the interval as it runs on this vault ([presenceScale]: never
                // earlier than that, the safe way for this notice).
                presenceCheckAt = if (deadline != null && interval != null) {
                    deadline.minusSeconds(TimeScales.divide(interval, presenceScale()))
                } else {
                    null
                }
                presenceFlow.value = true
            }
            true -> {
                presenceCheckAt = null
                presenceFlow.value = false
            }
            null -> Unit
        }
    }

    /**
     * A `vault.status` whose presence was recorded at or after the check that could not record it ends the notice: true then
     * (the caller keeps it). Under [setLock].
     */
    private fun presenceFromStatus(r: RecoveryStatus?): Boolean {
        val at = instant(r?.presentRecordedAt)
        // Without the check's time (an answer without deadline or interval) no status can show it was recorded since.
        val since = presenceCheckAt
        val recordedSince = at != null && since != null && !at.isBefore(since)
        val ends = presenceFlow.value && recordedSince
        if (ends) {
            presenceCheckAt = null
            presenceFlow.value = false
        }
        return ends
    }

    /** Forgets everything (a wipe, a deleted vault). */
    fun clear() {
        val save = synchronized(setLock) {
            order.cleared()
            unlockPin = null
            newEpoch()
            passedAt = null
            estimate = 0
            keepCount = false
            view.value = null
            clearRelay()
            markOpen()
            unlockOutcome.value = null
            noticeFlow.value = emptyList()
            heldTs = null
            requiredAt = null
            presenceFlow.value = false
            presenceCheckAt = null
            checkAfterCancelFlow.value = false
            idleFlow.value = null
            idleInForce = null
            idleAfterKnown = null
            lockedHere = false
            idleSettingFlow.value = null
            file.next(ByteArray(0))
        }
        file.write(save)
    }

    // --- state ---

    private fun unknownHeld() =
        OwnerCheckView(OwnerCheckState.HELD, null, OwnerCheckView.MAX_INTERVAL_S, 0, hold = true, holdOffUntil = null)

    /** Publishes (and keeps) what [f] makes of the view shown, read and published in one step; without a view nothing is shown. */
    private fun update(pass: Pass? = null, f: (OwnerCheckView) -> OwnerCheckView = { it }) {
        val save = synchronized(setLock) {
            val v = view.value
            // Nothing to show yet, but the pass is still known: a status read sent before it is dropped all the same.
            if (v == null) pass?.let { notePass(it) }
            v?.let { decide(f(it), pass) }
        }
        save?.let(file::write)
    }

    /**
     * A check passed: here or on another device, an unlock's own included. [counts]: with the vault open, not the check an
     * unlock makes ([OwnerCheckView.passes]); [at]: when, on the vault's clock (null: not known); [here]: this phone's own
     * check, whose answer is the newest message from the vault (the lift is then the vault's clock as that answer set it);
     * [spent]: the tries spent since that check was sent.
     */
    private class Pass(val counts: Boolean, val at: Instant?, val here: Boolean = false, val spent: Int = 0)

    /** Which `vault.status` answer is shown. Under [setLock]. */
    private val order = StatusOrder()

    /**
     * When the latest pass known was, on the vault's clock (null: none known): a `vault.held` or an `owner_check_required`
     * answer from before it says nothing of the state after it. Set under [setLock] with the pass's view.
     */
    @Volatile
    private var passedAt: Instant? = null

    /** Checks passed with the vault open in this process ([OwnerCheckView.passes]). */
    private val passCount = java.util.concurrent.atomic.AtomicInteger()

    private val setLock = Any()

    /**
     * [pass]: [v] is the OK of a check that passed; one that [Pass.counts] counts before [v] is published. The count is
     * read and published in one step, so a value built earlier (a slow status read) never publishes a lower one. [stale]
     * is asked in that same step: true, nothing is published (a pass came first) and the answer is false; [keep], after it,
     * makes the value to publish from the one shown.
     */
    private fun set(
        shown: OwnerCheckView,
        pass: Pass? = null,
        keep: (OwnerCheckView?) -> OwnerCheckView = { shown },
        stale: () -> Boolean = { false },
    ): Boolean {
        val save = decide(shown, pass, keep, stale) ?: return false
        file.write(save)
        return true
    }

    /** [set] without the write: what is to be written, or null when nothing was published. */
    private fun decide(
        shown: OwnerCheckView,
        pass: Pass? = null,
        keep: (OwnerCheckView?) -> OwnerCheckView = { shown },
        stale: () -> Boolean = { false },
    ): OrderedFile.Save? = synchronized(setLock) {
        if (stale()) {
            null
        } else {
            val v = keep(view.value)
            if (pass != null) notePass(pass)
            val t = now()
            if (view.value?.gated(t) == true && !v.gated(t)) runCatching { onLift(liftTime(v, pass)) }
            val passes = if (pass?.counts == true) passCount.incrementAndGet() else passCount.get()
            view.value = v.copy(passes = passes)
            // Before the deadline the idle lock's time is the deadline plus the value in force (§3.6.8).
            val d = v.deadline
            if (v.state == OwnerCheckState.OK && d != null && now().isBefore(d)) {
                v.idleAfterSeconds?.let { idleAfterKnown = it }
            }
            val idle = idleFlow.value
            val saved = SavedOwnerCheck.of(v, heldTs).copy(
                presenceUnrecorded = presenceFlow.value, presenceCheckAt = presenceCheckAt?.toString(),
                idleLocked = idle != null, idleAfter = idle?.afterSeconds, idleInForce = idleInForce,
                idleAfterKnown = idleAfterKnown, lockedHere = lockedHere,
            )
            file.next(json.encodeToString(SavedOwnerCheck.serializer(), saved).toByteArray())
        }
    }

    /** The phone's file: a write is numbered under [setLock] and made outside it. */
    private val file = OrderedFile(persist)

    /**
     * When the check that ends a due or held state passed, on the vault's clock: the pass's own time, else the value's
     * deadline less its interval as it runs on this vault (the last pass the vault counts; a staging time scale divides
     * it), never earlier than the latest pass known. Never [passedAt] alone: a pass known before the due state began is
     * earlier than its end, and due-era news would notify. Null: not known.
     */
    private fun liftTime(v: OwnerCheckView, pass: Pass?): Instant? = when {
        // This phone's own check: its answer just set the vault's clock, which [onLift] then falls back to.
        pass?.here == true -> null
        pass?.at != null -> pass.at
        else -> v.deadline?.minusSeconds(TimeScales.divide(v.intervalSeconds, lastTimeScale))?.let { fromDeadline ->
            passedAt?.let { maxOf(it, fromDeadline) } ?: fromDeadline
        }
    }

    /** Under [setLock]: [pass] happened; [passedAt] only ever moves forward. */
    private fun notePass(pass: Pass) {
        order.passed()
        // A passed check ends the run of failures. Another device's may be older than the count known here: the read after it
        // says the count, and until then the lower one stands.
        if (pass.here) estimate = (OwnerCheckView.MAX_FAILURES - pass.spent).coerceAtLeast(0)
        pass.at?.let { at -> if (passedAt?.isAfter(at) != true) passedAt = at }
    }

    private fun restore(): SavedOwnerCheck? = try {
        load()?.takeIf { it.isNotEmpty() }?.let { json.decodeFromString(SavedOwnerCheck.serializer(), String(it)) }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.io.IOException) {
        null
    } catch (_: java.security.GeneralSecurityException) {
        null
    }

    // Last in the class: every property above is set before this runs (InitOrderSourceTest).
    init {
        // (ANDROID-PLAN 0.1.95) The other operations that count as failed checks (§3.6.4) spend the same estimate.
        CheckSink.counter = object : CheckSink.Counter {
            override fun answered() {
                spendEstimate()
            }

            override fun unanswered() {
                spendEstimate() // it may have counted; the owner check's own type is not in the list (see [failed])
            }
        }
    }

    companion object {
        const val REASON_OWNER_CHECK = "owner_check"

        /** (Release L, §3.6.8) `vault.locking`'s reason for the idle lock. */
        const val REASON_IDLE = "idle"

        /** (Release L, §10.8) The idle lock's setting. */
        const val KEY_IDLE = "idle_lock.after_seconds"
        const val KEY_INTERVAL = "owner_check.interval_seconds"
        const val KEY_HOLD = "owner_check.hold"
        private const val CODE_BAD_PIN = "bad_pin"
        private const val CODE_BAD_PASSWORD = "bad_password"
        private const val CODE_BACKOFF = "backoff"
        private const val STATE_LOCKED = "locked"
        private const val STATUS_ACTIVE = "active"
        private const val KIND_ROTATION_FAILED = "identity.rotation_failed"

        /** (0.84.0) How long after a status that found the relay refused it is read once more (before the time scale). */
        private const val RELAY_RECHECK_MS = 60_000L
        private const val PRIORITY_URGENT = "urgent"
        private const val STATUS_AFTER_FAILURE_MS = 5_000L
        private const val HOLD_OFF_MARGIN_MIN = 10L
        val NOTICE_KINDS = setOf("owner_check.failed", "owner_check.locked", "owner_check.hold_changed")
        private val json = Json { ignoreUnknownKeys = true }
    }
}
