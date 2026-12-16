package com.vettid.feature.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.policy.PinPolicy
import com.vettid.core.data.vault.AccountRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.KeptTransfer
import com.vettid.core.data.vault.LockNotice
import com.vettid.core.data.vault.MAX_RETRY_ADVICE_SECONDS
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.MoveUnconfirmed
import com.vettid.core.data.vault.OwnerCheckRepository
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.ReleaseNotes
import com.vettid.core.data.vault.ReleaseNotesRepository
import com.vettid.core.data.vault.UnlockAttempt
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.VaultRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A message under the PIN field. */
sealed interface UnlockMessage {
    data object BadPin : UnlockMessage

    data class UpdateRefused(val code: String) : UnlockMessage

    data class Failed(val kind: FailureKind, val code: String?) : UnlockMessage

    /**
     * (Release R, §11.14.10) "The move didn't finish" failed: this old phone could not open the vault with its own keys
     * after approving a transfer. "Contact VettID within a day of the failed move: it may be repairable."
     */
    data object MoveBackFailed : UnlockMessage

    /**
     * No usable user_guid on this phone ([isNoUserGuid]): it can never unlock. The recover-or-erase notice says it, so the
     * screen shows this only where that notice is not shown (a kept check waiting): its words as plain text, no actions.
     */
    data object NoUserGuid : UnlockMessage
}

/** The unlock's own guard refused for want of a usable user_guid: both the kind and the code, nothing else. */
internal fun isNoUserGuid(r: UnlockAttempt.Failed): Boolean = isNoUserGuid(r.kind, r.code)

/** [isNoUserGuid] for a failure kept as its kind and code (a "Finish the move" that did not open the vault, the update). */
internal fun isNoUserGuid(kind: FailureKind?, code: String?): Boolean =
    kind == FailureKind.NOT_SUPPORTED && code == UnlockAttempt.CODE_NO_USER_GUID

/** Failures that say nothing about this phone's keys (the network, the service): never "the move back failed". */
private val TRANSIENT_FAILURES = setOf(
    FailureKind.NETWORK, FailureKind.SERVICE_PAUSED, FailureKind.VAULT_UNAVAILABLE, FailureKind.NO_RESPONSE,
    FailureKind.RATE_LIMITED, FailureKind.BUSY, FailureKind.RETRY, FailureKind.CLOCK, FailureKind.MANIFEST_UNAVAILABLE,
    // The release list not checked against the public log (VAULT-MESSAGING §11.10.1): nothing was sent, and neither message
    // says anything of the vault or this phone's keys.
    FailureKind.RELEASE_LOG_FAILED, FailureKind.RELEASE_LOG_UPDATE_APP,
)

/**
 * (VAULT-MESSAGING 0.88.17 §3.3, §11.4) Failures the vault gives only after this phone's keys opened the state: never "the
 * move back failed"; their own text is shown.
 */
private val KEYS_OPENED = setOf(FailureKind.STATE_UNREADABLE)

/** Failures that say nothing against this phone's keys: the temporary ones, and those given after the keys opened the state. */
private val NOT_AGAINST_THE_KEYS = TRANSIENT_FAILURES + KEYS_OPENED

/**
 * The message of a failed unlock: on an old phone that keeps its keys after approving a transfer ([keptTransfer]) any
 * failure that is not temporary means its own keys no longer open the vault (`device_secret`, an unreadable answer, …).
 */
internal fun unlockFailedMessage(r: UnlockAttempt.Failed, keptTransfer: Boolean): UnlockMessage =
    // Decided on this phone before anything is sent, so never "the move back failed" (the keys were not tried).
    if (isNoUserGuid(r)) {
        UnlockMessage.NoUserGuid
    } else if (keptTransfer && r.kind !in NOT_AGAINST_THE_KEYS && !openedThenLocked(r.kind, r.code)) {
        UnlockMessage.MoveBackFailed
    } else {
        UnlockMessage.Failed(r.kind, r.code)
    }

/**
 * The vault took the unlock, but a lock came first here (#244): [MoveRepository.CODE_LOCK_PENDING] while that lock is
 * pending, [MoveRepository.CODE_NOT_OPENED] after the vault's own lock. This phone's keys worked, so never "the move back
 * failed"; the unlock screen says what happened (`unlock_lock_pending`, `unlock_not_opened`).
 */
internal fun openedThenLocked(kind: FailureKind, code: String?): Boolean =
    kind == FailureKind.OTHER && (code == MoveRepository.CODE_LOCK_PENDING || code == MoveRepository.CODE_NOT_OPENED)

/** Immutable UI state of the unlock screen. */
private const val KEPT_MS_PER_SECOND = 1_000L

/** (#19722) The longest wait before the owner check's times are judged again on the unlock screen. */
internal const val JUDGE_STEP_MS = 30_000L

/**
 * (#19722) When the unlock screen judges [v] again after [now]: its deadline or its idle lock's time, the earlier of those
 * still ahead; null when neither is (nothing more changes with time).
 */
internal fun nextJudgement(v: com.vettid.core.data.vault.OwnerCheckView?, now: Instant): Instant? =
    listOfNotNull(v?.deadline, v?.idleLockAt).filter { it.isAfter(now) }.minOrNull()

data class UnlockUiState(
    val loading: Boolean = true,
    /**
     * (Release R, §11.14.10) This phone approved a transfer and keeps the keys until the new phone has finished the
     * move: the screen says so, and its unlock is "The move didn't finish".
     */
    val keptTransfer: Boolean = false,
    /**
     * (§11.14.10; owner decision 2026-10-23) The 7 days are over and the vault has not confirmed the move yet: this phone
     * keeps its keys and says "Your vault has not confirmed the move to this phone…", instead of any erase offer (also
     * after the relay's `token_revoked`): the phone's keys go only on the vault's own answer.
     */
    val keptCheckWaiting: Boolean = false,
    /** (STAGING-TIME-SCALE, S10) How long the kept transfer lasts at most: 7 days, divided by the time scale at the approval. */
    val keptForSeconds: Long = KeptTransfer.KEEP_MS / KEPT_MS_PER_SECOND,
    /** (STAGING-TIME-SCALE) A staging build adds its note to the kept transfer's text. */
    val stagingNote: Boolean = false,
    val email: String? = null,
    val preflight: PreflightInfo? = null,
    val preflightError: FailureKind? = null,
    /** The member read the "vault software was updated" notice (§11.10.6). */
    val updateAcknowledged: Boolean = false,
    /** What's new in the offered release (ANDROID-PLAN 0.1.31); null while it loads. Never gates the unlock. */
    val notes: ReleaseNotes? = null,
    val pin: String = "",
    val busy: Boolean = false,
    val message: UnlockMessage? = null,
    /** Seconds until the enclave's backoff allows another try (§11.8). */
    val waitSeconds: Long = 0,
    /**
     * Seconds until the paused vault service asked to be tried again (`Retry-After` of `503 vault_unavailable`,
     * MEMBER-API 1.2.0). Nothing retries by itself: the member's next try (PIN or "Try again") waits for it.
     */
    val serviceWaitSeconds: Long = 0,
    /**
     * Seconds until the vault, whose relay refused its registration (`retry` with `retry_after`, at most an hour), asked to
     * be tried again. Advice only (owner a, #28178): the vault does not enforce it, so Unlock stays usable; the screen counts
     * it down. A new attempt clears it.
     */
    val retryWaitSeconds: Long = 0,
    val recoveryPending: Boolean = false,
    /**
     * A cancel of the recovery did not end it (`bad_pin`, `backoff` while that waits, a failure, a new PIN asked for): the
     * recovery stays pending (the vault applies the cancel only after a correct PIN), the PIN typed is cleared, and the keypad
     * asks for it again, with any wait, for the cancel alone.
     */
    val cancelPinAsked: Boolean = false,
    val stateRollback: Boolean = false,
    /**
     * The vault answered `signer_refused` (VAULT-MESSAGING 0.27.0 §11.7.1): its release does not accept this
     * installation of VettID. A state of its own, not a wrong PIN: no count, no wait, and the same answer
     * whatever PIN is sent. Cleared by any other answer of the vault.
     */
    val signerRefused: Boolean = false,
    /** The member opened "How to recover your vault" under that notice. */
    val signerHelp: Boolean = false,
    /**
     * The last unlock's result was unreadable, as a phone the vault no longer knows sees it (§11.4: random
     * bytes): "Erase VettID from this phone" is offered. Cleared by any answer that shows the vault knows
     * this phone (a sealed result); a network failure leaves it as it was.
     */
    val notRecognised: Boolean = false,
    /**
     * This phone no longer holds the vault's keys (`device_secret`): erase-or-recover is offered, "Recover your vault"
     * first. Screen state: kept while the member types (the failure's message goes) and through a failure that did not
     * reach the vault (a network failure, a pause, a busy service); cleared by any answer of the vault (an attestation
     * or `transfer_incomplete` refusal included) and by a new release check. Also set when this phone has no usable
     * `user_guid`, which no update will add: read when the screen opens and at every new release check
     * ([noUserGuid], owner decision a, 2026-11-19), and by an unlock answered `no_user_guid`.
     */
    val keysGone: Boolean = false,
    /**
     * This phone has no usable user_guid ([com.vettid.core.data.vault.VaultRepository.userGuidUsable], read when the screen
     * loads, or an unlock answered `no_user_guid`): no PIN can ever open the vault here, so none is asked for, and the
     * recover-or-erase notice ([keysGone]) shows at once (owner decision a, 2026-11-19).
     */
    val noUserGuid: Boolean = false,
    /**
     * The open app was sent here because the relay kept refusing this phone's messages to the vault
     * ([VaultRepository.refusedByVault]): a phone replaced while the vault stayed unlocked on the new one never
     * sees this screen otherwise. Not proof: the PIN asks the enclave, and an unreadable result then sets
     * [notRecognised]. Nothing is erased without the member's confirmation.
     */
    val refused: Boolean = false,
    /**
     * The lock the member asked for ([VaultRepository.lockNotice]): on its way (nothing failed yet), or the vault
     * could not be told and may still be open (this phone is locked all the same and keeps trying), or it has now
     * confirmed.
     */
    val lock: LockNotice = LockNotice.None,
    /** The erase confirmation dialog is open. */
    val eraseConfirm: Boolean = false,
    /** The erase runs. */
    val erasing: Boolean = false,
    /**
     * The vault is past its owner-check deadline, as this phone last learnt (VAULT-MESSAGING §3.6.5): the
     * credential password is asked for with the PIN, and the check follows the unlock.
     */
    val checkDue: Boolean = false,
    val password: String = "",
    /** The vault locked after ten failed checks (§3.6.4). */
    val lockedByOwnerCheck: Boolean = false,
    /**
     * (VAULT-MESSAGING 0.29.0 §3.6.8, release L) The vault locked itself because no check was passed in time: said here,
     * with the unlock and the check on the same screen.
     */
    val idleLocked: com.vettid.core.data.vault.IdleLocked? = null,
    /**
     * (Release R, ANDROID-PLAN "Other screens") The vault has a phone secret: cancelling a recovery from here sends the
     * owner check at once, so the password is asked for with it.
     */
    val phoneSecret: Boolean = false,
    /**
     * (Release R, §11.14.10) Why the last "Finish the move" did not open the vault (`transfer_incomplete`: "Approve it
     * again on your old phone", a wrong PIN, a wait), said here after its lock sent the app to this screen.
     */
    val moveFailure: com.vettid.core.data.vault.MoveFailure? = null,
    /**
     * (VAULT-MESSAGING 0.44.0 §11.14.9 step 5) A PIN change got no answer and is not decided yet: the screen asks for the
     * previous PIN ("Enter your previous PIN"), which goes with the current record.
     */
    val previousPinStep: Boolean = false,
    /**
     * The previous PIN got `device_secret`: the change went through, and the screen asks for the new PIN ("Your PIN change
     * went through. Enter your new PIN."), which the next unlock tries with the new record.
     */
    val newPinStep: Boolean = false,
    /**
     * (ANDROID-PLAN 0.1.54) The stored marker of a release move that is not confirmed; with `failed`, "Return to release N"
     * is offered above the keypad at every start until the marker is cleared.
     */
    val move: MoveUnconfirmed? = null,
    /** The "Return to release N?" confirmation is open. */
    val returnConfirm: Boolean = false,
    /** The member confirmed "Return" without a PIN typed: the keypad asks for it, and the PIN goes to the way back. */
    val returnAsked: Boolean = false,
) {
    /** (0.1.54 point 3) "Return to release N" is offered: the marker has `failed`. */
    val returnOffered: Boolean get() = move?.failed == true && !noUserGuid

    /** The PIN for the way back may be typed: offered, and nothing running or waiting. */
    val returnPinAllowed: Boolean get() = returnOffered && waitSeconds == 0L && serviceWaitSeconds == 0L && !busy && !erasing

    /** The way back may be started with the PIN typed. */
    val returnSubmitAllowed: Boolean get() = returnPinAllowed && PinPolicy.wellFormed(pin)

    /**
     * "Cancel the recovery and unlock" may be pressed whenever it would be sent: a PIN, no wait, the password when the owner
     * check is due, and with a phone secret the password for its owner check too (after a cancel that did not end the
     * recovery, [cancelPinAsked], a new PIN is typed first).
     */
    val cancelAllowed: Boolean
        get() = recoveryPending && !busy && (!phoneSecret || password.isNotEmpty()) && submitAllowed

    /**
     * The vault cannot be opened from here and erasing this phone would not help (owner decision: a way forward, no
     * erase): the vault's release ended, or a rollback of the release or of the vault's state. The screen offers
     * "Recover your vault" (the account site) and contacting VettID support. Nothing unlocks or opens anything.
     */
    val recoverOnly: Boolean
        get() = preflightError == FailureKind.RELEASE_ENDED || preflight?.rollback == true || stateRollback

    /**
     * "Erase VettID from this phone" is offered: an unlock the vault did not recognise, or this phone's keys are gone;
     * never on a [recoverOnly] screen, which wins over both.
     */
    val eraseOffered: Boolean get() = eraseReady && !recoverOnly && !keptCheckWaiting && (notRecognised || keysGone)

    /**
     * An erase may be offered: not while the release is checked, and for a phone with no usable user_guid only after a check
     * that answered (a failed one could not rule out an ended release or a rollback, where erasing would not help).
     */
    private val eraseReady: Boolean get() = !loading && (!noUserGuid || preflight != null && preflightError == null)

    /** The recover-or-erase notice of a phone without the vault's keys is on the screen (the screen's own choice). */
    val stuckNoticeShown: Boolean get() = eraseReady && !recoverOnly && !keptCheckWaiting && !notRecognised && keysGone

    /**
     * The recover-or-erase words alone, with no actions: this phone has no usable user_guid but the notice with its
     * actions is not shown (a kept check waits, owner decision a, 2026-11-18), or an unlock answered `no_user_guid`
     * there. Not beside an ended release or a rollback, nor beside the move card of the same failure.
     */
    val stuckWordsOnly: Boolean
        get() = (noUserGuid || message == UnlockMessage.NoUserGuid) && !loading && !eraseOffered && !recoverOnly && !moveNoUserGuid

    /**
     * (Owner decision a, 2026-11-19) A phone with no usable user_guid after a release check that failed: "Recover your vault"
     * beside the recover-or-erase words, whichever card carries them ([stuckWordsOnly], or the move card of a "Finish the
     * move" refused for the same reason), next to "Try again", so a check that never succeeds still leaves a way forward. No
     * erase: a failed check could not rule out an ended release or a rollback ([eraseReady]). Not on a [recoverOnly] screen
     * (its own notice recovers), nor while a kept check waits (the words alone there, owner decision a, 2026-11-18).
     */
    val recoverBesideRetry: Boolean
        get() = noUserGuid && preflightError != null && !loading && !recoverOnly && !keptCheckWaiting

    /** The last "Finish the move" was refused for want of a usable user_guid ([isNoUserGuid]). */
    val moveNoUserGuid: Boolean get() = moveFailure?.let { isNoUserGuid(it.kind, it.code) } == true

    /** Whether "Try again" (after a failed release check) may be pressed now. */
    val retryAllowed: Boolean get() = serviceWaitSeconds == 0L && !loading

    /** Whether the PIN may be entered and sent now. */
    val pinAllowed: Boolean
        get() {
            val p = preflight ?: return false
            // Never a PIN while the last check of the vault's software failed (an earlier check does not count).
            if (preflightError != null) return false
            if (noUserGuid) return false
            return !p.rollback && (!p.softwareUpdated || updateAcknowledged) && waitSeconds == 0L && serviceWaitSeconds == 0L && !busy
        }

    /** Whether the unlock may be sent: a PIN, and with a check due, the password too. */
    val submitAllowed: Boolean get() = pinAllowed && PinPolicy.wellFormed(pin) && (!checkDue || password.isNotEmpty())

    override fun toString(): String =
        "UnlockUiState(loading=$loading, busy=$busy, message=$message, wait=$waitSeconds, serviceWait=$serviceWaitSeconds, " +
            "retryWait=$retryWaitSeconds, " +
            "refused=$refused, signerRefused=$signerRefused, " +
            "notRecognised=$notRecognised, erasing=$erasing, checkDue=$checkDue)"
}

/** What the unlock screen can ask for. */
@Suppress("TooManyFunctions")
interface UnlockActions {
    fun retryPreflight()
    fun acknowledgeUpdate()
    fun setPin(v: String)

    /** The credential password, asked for with the PIN when the owner check is due (§3.6.5). */
    fun setPassword(v: String)
    fun submit()
    fun cancelRecoveryAndUnlock()

    /** Shows or hides the recovery and transfer help under the `signer_refused` notice. */
    fun showSignerHelp(show: Boolean)

    /** Opens the "Erase VettID from this phone" confirmation (only when [UnlockUiState.eraseOffered]). */
    fun askErase()

    /** Closes it; nothing is erased. */
    fun dismissErase()

    /** Tries the unconfirmed lock again now. */
    fun retryLock() = Unit

    /** The member has read that the vault confirmed the lock. */
    fun dismissLockNotice() = Unit

    /** (Release L) "Lock it now" on "Your vault was opened again". */
    fun lockAgain() = Unit

    /** The member has read why "Finish the move" did not finish. */
    fun dismissMoveFailure() = Unit

    /** The member confirmed: erases this phone ([AccountRepository.eraseThisPhone]), then the welcome screen. */
    fun confirmErase()

    /** (ANDROID-PLAN 0.1.54) "Return to release N": opens its confirmation (only when [UnlockUiState.returnOffered]). */
    fun askReturn() = Unit

    /** Closes it, and drops a "Return" waiting for its PIN; nothing is sent. */
    fun dismissReturn() = Unit

    /** "Return", confirmed: with the PIN typed the way back starts; without one the keypad asks for it first. */
    fun confirmReturn() = Unit
}

/**
 * The vault unlock (§11.4): first the release check (§11.10.6: refuse an
 * older release, announce a newer one before the PIN, offer the newest
 * active release), then the PIN, the enclave's answer and its backoff, the
 * recovery-pending refusal (§11.11.4) and the state-rollback warning. An
 * unlock the vault did not recognise (an unreadable result: a phone replaced
 * while it was offline longer than the relay keeps its `device.unlinked`)
 * offers "Erase VettID from this phone" (owner decision, 2026-10-05). So does
 * one after the open app was sent here because the relay kept refusing this
 * phone's messages to the vault ([UnlockUiState.refused]); the refusals alone
 * offer nothing and never erase.
 */
@Suppress("TooManyFunctions")
@HiltViewModel
class UnlockViewModel @Inject constructor(
    private val vault: VaultRepository,
    private val account: AccountRepository,
    private val ownerCheck: OwnerCheckRepository,
    private val releaseNotes: ReleaseNotesRepository,
) : ViewModel(), UnlockActions {
    private val state = MutableStateFlow(
        UnlockUiState(email = account.account.value?.emailHint?.takeIf { it.isNotEmpty() }, phoneSecret = vault.usesPhoneSecret),
    )
    val uiState: StateFlow<UnlockUiState> = state.asStateFlow()
    private var ticker: Job? = null

    /** (#19722) Whether the screen is started and composed ([setVisible]): only then is the owner check judged again as time passes. */
    private val visible = MutableStateFlow(false)

    /**
     * [s] with the owner check judged at [now], one judgement for the screen's re-judging and for the tap: due when the
     * deadline passed, the vault was locked by the checks, or the idle lock's time passed (which also says why it locked).
     * (ANDROID-PLAN 0.1.95) A lock found by a read, cause unknown: locked, but not "ten wrong checks"; the password is asked
     * for only what is used, and a lock of unknown cause is not a check that is due.
     */
    private fun judged(s: UnlockUiState, now: Instant): UnlockUiState {
        val locked = ownerCheck.lockedByOwnerCheck.value && !ownerCheck.lockCauseUnknown.value
        val idle = ownerCheck.idleLockedNow(now)
        val due = ownerCheck.ownerCheck.value?.gated(now) == true
        return s.copy(checkDue = due || locked || idle != null, lockedByOwnerCheck = locked, idleLocked = idle)
    }

    /** The screen's start (true), and its stop or its leaving the composition (false). */
    fun setVisible(shown: Boolean) {
        visible.value = shown
        // A return reads the wait's clock again at once, not at the ticker's next step.
        if (shown) state.update { if (it.retryWaitSeconds > 0) it.copy(retryWaitSeconds = retryLeft()) else it }
    }

    /** Whether the screen counts as shown ([setVisible]); for the screen's own wiring test. */
    @androidx.annotation.VisibleForTesting
    internal val shown: Boolean get() = visible.value

    /**
     * The wall clock the owner check's times are judged against; tests set a virtual one before the first collection. A
     * test that calls [setVisible] with a deadline ahead must set it: with the real clock, virtual delays never reach it.
     */
    @androidx.annotation.VisibleForTesting
    internal var clock: () -> Instant = Instant::now
    private var serviceTicker: Job? = null
    private var retryTicker: Job? = null

    /**
     * The clock a refused registration's wait is counted on: it counts deep sleep, and a wall-clock change moves
     * nothing. Tests set a virtual one.
     */
    @androidx.annotation.VisibleForTesting
    internal var elapsed: () -> Long = android.os.SystemClock::elapsedRealtime

    /** When ([elapsed]) the wait asked for by the last `retry` ends. */
    private var retryUntil = 0L

    /** Bumped by each attempt and each fresh lock: an older attempt's `retry` sets no wait or text after it. */
    private var retryTurn = 0L
    private var notesJob: Job? = null

    init {
        retryPreflight()
        viewModelScope.launch { vault.refusedByVault.collect { r -> state.update { it.copy(refused = r) } } }
        viewModelScope.launch {
            vault.lockNotice.collect { n ->
                // A new lock (a new Unconfirmed, by its time asked) supersedes an unlock's advice: its wait and text go. An
                // earlier lock's retries or its end (ConfirmedLate, OpenedAgain) are not news about this attempt.
                if (newLock(state.value.lock, n)) dropRetry()
                state.update { it.copy(lock = n) }
            }
        }
        viewModelScope.launch {
            vault.transferKeptSince.collect { k ->
                state.update { it.copy(keptTransfer = k != null, keptForSeconds = vault.transferKeepSeconds) }
            }
        }
        viewModelScope.launch { vault.transferCheckWaiting.collect { w -> state.update { it.copy(keptCheckWaiting = w) } } }
        viewModelScope.launch { vault.timeScale.collect { t -> state.update { it.copy(stagingNote = t.stagingNote) } } }
        viewModelScope.launch { vault.finishMoveFailure.collect { f -> state.update { it.copy(moveFailure = f) } } }
        // ANDROID-PLAN 0.1.54: the offer follows the stored marker (a cleared marker takes the offer, and its dialog, away).
        viewModelScope.launch {
            vault.moveUnconfirmed.collect { m ->
                state.update {
                    val offered = m?.failed == true
                    it.copy(move = m, returnConfirm = it.returnConfirm && offered, returnAsked = it.returnAsked && offered)
                }
            }
        }
        // §11.14.9 step 5: which PIN is asked for follows the vault manager's state, so that the PIN typed is always the
        // one the next unlock sends with the matching record (also on a screen made afresh).
        viewModelScope.launch {
            combine(vault.pinChangeUnresolved, vault.newPinAsked) { u, n -> u to (u && n) }
                .collect { (u, n) -> state.update { it.copy(previousPinStep = u, newPinStep = n) } }
        }
        viewModelScope.launch {
            combine(
                ownerCheck.ownerCheck, ownerCheck.lockedByOwnerCheck, ownerCheck.idleLocked, ownerCheck.lockCauseUnknown,
            ) { v, _, _, _ -> v }
                .combine(visible) { v, shown -> v to shown }
                .collectLatest { (v, shown) ->
                    // (#19722) Judged again when the deadline or the idle lock's time passes while the screen is shown,
                    // and at each return to it: the view is kept across a lock, but the time it is judged at moves on.
                    while (true) {
                        val now = clock()
                        state.update { judged(it, now) }
                        // Away from the screen nothing waits: a return judges again.
                        val next = nextJudgement(v, now)?.takeIf { shown } ?: break
                        // In steps of at most [JUDGE_STEP_MS]: a delay does not run in deep sleep, the deadline's clock does.
                        delay(java.time.Duration.between(now, next).toMillis().coerceIn(1, JUDGE_STEP_MS))
                    }
                }
        }
    }

    override fun retryPreflight() {
        if (state.value.serviceWaitSeconds > 0) return
        // The result of an earlier check goes too: no PIN is asked for until this one has verified the vault's software.
        // So does an open erase confirmation: it does not come back by itself while the check runs or after it.
        // A phone with no usable user_guid is told so at once: recover-or-erase, with no PIN to try first.
        val noGuid = !vault.userGuidUsable
        state.update {
            it.copy(loading = true, preflightError = null, preflight = null, keysGone = noGuid, noUserGuid = noGuid, eraseConfirm = false)
        }
        viewModelScope.launch {
            try {
                val p = vault.preflight()
                state.update {
                    it.copy(loading = false, preflight = p, notes = null)
                }
                loadNotes(p)
            } catch (e: VaultFailure) {
                state.update { it.copy(loading = false, preflightError = e.kind) }
                if (e.kind == FailureKind.SERVICE_PAUSED) startServiceWait(e.retryAfterSeconds)
            }
        }
    }

    /** What's new for the offer (ANDROID-PLAN 0.1.31): information only, it never holds the unlock up. */
    private fun loadNotes(p: PreflightInfo) {
        val offer = p.offer?.takeIf { !p.rollback } ?: return
        notesJob?.cancel()
        notesJob = viewModelScope.launch {
            val n = releaseNotes.whatsNew(offer, p.between)
            state.update { if (it.preflight?.offer == offer) it.copy(notes = n) else it }
        }
    }

    override fun acknowledgeUpdate() = state.update { it.copy(updateAcknowledged = true) }

    override fun setPin(v: String) = state.update { it.copy(pin = PinPolicy.digits(v), message = null) }

    override fun setPassword(v: String) = state.update { it.copy(password = v, message = null) }

    override fun submit() = when {
        state.value.returnAsked -> wayBack()
        // With a recovery pending, only "Cancel the recovery and unlock" sends: never a plain unlock.
        state.value.recoveryPending -> Unit
        else -> attempt(cancelRecovery = false)
    }

    override fun askReturn() = state.update { if (it.returnOffered && !it.busy && !it.erasing) it.copy(returnConfirm = true) else it }

    override fun dismissReturn() = state.update { it.copy(returnConfirm = false, returnAsked = false) }

    override fun confirmReturn() {
        val s = state.value
        if (!s.returnConfirm) return
        state.update { it.copy(returnConfirm = false) }
        // The unlock screen's PIN is used, or the keypad asks for it first (ANDROID-PLAN 0.1.54 point 3).
        if (s.returnSubmitAllowed) wayBack() else state.update { it.copy(returnAsked = it.returnOffered, message = null) }
    }

    /**
     * The way back, with the PIN typed, only after the member's confirmed "Return to release N": the release update's own
     * steps run it and show it over this screen ([VaultRepository.returnToPreviousRelease]). The PIN is dropped here.
     */
    private fun wayBack() {
        val s = state.value
        if (!s.returnSubmitAllowed) return
        val started = vault.returnToPreviousRelease(s.pin)
        state.update {
            if (started) {
                it.copy(pin = "", returnAsked = false, message = null)
            } else {
                // Nothing was sent (an update is shown, or the offer just went): said, and the member chooses again.
                val why = UnlockMessage.Failed(FailureKind.OTHER, CODE_RETURN_NOT_STARTED)
                it.copy(pin = "", returnAsked = it.returnOffered, message = why)
            }
        }
    }

    override fun cancelRecoveryAndUnlock() {
        if (!state.value.cancelAllowed) return
        attempt(cancelRecovery = true)
    }

    override fun showSignerHelp(show: Boolean) = state.update { it.copy(signerHelp = show && it.signerRefused) }

    override fun askErase() = state.update { if (it.eraseOffered && !it.erasing) it.copy(eraseConfirm = true) else it }

    override fun dismissErase() = state.update { it.copy(eraseConfirm = false) }

    override fun retryLock() = vault.retryLock()

    override fun dismissLockNotice() = vault.dismissLockNotice()

    override fun lockAgain() {
        dropRetry()
        viewModelScope.launch { vault.lockAgain() }
    }

    override fun dismissMoveFailure() = vault.acknowledgeFinishMoveFailure()

    override fun confirmErase() {
        val s = state.value
        if (!s.eraseConfirm || !s.eraseOffered || s.erasing) return
        state.update { it.copy(eraseConfirm = false, erasing = true, pin = "") }
        // The phase becomes SignedOut at the end: the root shows the welcome screen and drops this screen.
        viewModelScope.launch { account.eraseThisPhone() }
    }

    @Suppress("CyclomaticComplexMethod") // one branch per §11.4 answer
    private fun attempt(cancelRecovery: Boolean) {
        val s = state.value
        if (!s.submitAllowed || s.erasing) return
        // (#19722) Judged again at the tap: a check that came due since the screen last judged asks for the password first,
        // and nothing is sent yet.
        val now = clock()
        if (!s.checkDue && judged(s, now).checkDue) {
            state.update { judged(it, now) }
            return
        }
        retryTicker?.cancel()
        val turn = ++retryTurn
        state.update { it.copy(busy = true, message = null, retryWaitSeconds = 0) }
        viewModelScope.launch {
            // The PIN only unlocks (Rule 3): the update is approved on the release gate's own screen once the vault is open.
            val r = if (cancelRecovery && s.phoneSecret) {
                // Release R: after a cancel from the app, the owner check at once, which records the member's presence.
                vault.unlockCancellingRecovery(s.pin, s.password)
            } else if (s.checkDue) {
                vault.unlockWithCheck(s.pin, s.password, cancelRecovery = cancelRecovery)
            } else {
                vault.unlock(s.pin, cancelRecovery = cancelRecovery)
            }
            // §3.6.5: the password is not kept beyond the unlock and the check that follows it.
            state.update {
                it.copy(
                    password = "", notRecognised = notRecognisedAfter(r, it.notRecognised),
                    signerRefused = signerRefusedAfter(r, it.signerRefused),
                    keysGone = keysGoneAfter(r, it.keysGone),
                    noUserGuid = it.noUserGuid || r is UnlockAttempt.Failed && isNoUserGuid(r),
                    cancelPinAsked = cancelRecovery && it.recoveryPending &&
                        r != UnlockAttempt.Success && r != UnlockAttempt.RecoveryPending,
                )
            }
            when (r) {
                // §11.7.1: not a PIN failure: no "wrong PIN" text, no count, no backoff. The notice says what to do.
                UnlockAttempt.SignerRefused -> state.update { it.copy(busy = false, pin = "", message = null) }
                UnlockAttempt.Success -> state.update { it.copy(busy = false, pin = "", recoveryPending = false) }
                // §11.14.9 step 5: decided before any PIN was tested; the PIN typed is not reused for the new record (the
                // screen asks for the new PIN from [VaultRepository.newPinAsked]).
                UnlockAttempt.NewPinNeeded -> state.update { it.copy(busy = false, pin = "", message = null) }
                is UnlockAttempt.BadPin -> {
                    state.update { it.copy(busy = false, pin = "", message = UnlockMessage.BadPin) }
                    startBackoff(r.retryAfterSeconds)
                }
                is UnlockAttempt.Backoff -> {
                    state.update { it.copy(busy = false, pin = "") }
                    startBackoff(r.retryAfterSeconds)
                }
                // The PIN stays in memory so that "cancel the recovery and unlock" can resend it.
                UnlockAttempt.RecoveryPending -> state.update { it.copy(busy = false, recoveryPending = true) }
                UnlockAttempt.StateRollback -> state.update { it.copy(busy = false, pin = "", stateRollback = true) }
                is UnlockAttempt.UpdateRefused -> state.update { it.copy(busy = false, pin = "", message =
                    UnlockMessage.UpdateRefused(r.code)) }
                is UnlockAttempt.Failed -> {
                    // A `retry` after a fresh lock (or a newer attempt) is not this screen's news any more.
                    val stale = r.kind == FailureKind.RETRY && turn != retryTurn
                    // Always stored; the screen decides from the current state whether the notice already says it.
                    state.update {
                        it.copy(busy = false, pin = "", message = if (stale) null else unlockFailedMessage(r, s.keptTransfer))
                    }
                    // A paused service (503, never proof of anything, never a wipe): wait as it asked, no automatic retry.
                    if (r.kind == FailureKind.SERVICE_PAUSED) startServiceWait(r.retryAfterSeconds)
                    // A refused relay registration: how long to wait, counted down; nothing is held (advice).
                    if (r.kind == FailureKind.RETRY && !stale) startRetryWait(r.retryAfterSeconds)
                }
            }
        }
    }

    /**
     * An unreadable answer: the vault may not know this phone. A wrong PIN, a backoff, a success and the other
     * sealed answers show that it does; other failures (network, refusals) say nothing either way. The member API
     * refusing this phone's app key (`401`, MEMBER-API 2.0.0: another phone's key replaced it at a transfer or a
     * recovery) is no proof either, but the member may then erase VettID here too.
     */
    private fun notRecognisedAfter(r: UnlockAttempt, before: Boolean): Boolean =
        if (r is UnlockAttempt.Failed) r.code == CODE_UNREADABLE || r.kind == FailureKind.UNAUTHORIZED || before else false

    /**
     * Whether the `signer_refused` notice stays: set by that answer, cleared by any other sealed answer (the
     * vault accepted this installation's signer after all, e.g. on another release), kept through failures that
     * never reached the enclave (network, a paused service).
     */
    private fun keysGoneAfter(r: UnlockAttempt, before: Boolean): Boolean = when {
        r is UnlockAttempt.Failed && r.kind == FailureKind.DEVICE_SECRET -> true
        // No usable user_guid (a move an older build completed without one, or a damaged record): nothing will ever add it,
        // so this phone cannot unlock; the same recover-or-erase notice (owner decision a, 2026-11-18).
        r is UnlockAttempt.Failed && isNoUserGuid(r) -> true
        r is UnlockAttempt.Failed && r.kind in TRANSIENT_FAILURES -> before
        else -> false
    }

    private fun signerRefusedAfter(r: UnlockAttempt, before: Boolean): Boolean = when (r) {
        UnlockAttempt.SignerRefused -> true
        is UnlockAttempt.Failed -> before
        else -> false
    }

    private fun startBackoff(seconds: Long) {
        if (seconds <= 0) return
        ticker?.cancel()
        state.update { it.copy(waitSeconds = seconds) }
        ticker = viewModelScope.launch {
            while (state.value.waitSeconds > 0) {
                delay(TICK_MS)
                state.update { it.copy(waitSeconds = (it.waitSeconds - 1).coerceAtLeast(0)) }
            }
        }
    }

    /** Counts [UnlockUiState.serviceWaitSeconds] down; the member tries again when it reaches 0. */
    private fun startServiceWait(seconds: Long) {
        if (seconds <= 0) return
        serviceTicker?.cancel()
        state.update { it.copy(serviceWaitSeconds = seconds) }
        serviceTicker = viewModelScope.launch {
            while (state.value.serviceWaitSeconds > 0) {
                delay(TICK_MS)
                state.update { it.copy(serviceWaitSeconds = (it.serviceWaitSeconds - 1).coerceAtLeast(0)) }
            }
        }
    }

    /**
     * Shows [UnlockUiState.retryWaitSeconds] until [retryUntil] on [elapsed]; display only, Unlock stays usable meanwhile.
     * Each step reads the clock again, so a step late (deep sleep, a busy main thread) shows the time really left.
     */
    private fun startRetryWait(asked: Long) {
        if (asked <= 0) return
        // At most an hour here too, whatever path brought it (the sealed refusal caps it already), so `* 1000` cannot overflow.
        val seconds = asked.coerceAtMost(MAX_RETRY_ADVICE_SECONDS)
        retryTicker?.cancel()
        retryUntil = elapsed() + seconds * MS_PER_SECOND
        state.update { it.copy(retryWaitSeconds = seconds) }
        retryTicker = viewModelScope.launch {
            while (state.value.retryWaitSeconds > 0) {
                delay(TICK_MS)
                state.update { it.copy(retryWaitSeconds = retryLeft()) }
            }
        }
    }

    /** Whole seconds until [retryUntil], rounded up. */
    private fun retryLeft(): Long = ((retryUntil - elapsed()).coerceAtLeast(0) + MS_PER_SECOND - 1) / MS_PER_SECOND

    /** Whether [n] is the notice of a lock begun after [old]'s: a new [LockNotice.Unconfirmed], not a retry of the same one. */
    private fun newLock(old: LockNotice, n: LockNotice): Boolean =
        n is LockNotice.Unconfirmed && (old !is LockNotice.Unconfirmed || old.askedAt != n.askedAt)

    /** A fresh lock: the last attempt's advice goes, and an attempt still on its way sets none ([retryTurn]). */
    private fun dropRetry() {
        retryTurn++
        retryTicker?.cancel()
        state.update {
            val retrying = (it.message as? UnlockMessage.Failed)?.kind == FailureKind.RETRY
            it.copy(retryWaitSeconds = 0, message = if (retrying) null else it.message)
        }
    }

    companion object {
        /** (ANDROID-PLAN 0.1.54) The way back could not start; nothing was sent. */
        const val CODE_RETURN_NOT_STARTED = "return_not_started"

        /** The unlock result this phone could not read ([com.vettid.core.data.vault.VaultFailure] code). */
        const val CODE_UNREADABLE = "unreadable_result"

        private const val TICK_MS = 1000L
        private const val MS_PER_SECOND = 1000L
    }
}
