package com.vettid.core.testing

import com.vettid.core.altchan.RecoveryCode
import com.vettid.core.altchan.TypedRecoveryCode
import com.vettid.core.data.vault.AccountInfo
import com.vettid.core.data.vault.AccountRepository
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.AttestationInfo
import com.vettid.core.data.vault.ChangeCheck
import com.vettid.core.data.vault.CredentialAlarm
import com.vettid.core.data.vault.CredentialKeyAnswer
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.CredentialStatus
import com.vettid.core.data.vault.EnrollStep
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.RecoveryView
import com.vettid.core.data.vault.ReleaseView
import com.vettid.core.data.vault.SetupStage
import com.vettid.core.data.vault.UnlockAttempt
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.VaultOverview
import com.vettid.core.data.vault.VaultProbe
import com.vettid.core.data.vault.VaultRepository
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.DeletionView
import com.vettid.core.data.vault.HoldOff
import com.vettid.core.data.vault.OwnerCheckNotice
import com.vettid.core.data.vault.OwnerCheckOutcome
import com.vettid.core.data.vault.OwnerCheckRepository
import com.vettid.core.data.vault.ProfileRepository
import com.vettid.core.data.vault.OwnProfile
import com.vettid.core.data.vault.NameRequestView
import com.vettid.core.data.vault.NameRequestState
import com.vettid.core.data.vault.NameChangeOutcome
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.RecoverOutcome
import com.vettid.core.data.vault.RecoveryRegistration
import com.vettid.core.data.vault.RecoveryStage
import com.vettid.core.data.vault.SetupCodeInput
import com.vettid.core.data.vault.TransferOfferView
import com.vettid.core.data.vault.TransferPendingView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import java.time.Instant

/**
 * TEST ONLY. An in-memory account, vault and credential for ViewModel tests:
 * every call is recorded in [calls]; [fail] makes the next calls of a name
 * throw; the unlock outcomes are scripted in [unlockResults].
 */
@Suppress("TooManyFunctions", "LargeClass") // TEST ONLY: one fake for every repository the ViewModels use
class FakeVault(initial: AppPhase = AppPhase.SignedOut) :
    AccountRepository, VaultRepository, CredentialRepository, MoveRepository, OwnerCheckRepository, ProfileRepository {
    val calls = mutableListOf<String>()

    /** (VAULT-MESSAGING 0.44.0 §11.14.9) The decision of a change whose answer was lost, as a test sets it. */
    override val changeCheck = MutableStateFlow<ChangeCheck?>(null)

    /** (ANDROID-PLAN 0.1.57 (1)) "This phone can't use your vault"; Try again and clear recorded in [calls]. */
    override val credentialRequired = MutableStateFlow<com.vettid.core.data.vault.CredentialRequired.Refusal?>(null)

    override suspend fun retryCredentialRequired() {
        calls += "retryCredentialRequired"
        credentialRequired.value = null
    }

    override fun clearCredentialRequired() {
        calls += "clearCredentialRequired"
        credentialRequired.value = null
    }
    var changeCheckAcknowledged = 0

    override fun acknowledgeChangeCheck() {
        changeCheckAcknowledged++
        changeCheck.value = changeCheck.value?.takeIf { it.open }
    }

    /** (§11.14.9 step 2) Why a lock-and-unlock flow is held, as a test sets it. */
    override val changeHold = MutableStateFlow<FailureKind?>(null)

    /** (§11.14.9 step 5) A PIN change is unresolved: the unlock's two steps. */
    override val pinChangeUnresolved = MutableStateFlow(false)

    /** As the vault manager: set by [UnlockAttempt.NewPinNeeded], kept through a network failure, cleared by any other answer. */
    override val newPinAsked = MutableStateFlow(false)

    /** MEMBER-API 1.2.0: the vault service paused (the banner). */
    override val servicePaused = MutableStateFlow(false)
    val fail = mutableMapOf<String, VaultFailure>()
    val unlockResults = ArrayDeque<UnlockAttempt>()
    /** What [redeemSetupCode] answers (`email_hint`); the phase it moves to. */
    var emailHint = "m***@example.com"
    var phaseAfterRedeem: AppPhase = AppPhase.Setup(SetupStage.NEW_VAULT)
    var lastRedeemed: SetupCodeInput? = null
    var preflightInfo = PreflightInfo(release(3), 3, softwareUpdated = false, rollback = false, offer = null)
    var credential = CredentialStatus(
        true,
        2,
        "abc",
        "2026-10-04T12:00:00Z",
        null,
        backup = true,
        unlockTtlSeconds = 300,
        criticalItems = 0,
    )
    var overviewValue = VaultOverview("0123456789abcdef0123456789abcdef", "unlocked", null, 3, null, false, 1, 0)
    var recoveryValue: RecoveryView? = null
    var lastPin: String? = null
    var lastPassword: String? = null
    var lastBackup: Boolean? = null
    var lastCancelRecovery = false

    // --- recovery and transfer (MoveRepository) ---
    var recoveryStageValue = RecoveryStage.CODE
    val registrations = ArrayDeque<RecoveryRegistration>()
    var lastRegistered: RecoveryCode? = null

    /** The typed code last given to [registerTypedRecovery], and the recovery its claim "named" for a refusal. */
    var lastTyped: TypedRecoveryCode? = null
    var typedRecoveryId: String? = "01JA0RECVERY0000000000001X"
    val recoveryUnlockResults = ArrayDeque<UnlockAttempt>()
    var recoverOutcome = RecoverOutcome.RECOVERED

    /** The recovery unlock's `credential_backup` (null: an older vault that does not send it). */
    var recoveryCredentialBackupValue: Boolean? = null
    var transferSas = "042817"

    /** When set, the new phone's wait for the vault's `hs.resp` (and so the SAS) lasts until it completes. */
    var transferHsResp: CompletableDeferred<String>? = null
    var lastTransferCode: String? = null

    /** Completes (or fails) the new phone's wait for the old phone's approval. */
    var transferApproval = CompletableDeferred<Unit>()
    var offer = TransferOfferView("01JTRANSFER000000000000000", "{\"v\":2,\"t\":\"p\"}", "eyJ2Ijoy", Instant.parse("2026-10-05T12:10:00Z"))

    /** Completes the old phone's wait for `device.transfer.pending` (null: the code expired). */
    var pendingTransfer = CompletableDeferred<TransferPendingView?>()
    var lastTransferApproved: String? = null
    var lastTransferRejected: String? = null

    override val phase = MutableStateFlow(initial)
    override val account = MutableStateFlow<AccountInfo?>(null)
    override val alarm = MutableStateFlow<CredentialAlarm?>(null)
    override val unlockWindow = MutableStateFlow<Instant?>(null)

    /** Set by a test: the open app was sent to the unlock screen after repeated relay refusals. */
    override val refusedByVault = MutableStateFlow(false)

    /** (#19721 step 4) Set by a test; [unlockAgain] is recorded in [calls]. */
    override val vaultSilent = MutableStateFlow(false)

    override fun unlockAgain() {
        call("unlockAgain")
    }
    override val lockNotice = MutableStateFlow<com.vettid.core.data.vault.LockNotice>(com.vettid.core.data.vault.LockNotice.None)

    override fun retryLock() {
        calls += "retryLock"
    }

    override suspend fun lockAgain() {
        calls += "lockAgain"
    }

    override fun dismissLockNotice() {
        calls += "dismissLockNotice"
        lockNotice.value = com.vettid.core.data.vault.LockNotice.None
    }
    override val devHint: String? = null
    override val apiOrigin: String = "https://account.vettid.org"

    private fun call(name: String) {
        calls += name
        fail.remove(name)?.let { throw it }
    }

    /** When set, what [refresh] reads the phase as (the vault's state read again). */
    var phaseAfterRefresh: AppPhase? = null

    /** When set, [refresh] waits for it after recording the call (a slow read of the vault's state). */
    var refreshGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun refresh() {
        call("refresh")
        refreshGate?.await()
        phaseAfterRefresh?.let { phase.value = it }
    }

    override suspend fun redeemSetupCode(code: SetupCodeInput): String {
        call("redeemSetupCode")
        lastRedeemed = code
        account.value = AccountInfo(emailHint)
        phase.value = phaseAfterRedeem
        return emailHint
    }

    override suspend fun forgetSetupCode() {
        call("forgetSetupCode")
        account.value = null
        phase.value = AppPhase.SignedOut
    }

    override suspend fun forgetMissingVault() {
        call("forgetMissingVault")
        phase.value = AppPhase.SignedOut
    }

    override suspend fun eraseThisPhone() {
        call("eraseThisPhone")
        account.value = null
        phase.value = AppPhase.SignedOut
    }

    override suspend fun removeDeletedVault() {
        call("removeDeletedVault")
        if (phase.value !is AppPhase.Deleting) return
        account.value = null
        phase.value = AppPhase.SignedOut
    }

    // --- ANDROID-PLAN 0.1.54 ---

    /** The stored marker of an unconfirmed release move, as a test sets it. */
    override val moveUnconfirmed = MutableStateFlow<com.vettid.core.data.vault.MoveUnconfirmed?>(null)

    /** What [returnToPreviousRelease] answers. */
    var returnResult = true

    override fun returnToPreviousRelease(pin: String): Boolean {
        calls += "returnToPreviousRelease:$pin"
        return returnResult
    }

    /** What each "Check again" answers in turn (then [com.vettid.core.data.vault.DeletionCheck.LISTED]). */
    val deletionChecks = ArrayDeque<com.vettid.core.data.vault.DeletionCheck>()

    /** When set, each "Check again" waits for it before answering. */
    var deletionCheckGate: CompletableDeferred<Unit>? = null

    override suspend fun checkDeletion(): com.vettid.core.data.vault.DeletionCheck {
        calls += "checkDeletion"
        deletionCheckGate?.await()
        val r = deletionChecks.removeFirstOrNull() ?: com.vettid.core.data.vault.DeletionCheck.LISTED
        if (r == com.vettid.core.data.vault.DeletionCheck.GONE) phase.value = AppPhase.SignedOut
        return r
    }

    override val deletedNotice = MutableStateFlow(false)

    override fun acknowledgeDeletedNotice() {
        calls += "acknowledgeDeletedNotice"
        deletedNotice.value = false
    }

    override suspend fun enroll(pin: String, onStep: (EnrollStep) -> Unit) {
        // (A6 audit N3) A failure with [pendingAfterFailure] leaves the request outstanding (a lost answer).
        try {
            call("enroll")
        } catch (e: VaultFailure) {
            if (pendingAfterFailure) pending = true
            throw e
        }
        pending = false
        lastPin = pin
        listOf(EnrollStep.ENROLL, EnrollStep.WAIT_FOR_VAULT, EnrollStep.HANDSHAKE).forEach(onStep)
    }

    /** (A6 audit N3) An enrollment posted earlier is outstanding ([enrollPending]); a failure of "enroll" leaves it so. */
    var pending = false
    var pendingAfterFailure = false
    override val enrollPending: Boolean get() = pending

    /** (N3) What [resumeEnroll] finds: true, the vault was made (pinned and paired); false, nothing outstanding made one. */
    var resumeMadeVault = true

    override suspend fun resumeEnroll(onStep: (EnrollStep) -> Unit): Boolean {
        call("resumeEnroll")
        listOf(EnrollStep.ENROLL, EnrollStep.WAIT_FOR_VAULT, EnrollStep.HANDSHAKE).forEach(onStep)
        pending = false
        return resumeMadeVault
    }

    // --- release R ---

    /** This phone holds a phone secret (a vault of release R). */
    var phoneSecret = false
    override val usesPhoneSecret: Boolean get() = phoneSecret

    /** The vault came here by a direct transfer ([movedIn]). */
    var movedInFlag = false
    override val movedIn: Boolean get() = movedInFlag

    /** The PIN the last `credential.create` and `credential.password.change` carried (release R). */
    var lastCredentialPin: String? = null
    var lastPasswordChangePin: String? = null

    /** What [recoveryOpen] answers, in order; an empty queue answers `ok`. */
    val recoveryOpenOutcomes = ArrayDeque<com.vettid.core.data.vault.RecoveryOpenOutcome>()
    var recoveryOpenedValue = false
    override var recoveryAttemptsUsed: Int? = null
    override val transferKeptSince = MutableStateFlow<Instant?>(null)
    override val transferCheckWaiting = MutableStateFlow(false)
    override val finishMovePending = MutableStateFlow(false)
    override val finishMoveFailure = MutableStateFlow<com.vettid.core.data.vault.MoveFailure?>(null)

    override fun acknowledgeFinishMoveFailure() {
        finishMoveFailure.value = null
    }

    /** What [pinGeneration] reads; [finishMoveTaken] records the reading each "Finish the move" PIN came with. */
    override var pinGeneration = 0
    val finishMoveTaken = mutableListOf<Int?>()

    /** As the vault manager: nothing is sent once [pinGeneration] moved since [taken]; otherwise lock, then unlock. */
    override suspend fun finishMove(pin: String, taken: Int?): UnlockAttempt {
        finishMoveTaken += taken
        return when {
            taken != null && taken != pinGeneration -> UnlockAttempt.Failed(FailureKind.CREDENTIAL_UNSETTLED, "pin_taken_before_change")
            // As the manager: without a usable user_guid nothing is locked or sent.
            !userGuidUsable -> UnlockAttempt.Failed(FailureKind.NOT_SUPPORTED, UnlockAttempt.CODE_NO_USER_GUID)
            else -> {
                lock()
                unlock(pin)
            }
        }
    }
    override val movedBack = MutableStateFlow(false)

    override val moveNotDone = MutableStateFlow(false)

    override fun acknowledgeMoveNotDone() {
        calls += "acknowledgeMoveNotDone"
        moveNotDone.value = false
    }

    override fun acknowledgeMovedBack() {
        calls += "acknowledgeMovedBack"
        movedBack.value = false
    }

    override suspend fun recoveryOpen(pin: String, password: String): com.vettid.core.data.vault.RecoveryOpenOutcome {
        call("recoveryOpen")
        lastPin = pin
        lastPassword = password
        return recoveryOpenOutcomes.removeFirstOrNull() ?: com.vettid.core.data.vault.RecoveryOpenOutcome("ok", 1, attemptUsed = false)
    }

    override suspend fun recoveryOpened(): Boolean = recoveryOpenedValue

    /** (ANDROID-PLAN 0.1.78) What [couldNotTell] answers in turn (then NOT_APPLICABLE), whether a lost-ok is due, and the lock. */
    val couldNotTellAnswers = ArrayDeque<com.vettid.core.data.vault.CouldNotTell>()
    var lostOkDueValue = false
    var undecidedValue = false
    override val recoveryUndecided: Boolean get() = undecidedValue
    override fun lostOkDue(): Boolean = lostOkDueValue
    var newCodeAllowedValue = false
    override fun newCodeAllowed(): Boolean = newCodeAllowedValue

    override suspend fun couldNotTell(): com.vettid.core.data.vault.CouldNotTell {
        call("couldNotTell")
        return couldNotTellAnswers.removeFirstOrNull()
            ?: com.vettid.core.data.vault.CouldNotTell(com.vettid.core.data.vault.CouldNotTell.Kind.NOT_APPLICABLE)
    }

    /** What [resumeLostOk] answers, in order; an empty queue answers `ok`. */
    val lostOkOutcomes = ArrayDeque<com.vettid.core.data.vault.RecoveryOpenOutcome>()

    override suspend fun resumeLostOk(pin: String): com.vettid.core.data.vault.RecoveryOpenOutcome {
        call("resumeLostOk")
        lastPin = pin
        return lostOkOutcomes.removeFirstOrNull() ?: com.vettid.core.data.vault.RecoveryOpenOutcome("ok", 2, attemptUsed = false)
    }

    /** (0.34.0) Whether the vault's release offers recovery. */
    var recoveryOfferedValue = true
    override val recoveryOffered: Boolean get() = recoveryOfferedValue

    /**
     * Whether setup was finished on this phone (`finishSetup`); a recovered phone is a new install, so false. Like the
     * account record's `setupComplete`.
     */
    var setupComplete = false

    /** Set by a test: a lock was asked for and is not confirmed (VaultManager's `LockKeeper.pending`). */
    var lockPending = false

    /**
     * Set by a test: [finishRecoveryOpen] returns with the phone still at [SetupStage.FINISHING] instead of finishing
     * setup, as an app that did not open by itself; for the recovery screen's own hand-over to the end of setup.
     */
    var recoveryOpenLeavesFinishing = false

    /**
     * As VaultManager's (`RecoveryOpenFinish`): a pending lock first (Locked, and `lock_pending`); then the vault's own
     * unlock ends (`afterUnlocked`) in the open app when setup is complete, otherwise in [SetupStage.FINISHING], and
     * setup is finished under [finishSetup]'s gate; an app that did not open is `not_opened`. The finish here is not
     * recorded in [calls]: `finishSetup` there is always a screen's. Not modelled: VaultManager's generation check (a lock
     * or a wipe while the phase is computed or the record written); that is `RecoveryOpenFinishTest`'s.
     */
    override suspend fun finishRecoveryOpen() {
        call("finishRecoveryOpen")
        if (lockPending) {
            phase.value = AppPhase.Locked
            throw VaultFailure(FailureKind.NO_RESPONSE, MoveRepository.CODE_LOCK_PENDING)
        }
        phase.value = if (setupComplete) AppPhase.Unlocked else AppPhase.Setup(SetupStage.FINISHING)
        if (setupComplete || recoveryOpenLeavesFinishing) return
        if (!finishSetupGated()) throw VaultFailure(FailureKind.OTHER, MoveRepository.CODE_NOT_OPENED)
    }

    override suspend fun createCredential(password: String, backup: Boolean, onStep: (EnrollStep) -> Unit, pin: String?) {
        lastCredentialPin = pin?.takeIf { phoneSecret }
        createCredential(password, backup, onStep)
    }

    override suspend fun changePassword(password: String, newPassword: String, pin: String?) {
        lastPasswordChangePin = pin?.takeIf { phoneSecret }
        changePassword(password, newPassword)
    }

    override suspend fun createCredential(password: String, backup: Boolean, onStep: (EnrollStep) -> Unit) {
        call("createCredential")
        lastPassword = password
        lastBackup = backup
        listOf(EnrollStep.CREATE_CREDENTIAL, EnrollStep.BACKUP, EnrollStep.CONFIRM).forEach(onStep)
        phase.value = AppPhase.Setup(SetupStage.FINISHING)
    }

    /** As VaultManager's, under its gate (`FinishSetupGate`): only from [SetupStage.FINISHING], never with a lock pending. */
    override suspend fun finishSetup() {
        call("finishSetup")
        finishSetupGated()
    }

    private fun finishSetupGated(): Boolean {
        if (phase.value != AppPhase.Setup(SetupStage.FINISHING) || lockPending) return false
        setupComplete = true
        phase.value = AppPhase.Unlocked
        return true
    }

    override suspend fun preflight(): PreflightInfo {
        call("preflight")
        return preflightInfo
    }

    override suspend fun unlock(pin: String, cancelRecovery: Boolean): UnlockAttempt {
        call("unlock")
        // As the manager's guard: no usable user_guid, nothing is sent.
        if (!userGuidUsable) return UnlockAttempt.Failed(FailureKind.NOT_SUPPORTED, UnlockAttempt.CODE_NO_USER_GUID)
        lastPin = pin
        lastCancelRecovery = cancelRecovery
        duringUnlock?.invoke()
        unlockGate?.await()
        val r = unlockResults.removeFirstOrNull() ?: UnlockAttempt.Success
        if (r !is UnlockAttempt.Failed) refusedByVault.value = false // a sealed answer, as VaultManager
        if (!(r is UnlockAttempt.Failed && r.kind in setOf(FailureKind.NETWORK, FailureKind.NO_RESPONSE))) {
            newPinAsked.value = r == UnlockAttempt.NewPinNeeded
        }
        if (r == UnlockAttempt.Success) phase.value = AppPhase.Unlocked
        return r
    }

    /** The password the last unlock that cancelled a recovery sent with its owner check (release R). */
    var lastCancelCheckPassword: String? = null

    override suspend fun unlockCancellingRecovery(pin: String, password: String): UnlockAttempt {
        lastCancelCheckPassword = password
        return unlock(pin, true)
    }

    /** The PIN and password of the last `vault.secret.renew` (release R). */
    var lastRenew: Pair<String, String>? = null

    override suspend fun renewPhoneSecret(pin: String, password: String) {
        call("renewPhoneSecret")
        lastRenew = pin to password
    }


    override suspend fun unlockWithCheck(pin: String, password: String, cancelRecovery: Boolean): UnlockAttempt {
        lastPassword = password
        val gen = foregroundGen
        val r = unlock(pin, cancelRecovery)
        calls += "unlockWithCheck"
        if (r == UnlockAttempt.Success || r is UnlockAttempt.UpdateRefused) {
            val o = checkResults.removeFirstOrNull() ?: passed()
            unlockCheckOutcome.value = o
            lockIfTenth(o)
            val retry = (o is OwnerCheckOutcome.BadPassword && (o.checksLeft ?: 0) > 0) || o is OwnerCheckOutcome.Backoff
            unlockPin = pin.takeIf { retry && foregroundFlow.value && gen == foregroundGen }
        }
        return r
    }

    private var unlockPin: String? = null

    /** As the manager: the tenth failed check locks the vault, whether or not `vault.locking` has arrived. */
    private fun lockIfTenth(o: OwnerCheckOutcome) {
        val left = (o as? OwnerCheckOutcome.BadPassword)?.takeIf { !it.estimated }?.checksLeft
            ?: (o as? OwnerCheckOutcome.BadPin)?.takeIf { !it.estimated }?.checksLeft
        if (left == 0) lockedByOwnerCheck.value = true
    }

    override fun takeUnlockPin(): String? = unlockPin.also { unlockPin = null }

    override fun setForeground(inFront: Boolean) {
        if (!inFront) {
            foregroundGen++
            unlockPin = null
        }
        foregroundFlow.value = inFront
    }

    private var foregroundGen = 0
    override val foregroundGeneration: Int get() = foregroundGen

    /** Runs inside [unlock], as the app's leaving and coming back would while the request is on its way. */
    var duringUnlock: (() -> Unit)? = null

    /** When set, an unlock waits here (after [duringUnlock]) before it answers: a test holds it while something else happens. */
    var unlockGate: CompletableDeferred<Unit>? = null

    private val foregroundFlow = MutableStateFlow(true)
    override val inFront: kotlinx.coroutines.flow.StateFlow<Boolean> get() = foregroundFlow

    override val pendingDeletion = MutableStateFlow<DeletionView?>(null)

    override suspend fun cancelDeletion(): Boolean {
        call("cancelDeletion")
        val was = pendingDeletion.value?.cancellable == true
        if (was) pendingDeletion.value = null
        return was
    }

    override suspend fun lock() {
        call("lock")
        phase.value = AppPhase.Locked
    }

    /** Whether this phone has a usable user_guid, for [lockToSettlePin] (as `VaultManager.guidUsable`). */
    override var userGuidUsable = true

    override suspend fun lockToSettlePin(): Boolean {
        call("lockToSettlePin")
        if (!userGuidUsable) return false
        lock()
        return true
    }

    /** What the next `credentialKey()` answers (`credential.version`); a failure is `fail["credentialKey"]`. */
    var credentialKeyAnswer = CredentialKeyAnswer(true, null)
    private val keyUpdates = MutableSharedFlow<String?>(extraBufferCapacity = 4)
    override val credentialKeyUpdates: SharedFlow<String?> = keyUpdates

    /** A test: when set, `credentialKey()` waits for it (after recording the call), to hold an ask open. */
    var credentialKeyGate: CompletableDeferred<Unit>? = null

    /** A test: the vault answered a create, rotate or reset whose key has this [fingerprint]; null: it named no key. */
    fun answerWithKey(fingerprint: String?) {
        keyUpdates.tryEmit(fingerprint)
    }

    override suspend fun credentialKey(): CredentialKeyAnswer {
        call("credentialKey")
        val answer = credentialKeyAnswer // the answer as the vault gave it when asked, whatever is released later
        credentialKeyGate?.await()
        return answer
    }

    override suspend fun overview(): VaultOverview {
        call("overview")
        return overviewValue
    }

    /** When set, [changePin] waits for it after recording the call: a change in flight. */
    var changePinGate: CompletableDeferred<Unit>? = null

    override suspend fun changePin(pin: String, newPin: String) {
        call("changePin")
        changePinGate?.await()
        lastPin = newPin
    }

    override suspend fun deleteVault(pin: String, password: String) {
        call("deleteVault")
        lastPin = pin
        lastPassword = password
        phase.value = AppPhase.SignedOut // a new vault needs a new setup code
    }

    override suspend fun recovery(): RecoveryView? {
        call("recovery")
        return recoveryValue
    }


    override suspend fun attestationInfo(): AttestationInfo {
        call("attestationInfo")
        return AttestationInfo("test", true, "STRONG_BOX", true, 300, "SelfSigned", true, "4e8e e8f7", 3, "aaaa bbbb")
    }

    override suspend fun status(): CredentialStatus {
        call("status")
        return credential.copy(alarm = alarm.value)
    }

    override suspend fun openUnlockWindow(password: String) {
        call("openUnlockWindow")
        lastPassword = password
        unlockWindow.value = Instant.parse("2026-10-04T12:05:00Z")
    }

    override suspend fun closeUnlockWindow() {
        call("closeUnlockWindow")
        unlockWindow.value = null
    }

    override suspend fun changePassword(password: String, newPassword: String) {
        call("changePassword")
        lastPassword = newPassword
    }

    override suspend fun rotate(password: String) {
        call("rotate")
        lastPassword = password
        alarm.value = null
    }

    var lastNewPassword: String? = null

    override suspend fun newCredential(pin: String, password: String, newPassword: String) {
        call("newCredential")
        lastPin = pin
        lastPassword = password
        lastNewPassword = newPassword
    }

    override suspend fun setBackup(on: Boolean) {
        call("setBackup")
        lastBackup = on
        credential = credential.copy(backup = on)
    }

    override suspend fun setUnlockTtl(seconds: Int) {
        call("setUnlockTtl")
        credential = credential.copy(unlockTtlSeconds = seconds)
    }

    override suspend fun confirmAlarm(mine: Boolean) {
        call("confirmAlarm")
        alarm.value = alarm.value?.copy(state = CredentialAlarm.STATE_ROTATION_REQUIRED)
    }

    // --- MoveRepository ---

    override suspend fun recoveryStage(): RecoveryStage {
        call("recoveryStage")
        return recoveryStageValue
    }

    override suspend fun registerRecovery(code: RecoveryCode): RecoveryRegistration {
        call("registerRecovery")
        lastRegistered = code
        val r = registrations.removeFirstOrNull() ?: RecoveryRegistration.Registered(emailHint)
        if (r is RecoveryRegistration.Registered) phase.value = AppPhase.Setup(SetupStage.RECOVERING)
        return r
    }

    override suspend fun registerTypedRecovery(typed: TypedRecoveryCode): RecoveryRegistration {
        call("registerTypedRecovery")
        lastTyped = typed
        val r = registrations.removeFirstOrNull() ?: RecoveryRegistration.Registered(emailHint)
        if (r is RecoveryRegistration.Registered) phase.value = AppPhase.Setup(SetupStage.RECOVERING)
        // As VaultManager: a refusal after the claim names the recovery; the claim's own 404 names none.
        return if (r is RecoveryRegistration.Refused && r.code != "no_recovery") r.copy(recoveryId = r.recoveryId ?: typedRecoveryId) else r
    }

    override suspend fun recoveryPreflight(): PreflightInfo {
        call("recoveryPreflight")
        return preflightInfo
    }

    override suspend fun recoveryCredentialBackup(): Boolean? {
        call("recoveryCredentialBackup")
        return recoveryCredentialBackupValue
    }

    override suspend fun recoveryUnlock(pin: String): UnlockAttempt {
        call("recoveryUnlock")
        lastPin = pin
        return recoveryUnlockResults.removeFirstOrNull() ?: UnlockAttempt.Success
    }

    override suspend fun abandonRecovery() {
        call("abandonRecovery")
        phase.value = AppPhase.SignedOut
    }

    override suspend fun recoverCredential(password: String): RecoverOutcome {
        call("recoverCredential")
        lastPassword = password
        if (recoverOutcome == RecoverOutcome.RECOVERED) phase.value = AppPhase.Setup(SetupStage.FINISHING)
        return recoverOutcome
    }

    /** The code [isOpenTransferCode] recognises as the open transfer's own (whatever its exp); null: none. */
    var openTransferCode: String? = null

    /** When set, [isOpenTransferCode] waits for it after recording the call (a code check still running). */
    var openCodeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun isOpenTransferCode(code: String): Boolean {
        call("isOpenTransferCode")
        openCodeGate?.await()
        return code == openTransferCode
    }

    /** When set, [transferIn] throws it (the real repository refuses a new code with VAULT_EXISTS once the move landed). */
    var transferInFailure: VaultFailure? = null

    override suspend fun transferIn(code: String): String {
        call("transferIn")
        lastTransferCode = code
        transferInFailure?.let { throw it }
        return transferHsResp?.await() ?: transferSas
    }

    override suspend fun awaitTransferIn() {
        call("awaitTransferIn")
        transferApproval.await()
        phase.value = AppPhase.Setup(SetupStage.FINISHING)
    }

    /** What [takeTransferStopped] answers, once (a move that stopped for its `user_guid` before a restart). */
    var transferStopped = false

    /** When set, [takeTransferStopped] waits for it before it reads. */
    var stoppedGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun takeTransferStopped(): Boolean {
        stoppedGate?.await()
        return transferStopped.also { transferStopped = false }
    }

    /** When set, [abandonTransferIn] throws it (refused at minute 10, or a drop whose save failed). */
    var abandonFailure: Throwable? = null

    /** With [abandonFailure]: the transfer was dropped from memory before the throw (a drop whose save failed). */
    var abandonFailureDrops = false

    /** When set, [abandonTransferIn] keeps the transfer and returns (it was paired meanwhile: nothing is dropped). */
    var abandonKeepsPaired = false

    /** When set, [abandonTransferIn] waits for it after recording the call. */
    var abandonGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun abandonTransferIn() {
        call("abandonTransferIn")
        abandonGate?.await()
        abandonFailure?.let {
            if (abandonFailureDrops) waitingTransfer = null
            throw it
        }
        if (!abandonKeepsPaired) waitingTransfer = null
    }

    /** (A6 audit N1) A transfer to this phone that waits for the old phone, as a restart finds it ([transferInWaiting]). */
    var waitingTransfer: com.vettid.core.data.vault.TransferInWaiting? = null

    /** When set, [transferInWaiting] throws it (the screen cannot read the transfer back). */
    var waitingFailure: VaultFailure? = null

    /** (#491 pair) The transfer device stopped after a drop it could not save ([MoveRepository.transferDeviceStopped]). */
    override var transferDeviceStopped = false

    override suspend fun endStoppedTransferSession() {
        call("endStoppedTransferSession")
        transferDeviceStopped = false // the session ends with its device, as the repository's does
    }

    /** When set, [transferInWaiting] throws it: another failure than the vault's (no session, the fallback read). */
    var waitingThrows: Exception? = null

    /** Gates for the next [transferInWaiting] reads, one each in order: the read waits for it, then reads. */
    val waitingGates = ArrayDeque<kotlinx.coroutines.CompletableDeferred<Unit>>()

    /** A read: not recorded in [calls]. */
    override suspend fun transferInWaiting(): com.vettid.core.data.vault.TransferInWaiting? {
        waitingGates.removeFirstOrNull()?.await()
        waitingFailure?.let { throw it }
        waitingThrows?.let { throw it }
        return waitingTransfer
    }

    override suspend fun transferCreate(): TransferOfferView {
        call("transferCreate")
        return offer
    }

    override suspend fun awaitTransferPending(transferId: String, until: Instant): TransferPendingView? {
        call("awaitTransferPending")
        return pendingTransfer.await()
    }

    /** Whether the vault's `device.unlinked{transferred}` follows an approval (and wipes this phone). */
    var transferConfirmed = true

    /**
     * The class the vault wants confirmed (`device.transfer.pending.signer_changed`, VAULT-MESSAGING 0.27.0 §11.7.1):
     * as vettid-vault, an approval that does not name it is answered `signer_unconfirmed` before anything is
     * checked or counted, and one that names a class the new app does not have is refused the same way.
     */
    var transferSignerRequired: String? = null

    /** The new app's class when the vault names one without requiring it (same signer). */
    var transferSignerClass: String? = null

    /** The `signer` of every approval sent, in order (null: the member was absent). */
    val transferSigners = mutableListOf<String?>()

    override suspend fun transferApprove(transferId: String, pin: String, password: String, signer: String?): Boolean {
        call("transferApprove")
        transferSigners += signer
        val missing = transferSignerRequired != null && signer == null
        val wrong = signer != null && signer != (transferSignerRequired ?: transferSignerClass)
        if (missing || wrong) throw VaultFailure(FailureKind.OTHER, "signer_unconfirmed")
        lastTransferApproved = transferId
        lastPin = pin
        lastPassword = password
        if (transferConfirmed) phase.value = AppPhase.SignedOut // the wipe: as freshly installed
        return transferConfirmed
    }

    override suspend fun transferReject(transferId: String) {
        call("transferReject")
        lastTransferRejected = transferId
    }

    // --- the daily owner check (OwnerCheckRepository) ---

    override val ownerCheck = MutableStateFlow<OwnerCheckView?>(null)
    override val lockedByOwnerCheck = MutableStateFlow(false)
    override val unlockCheckOutcome = MutableStateFlow<OwnerCheckOutcome?>(null)
    override val notices = MutableStateFlow<List<OwnerCheckNotice>>(emptyList())
    override val presenceUnrecorded = MutableStateFlow(false)
    override val relayRefused = MutableStateFlow(false)
    override val checkAfterCancel = MutableStateFlow(false)
    override val lockCauseUnknown = MutableStateFlow(false)

    /** (ANDROID-PLAN 0.1.95) A relay reconnect: [relayReconnects] emits. */
    private val reconnects = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val relayReconnects: kotlinx.coroutines.flow.Flow<Unit> = reconnects

    fun reconnectRelay() {
        reconnects.tryEmit(Unit)
    }

    /** Scripted answers to [probeVault] (default: no answer); a [VaultProbe.LOCKED] sets the lock flags as the manager does. */
    val probeResults = ArrayDeque<VaultProbe>()

    /** How long one [probeVault] takes (virtual time), the most that ran at once, and a hook run as each starts. */
    var probeTakes: Long = 0
    var maxConcurrentProbes = 0
    var onProbe: () -> Unit = {}
    private var probing = 0

    /**
     * A [probeVault] cancelled while it takes [probeTakes] goes on for [probeTakes] more and answers no answer instead of
     * ending (a reader that swallowed the cancellation and finished its read).
     */
    var probeSwallowsCancel = false

    /** Waits [probeTakes]; true: it was cancelled and [probeSwallowsCancel] took that for no answer, after [probeTakes] more. */
    @Suppress("SwallowedException") // the point: a reader that takes a cancellation for no answer
    private suspend fun probeWait(): Boolean = when {
        probeTakes <= 0 -> false
        !probeSwallowsCancel -> {
            kotlinx.coroutines.delay(probeTakes)
            false
        }
        else -> try {
            kotlinx.coroutines.delay(probeTakes)
            false
        } catch (e: kotlinx.coroutines.CancellationException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.delay(probeTakes) }
            true
        }
    }

    override suspend fun probeVault(lockCauseKnown: Boolean): VaultProbe {
        call("probeVault")
        onProbe()
        probing++
        maxConcurrentProbes = maxOf(maxConcurrentProbes, probing)
        val swallowed = try {
            probeWait()
        } finally {
            probing--
        }
        if (swallowed) return VaultProbe.NO_ANSWER
        val r = probeResults.removeFirstOrNull() ?: VaultProbe.NO_ANSWER
        if (r == VaultProbe.LOCKED) {
            lockCauseUnknown.value = !lockCauseKnown
            lockedByOwnerCheck.value = true
        }
        return r
    }

    override fun consumeCheckAfterCancel() {
        checkAfterCancel.value = false
    }

    /** Scripted answers to [check] (default: passed). */
    val checkResults = ArrayDeque<OwnerCheckOutcome>()
    var lastHoldOff: HoldOff? = null
    var lastInterval: Long? = null

    /** The wall clock a passed check's next deadline is counted from; a test on a virtual clock sets it to that clock. */
    var clock: () -> Instant = Instant::now

    private fun passed(): OwnerCheckOutcome {
        ownerCheck.value = ownerCheck.value?.copy(
            state = OwnerCheckState.OK, deadline = clock().plusSeconds(86_400), failures = 0, waiting = null,
        )
        return OwnerCheckOutcome.Passed
    }

    override suspend fun refreshOwnerCheck() = call("refreshOwnerCheck")

    /** A test: when set, [check] waits for it (after recording the call), to hold a check with the vault. */
    var checkGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun check(pin: String, password: String, holdOff: HoldOff?): OwnerCheckOutcome {
        call("check")
        lastPin = pin
        lastPassword = password
        lastHoldOff = holdOff
        checkGate?.await()
        val r = checkResults.removeFirstOrNull() ?: passed()
        if (r == OwnerCheckOutcome.Passed && holdOff != null) {
            ownerCheck.value = ownerCheck.value?.copy(hold = false, holdOffUntil = holdOff.until)
        }
        return r
    }

    override suspend fun setCheckInterval(seconds: Long) {
        call("setCheckInterval")
        lastInterval = seconds
        ownerCheck.value = ownerCheck.value?.copy(intervalSeconds = seconds)
    }

    /** (Release L) The idle lock: null for a vault before L. */
    override val idleLocked = MutableStateFlow<com.vettid.core.data.vault.IdleLocked?>(null)
    override val idleLockSetting = MutableStateFlow<com.vettid.core.data.vault.IdleLockSetting?>(null)

    override suspend fun refreshIdleLockSetting() {
        call("refreshIdleLockSetting")
    }

    /** As the vault: a shorter value at once, a longer one after the next check (the lowest since then in force). */
    override suspend fun setIdleLockAfter(seconds: Long) {
        call("setIdleLockAfter")
        val before = idleLockSetting.value ?: return
        idleLockSetting.value = com.vettid.core.data.vault.IdleLockSetting(seconds, minOf(before.inForceSeconds, seconds))
    }

    override suspend fun turnHoldOn() {
        call("turnHoldOn")
        ownerCheck.value = ownerCheck.value?.copy(hold = true, holdOffUntil = null)
    }

    override fun consumeUnlockCheckOutcome() {
        unlockCheckOutcome.value = null
    }

    override suspend fun dismissNotices() {
        call("dismissNotices")
        notices.value = emptyList()
    }

    // --- the shared profile and the account's names (ProfileRepository) ---

    override val profile = MutableStateFlow<OwnProfile?>(null)

    /** Scripted answers to [changeName] (default: a pending request with the next seq). */
    val nameResults = ArrayDeque<NameChangeOutcome>()
    var lastNames: Pair<String, String>? = null
    private var nameSeq = 0L

    override suspend fun refreshProfile() = call("refreshProfile")

    override suspend fun setDisplayName(name: String) {
        call("setDisplayName")
        profile.value = profile.value?.let { it.copy(displayName = name, version = it.version + 1) }
    }

    /** The last photo [setPhoto] was given ("" for a removal). */
    var lastPhoto: String? = null

    override suspend fun setPhoto(photo: String) {
        call("setPhoto")
        lastPhoto = photo
        profile.value = profile.value?.let { it.copy(photo = photo.takeIf { p -> p.isNotEmpty() }, version = it.version + 1) }
    }

    /** When set, [changeName] waits on it after it is called (an `account.name.set` still on its way). */
    var changeNameGate: CompletableDeferred<Unit>? = null

    override suspend fun changeName(pin: String, password: String, firstName: String, lastName: String): NameChangeOutcome {
        call("changeName")
        changeNameGate?.await()
        lastPin = pin
        lastPassword = password
        lastNames = firstName to lastName
        val r = nameResults.removeFirstOrNull()
            ?: NameChangeOutcome.Requested(NameRequestView(++nameSeq, firstName, lastName, Instant.now(), NameRequestState.PENDING))
        if (r is NameChangeOutcome.Requested) account.value = account.value?.copy(nameRequest = r.request)
        return r
    }

    companion object {
        fun release(n: Long, status: String = "active") =
            ReleaseView(n, n.toString().padStart(2, '0').repeat(48), status, null, "https://vettid.org/releases/$n")

        fun failure(kind: FailureKind, code: String? = null, retry: Long = 0) = VaultFailure(kind, code, retry)
    }
}
