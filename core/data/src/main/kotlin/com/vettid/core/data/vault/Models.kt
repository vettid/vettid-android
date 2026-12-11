package com.vettid.core.data.vault

import java.time.Instant

/** Where the app is (the root of the UI follows it). */
sealed interface AppPhase {
    /** Reading local state at start. */
    data object Starting : AppPhase

    /**
     * The member API could not be reached at start ([failure] says why). [longUnreachable]: nothing has reached the vault
     * service from this phone for [StuckScreens.LONG_UNREACHABLE] or more ([StuckScreens.longUnreachable]), or as divided
     * by the vault's time scale ([unreachableAfterSeconds], for the text).
     */
    data class Unreachable(
        val failure: FailureKind,
        val longUnreachable: Boolean = false,
        val unreachableAfterSeconds: Long = StuckScreens.LONG_UNREACHABLE.seconds,
    ) : AppPhase

    /**
     * Nothing set up on this phone: the welcome screen (a setup code, a recovery or a transfer). The app never
     * signs in (VAULT-MESSAGING 0.15.0 §11.12); the name is kept from when it did.
     */
    data object SignedOut : AppPhase

    /** A setup code was redeemed (or a recovery claimed): setting the vault up on this device. */
    data class Setup(val stage: SetupStage) : AppPhase

    /** Enrolled; the vault is locked: unlock with the PIN. */
    data object Locked : AppPhase

    /** The vault is open and this app is its holder. */
    data object Unlocked : AppPhase

    /**
     * (ANDROID-PLAN 0.1.54) The vault sent `device.unlinked{vault_deleted}` (VAULT-MESSAGING §12.5 step 1): "Your vault is
     * being deleted", over every other phase, until the member API no longer lists the vault ([VaultDeletion]). [slow]:
     * still listed at the bound, "Still finishing" with "Check again".
     * (0.1.78) [apiOnly]: "Your vault was deleted" from the member API's `410` alone, without the vault's word; [slow]
     * is then the bound after the first 410, from which a confirmed "Remove from this phone" is offered; [removeFromMs] is
     * that bound (epoch ms, this phone's clock), which the screen names before it is reached (owner decision 2026-11-15).
     */
    data class Deleting(val slow: Boolean = false, val apiOnly: Boolean = false, val removeFromMs: Long? = null) : AppPhase

    // A phone that a transfer or a recovery replaced has no phase of its own: it erases itself and is
    // SignedOut, as freshly installed (owner decision, 2026-10-05; VaultManager, HolderWatch).
}

enum class SetupStage {
    /** No vault yet: enroll one (PIN, password, backup). */
    NEW_VAULT,

    /** The account has a vault this device does not hold (one app per vault, §3.5.9). */
    VAULT_ELSEWHERE,

    /**
     * (A6 audit N3) An enrollment this phone posted is outstanding (its `vault.enrolled` not applied yet; after a lost
     * answer, a crash or a restart): it is resumed ([VaultRepository.resumeEnroll]) before any new one is posted, and
     * the PIN is not asked for again (the vault may already hold the PIN chosen then).
     */
    ENROLLING,

    /**
     * (A6 audit N1) A transfer to this phone whose code was compared (its `hs.fin` sent) waits for the old phone's
     * approval: after a restart the transfer screen shows the code again and goes on waiting ([MoveRepository.transferInWaiting]).
     */
    TRANSFER_WAITING,

    /** Enrolled and paired, but the Protean Credential is not created yet (§3.5.7). */
    NEEDS_CREDENTIAL,

    /** Everything done; the member has not left the final onboarding screen yet. */
    FINISHING,

    /** This phone is recovering the vault (§11.11): registered with the code, until the credential is recovered or reset. */
    RECOVERING,
}

/**
 * The member's account as the vault reports it (VAULT-MESSAGING §11.13, 0.15.0): membership, terms and
 * subscription, read-only and display only (changes are made on the account portal). Before the first snapshot
 * only [emailHint] is known (from the setup code's redeem or the recovery's claim).
 */
data class AccountInfo(
    /** The masked address, `m***@example.com`. */
    val emailHint: String,
    /** `member` or another account state; null before the vault sent a snapshot. */
    val state: String? = null,
    /** `active` or `canceled`. */
    val accountStatus: String? = null,
    /** When a cancelled account's vault is deleted. */
    val deletesAt: Instant? = null,
    val termsNeedAcceptance: Boolean = false,
    val subscription: SubscriptionInfo? = null,
    val votingRights: Boolean = false,
    val asOf: Instant? = null,
    /** The account's names (VAULT-MESSAGING 0.18.0 §11.13): what every connection sees; null before a snapshot had them. */
    val firstName: String? = null,
    val lastName: String? = null,
    /** `name_change.allowed_after`: the next name change is applied only after it; null: now. */
    val nameAllowedAfter: Instant? = null,
    /** The latest name change this app asked for (`account.get`'s `name_request`, §10.8). */
    val nameRequest: NameRequestView? = null,
    /**
     * The member's full address from the snapshot (VAULT-MESSAGING 0.20.0 `email`, required in every snapshot), shown to
     * the member only; null before a snapshot, or when the snapshot's does not read as an address (nothing is shown then,
     * never the masked [emailHint]).
     */
    val email: String? = null,
) {
    val hasSnapshot: Boolean get() = state != null

    /** "First Last" (§10.8); null before the snapshot carried the names. */
    val fullName: String? get() = com.vettid.core.data.account.AccountNames.full(firstName, lastName)

    /** Whether a name change would be refused `too_soon` at [now] (the snapshot's `allowed_after` lies ahead). */
    fun nameChangeTooSoon(now: Instant): Boolean = nameAllowedAfter?.isAfter(now) == true
    val canceled: Boolean get() = accountStatus == ACCOUNT_CANCELED

    companion object {
        const val ACCOUNT_CANCELED = "canceled"
    }
}

/**
 * What the top bar, the avatar sheet and the Settings card may show of the account (ANDROID-PLAN §4 "The member's own
 * profile"; owner decision of 2026-10-21): the account only while it comes from the open vault's snapshot (kept in memory
 * only while the vault is open); null otherwise, and they show only the initial tile: no name, no address, not even the
 * masked hint (which only the unlock screen shows).
 */
fun AccountInfo?.shownInShell(): AccountInfo? = this?.takeIf { it.hasSnapshot }

/**
 * The name the top bar, the avatar sheet and the Settings card show for [shownInShell]'s account: "First Last", else the
 * full address (VAULT-MESSAGING 0.20.0 `email`); null when it has neither (the caller's placeholder). Never the masked hint.
 */
fun AccountInfo.shellName(): String? = fullName ?: email

/** The address under the names; null without names (the address is then the name) or without an address. Never the hint. */
fun AccountInfo.shellDetail(): String? = fullName?.let { email }

/** The member's subscription (§11.13): `trial`, `active`, `expired` or `canceled`. */
data class SubscriptionInfo(val typeName: String?, val status: String?, val paid: Boolean, val expiresAt: Instant?) {
    /** The status to show at [now]: a trial (or any subscription) whose `expires_at` has passed reads `expired`. */
    fun statusAt(now: Instant): String? = if (expiresAt != null && !now.isBefore(expiresAt) && status != STATUS_CANCELED) {
        STATUS_EXPIRED
    } else {
        status
    }

    companion object {
        const val STATUS_TRIAL = "trial"
        const val STATUS_ACTIVE = "active"
        const val STATUS_EXPIRED = "expired"
        const val STATUS_CANCELED = "canceled"
    }
}

/** A setup code as the member gave it (VAULT-MESSAGING §11.12.1). */
sealed interface SetupCodeInput {
    /** The QR's (or the App Link's) 128-bit secret. */
    data class Secret(val secret: String) : SetupCodeInput {
        override fun toString(): String = "Secret(…)"
    }

    /** The typed code (canonical, 8 symbols) with the member's email. */
    data class Typed(val email: String, val code: String) : SetupCodeInput {
        override fun toString(): String = "Typed(…)"
    }
}

/** The enrollment steps the progress screen shows (§11.3, §3.5.7). */
enum class EnrollStep { ENROLL, WAIT_FOR_VAULT, HANDSHAKE, CREATE_CREDENTIAL, BACKUP, CONFIRM }

/** A release as the app shows it (§11.10.3: number, notes, PCR0 fingerprint). */
data class ReleaseView(
    val number: Long,
    val pcr0: String,
    val status: String,
    val endsAt: Instant?,
    val notes: String,
) {
    /** The first 16 hex digits of PCR0 in groups of four, for display. */
    val fingerprint: String get() = pcr0.take(FINGERPRINT_HEX).chunked(GROUP).joinToString(" ")

    private companion object {
        const val FINGERPRINT_HEX = 16
        const val GROUP = 4
    }
}

/** The release check before an unlock (§11.10.6). */
data class PreflightInfo(
    val routed: ReleaseView,
    val lastNumber: Long,
    /** Newer than the release this device last unlocked into: "vault software was updated". */
    val softwareUpdated: Boolean,
    /** Older: never send the PIN. */
    val rollback: Boolean,
    /** The newest active release, newer than the routed one: the member may approve the move. */
    val offer: ReleaseView?,
    /** The manifest's releases between the routed one and [offer] (What's new, ANDROID-PLAN 0.1.31). */
    val between: List<ReleaseView> = emptyList(),
)

/** The outcome of an unlock (§11.4). */
sealed interface UnlockAttempt {
    data object Success : UnlockAttempt

    data class BadPin(val retryAfterSeconds: Long) : UnlockAttempt

    data class Backoff(val retryAfterSeconds: Long) : UnlockAttempt

    /** A recovery is in progress and the request did not cancel it (§11.11.4). */
    data object RecoveryPending : UnlockAttempt

    /** The vault's stored state is older than state this device has seen (§13.2). */
    data object StateRollback : UnlockAttempt

    /** The release update was refused ([code]); the vault stayed where it was. */
    data class UpdateRefused(val code: String) : UnlockAttempt

    /**
     * `signer_refused` (VAULT-MESSAGING 0.27.0 §11.7.1): the running release does not pin the signer recorded
     * for this installation's key (or recorded none and got no valid chain). Decided before the PIN and the same
     * whatever PIN was sent: not a PIN failure, no backoff, nothing to wait for.
     */
    data object SignerRefused : UnlockAttempt

    /** [retryAfterSeconds]: when the service said when to try again (`Retry-After`, e.g. [FailureKind.SERVICE_PAUSED]). */
    data class Failed(val kind: FailureKind, val code: String?, val retryAfterSeconds: Long = 0) : UnlockAttempt

    /**
     * (VAULT-MESSAGING 0.44.0 §11.14.9 step 5) A PIN change is unresolved and the previous PIN, sent with the current
     * record, got `device_secret` (decided before any PIN is tested): the change went through, and the unlock now asks
     * for the new PIN, which the next [VaultRepository.unlock] tries with the new record.
     */
    data object NewPinNeeded : UnlockAttempt

    companion object {
        /**
         * [Failed]'s code when this phone has no `user_guid` to unlock with (§11.4): a damaged record, or a direct
         * transfer an older app build completed without one (this build fails such a transfer, VAULT-MESSAGING §6.7.1).
         */
        const val CODE_NO_USER_GUID = "no_user_guid"
    }
}

/** A clone alarm on the Protean Credential (§3.5.9). */
data class CredentialAlarm(
    val alarmId: String,
    /** `frozen` or `rotation_required`. */
    val state: String,
    val at: String?,
    /** `holder` or `other`, when the alert said. */
    val presenter: String? = null,
) {
    val frozen: Boolean get() = state == STATE_FROZEN
    val rotationRequired: Boolean get() = state == STATE_ROTATION_REQUIRED

    companion object {
        const val STATE_FROZEN = "frozen"
        const val STATE_ROTATION_REQUIRED = "rotation_required"
        const val STATE_RESOLVED = "resolved"
    }
}

/** The credential screen's data (§3.5, §10.6, §10.8). */
data class CredentialStatus(
    val exists: Boolean,
    val version: Long?,
    val keyFingerprint: String?,
    val updatedAt: String?,
    val alarm: CredentialAlarm?,
    /** `credential.backup` (§3.5.6). */
    val backup: Boolean,
    /** `credential.unlock_ttl_seconds` (30–3,600). */
    val unlockTtlSeconds: Int,
    val criticalItems: Int?,
)

/**
 * `credential.version` as Vault status needs it (VAULT-MESSAGING 0.83.8 §10.8): whether the vault holds a credential and,
 * if so, the [fingerprint] of its `key` as shown (`e939 754d 09aa a93a`; null when the answer named no key, or one that is
 * not 32 bytes). The key itself does not leave `:core:data`. Not a secret, but never printed.
 */
class CredentialKeyAnswer(val exists: Boolean, val fingerprint: String?) {
    override fun toString(): String = "CredentialKeyAnswer"
}

/** Vault status for Settings: the member API's advisory status plus the vault's own. */
data class VaultOverview(
    val vaultId: String?,
    /** `enrolling`, `locked`, `unlocked` (advisory). */
    val state: String?,
    val release: ReleaseInfoView?,
    /** The release this device last unlocked into. */
    val lastRelease: Long,
    val recoveryState: String?,
    val provisional: Boolean?,
    val devices: Int?,
    val connections: Int?,
    /**
     * The vault's signer binding from this app's own `device.list` entry (VAULT-MESSAGING 0.27.0 §10.3), for the
     * "Installed from" line; null when the vault reports none or is not open.
     */
    val signer: SignerView? = null,
    /** (Release R, VAULT-MESSAGING 0.33.0 §11.14.11) `vault.status`'s `recovery`; null from an earlier release. */
    val recovery: RecoveryStatusView? = null,
    /**
     * (0.34.0, §11.10.9) Whether the vault's release offers recovery: false for a release with `recovery_r` and without
     * `recovery_offered` (recovery is hidden: "This vault's release does not offer recovery").
     */
    val recoveryOffered: Boolean = true,
)

/** `vault.status`'s `recovery` for the status screen: never shown as "0 of 10" when [state] is `unknown`. */
data class RecoveryStatusView(
    val state: String,
    val used: Int?,
    val counterUnavailable: Boolean,
    /**
     * (§11.14.5) Unavailable at every read for 24 hours (divided by the vault's time scale when the clock started,
     * STAGING-TIME-SCALE S8): shown with the urgency of a used attempt.
     */
    val unknownForADay: Boolean = false,
    /** (STAGING-TIME-SCALE, S8) How long the counter was unavailable before [unknownForADay], in seconds, for the text. */
    val unknownForSeconds: Long = RecoveryUnknownClock.URGENT_S,
)

/** MEMBER-API `ReleaseInfo` (advisory; the manifest decides). */
data class ReleaseInfoView(
    val number: Long?,
    val status: String,
    val endsAt: String?,
    val newestActive: Long?,
    val notice: String?,
)

/** A recovery in progress, as `GET /api/vault/status` reports it (`recovery: {state, available_at}`). */
data class RecoveryView(val state: String, val availableAt: String)

/** What Settings shows about attestation: this device's key and the enclave last verified. */
data class AttestationInfo(
    val environment: String,
    val keyPresent: Boolean,
    /** `STRONG_BOX`, `TEE`, `SOFTWARE` or `UNKNOWN`. */
    val keyLevel: String?,
    val strongBoxAvailable: Boolean,
    val attestationVersion: Int?,
    /** `Verified`, `SelfSigned`, `Unverified`, `Failed`. */
    val verifiedBoot: String?,
    val deviceLocked: Boolean?,
    val bootKeyFingerprint: String?,
    val lastRelease: Long,
    val lastReleaseFingerprint: String?,
    /** (ANDROID-PLAN 0.1.124) This app's version and build, "1.2.3 (45)". */
    val appVersion: String = "",
    /**
     * (ANDROID-PLAN 0.1.124, VAULT-RELEASES) The signed tag's prefix of this build's channel, "release/prod/" or
     * "release/staging/"; null where no tag names the vault's releases (the dev stack).
     */
    val releaseTagPrefix: String? = null,
    /**
     * (ANDROID-PLAN 0.1.124) SHA-256 of the Nitro root this build checks the chain against (built in, never from the network):
     * the AWS root in production and staging, the dev stack's test root there.
     */
    val rootFingerprint: String = com.vettid.core.attestation.nitro.NitroRoot.fingerprint,
)

/** (A6 audit N1) A transfer to this phone waiting for the old phone's approval: its code, and when its `hs.init` went out. */
data class TransferInWaiting(val sas: String, val startedAt: Instant)

/** Why an action failed, for the UI. */
enum class FailureKind {
    NETWORK,
    UNAUTHORIZED,

    /** A setup code the member API refused (`404 invalid_code`: wrong, expired, used, or another email's). */
    SETUP_CODE_INVALID,
    TERMS_REQUIRED,
    RATE_LIMITED,
    VAULT_UNAVAILABLE,

    /**
     * The operator paused the vault service (MEMBER-API 1.2.0, `503 vault_unavailable` with `service: "paused"`):
     * temporary, try again after the failure's `retryAfterSeconds`. Members see only the generic text.
     */
    SERVICE_PAUSED,
    RELEASE_ENDED,

    /** (MEMBER-API 2.11.0) `410 vault_deleted` or `410 account_deleted` to the app key; see [VaultDeletion.isGone410]. */
    VAULT_DELETED,
    BAD_PIN,
    BAD_PASSWORD,
    BACKOFF,
    CREDENTIAL_FROZEN,
    ROTATION_REQUIRED,
    NOT_SUPPORTED,
    NO_RESPONSE,
    VAULT_EXISTS,
    /** The vault refused this PHONE's attestation (the `attestation` result of an enrollment or an unlock). */
    ATTESTATION,
    ROLLBACK,

    /**
     * (0.34.0, §11.10.9) The vault's instance lacks `recovery_r` although this phone has seen release R for the vault:
     * refused like a rollback, nothing sent.
     */
    CAPABILITY_ROLLBACK,

    /** The release manifest did not verify (signature, key, format, serial), or the vault refused the app's. */
    MANIFEST,

    /** The release manifest could not be loaded (the server answered, but not with the document). */
    MANIFEST_UNAVAILABLE,

    /**
     * (VAULT-MESSAGING §11.10.1 "The release log check") The manifest's release log entry names a log or key the pinned
     * root does not accept, or a `dsse` entry of an `apiVersion` this build does not accept: this build cannot check the
     * release list and a newer one can. Nothing was sent.
     */
    RELEASE_LOG_UPDATE_APP,

    /** (§11.10.1) Every other failure of the release log check: the release list could not be checked against the public log. */
    RELEASE_LOG_FAILED,

    /**
     * The vault runs a release that is not in the manifest this app trusts (VAULT-MESSAGING §11.10.1: "absent from
     * the manifest is unknown: apps refuse to send it a PIN"): a stale or blocked manifest fetch, or a canary
     * release whose manifest this app does not have. Every try loads the manifest again.
     */
    RELEASE_UNKNOWN,

    /** The ENCLAVE's attestation document or descriptor did not verify: nothing was sent to it. */
    ENCLAVE,

    /**
     * (ANDROID-PLAN 0.1.54 point 6) After `update: moved` the member API still routes the vault to the release it moved
     * from, after about a minute of fetching the route again: nothing was sent; the screens say
     * `release_update_route_pending` and offer "Try again" and "Return to release N".
     */
    ROUTE_PENDING,

    /**
     * (STAGING-TIME-SCALE §4 item 4) The vault's release has a time scale this build does not accept (a production build:
     * any but 1), in its descriptor or a transfer bundle: refused as malformed, nothing was sent to it.
     */
    TIME_SCALE,
    NOT_FOUND,
    CONNECTION_UNAVAILABLE,
    INVITE_INVALID,
    INVITE_EXPIRED,
    INVITE_NOT_CONNECTION,
    INVITE_UNAVAILABLE,
    BLOCKED,
    CREDENTIAL_LOCKED,
    CONFLICT,
    LIMIT,

    /** A tag a share rule names cannot be deleted or merged (`in_use`, §10.8). */
    IN_USE,

    /**
     * The vault is past its owner-check deadline (`owner_check_required`, VAULT-MESSAGING §3.6.3): nothing but
     * the check until it passes. What the member entered stays; the check follows when they leave the screen.
     */
    OWNER_CHECK_REQUIRED,

    /** The owner rejected this phone's transfer on their old phone (`device.pair.rejected`, §6.7). */
    REJECTED,

    /**
     * The vault's release does not accept this installation's signer (`signer_refused`, VAULT-MESSAGING 0.27.0
     * §11.7.1): not a wrong PIN, nothing counted; the app is updated, or the vault recovered with a current one.
     */
    SIGNER_REFUSED,

    /**
     * The member API refused this phone's requests (`401`) and its answer shows the phone's clock to be more than a
     * few minutes off: the cause is the date and time, not a key the vault no longer has (A6 audit N4, N5).
     */
    CLOCK,

    /**
     * The member API said, explicitly, that the account has no vault (`"vault": null`; A6 audit N6): after a vault
     * was deleted or an account closed, but also in a fault of the service (MEMBER-API "Dark launch" answers it to
     * every member). Never acted on by itself: the member decides whether this phone starts over.
     */
    NO_VAULT,

    /**
     * What this phone stores for the vault (its keys and device state, the account record) cannot be read: a
     * Keystore or file failure. Nothing is reset by itself (A6 audit P4): the member tries again or erases the phone.
     */
    LOCAL_STATE,

    /**
     * A wipe of this phone did not finish, or could not start (its marker could not be written): the old vault's keys
     * may still be here. Nothing is enrolled and no session opens until a wipe finishes ("Try again" runs it again).
     */
    ERASE_FAILED,

    // --- release R (VAULT-MESSAGING 0.33.0 §11.14; ANDROID-PLAN 0.1.40) ---

    /** This phone no longer holds the vault's keys: `device_secret` at the next epoch too, or the phone key is gone. */
    DEVICE_SECRET,

    /** The move to this phone did not finish (`transfer_incomplete`): the old phone approves it again. */
    TRANSFER_INCOMPLETE,

    /**
     * (VAULT-MESSAGING 0.88.17 §3.3, §11.4) `state_unreadable`: the part of a feature others call directly does not read,
     * so the vault did not open. Nothing was written or lost, and it is not a PIN failure; the member is never told to set
     * the vault up again. A later try (or a release that reads the part) opens it.
     */
    STATE_UNREADABLE,

    /**
     * (VAULT-MESSAGING 0.83.11 §11.14.10) `transfer_incomplete` to one of [VaultCodes.MOVE_GATED]: the move to this phone
     * is not finished ("Finish the move" is still to do). Not [TRANSFER_INCOMPLETE], which is the unlock's.
     */
    MOVE_NOT_FINISHED,

    /** The service is busy (`busy`, the heavy-derivation permit): nothing was used or changed; try again in a minute. */
    BUSY,

    /** The service was too slow (`retry`): nothing was used or changed; try again. */
    RETRY,

    /** The attempt record cannot be reached (`counter_unavailable`): nothing was used or changed. */
    COUNTER_UNAVAILABLE,

    /** The vault's stored data could not be opened (`stored_mismatch`): contact VettID. */
    STORED_MISMATCH,

    /** The new password breaks a rule (`weak_password`); the reason is [VaultFailure.weakPasswordReason]. */
    WEAK_PASSWORD,

    /** The phone keeps its keys in software only: no enrollment, transfer to it or recovery. */
    HARDWARE_KEYS,
    /**
     * The vault's answer was too large to send to this phone (`response_too_large`, VAULT-MESSAGING 0.32.0 §8.1): an
     * answer is never silence. Nothing changed; a list asked for again in smaller pages may fit.
     */
    RESPONSE_TOO_LARGE,

    // --- a lost answer to a PIN or password change (VAULT-MESSAGING 0.44.0 §11.14.9; ANDROID-PLAN 0.1.45) ---

    /**
     * The change got no answer: not a failure. VettID decides it ([VaultRepository.changeCheck]); the screen keeps the
     * member's new entries and says it is checking.
     */
    CHANGE_CHECKING,

    /**
     * A PIN or password change is still undecided: no other change, owner check or credential operation is sent until
     * it is ("VettID is still checking whether your last change went through.").
     */
    CHANGE_UNRESOLVED,

    /** The vault can be reached and the PIN change is simply not decided yet (up to about 10 minutes): nothing was sent. */
    CHANGE_UNDECIDED,

    /** As [CHANGE_UNDECIDED], for a password change. */
    CHANGE_UNDECIDED_PASSWORD,

    /** As [CHANGE_UNDECIDED], for a new credential (`credential.reset`, 0.48.0). */
    RESET_UNDECIDED,

    /**
     * (0.45.0 §11.14.9 step 3) A PIN change's check ended without a decision: the PIN is uncertain, and nothing that
     * carries it is sent until a lock and two-step unlock settles it ("Lock and unlock now").
     */
    PIN_UNCERTAIN,

    /**
     * (0.45.0 §11.14.9 step 5, N1) A new phone secret got no answer and `credential.version` cannot tell whether it
     * applied: no PIN change until a lock and unlock settles it (at no cost: the PIN did not change).
     */
    RENEW_UNCONFIRMED,

    /**
     * An earlier credential operation of this phone may still reach the vault: a PIN or password change waits until it
     * is answered or can no longer apply, so that its decision can only be its own. Nothing was sent.
     */
    CREDENTIAL_UNSETTLED,

    /**
     * (A6 audit N3) The enrollment made the vault (its result was `ok`), but its `vault.enrolled` has not arrived yet (a
     * cold host, the relay out of reach). Nothing is posted again: "Try again" waits for it once more.
     */
    ENROLL_WAITING,

    /**
     * (ANDROID-PLAN 0.1.57 (1), 0.1.58 (3)) `credential_required`: the vault has no credential, or a credential but no
     * holder (`{"reason": "no_holder"}`), and refused before testing any PIN or password. Shown as the full screen
     * "This phone can't use your vault" ([CredentialRequired]). Not a proof for an erase: nothing is erased.
     */
    CREDENTIAL_REQUIRED,

    /**
     * (ANDROID-PLAN 0.1.57 (3)) `forbidden` to a holder-only type ([VaultCodes.HOLDER_ONLY], outside an unresolved
     * change): another app holds the vault's credential. `vault_not_holder`. Not a proof for an erase.
     */
    NOT_HOLDER,

    /**
     * (ANDROID-PLAN 0.1.90) `forbidden` to something sent to a service (VAULT-MESSAGING §6.4): "Services can't do that."
     * Set by the screen that sent it (it knows the connection); the vault's code alone is not enough.
     */
    SERVICE_FORBIDDEN,
    OTHER,
}

/** (VAULT-MESSAGING 0.44.0 §11.14.9) The change a lost answer is decided for. */
enum class ChangeKind {
    PIN,
    PASSWORD,

    /** (0.48.0 §11.14.9 "A lost answer to `credential.reset`", ANDROID-PLAN 0.1.51) A new credential. */
    RESET,
}

/**
 * (VAULT-MESSAGING 0.44.0 §11.14.9, ANDROID-PLAN 0.1.45) Where the decision of a PIN or password change whose answer was
 * lost stands. [open] while undecided: no other change, owner check or credential operation is sent meanwhile.
 */
sealed interface ChangeCheck {
    val kind: ChangeKind
    val open: Boolean get() = false

    /** VettID is checking (resending the same request, asking `credential.version`). */
    data class Checking(override val kind: ChangeKind) : ChangeCheck {
        override val open: Boolean get() = true
    }

    /** The vault cannot be reached: VettID checks again when it can (at a reconnection, a start, an unlock). */
    data class Unreachable(override val kind: ChangeKind) : ChangeCheck {
        override val open: Boolean get() = true
    }

    /** The change went through: the usual success text. */
    data class Applied(override val kind: ChangeKind) : ChangeCheck

    /** The change did not apply and never will: "Your PIN was not changed. You can try again." */
    data class NotApplied(override val kind: ChangeKind) : ChangeCheck

    /**
     * An answer to the request came at last and refused the change ([failure], shown as it is; [shownCode] the code
     * `error_vault_code` names, ANDROID-PLAN 0.1.57 (2), when this phone saw it).
     */
    data class Refused(override val kind: ChangeKind, val failure: FailureKind, val shownCode: String? = null) : ChangeCheck

    /**
     * (ANDROID-PLAN 0.1.55, VAULT-MESSAGING 0.51.1 §11.14.9 "Another phone became the holder") The vault answered a
     * request of the resolution `forbidden`: the change ended (the marker and the candidate cleared, the PIN not left
     * uncertain) and the one-time notice is "Your vault moved to a new phone". Nothing is erased.
     */
    data class Moved(override val kind: ChangeKind) : ChangeCheck

    /** The check ended without a decision (no credential, another version, a clone alarm): that answer's own path. */
    data class Ended(override val kind: ChangeKind) : ChangeCheck
}

/**
 * A failed action: [kind] for the UI, [code] the spec's or API's code; [limit] the limit a `limit` error names
 * (VAULT-MESSAGING 0.21.0 §10.1), null from an older vault.
 */
class VaultFailure(
    val kind: FailureKind,
    val code: String? = null,
    val retryAfterSeconds: Long = 0,
    cause: Throwable? = null,
    val limit: VaultLimit? = null,
) : Exception("$kind${code?.let { " ($it)" } ?: ""}${limit?.let { " [${it.name}]" } ?: ""}", cause) {
    /** `weak_password`'s `reason` (§11.14.7): `short`, `repeated`, `common`, `same_as_pin` or `guessable`. */
    val weakPasswordReason: String?
        get() = (cause as? com.vettid.core.vault.VaultOpException)?.body?.let { com.vettid.core.vault.VaultJson.str(it, "reason") }

    /**
     * (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names: for a vault error answer the app does not map
     * ([FailureKind.OTHER] from the vault's own error response), its code checked by [VaultCodes.shown]; null for a
     * mapped code and for every failure that is not a vault answer (network, relay, member API, host, no answer), which
     * keep their own texts.
     */
    val shownCode: String?
        get() = if (kind == FailureKind.OTHER) (cause as? com.vettid.core.vault.VaultOpException)?.code?.let(VaultCodes::shown) else null
}

/**
 * The limit a `limit` error names (VAULT-MESSAGING 0.21.0 §10.1: `{limit, max, size?}`): [name] one of the spec's
 * table (a name this app does not know reads as a generic "limit reached"), [max] the bound (a count, or bytes for a
 * `*_size` limit), [size] for a size limit the size the refused request would have reached.
 */
data class VaultLimit(val name: String, val max: Long? = null, val size: Long? = null)

// --- recovery on a new phone (§11.11) and direct transfer (§6.7.1) ---

/** Where a recovery on this phone stands (it survives restarts). */
enum class RecoveryStage {
    /** Not registered yet: scan or type the code. */
    CODE,

    /** Registered (§11.11.3): unlock with the PIN. */
    PIN,

    /** Unlocked and paired as a restricted app: the credential password (§11.11.5). */
    PASSWORD,
}

/** `vault.recovery.register`'s answer (§11.11.3), or the member API's gate before it. */
sealed interface RecoveryRegistration {
    /** Claimed and registered: [emailHint] names the account the vault belongs to (§11.11.7). */
    data class Registered(val emailHint: String) : RecoveryRegistration

    /**
     * Refused: [code] is the enclave's (`no_recovery`, `used`, `expired`, `too_early`, `bad_code`,
     * `attestation`, `bad_request`, `retry`), `not_available` (the API's `409 recovery_not_available`, at the claim
     * or the register) or `no_recovery` (the claim's `404`: the QR, or a typed code's locator, does not name a
     * vault's current recovery). [recoveryId] is the recovery a typed code's claim named (0.25.0 §11.11.10), so that
     * wrong codes are counted per recovery however they were read; null when the claim did not answer with one.
     */
    data class Refused(val code: String, val recoveryId: String? = null) : RecoveryRegistration

    /**
     * (ANDROID-PLAN 0.1.78) `409 key_in_use` at the claim of a new code reusing K: K is the vault's key, so this phone is
     * the vault's app. The next step is the lost-ok unlock with the PIN, not a registration.
     */
    data object KeyInUse : RecoveryRegistration

    /** (0.1.78) The earlier open's slot held a readable `ok`: that open recovered the vault; the PIN finishes it. */
    data object EarlierOpened : RecoveryRegistration
}

/** What [MoveRepository.couldNotTell] found (ANDROID-PLAN 0.1.78 "A phone that could not tell"). */
data class CouldNotTell(val kind: Kind, val retryAtMs: Long? = null) {
    enum class Kind {
        /** No open of this phone's is unanswered: the ordinary "recovery ended". */
        NOT_APPLICABLE,

        /** `200` with the recovery ended: the lost-ok unlock (a `200` alone is not proof of adoption). */
        LOST_OK,

        /** `200` and the recovery still shows `registered`: the phone opens again. */
        OPEN_AGAIN,

        /** One read says ended; the next may be at [retryAtMs] (5 minutes after the first). */
        WAIT,

        /** Two reads at least 5 minutes apart say ended: the member may start a new recovery and use this phone for it. */
        START_NEW,

        /** The read concluded nothing (network, clock, the service). */
        UNKNOWN,
    }
}

/** `credential.recover`'s outcome (§11.11.5). */
enum class RecoverOutcome {
    /** The credential was handed over: this phone holds the vault; the old app is removed. */
    RECOVERED,

    /**
     * The vault keeps no backup copy of its credential (`no_backup`): it cannot be recovered (VAULT-MESSAGING 0.16.0);
     * it can only be deleted on the account site and replaced.
     */
    NO_BACKUP,

    /** `credential_required`: the vault has no credential (should not happen past enrollment). */
    CREDENTIAL_REQUIRED,
    ;

    companion object {
        /**
         * The outcome a refusal of `credential.recover` with [code] stands for; null for every other code, which the
         * caller throws as the vault's error (nothing is recovered).
         */
        fun ofRefusal(code: String?): RecoverOutcome? = when (code) {
            "no_backup" -> NO_BACKUP
            "credential_required" -> CREDENTIAL_REQUIRED
            else -> null
        }

        /**
         * `credential.recover` sent by [recover]: [RECOVERED] when it returned, the outcome of a refusal [ofRefusal] knows,
         * and any other refusal thrown as it came (the caller's guard makes it a [VaultFailure]; nothing is recovered and the
         * recovery's registration stays).
         */
        suspend fun answering(recover: suspend () -> Unit): RecoverOutcome = try {
            recover()
            RECOVERED
        } catch (e: com.vettid.core.vault.VaultOpException) {
            ofRefusal(e.code) ?: throw e
        }
    }
}

/**
 * A pending start-over (VAULT-MESSAGING 0.16.0 §11.11.9): the vault is deleted at [deletesAt] unless cancelled.
 * [executing]: too late to cancel. [deletionId]: the API's id when the status names it (needed to cancel in the app).
 */
data class DeletionView(val deletesAt: Instant, val executing: Boolean, val deletionId: String?) {
    val cancellable: Boolean get() = !executing && deletionId != null
}

/** A direct transfer the old phone opened (`device.transfer.create`, §6.7.1). */
data class TransferOfferView(
    val transferId: String,
    /** The QR content: the compact JSON pairing payload (§6.4). */
    val qrPayload: String,
    /** The same code as a link, for pasting. */
    val link: String,
    val expiresAt: Instant,
)

/**
 * `device.transfer.pending` (§6.7.1): the new phone's handshake checked out. (0.27.0, §11.7.1) [signer]: the
 * attested class of the new app's signer as the vault named it (null: an older vault, or not an Android app);
 * [signerChanged]: it differs from the signer the vault is bound to, so the member confirms the change before the
 * PIN and the approval names [signer]; [currentSigner]: this app's own signer, for that confirmation's text (null
 * when it could not be read).
 */
data class TransferPendingView(
    val transferId: String,
    val name: String,
    val sas: String,
    val signer: String? = null,
    val signerChanged: Boolean = false,
    val currentSigner: SignerClass? = null,
)
