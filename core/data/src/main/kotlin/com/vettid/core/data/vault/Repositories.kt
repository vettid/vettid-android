package com.vettid.core.data.vault

import com.vettid.core.altchan.RecoveryCode
import com.vettid.core.altchan.TypedRecoveryCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/** Pages on this build's account site, built from [AccountRepository.apiOrigin] (production, staging, or the dev stack's own). */
object AccountSite {
    /** MEMBER-API 2.1.0: the account site's "Delete my vault and start over". */
    const val START_OVER_PATH = "/account/vault/deletion/"

    /** The account site's page that deletes the whole VettID account (Google Play requires a link to it from the app). */
    const val DELETE_ACCOUNT_PATH = "/account/delete/"

    fun url(origin: String, path: String): String = origin.trimEnd('/') + path
}

/** No transfer kept ([VaultRepository.transferKeptSince]'s default). */
val NO_KEPT_TRANSFER: StateFlow<Instant?> = MutableStateFlow(null)

/** No failure: the default of a flow of a [FailureKind] (a change hold, a release check's failure). */
val NO_FAILURE: StateFlow<FailureKind?> = MutableStateFlow(null)

/** No failed "Finish the move" ([VaultRepository.finishMoveFailure]'s default). */
val NO_MOVE_FAILURE: StateFlow<MoveFailure?> = MutableStateFlow(null)

private const val KEEP_MS_PER_SECOND = 1_000L

/** No move to finish ([VaultRepository.finishMovePending]'s default). */
val NO_MOVE_TO_FINISH: StateFlow<Boolean> = MutableStateFlow(false)

/** No change being decided ([VaultRepository.changeCheck]'s default). */
val NO_CHANGE_CHECK: StateFlow<ChangeCheck?> = MutableStateFlow(null)

/**
 * The answer to `vault.recovery.open` (§11.14.6): [code] `ok` or one of the result codes (`wrong`, `wrong_again`,
 * `attempt_lost`, `quiet`, `wait`, `busy`, `retry`, `stored_mismatch`, `exhausted`, `closed`, `not_armed`,
 * `counter_unavailable`, …); [used] of 10 attempts when the counter answered; [retryAt] with `quiet`, `wait`, and a
 * wrong or lost attempt that began a wait.
 */
data class RecoveryOpenOutcome(
    val code: String,
    val used: Int? = null,
    val retryAt: Instant? = null,
    /** The open before this one was taken by the member API and got no answer (§11.14.6 "A right entry…"). */
    val afterUnanswered: Boolean = false,
    /**
     * The vault had already answered `ok` and made this phone its app, but the phone could not finish opening it: [code]
     * is then the answer of this phone's own unlock (`bad_pin`, `backoff`, …), and nothing of the recovery was used.
     */
    val opened: Boolean = false,
    /**
     * (0.34.0) Whether THIS request used an attempt, as the vault says (`attempt_used`, REQUIRED in every result: an answer
     * without it is unreadable and is never an outcome). Required here too, so that no outcome the app makes leaves it out.
     */
    val attemptUsed: Boolean,
    /**
     * (ANDROID-PLAN 0.1.78) The lost-ok unlock after `409 key_in_use` has been refused for a day: the approved text "Your
     * vault took this phone, but it cannot be unlocked right now. Contact VettID." Nothing is forgotten.
     */
    val contactVettid: Boolean = false,
    /**
     * (ANDROID-PLAN 0.1.80, DRAFT text `recover_could_not_recover`) Both identities stand, the lost-ok unlock has been refused
     * for a day, and K is not the vault's key: "This phone could not recover your vault…" with an Email support action.
     */
    val contactCouldNotRecover: Boolean = false,
    /**
     * (vettid-vault #383) This phone's own unlock ([opened]) answered `retry`: the vault's relay refused its registration and
     * asked to be tried again after this many seconds (at most an hour). Advice only: nothing is held.
     */
    val retryAfterSeconds: Long = 0,
) {
    val ok: Boolean get() = code == "ok"
    val left: Int? get() = used?.let { (ATTEMPTS - it).coerceAtLeast(0) }

    companion object {
        const val ATTEMPTS = 10
    }
}

/**
 * The member's account on this device: the phase the app is in, the setup code that starts a vault here
 * (VAULT-MESSAGING 0.15.0 §11.12: the app never signs in), and the account as the vault reports it (§11.13).
 * Every failure is a [VaultFailure].
 */
// The account's whole surface for the app (its lifecycle hooks among them), one interface for the screens and the notifier.
@Suppress("TooManyFunctions")
interface AccountRepository {
    val phase: StateFlow<AppPhase>

    /** The member's account from the vault's snapshot (read-only), or only its masked email before one arrived. */
    val account: StateFlow<AccountInfo?>

    /** A development hint for the setup screens (devStack builds only). */
    val devHint: String?

    /**
     * This build's member API origin (`https://account.vettid.org`): setup and recovery QR codes name the portal
     * that made them in `api`, which must equal it exactly (an identifier, never contacted).
     */
    val apiOrigin: String

    /**
     * The operator paused the vault service (MEMBER-API 1.2.0): `GET /api/vault/status` said `service: "paused"`,
     * or a vault route answered `503 vault_unavailable` with it. For a non-blocking banner only; cleared when
     * `status` says the service is available again.
     */
    val servicePaused: StateFlow<Boolean> get() = NEVER_PAUSED

    /** Re-reads the vault's state and sets [phase]. */
    suspend fun refresh()

    /** The app came back to the foreground: whatever stopped while it was in the background is checked again. */
    fun onForeground() {}

    /**
     * (ANDROID-PLAN 0.1.134 "A push wake") An activity of the app is being created (before its start): a push from now on
     * did not start this process, the member did.
     */
    fun onUiCreated() {}

    /** (ANDROID-PLAN 0.1.134 "A push wake") No activity of the app is in front any more ([onUiCreated] until this). */
    fun onUiStopped() {}

    /**
     * Redeems the portal's setup code with this phone's app key (§11.12.1) and returns the account's masked email
     * (`email_hint`) for the member to confirm before a PIN is asked for. [FailureKind.SETUP_CODE_INVALID] for any
     * refusal of the code itself.
     */
    suspend fun redeemSetupCode(code: SetupCodeInput): String

    /** "That is not my account" after a redeem, or a pending key that expired: back to the welcome screen. */
    suspend fun forgetSetupCode()

    /**
     * The member confirmed "Start over" on [FailureKind.NO_VAULT] (A6 audit N6): asks the member API once more and,
     * only if it again says explicitly that the account has no vault, forgets this phone's keys for it; the welcome
     * screen follows. Any other answer is the new phase ([refresh]).
     */
    suspend fun forgetMissingVault() {}

    /** Re-reads the account snapshot from the vault (`account.get`); quiet on failure. */
    suspend fun refreshAccount() {}

    /**
     * The member's "Erase VettID from this phone" (owner decision, 2026-10-05), offered only where the vault
     * did not recognise this phone at unlock: the same crash-safe wipe as a replaced phone's (`LocalWipe`),
     * with the same best-effort, bounded relay cleanup. The erase itself needs no network. Returns once the phone
     * is as freshly installed ([phase] [AppPhase.SignedOut]); it runs to the end even if the caller is cancelled.
     */
    suspend fun eraseThisPhone()

    /**
     * (ANDROID-PLAN 0.1.78) The confirmed "Remove from this phone" on "Your vault was deleted": [eraseThisPhone]'s wipe, run
     * only while the vault is still being deleted ([AppPhase.Deleting]) when it starts. Nothing is erased once that state
     * ended (the vault's word erased it already, or the vault is listed again).
     */
    suspend fun removeDeletedVault()

    /**
     * (ANDROID-PLAN 0.1.54 "A vault being deleted") "Check again" on the "still finishing" screen: one read of `GET
     * /api/vault/status`; a tap while one runs waits for it.
     * [DeletionCheck.GONE] (only `410 vault_deleted` / `account_deleted`, and only with the vault's own
     * word) has moved the app to "no vault"; [DeletionCheck.API_ONLY] (the 410 alone) and every other answer leave the state as it is.
     */
    suspend fun checkDeletion(): DeletionCheck = DeletionCheck.LISTED

    /** (0.1.54) "Your vault was deleted": said once on "no vault" after the deletion's state, until [acknowledgeDeletedNotice]. */
    val deletedNotice: StateFlow<Boolean> get() = NEVER_PAUSED

    fun acknowledgeDeletedNotice() {}
}

/** [AccountRepository.servicePaused] of a repository that does not follow the service switch. */
private val NEVER_PAUSED: StateFlow<Boolean> = MutableStateFlow(false)

/** [VaultRepository.pendingDeletion] of a repository that does not follow it. */
private val NO_DELETION: StateFlow<DeletionView?> = MutableStateFlow(null)
private val NOT_SILENT: StateFlow<Boolean> = MutableStateFlow(false)
private val NO_LOCK_NOTICE: StateFlow<LockNotice> = MutableStateFlow(LockNotice.None)

/** The vault on this device: enrollment, unlock and lock, status, PIN, deletion, recovery. */
@Suppress("TooManyFunctions")
interface VaultRepository {
    /**
     * The open app was sent to the unlock screen because the relay kept refusing this phone's messages to the
     * vault (`token_revoked`, [RefusalWatch]): the vault may no longer know it. Not proof: the PIN asks the
     * enclave. Cleared by any sealed unlock result or message from the vault.
     */
    val refusedByVault: StateFlow<Boolean>

    /**
     * (#19721 step 4, owner decision a, #19767) The vault is open on this phone, and two checks in a row, a minute apart at
     * least, neither reached it nor found it locked: "Your vault isn't answering". Gone as soon as anything from the vault
     * arrives. The shell does not show it during a call.
     */
    val vaultSilent: StateFlow<Boolean> get() = NOT_SILENT

    /**
     * "Unlock again" on that notice: the unlock screen, with nothing sent to the vault first. The member's unlock restarts a
     * vault that is still running (VAULT-MESSAGING §11.4). Does nothing unless [vaultSilent].
     */
    fun unlockAgain() = Unit

    /**
     * What to tell the member about the lock they asked for ([LockNotice]): that the vault could not be told and
     * may still be open (this phone is locked all the same and keeps trying), or that it has now confirmed.
     */
    val lockNotice: StateFlow<LockNotice> get() = NO_LOCK_NOTICE

    /** Tries the pending lock again now. */
    fun retryLock() = Unit

    /** The member has read that the vault confirmed a lock that was in doubt. */
    fun dismissLockNotice() = Unit

    /**
     * (Release L, owner decision 2026-10-24) "Lock it now" after [LockNotice.OpenedAgain]: a fresh lock of the vault as
     * it is now, bound to its current opening when the vault's status names it, unconditional otherwise; made and
     * retried as any lock. Returns once it is asked for.
     */
    suspend fun lockAgain() {}

    /**
     * Enrolls a vault with [pin] (§11.3) and runs the first handshake. (A6 audit N3) An enrollment this phone posted
     * before is resumed first, never posted over: [pin] is used only when nothing outstanding can still make a vault.
     */
    suspend fun enroll(pin: String, onStep: (EnrollStep) -> Unit)

    /**
     * (A6 audit N3, [SetupStage.ENROLLING]) Resumes the outstanding enrollment without a PIN: true once the vault is
     * pinned and the first handshake done (the credential steps follow); false when it made no vault, and a new one needs
     * the member's PIN ([SetupStage.NEW_VAULT]).
     */
    suspend fun resumeEnroll(onStep: (EnrollStep) -> Unit): Boolean = false

    /** (N3) An enrollment this phone posted is outstanding: a retry resumes it, with the PIN chosen then. */
    val enrollPending: Boolean get() = false

    /**
     * A start-over requested on the account portal (VAULT-MESSAGING 0.16.0 §11.11.9, `deletion` in `GET
     * /api/vault/status`): null when none is pending.
     */
    val pendingDeletion: StateFlow<DeletionView?> get() = NO_DELETION

    /**
     * (ANDROID-PLAN 0.1.119 §4 "Owner check and status") `credential.version` for the Credential key row of Vault status,
     * asked each time the screen opens. Throws [VaultFailure] when it cannot be asked (an error, a timeout, a locked vault).
     */
    suspend fun credentialKey(): CredentialKeyAnswer

    /**
     * The fingerprint of the `key` of every `credential.create`, `.rotate`, `.reset` (and recovery or transfer) answer the
     * vault gives this phone, so that the row shows the new one at once. Null: the credential changed and its key is not
     * known (an answer without one), so the screen asks again. Not replayed.
     */
    val credentialKeyUpdates: SharedFlow<String?>

    /** Cancels the pending start-over (`POST /api/vault/deletion/cancel`, signed by the app key). True when cancelled. */
    suspend fun cancelDeletion(): Boolean = false

    /**
     * (ANDROID-PLAN 0.1.54) The stored marker of a release move that is not confirmed yet ([MoveUnconfirmed]); with
     * `failed`, the unlock screen offers "Return to release N".
     */
    val moveUnconfirmed: StateFlow<MoveUnconfirmed?> get() = NO_MOVE_UNCONFIRMED

    /**
     * (0.1.54 point 3) The unlock screen's "Return to release N", confirmed, with [pin]: the way back runs as on the update
     * screen ([ReleaseUpdateRepository.returnToPrevious]), whose screens show it. False when it cannot start.
     */
    fun returnToPreviousRelease(pin: String): Boolean = false

    /** Creates the Protean Credential (§3.5.5), sets the backup (§3.5.6) and confirms the vault. */
    suspend fun createCredential(password: String, backup: Boolean, onStep: (EnrollStep) -> Unit)

    /** (Release R, VAULT-MESSAGING 0.33.0 §11.14.9) The same, with the PIN, which the vault verifies and arms recovery with. */
    suspend fun createCredential(password: String, backup: Boolean, onStep: (EnrollStep) -> Unit, pin: String?) =
        createCredential(password, backup, onStep)

    /**
     * (Release R) `pin.change` with the password and the phone's next secret (§11.14.9). Refused for a vault without a
     * phone secret ([changePin] of two arguments is the earlier operation).
     */
    suspend fun changePin(pin: String, newPin: String, password: String): Unit = throw VaultFailure(FailureKind.NOT_SUPPORTED)

    /**
     * (VAULT-MESSAGING 0.44.0 §11.14.9) Where the decision of a PIN or password change whose answer was lost stands; null
     * when there is none. A decided state stays until [acknowledgeChangeCheck].
     */
    val changeCheck: StateFlow<ChangeCheck?> get() = NO_CHANGE_CHECK

    /** The member has read the decided state of [changeCheck]. */
    fun acknowledgeChangeCheck() {}

    /**
     * (ANDROID-PLAN 0.1.57 (1), 0.1.58 (3)) The vault answered `credential_required`: "This phone can't use your vault"
     * is shown while this is not null ([CredentialRequired]).
     */
    val credentialRequired: StateFlow<CredentialRequired.Refusal?> get() = CredentialRequired.state

    /** **Try again** on "This phone can't use your vault": the request that failed is sent again. */
    suspend fun retryCredentialRequired() = CredentialRequired.tryAgain()

    /** The screen goes (**Lock vault**, which also locks; or the vault no longer open). */
    fun clearCredentialRequired() = CredentialRequired.clear()

    /** (P4) The decided state kept on the phone was already posted as a notification. */
    fun changeDecisionNotified(): Boolean = false

    /** (P4) It has been posted now. */
    fun markChangeDecisionNotified() {}

    /**
     * (§11.14.9 step 5) A PIN change is unresolved: the unlock asks for the previous PIN, and for the new PIN only after
     * the vault showed that it holds the change ([UnlockAttempt.NewPinNeeded]).
     */
    val pinChangeUnresolved: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    /**
     * (§11.14.9 step 5) The previous PIN showed that the PIN change went through: the next [unlock] tries the PIN typed as
     * the NEW one. Kept through a failure that never reached the vault; cleared by any answer to that try.
     */
    val newPinAsked: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    /**
     * (0.45.0 §11.14.9 step 2) Why a flow that locks and unlocks with a PIN typed on its own screen ("Finish the move", the
     * release update) is held: the gate's text for an unresolved change or an uncertain PIN; null when it is not.
     */
    val changeHold: StateFlow<FailureKind?> get() = NO_FAILURE

    /** (Release R) `vault.secret.renew`: a new phone secret with the PIN unchanged (Settings → Security). */
    suspend fun renewPhoneSecret(pin: String, password: String): Unit = throw VaultFailure(FailureKind.NOT_SUPPORTED)

    /** (Release R) Whether this phone holds a phone secret for its vault (a vault of release R). */
    val usesPhoneSecret: Boolean get() = false

    /** This phone received its vault by a direct transfer and has not left onboarding yet. */
    val movedIn: Boolean get() = false

    /**
     * (0.34.0, §11.10.9) Whether the vault's release offers recovery: true for a release before R (its earlier
     * recovery), and from release R only when its capabilities list `recovery_offered`.
     */
    val recoveryOffered: Boolean get() = true

    /**
     * (Release R, §11.14.10) When this phone approved a transfer it still keeps the keys for (until the new phone's
     * first unlock, at most 7 days); null otherwise. The shell shows "Finish the move on your new phone".
     */
    val transferKeptSince: StateFlow<Instant?> get() = NO_KEPT_TRANSFER

    /**
     * (Release R, §11.14.10; owner decision 2026-10-23) The 7 days of a kept transfer are over but the vault has not
     * given a definite answer to the end-of-keep check (locked, offline, no answer, `token_revoked`): this phone keeps its
     * keys, says "Your vault has not confirmed the move to this phone…" instead of any erase offer, and checks again at
     * every start and return to the foreground.
     */
    val transferCheckWaiting: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    /** (STAGING-TIME-SCALE §5.2) The vault's time scale as this phone knows it ([TimeScaleSource]). */
    val timeScale: StateFlow<TimeScaleView> get() = TimeScaleSource.RealTime.timeScale

    /**
     * (STAGING-TIME-SCALE, S10) How long this phone keeps its keys after the approval, for the texts: 7 days, divided by
     * the vault's time scale when the approval started it.
     */
    val transferKeepSeconds: Long get() = KeptTransfer.KEEP_MS / KEEP_MS_PER_SECOND

    /**
     * (Release R, §11.14.10) This new phone received a transfer and has not yet finished the move (an unlock from
     * storage with its own secret): the app asks again at every start until it is done.
     */
    val finishMovePending: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    /**
     * (Release R, §11.14.10) "Finish the move": `vault.lock`, then `vault.unlock` with [pin] and this phone's own secret.
     * Without a usable user_guid on this phone neither is sent: [UnlockAttempt.Failed] with `no_user_guid` at once.
     * While it runs, [finishingMove] is true: the phone counts as locked (as after any lock) but the screen that asked
     * stays, so that the member sees the move finish instead of the unlock screen and the notice of a lock in doubt
     * that the vault, still in the middle of the move, may not answer at once.
     *
     * (VAULT-MESSAGING §11.14.9 step 2; chosen, not in the spec) [taken]: [pinGeneration] as the screen read it when its
     * keypad became usable (null: read now). Once it moved, nothing is sent: [UnlockAttempt.Failed] with
     * [FailureKind.CREDENTIAL_UNSETTLED] and `pin_taken_before_change`, and the PIN is asked for again.
     */
    suspend fun finishMove(pin: String, taken: Int? = null): UnlockAttempt {
        lock()
        return unlock(pin)
    }

    /**
     * (VAULT-MESSAGING §11.14.9 step 2; chosen, not in the spec) Which PIN the vault expects, as a generation that moves
     * with every change of it (a PIN or password change sent or decided, a renew, the uncertain PIN set or settled, the
     * unlock's PIN step, the records reset). A screen that unlocks with a PIN typed on it reads it when its keypad becomes
     * usable and hands it over with the PIN ([finishMove]).
     */
    val pinGeneration: Int get() = 0

    /** (Release R) True while [finishMove] runs, for at most a bounded time. */
    val finishingMove: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    /**
     * (Release R) Why the last [finishMove] did not open the vault (`transfer_incomplete`, a wrong PIN, a wait, the
     * network), for the unlock screen that follows it; null after a success or [acknowledgeFinishMoveFailure].
     */
    val finishMoveFailure: StateFlow<MoveFailure?> get() = NO_MOVE_FAILURE

    fun acknowledgeFinishMoveFailure() {}

    /**
     * (Release R, §11.14.10) This old phone opened the vault with its own keys after approving a transfer ("The move
     * didn't finish"): it is the vault's phone again. Told once, until [acknowledgeMovedBack].
     */
    val movedBack: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    fun acknowledgeMovedBack() {}

    /**
     * (Release R, owner decision 2026-10-16) At the end of the 7 days after approving a transfer, the vault confirmed
     * that this phone is still its app: the move did not happen and the phone keeps its keys. Told once.
     */
    val moveNotDone: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    fun acknowledgeMoveNotDone() {}

    /**
     * (Release R, §11.14.10) This old phone removed its keys at the end of a kept transfer (the new phone finished the
     * move, or 7 days passed): "Your vault has moved to your new phone. VettID has removed its keys from this phone."
     * Told once, in this process, until [acknowledgeMovedAway].
     */
    val movedAway: StateFlow<Boolean> get() = NO_MOVE_TO_FINISH

    fun acknowledgeMovedAway() {}

    /** Leaves onboarding for the app. */
    suspend fun finishSetup()

    /** The release check before the PIN (§11.10.6). */
    suspend fun preflight(): PreflightInfo

    /**
     * Unlocks (§11.4), optionally cancelling a recovery (§11.11.4). Never approves a release (Rule 3): the update is
     * approved on the release gate's screen, through [ReleaseUpdateRepository].
     */
    suspend fun unlock(pin: String, cancelRecovery: Boolean = false): UnlockAttempt

    /**
     * (Release R, ANDROID-PLAN "Other screens") An unlock that cancels a pending recovery (`cancel_recovery`), followed
     * at once by the owner check with [pin] and [password], which records that the member is present. Before release R:
     * the unlock with `cancel_recovery` alone.
     */
    suspend fun unlockCancellingRecovery(pin: String, password: String): UnlockAttempt =
        unlock(pin, cancelRecovery = true)

    /**
     * Unlocks a vault past its owner-check deadline (VAULT-MESSAGING §3.6.5): the PIN unlocks; if `vault.status`
     * then says held or due, the check follows with [pin] and [password] ([OwnerCheckRepository.unlockCheckOutcome]).
     */
    suspend fun unlockWithCheck(
        pin: String,
        password: String,
        cancelRecovery: Boolean = false,
    ): UnlockAttempt =
        unlock(pin, cancelRecovery)

    suspend fun lock()

    /**
     * "Lock and unlock now" (VAULT-MESSAGING 0.45.0 §11.14.9 step 3: an uncertain PIN or an unconfirmed new phone secret,
     * settled by a lock and the unlock screen's two steps): [lock], but only on a phone with a usable `user_guid`
     * (§6.7.1). Without one the unlock that follows could never open the vault again, so nothing is locked or sent and
     * it answers false: the caller shows the recover-or-erase words. True once the lock was asked for.
     */
    suspend fun lockToSettlePin(): Boolean

    /**
     * This phone holds a usable `user_guid` (§6.7.1): without one no unlock can ever open the vault here (the unlock's own
     * check, the same one [lockToSettlePin] and the flows that lock first use). The unlock screen shows recover-or-erase
     * at once then, with no PIN asked for (owner decision a, 2026-11-19).
     */
    val userGuidUsable: Boolean

    suspend fun overview(): VaultOverview

    /** `pin.change` (§10.6). */
    suspend fun changePin(pin: String, newPin: String)

    /** `vault.delete` (§12.5): irreversible. */
    suspend fun deleteVault(pin: String, password: String)

    /** A recovery in progress, from `GET /api/vault/status` (it is cancelled on the account portal, or by an unlock). */
    suspend fun recovery(): RecoveryView?

    suspend fun attestationInfo(): AttestationInfo

    /**
     * (ANDROID-PLAN 0.1.124) The record of this phone's last verification of the enclave its vault runs on, or null when
     * there is none yet.
     */
    val enclaveRecord: kotlinx.coroutines.flow.StateFlow<com.vettid.core.attestation.EnclaveRecord?>
        get() = kotlinx.coroutines.flow.MutableStateFlow(null)

    companion object {
        /**
         * (A6 audit N3, review F1) [enroll] found a request outstanding that this process did not post with that PIN (a
         * new screen after Back, a restart): nothing was posted or accepted with the PIN, and the phase is
         * [SetupStage.ENROLLING], where the request is resumed without one ([resumeEnroll]).
         */
        const val CODE_ENROLL_PENDING = "enroll_pending"
    }
}

/** The Protean Credential (§3.5): status, unlock window, password, rotation, backup, clone alarms. */
interface CredentialRepository {
    /** The open clone alarm, if any (§3.5.9). */
    val alarm: StateFlow<CredentialAlarm?>

    /** Until when the unlock window is open (§3.5.3), as this app opened it. */
    val unlockWindow: StateFlow<Instant?>

    suspend fun status(): CredentialStatus

    suspend fun openUnlockWindow(password: String)

    suspend fun closeUnlockWindow()

    suspend fun changePassword(password: String, newPassword: String)

    /** (Release R, §11.14.9) With the PIN, which the vault verifies; the change closes the recovery generation. */
    suspend fun changePassword(password: String, newPassword: String, pin: String?) = changePassword(password, newPassword)

    suspend fun rotate(password: String)

    /**
     * A new credential (`credential.reset`, VAULT-MESSAGING 0.15.2 §3.5.5): the PIN, the current password and the
     * new one. Every critical item is destroyed. Refused while the vault is held; restarts the owner-check clock.
     */
    suspend fun newCredential(pin: String, password: String, newPassword: String)

    suspend fun setBackup(on: Boolean)

    suspend fun setUnlockTtl(seconds: Int)

    /** Answers the alarm: [mine] = "that was me" (§3.5.9). Either way a rotation follows. */
    suspend fun confirmAlarm(mine: Boolean)
}

/**
 * Moving the vault to another phone (VAULT-MESSAGING §11.11 recovery, §6.7.1
 * direct transfer), on both phones. Every failure is a [VaultFailure].
 */
@Suppress("TooManyFunctions")
interface MoveRepository {
    /**
     * (#491 pair) This phone's transfer device was stopped: a drop it could not save (the file still holds the transfer), after
     * which nothing more is saved or sent from it.
     */
    val transferDeviceStopped: Boolean get() = false

    /**
     * (#491 pair, the lead's ruling) Ends the session of a stopped transfer device **without forgetting it**, as the app's own
     * stop does: the file, the transfer it holds included, stays, and the next start or code loads it again. Nothing when the
     * device is not stopped.
     */
    suspend fun endStoppedTransferSession() {}

    // --- recovery, on the new phone (§11.11) ---

    /** Where a recovery on this phone stands. */
    suspend fun recoveryStage(): RecoveryStage

    /**
     * Claims the recovery of the portal's QR with this phone's app key (§11.11.7, 0.15.0), then registers this
     * phone with its code (§11.11.3), attested.
     */
    suspend fun registerRecovery(code: RecoveryCode): RecoveryRegistration

    /**
     * The same for a typed code (VAULT-MESSAGING 0.25.0 §11.11.10), whose check characters already matched this
     * app's member API origin: claims by its locator, takes the vault and the recovery from the answer, and then
     * registers exactly as [registerRecovery] does for the scanned QR of that recovery.
     */
    suspend fun registerTypedRecovery(typed: TypedRecoveryCode): RecoveryRegistration

    /** The release check before the PIN (§11.10.6), as for an unlock. */
    suspend fun recoveryPreflight(): PreflightInfo

    /** Unlocks with the PIN (§11.11.5 step 1) and runs the first handshake (step 2). */
    suspend fun recoveryUnlock(pin: String): UnlockAttempt

    /**
     * Whether the vault keeps a copy of the credential, from this phone's recovery unlock (`credential_backup`,
     * 0.10.6, §11.11.5 step 1): true, the password recovers it; false, the vault cannot be recovered (0.16.0: no
     * recovery with the backup off; a vault of 0.16.0 refuses such an unlock with `no_backup` already); null, the
     * vault did not say: ask.
     */
    suspend fun recoveryCredentialBackup(): Boolean?

    /**
     * Forgets this phone's recovery registration and device state, so that a new recovery code, a setup code or a
     * transfer starts afresh: when the vault cannot be recovered (`no_backup`, VAULT-MESSAGING 0.16.0), and when the
     * member starts over from the PIN or password step (A6 audit E1). The recovery itself is not cancelled by this:
     * the app has no such call (§11.11.4).
     */
    suspend fun abandonRecovery() {}

    /** `credential.recover` with the password (§11.11.5 step 3). */
    suspend fun recoverCredential(password: String): RecoverOutcome


    // --- direct transfer, the new phone (§6.7.1) ---

    /**
     * Starts the transfer from the old phone's code ([code]: the scanned QR or a
     * pasted link) and returns the SAS once the handshake checked out. Without the
     * vault's `hs.resp` within [HS_RESP_WAIT_MS], drops the transfer and fails with
     * [FailureKind.NO_RESPONSE] and [CODE_HS_UNANSWERED].
     */
    suspend fun transferIn(code: String): String

    /**
     * (VAULT-MESSAGING 0.88.3 §11.14.10 rule 5) Whether [code] is the open transfer's own code (the same relay and claim id,
     * whatever its `exp`): asked before a code is refused as expired, since [transferIn] then returns that move as it stands.
     */
    suspend fun isOpenTransferCode(code: String): Boolean = false

    /**
     * Waits for the old phone's approval, then takes the credential over (`credential.get`,
     * `credential.ack`, `credential.utk.get`). [FailureKind.REJECTED] when the owner rejected it;
     * [FailureKind.NO_RESPONSE] with [CODE_TRANSFER_DROPPED] at the 11-minute deadline, after collecting for the settlement
     * window (the relay's advertised visibility timeout + the 25 s long-poll cap + 5 s, about 90 s;
     * A6 audit N1, VAULT-MESSAGING 0.56.2 §11.14.10 rule 5 erratum, owner decision a,
     * 2026-11-05; RELAY-PROTOCOL §6.3). The vault's `device.paired` must carry the member's `user_guid`
     * (VAULT-MESSAGING §6.7.1), which this phone's unlocks need: without a valid one the transfer failed and was
     * dropped on this phone, [FailureKind.RETRY] with [CODE_TRANSFER_SESSION_ENDED].
     */
    suspend fun awaitTransferIn()

    /**
     * (A6 audit N1) The transfer to this phone that waits for the old phone's approval (after a restart, or after the
     * screen was left), or null. Its wait goes on from when its `hs.init` went out.
     */
    suspend fun transferInWaiting(): TransferInWaiting? = null

    /**
     * (VAULT-MESSAGING §6.7.1) True once when the last transfer to this phone was dropped for a `device.paired` without a
     * valid `user_guid` and the member was not told (the process ended first): the screen then says the move stopped
     * ([CODE_TRANSFER_SESSION_ENDED]'s screen). Reading it clears it; so does a new scan.
     */
    suspend fun takeTransferStopped(): Boolean = false

    /**
     * Drops a transfer this phone started and has not completed. (A6 audit N1) Only on the member's confirmed cancel:
     * if the old phone already approved it, this phone loses the vault it was receiving.
     */
    suspend fun abandonTransferIn()

    // --- direct transfer, the old phone (§6.7.1) ---

    /** `device.transfer.create`. */
    suspend fun transferCreate(): TransferOfferView

    /** Waits until [until] for the new phone's `device.transfer.pending`; null when the code expired first. */
    suspend fun awaitTransferPending(transferId: String, until: Instant): TransferPendingView?

    /**
     * Approves with the PIN and the password (§6.7.1 step 3), then waits a little for the vault's
     * `device.unlinked{transferred}`, which erases this phone (the app is then SignedOut, as freshly
     * installed). True when that happened; false when the notice has not arrived yet (it wipes when it does).
     */
    suspend fun transferApprove(transferId: String, pin: String, password: String, signer: String? = null): Boolean

    suspend fun transferReject(transferId: String)

    /**
     * (Release R, VAULT-MESSAGING 0.33.0 §11.14.6) Opens the registered recovery with the PIN and the password together
     * and this phone's unlock secret. On `ok` the phone becomes the vault's app (its first handshake and the
     * credential follow) and the app opens; every other answer is the table of ANDROID-PLAN 0.1.40.
     */
    suspend fun recoveryOpen(pin: String, password: String): RecoveryOpenOutcome = throw VaultFailure(FailureKind.NOT_SUPPORTED)

    /**
     * (Release R) The vault answered `ok` to this phone's open, which has not finished opening it yet (the handshake or
     * the credential did not complete, or the app stopped): [recoveryOpen] then finishes that recovery with the PIN and
     * sends no new open, and [abandonRecovery] is refused ([CODE_RECOVERY_OPENED]).
     */
    suspend fun recoveryOpened(): Boolean = false

    /**
     * (ANDROID-PLAN 0.1.78) An open of this phone's was taken by the member API and its answer is unknown, or a reused-key
     * recovery is under way: K is never forgotten and "Start over" is refused until the vault answered `ok` and the pairing
     * completed.
     */
    val recoveryUndecided: Boolean get() = false

    /**
     * (0.1.78) One look at status with K when the recovery has ended after an open whose answer was never readable (at least
     * 5 minutes after the one before; the clock checked). Nothing is deleted by any answer.
     */
    suspend fun couldNotTell(): CouldNotTell = CouldNotTell(CouldNotTell.Kind.NOT_APPLICABLE)

    /**
     * (ANDROID-PLAN 0.1.80) A new recovery code may be used with this phone (it reuses the second identity; never a third):
     * two reads allowed it, or the lost-ok unlock found the recovery ended.
     */
    fun newCodeAllowed(): Boolean = false

    /** (0.1.78) The next step is the lost-ok unlock: a `200` on status, or a `409 key_in_use` at a claim. */
    fun lostOkDue(): Boolean = false

    /** (Release R) The attempts used of the registered recovery as last reported (also after a restart); null before. */
    val recoveryAttemptsUsed: Int? get() = null

    /**
     * (Release R, 0.34.0 §11.14.6 "A lost ok") The open's answer never arrived or could not be read: an unlock with the
     * PIN and this phone's secret; when its result carries the vault's bundle the recovery completed and is finished
     * here (handshake again, credential). No attempt is used.
     */
    suspend fun resumeLostOk(pin: String): RecoveryOpenOutcome = throw VaultFailure(FailureKind.NOT_SUPPORTED)

    /**
     * (Release R) After an `ok` [recoveryOpen] the member has read: the app opens (setup is finished: the `ok` text is a
     * recovered phone's last setup screen). Returns only once the app is open. Otherwise a [VaultFailure], and the app
     * stays closed: [CODE_LOCK_PENDING] when a lock asked for meanwhile is pending (the phase is then Locked),
     * [CODE_NOT_OPENED] when the app did not open for another reason.
     */
    suspend fun finishRecoveryOpen() {}

    companion object {
        /** (Release R) [abandonRecovery] after the vault made this phone its app: never; the phone key stays. */
        const val CODE_RECOVERY_OPENED = "recovery_opened"

        /** [finishRecoveryOpen]: a lock is pending, so the app did not open (as a release update's lock). */
        const val CODE_LOCK_PENDING = ReleaseUpdateManager.CODE_LOCK_PENDING

        /** [finishRecoveryOpen]: the app did not open (a lock or a wipe meanwhile, or setup could not be finished). */
        const val CODE_NOT_OPENED = "not_opened"

        /**
         * How long the new phone waits for the vault's `hs.resp` after its transfer `hs.init` (§6.7.1 step 2,
         * 0.10.6, a SHOULD): the vault answers at once, but never a dropped `hs.init` (a spent or expired code,
         * a failed attestation).
         */
        const val HS_RESP_WAIT_MS = 60_000L

        /** [transferIn]'s [FailureKind.NO_RESPONSE] code when no `hs.resp` came within [HS_RESP_WAIT_MS]. */
        const val CODE_HS_UNANSWERED = "hs_unanswered"

        /**
         * (A6 audit N1; VAULT-MESSAGING 0.56.2 §11.14.10 rule 5) [awaitTransferIn] reached the 11-minute deadline, and the
         * collecting for the settlement window after it (the relay's visibility timeout + 25 s + 5 s;
         * rule 5 erratum, owner decision a, 2026-11-05; RELAY-PROTOCOL §6.3)
         * brought no `device.paired`: the handshake was dropped; a new code is needed.
         */
        const val CODE_TRANSFER_DROPPED = "transfer_dropped"

        /**
         * (VAULT-MESSAGING 0.85.2 §11.14.10 rule 5, ANDROID-PLAN 0.1.121 (vettid.org #537))
         * [awaitTransferIn]'s settlement window was cut short because the session went away
         * (a wipe, a forget, a sign-out, a dead mailbox), with [FailureKind.RETRY]: the transfer was not dropped by it;
         * the screen offers a new code or a recovery. Also a transfer whose `device.paired` had no valid `user_guid`
         * (VAULT-MESSAGING §6.7.1): dropped on this phone, though the vault may have moved to it (a recovery).
         */
        const val CODE_TRANSFER_SESSION_ENDED = "transfer_session_ended"

        /**
         * (VAULT-MESSAGING 0.85.2 §11.14.10 rule 5, ANDROID-PLAN 0.1.121 (vettid.org #537)) The settlement window is running: a
         * new code and the member's abandon are refused until it ends ([FailureKind.BUSY]); the screen does not offer them.
         */
        const val CODE_TRANSFER_SETTLING = "transfer_settling"

        /** The open transfer could not be dropped for a new code (its device file could not be cleared): nothing changed. */
        const val CODE_TRANSFER_NOT_DROPPED = "transfer_not_dropped"
    }
}
