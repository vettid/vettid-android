package com.vettid.feature.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vettid.core.data.prefs.AppLockMethod
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.LockNotice
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.MoveUnconfirmed
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.UnlockAttempt
import com.vettid.core.data.vault.messageRes
import com.vettid.core.ui.components.ConfirmDialog
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.GetTheUpdate
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.SecretField
import com.vettid.core.ui.format.Durations
import com.vettid.core.ui.format.StagingTimeNote
import com.vettid.core.ui.format.durationText
import com.vettid.core.ui.format.failureText
import com.vettid.core.ui.format.scaledDurationText
import com.vettid.core.ui.format.stagingNoteSuffix
import com.vettid.core.ui.theme.Spacing
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The unlock screen, driven by [UnlockViewModel]. */
@Composable
fun UnlockRoute(viewModel: UnlockViewModel = hiltViewModel(), onOpenAccountSite: () -> Unit = {}) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // (#19722) While the screen is started and composed, the owner check's deadline is judged again as time passes. Its
    // leaving the composition ends that too: the app lock replaces the screen without a stop, the view model stays.
    androidx.lifecycle.compose.LifecycleStartEffect(viewModel) {
        viewModel.setVisible(true)
        onStopOrDispose { viewModel.setVisible(false) }
    }
    UnlockContent(state, viewModel, onOpenAccountSite)
}

/** `m:ss` for a backoff countdown. */
fun formatWait(seconds: Long): String = "%d:%02d".format(seconds / SECONDS_PER_MINUTE, seconds % SECONDS_PER_MINUTE)

private const val SECONDS_PER_MINUTE = 60

/**
 * The unlock screen for [state] (stateless). [onOpenAccountSite]: "Recover your vault" (keys gone, or recover-only).
 * [onContactSupport]: "Contact support" (recover-only), false when no mail app took it ([SupportMail]).
 */
@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
fun UnlockContent(
    state: UnlockUiState,
    actions: UnlockActions,
    onOpenAccountSite: () -> Unit = {},
    onContactSupport: (() -> Boolean)? = null,
) {
    val context = LocalContext.current
    val contactSupport = onContactSupport ?: { SupportMail.open(context) }
    val p = state.preflight
    val blocked = state.preflightError == FailureKind.RELEASE_ENDED || p?.rollback == true || state.stateRollback
    FormScaffold(
        title = stringResource(R.string.unlock_title),
        body = state.email?.let { stringResource(R.string.unlock_body_account, it) } ?: stringResource(R.string.unlock_body),
        primaryLabel = when {
            // ANDROID-PLAN 0.1.54: "Return" was confirmed without a PIN; the PIN typed now goes to the way back.
            state.returnAsked -> stringResource(R.string.release_update_return, state.move?.fromNumber?.toInt() ?: 0)
            state.preflightError != null && !blocked -> stringResource(R.string.unlock_retry)
            // No usable user_guid: no PIN is asked for, so no "Unlock" (owner decision a, 2026-11-19).
            blocked || state.recoveryPending || state.noUserGuid -> null
            else -> stringResource(R.string.unlock_submit)
        },
        onPrimary = if (state.preflightError != null && !state.returnAsked) actions::retryPreflight else actions::submit,
        primaryEnabled = when {
            state.returnAsked -> state.returnSubmitAllowed
            state.preflightError != null -> state.retryAllowed
            else -> state.submitAllowed
        },
        busy = state.busy || state.loading || state.erasing,
        // ANDROID-PLAN 0.1.54: a "Return" waiting for its PIN can be left for the ordinary unlock.
        secondaryLabel = if (state.returnAsked) stringResource(com.vettid.core.ui.R.string.core_ui_cancel) else null,
        onSecondary = actions::dismissReturn,
        header = {
            Spacer(Modifier.height(Spacing.l))
            Icon(
                Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.height(40.dp),
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            if (state.loading) {
                val label = stringResource(R.string.unlock_checking)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) {}) {
                    CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(Spacing.m))
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (state.keptCheckWaiting) {
                // §11.14.10 (owner decision 2026-10-23): the 7 days are over, the vault has not confirmed the move yet.
                NoticeCard(
                    NoticeKind.WARNING,
                    stringResource(R.string.onboarding_kept_check_waiting_title),
                    stringResource(R.string.onboarding_kept_check_waiting),
                    modifier = Modifier.testTag("kept_check_waiting"),
                )
            }
            if (state.keptTransfer) {
                // Release R (§11.14.10): the old phone after a transfer's approval.
                NoticeCard(
                    NoticeKind.INFO,
                    stringResource(R.string.onboarding_move_didnt_finish),
                    stringResource(R.string.onboarding_kept_transfer) + "\n\n" +
                        stringResource(R.string.onboarding_move_didnt_finish_body),
                    modifier = Modifier.testTag("kept_transfer"),
                )
                if (state.stagingNote) StagingTimeNote()
            }
            state.preflightError?.let {
                NoticeCard(
                    // The vault's software did not verify: alarming, unlike a list that is stale or could not be loaded.
                    if (blocked || it == FailureKind.ENCLAVE) NoticeKind.URGENT else NoticeKind.WARNING,
                    stringResource(
                        when (it) {
                            FailureKind.RELEASE_UNKNOWN -> R.string.unlock_release_unknown_title
                            FailureKind.ENCLAVE -> R.string.unlock_enclave_title
                            else -> R.string.unlock_title
                        },
                    ),
                    if (it == FailureKind.ROUTE_PENDING) {
                        stringResource(R.string.release_update_route_pending, state.move?.toNumber?.toInt() ?: 0)
                    } else {
                        failureText(it.messageRes())
                    },
                    modifier = Modifier.testTag("unlock_preflight_error"),
                )
                if (it == FailureKind.RELEASE_LOG_UPDATE_APP) GetTheUpdate()
            }
            if (state.serviceWaitSeconds > 0) {
                Text(
                    stringResource(R.string.unlock_service_wait, formatWait(state.serviceWaitSeconds)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("unlock_service_wait"),
                )
            }
            if (p != null) PreflightNotices(p, state.updateAcknowledged, actions::acknowledgeUpdate)
            // The lock the member asked for, until the vault has confirmed it: said here, wherever they locked from.
            // These appear and change by themselves, so each is announced to a screen reader when it does.
            when (val lock = state.lock) {
                // Nothing has failed yet: no warning, only that the lock is on its way.
                is LockNotice.Unconfirmed -> if (!lock.inDoubt) {
                    Text(
                        stringResource(R.string.unlock_lock_locking),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("unlock_lock_locking"),
                    )
                } else {
                    NoticeCard(
                        NoticeKind.URGENT,
                        stringResource(R.string.unlock_lock_unconfirmed_title),
                        stringResource(R.string.unlock_lock_unconfirmed_body),
                        modifier = Modifier.testTag("unlock_lock_unconfirmed"),
                        announce = LiveRegionMode.Assertive,
                        actions = { TextButton(onClick = actions::retryLock) { Text(stringResource(R.string.unlock_lock_try_again)) } },
                    )
                }
                LockNotice.ConfirmedLate -> NoticeCard(
                    NoticeKind.SUCCESS,
                    stringResource(R.string.unlock_lock_confirmed),
                    "",
                    modifier = Modifier.testTag("unlock_lock_confirmed"),
                    announce = LiveRegionMode.Polite,
                    actions = { TextButton(onClick = actions::dismissLockNotice) { Text(stringResource(R.string.unlock_lock_ok)) } },
                )
                // (Release L) The vault was opened again after this lock: not locked, and said so. This phone stays locked.
                LockNotice.OpenedAgain -> NoticeCard(
                    NoticeKind.WARNING,
                    stringResource(R.string.unlock_lock_opened_again_title),
                    stringResource(R.string.unlock_lock_opened_again_body),
                    modifier = Modifier.testTag("unlock_lock_opened_again"),
                    announce = LiveRegionMode.Assertive,
                    actions = {
                        // (Owner decision 2026-10-24) A fresh lock of the vault as it is now.
                        TextButton(onClick = actions::lockAgain, modifier = Modifier.testTag("unlock_lock_again")) {
                            Text(stringResource(R.string.unlock_lock_again))
                        }
                        TextButton(onClick = actions::dismissLockNotice) { Text(stringResource(R.string.unlock_lock_ok)) }
                    },
                )
                LockNotice.None -> Unit
            }
            if (state.refused && !state.notRecognised && !state.keptCheckWaiting) {
                NoticeCard(
                    NoticeKind.WARNING,
                    stringResource(R.string.unlock_refused_title),
                    stringResource(R.string.unlock_refused_body),
                    modifier = Modifier.testTag("unlock_refused"),
                )
            }
            if (state.lockedByOwnerCheck) {
                NoticeCard(
                    NoticeKind.URGENT,
                    stringResource(R.string.unlock_owner_check_locked_title),
                    stringResource(R.string.unlock_owner_check_locked_body),
                    modifier = Modifier.testTag("unlock_owner_check_locked"),
                )
            } else if (state.idleLocked != null) {
                // (Release L, §3.6.8; ANDROID-PLAN §4 "Locking the vault" part 2) It locked itself: why, then the unlock
                // and the check on this screen.
                val after = state.idleLocked.afterSeconds
                NoticeCard(
                    NoticeKind.WARNING,
                    stringResource(R.string.unlock_idle_locked_title),
                    // The staging note where a scaled wait is shown (ANDROID-PLAN 0.1.44).
                    if (after != null) {
                        // One day is "1 day", as the setting names it (approved by the owner 2026-10-24).
                        val words = if (after == SECONDS_PER_DAY) {
                            pluralStringResource(com.vettid.core.ui.R.plurals.core_ui_duration_days, 1, 1)
                        } else {
                            durationText(after)
                        }
                        stringResource(R.string.unlock_idle_locked_body, words)
                    } else {
                        stringResource(R.string.unlock_idle_locked_body_unknown)
                    } + stagingNoteSuffix(),
                    modifier = Modifier.testTag("unlock_idle_locked"),
                )
            } else if (state.checkDue) {
                NoticeCard(
                    NoticeKind.INFO,
                    stringResource(R.string.unlock_owner_check_title),
                    stringResource(R.string.unlock_owner_check_body),
                    modifier = Modifier.testTag("unlock_owner_check"),
                )
            }
            // The no-user_guid card is not shown beside the recover-or-erase notice, which says the same, nor beside the
            // recover-only notice of an ended release or a rollback, which offers no erase and is the way forward there.
            state.moveFailure?.takeUnless { state.moveNoUserGuid && (state.stuckNoticeShown || state.recoverOnly) }?.let { f ->
                // Release R (§11.14.10): "Finish the move" did not open the vault: it locked it and its unlock failed, or,
                // with no usable user_guid on this phone, it locked nothing and sent nothing. Then the recover-or-erase
                // notice's words, with no erase here (that comes after the next PIN, with its confirmation), never "does
                // not support this yet".
                val noGuid = isNoUserGuid(f.kind, f.code)
                NoticeCard(
                    if (noGuid) NoticeKind.URGENT else NoticeKind.WARNING,
                    stringResource(if (noGuid) com.vettid.core.ui.R.string.unlock_stuck_title else R.string.onboarding_finish_move_title),
                    if (noGuid) stringResource(com.vettid.core.ui.R.string.unlock_stuck_body) else failureText(f.kind.messageRes()),
                    modifier = Modifier.testTag("unlock_move_failure"),
                    announce = LiveRegionMode.Polite,
                    actions = {
                        // After a failed release check: "Recover your vault" here too, as on the words' own card.
                        if (noGuid && state.recoverBesideRetry) {
                            TextButton(onClick = onOpenAccountSite, modifier = Modifier.testTag("recover_vault")) {
                                Text(stringResource(R.string.unlock_recover))
                            }
                        }
                        TextButton(onClick = actions::dismissMoveFailure) { Text(stringResource(R.string.onboarding_continue)) }
                    },
                )
                if (!noGuid && f.kind == FailureKind.RELEASE_LOG_UPDATE_APP) GetTheUpdate()
            }
            if (state.stateRollback) {
                NoticeCard(
                    NoticeKind.URGENT,
                    stringResource(R.string.unlock_rollback_state_title),
                    stringResource(R.string.unlock_rollback_state_body),
                )
            }
            if (state.recoveryPending) {
                NoticeCard(
                    NoticeKind.URGENT,
                    stringResource(R.string.unlock_recovery_title),
                    stringResource(R.string.unlock_recovery_body),
                    modifier = Modifier.testTag("recovery_pending"),
                    actions = {
                        TextButton(onClick = actions::cancelRecoveryAndUnlock, enabled = state.cancelAllowed) {
                            Text(stringResource(R.string.unlock_recovery_cancel), color = MaterialTheme.colorScheme.error)
                        }
                    },
                )
                if (state.phoneSecret || state.checkDue) {
                    // Release R: the owner check follows the cancel at once (the PIN, kept from the unlock or typed again after a
                    // refused cancel, and the password); a due owner check (§3.6.5) goes with the cancel too. Only the cancel
                    // button sends it.
                    SecretField(
                        value = state.password,
                        onValueChange = actions::setPassword,
                        label = stringResource(R.string.unlock_password_label),
                        enabled = !state.busy,
                        onImeAction = null,
                        modifier = Modifier.testTag("unlock_cancel_password"),
                    )
                }
                if (state.busy) {
                    // The screen has no primary button here, so its busy indicator is not shown: the cancel, and the owner
                    // check that follows it, show their progress here.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                            .testTag("unlock_recovery_cancelling"),
                    ) {
                        CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(Spacing.m))
                        Text(stringResource(R.string.unlock_recovery_cancelling), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            state.move?.takeIf { state.returnOffered }?.let { m -> MoveUnconfirmedNotice(m, enabled = !state.busy, actions::askReturn) }
            // Never a PIN field while the last check of the vault's software failed (the way back asks for its own PIN).
            val verified = p != null && state.preflightError == null
            // While a recovery is pending, only for a cancel refused for its PIN: the cancel button sends it, never the keypad.
            val cancelPin = state.recoveryPending && state.cancelPinAsked
            val unlockPin = !blocked && (!state.recoveryPending || cancelPin) && verified && !state.noUserGuid
            if (unlockPin || state.returnAsked) {
                // VAULT-MESSAGING 0.44.0 §11.14.9 step 5: an unresolved PIN change asks for the previous PIN first, and for
                // the new one only after the vault showed that it holds the change.
                if (state.newPinStep) {
                    NoticeCard(
                        NoticeKind.SUCCESS,
                        stringResource(R.string.unlock_new_pin_title),
                        stringResource(R.string.unlock_new_pin_body),
                        modifier = Modifier.testTag("unlock_new_pin"),
                        announce = LiveRegionMode.Polite,
                    )
                } else if (state.previousPinStep) {
                    NoticeCard(
                        NoticeKind.INFO,
                        stringResource(R.string.unlock_previous_pin_title),
                        stringResource(R.string.unlock_previous_pin_body),
                        modifier = Modifier.testTag("unlock_previous_pin"),
                    )
                }
                Spacer(Modifier.height(Spacing.s))
                val waitText = if (state.waitSeconds > 0) stringResource(R.string.unlock_wait, formatWait(state.waitSeconds)) else null
                SecretField(
                    value = state.pin,
                    onValueChange = actions::setPin,
                    label = stringResource(R.string.unlock_pin_label),
                    isPin = true,
                    enabled = state.pinAllowed || (state.returnAsked && state.returnPinAllowed),
                    error = if (state.message == UnlockMessage.BadPin) stringResource(R.string.unlock_bad_pin) else null,
                    supporting = waitText,
                    imeAction = if (state.checkDue && !state.returnAsked && !cancelPin) ImeAction.Next else ImeAction.Done,
                    onImeAction = when {
                        state.returnAsked -> actions::submit
                        cancelPin || state.checkDue -> null
                        else -> actions::submit
                    },
                    modifier = Modifier.testTag("unlock_pin"),
                )
                // With a recovery pending, the recovery card has the password field.
                if (state.checkDue && !state.returnAsked && !cancelPin) {
                    // §3.6.5: a locked vault past its deadline asks for the PIN and the password on one screen.
                    SecretField(
                        value = state.password,
                        onValueChange = actions::setPassword,
                        label = stringResource(R.string.unlock_password_label),
                        enabled = state.pinAllowed,
                        onImeAction = actions::submit,
                        modifier = Modifier.testTag("unlock_password"),
                    )
                }
                when (val m = state.message) {
                    // Release R (§11.14.10): the old phone's "The move didn't finish" could not open the vault.
                    UnlockMessage.MoveBackFailed -> NoticeCard(
                        NoticeKind.URGENT,
                        stringResource(R.string.onboarding_move_didnt_finish),
                        stringResource(R.string.onboarding_move_back_failed),
                        modifier = Modifier.testTag("move_back_failed"),
                    )
                    // No usable user_guid: the recover-or-erase notice below says it; where it is not shown (a kept check
                    // waiting) its words alone, with no actions (owner decision a, 2026-11-18). Not beside an ended release
                    // or a rollback, whose notice offers no erase.
                    // Not beside the move card of the same failure, which has the same words and its Continue.
                    UnlockMessage.NoUserGuid -> Unit // [UnlockUiState.stuckWordsOnly], below
                    is UnlockMessage.UpdateRefused -> NoticeCard(
                        NoticeKind.WARNING,
                        stringResource(R.string.unlock_title),
                        stringResource(R.string.unlock_update_refused, m.code),
                    )
                    // An unreadable result is the "not recognised" notice below, with its erase action.
                    is UnlockMessage.Failed -> if (m.code != UnlockViewModel.CODE_UNREADABLE || !state.notRecognised) {
                        NoticeCard(
                            // The service paused for maintenance or not there yet, or a lock that came first: not alarming.
                            unlockFailedNotice(m.kind, m.code),
                            stringResource(R.string.unlock_title),
                            when {
                                m.code == UnlockViewModel.CODE_UNREADABLE -> stringResource(R.string.unlock_unreadable)
                                // A lock came first (#244): what happened and what to do, not "Something went wrong".
                                openedThenLocked(m.kind, m.code) && m.code == MoveRepository.CODE_LOCK_PENDING ->
                                    stringResource(R.string.unlock_lock_pending)
                                openedThenLocked(m.kind, m.code) -> stringResource(R.string.unlock_not_opened)
                                // ANDROID-PLAN 0.1.54 point 6: still routed to release N after the retries.
                                m.kind == FailureKind.ROUTE_PENDING ->
                                    stringResource(R.string.release_update_route_pending, state.move?.toNumber?.toInt() ?: 0)
                                else -> failureText(m.kind.messageRes())
                            },
                            modifier = Modifier.testTag("unlock_failed"),
                        )
                        if (m.kind == FailureKind.RELEASE_LOG_UPDATE_APP) GetTheUpdate()
                    }
                    else -> Unit
                }
                // (Owner a, #28177) A refused relay registration's wait, counted down beside its text; Unlock stays usable
                // (advice only). Not beside another message, nor alone once typing cleared that text.
                val retrying = (state.message as? UnlockMessage.Failed)?.kind == FailureKind.RETRY
                if (retrying && state.retryWaitSeconds > 0) {
                    Text(
                        stringResource(R.string.unlock_service_wait, formatWait(state.retryWaitSeconds)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("unlock_retry_wait"),
                    )
                }
            }
            if (state.stuckWordsOnly) {
                NoticeCard(
                    NoticeKind.URGENT,
                    stringResource(com.vettid.core.ui.R.string.unlock_stuck_title),
                    stringResource(com.vettid.core.ui.R.string.unlock_stuck_body),
                    modifier = Modifier.testTag("unlock_no_user_guid"),
                    // After a failed release check: "Recover your vault" next to "Try again" (no erase until a check answers).
                    actions = if (state.recoverBesideRetry) {
                        {
                            TextButton(onClick = onOpenAccountSite, modifier = Modifier.testTag("recover_vault")) {
                                Text(stringResource(R.string.unlock_recover))
                            }
                        }
                    } else {
                        null
                    },
                )
            }
            if (state.signerRefused) SignerRefusedNotice(state.signerHelp, actions::showSignerHelp)
            // An ended release or a rollback wins: no erase there, whatever else the last answers said.
            when {
                state.recoverOnly -> RecoverOnlyNotice(onOpenAccountSite, contactSupport)
                // §11.14.10 (owner decision 2026-10-23): waiting for the vault's answer, the notice above; no erase offer.
                state.keptCheckWaiting -> Unit
                state.notRecognised -> NotRecognisedNotice(state.erasing, actions::askErase, canErase = state.eraseOffered)
                state.stuckNoticeShown -> StuckNotice(state.erasing, actions::askErase, onOpenAccountSite)
            }
            // The release offer last: after the PIN and every result of the unlock (their explanations and the erase come
            // first), compact, the full notes one tap away (owner decision 2026-11-07, ANDROID-PLAN 0.1.122).
            if (p != null) ReleaseOfferNotice(p, state.notes)
        }
    }
    state.move?.takeIf { state.returnConfirm }?.let { m ->
        ConfirmDialog(
            title = stringResource(R.string.release_update_return_confirm_title, m.fromNumber.toInt()),
            text = stringResource(R.string.release_update_return_confirm_body, m.fromNumber.toInt(), m.toNumber.toInt()),
            confirmLabel = stringResource(R.string.release_update_return, m.fromNumber.toInt()),
            onConfirm = actions::confirmReturn,
            onDismiss = actions::dismissReturn,
            modifier = Modifier.testTag("unlock_return_confirm"),
        )
    }
    if (state.eraseConfirm && state.eraseOffered) {
        ConfirmDialog(
            title = stringResource(R.string.unlock_erase_confirm_title),
            // A phone without its vault's keys: the root screen's text, which says what a recovery then needs.
            text = stringResource(
                if (state.keysGone && !state.notRecognised) com.vettid.core.ui.R.string.core_ui_erase_phone_body
                else R.string.unlock_erase_confirm_body,
                // The erase text's recovery wait (unused by the other text).
                scaledDurationText(Durations.DAY),
            ) + stagingNoteSuffix(),
            confirmLabel = stringResource(R.string.unlock_erase_confirm),
            onConfirm = actions::confirmErase,
            onDismiss = actions::dismissErase,
            modifier = Modifier.testTag("erase_confirm"),
            destructive = true,
        )
    }
}

/**
 * (ANDROID-PLAN 0.1.54 point 3) The new release has not opened the vault since the move, and the move is not confirmed
 * ([m] with `failed`): trying again with the PIN, or "Return to release N", which asks first.
 */
@Composable
private fun MoveUnconfirmedNotice(m: MoveUnconfirmed, enabled: Boolean, onReturn: () -> Unit) {
    NoticeCard(
        NoticeKind.WARNING,
        stringResource(R.string.release_update_new_failed_title, m.toNumber.toInt()),
        stringResource(R.string.unlock_move_unconfirmed, m.toNumber.toInt(), m.fromNumber.toInt()),
        modifier = Modifier.testTag("unlock_move_unconfirmed"),
        actions = {
            TextButton(onClick = onReturn, enabled = enabled, modifier = Modifier.testTag("unlock_return")) {
                Text(stringResource(R.string.release_update_return, m.fromNumber.toInt()))
            }
        },
    )
}

/**
 * The vault did not recognise this phone at unlock (an unreadable result): the phone may have been replaced
 * while it was offline longer than the relay keeps its `device.unlinked`. Offers "Erase VettID from this
 * phone" (owner decision, 2026-10-05); [erasing] shows the erase running.
 */
@Composable
private fun NotRecognisedNotice(erasing: Boolean, onErase: () -> Unit, canErase: Boolean) {
    NoticeCard(
        NoticeKind.URGENT,
        stringResource(R.string.unlock_not_recognised_title),
        stringResource(R.string.unlock_not_recognised_body),
        modifier = Modifier.testTag("unlock_not_recognised"),
        // The erase only when it is offered ([UnlockUiState.eraseOffered]): never after a release check that failed on a phone
        // with no usable user_guid, where the button would do nothing.
        actions = if (canErase) {
            {
                TextButton(onClick = onErase, enabled = !erasing, modifier = Modifier.testTag("erase_phone")) {
                    Text(stringResource(R.string.unlock_erase), color = MaterialTheme.colorScheme.error)
                }
            }
        } else {
            null
        },
    )
    if (erasing) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) {}) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(Spacing.m))
            Text(stringResource(R.string.unlock_erasing), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * This phone no longer holds the vault's keys ([UnlockUiState.keysGone]): recover-or-erase. "Recover your vault" first
 * (the account site, where a recovery starts); "Erase VettID from this phone" opens the erase confirmation. Neither
 * unlocks or opens anything.
 */
@Composable
private fun StuckNotice(erasing: Boolean, onErase: () -> Unit, onRecover: () -> Unit) {
    NoticeCard(
        NoticeKind.URGENT,
        stringResource(com.vettid.core.ui.R.string.unlock_stuck_title),
        stringResource(com.vettid.core.ui.R.string.unlock_stuck_body),
        modifier = Modifier.testTag("unlock_stuck"),
        actions = {
            TextButton(onClick = onRecover, modifier = Modifier.testTag("recover_vault")) {
                Text(stringResource(R.string.unlock_recover))
            }
            TextButton(onClick = onErase, enabled = !erasing, modifier = Modifier.testTag("erase_phone")) {
                Text(stringResource(R.string.unlock_erase), color = MaterialTheme.colorScheme.error)
            }
        },
    )
    if (erasing) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) {}) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(Spacing.m))
            Text(stringResource(R.string.unlock_erasing), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * The vault cannot be opened and erasing this phone would not help ([UnlockUiState.recoverOnly]: an ended release, a
 * rollback): "Recover your vault" (the account site) first, "Contact support" second (an email with nothing of the
 * member's in it; without a mail app the address is shown to copy). No erase.
 */
@Composable
private fun RecoverOnlyNotice(onRecover: () -> Unit, onContactSupport: () -> Boolean) {
    var noMailApp by rememberSaveable { mutableStateOf(false) }
    NoticeCard(
        NoticeKind.URGENT,
        stringResource(com.vettid.core.ui.R.string.unlock_stuck_title),
        stringResource(R.string.unlock_recover_only_body),
        modifier = Modifier.testTag("unlock_recover_only"),
        actions = {
            TextButton(onClick = onRecover, modifier = Modifier.testTag("recover_vault")) {
                Text(stringResource(R.string.unlock_recover))
            }
            TextButton(onClick = { noMailApp = !onContactSupport() }, modifier = Modifier.testTag("contact_support")) {
                Text(stringResource(R.string.unlock_contact_support))
            }
        },
    )
    if (noMailApp) {
        SelectionContainer {
            Text(
                SupportMail.ADDRESS,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("support_address"),
            )
        }
    }
}

/**
 * The vault's release does not accept this installation of VettID (`signer_refused`, VAULT-MESSAGING 0.27.0
 * §11.7.1; the text is the spec's). Not a wrong PIN: nothing counts and nothing waits. [help] shows how to recover
 * or transfer the vault (both start elsewhere: the account site, or another phone where the vault is open).
 */
@Composable
private fun SignerRefusedNotice(help: Boolean, onHelp: (Boolean) -> Unit) {
    NoticeCard(
        NoticeKind.URGENT,
        stringResource(R.string.unlock_signer_refused_title),
        stringResource(R.string.unlock_signer_refused_body),
        modifier = Modifier.testTag("unlock_signer_refused"),
        actions = {
            TextButton(onClick = { onHelp(!help) }, modifier = Modifier.testTag("signer_refused_help")) {
                Text(stringResource(if (help) R.string.unlock_signer_refused_help_hide else R.string.unlock_signer_refused_help))
            }
        },
    )
    if (help) {
        NoticeCard(
            NoticeKind.INFO,
            stringResource(R.string.unlock_signer_refused_help_title),
            stringResource(R.string.unlock_signer_refused_help_body, scaledDurationText(Durations.DAY)),
            modifier = Modifier.testTag("signer_refused_help_text"),
        )
    }
}

/** The app lock's screen (D6): the prompt opens on its own; the button opens it again. Its text follows [method]. */
@Composable
fun AppLockScreen(onUnlock: () -> Unit, method: AppLockMethod = AppLockMethod.BIOMETRICS) {
    FormScaffold(
        title = stringResource(R.string.app_lock_title),
        body = stringResource(
            if (method == AppLockMethod.SCREEN_LOCK) R.string.app_lock_body_screen_lock else R.string.app_lock_body,
        ),
        primaryLabel = stringResource(R.string.app_lock_unlock),
        onPrimary = onUnlock,
        header = {
            Spacer(Modifier.height(Spacing.xxl))
            com.vettid.core.ui.components.RookLogo(height = 72.dp)
            Spacer(Modifier.height(Spacing.l))
        },
    ) {}
}

/**
 * The release check's notices before the PIN (§11.10.6): an older release (the PIN is not sent), a newer
 * one to acknowledge, a deprecated or retired release. The newest active release is [ReleaseOfferNotice], below the
 * PIN (shown only: the update is approved on the release gate's own screen, Rule 3). Shared by the unlock and the
 * recovery's PIN step.
 */
@Composable
internal fun PreflightNotices(p: PreflightInfo, updateAcknowledged: Boolean, onAcknowledgeUpdate: () -> Unit) {
    if (p.rollback) {
        NoticeCard(
            NoticeKind.URGENT,
            stringResource(R.string.unlock_rollback_title),
            stringResource(R.string.unlock_rollback_body, p.routed.number.toInt(), p.lastNumber.toInt()),
            modifier = Modifier.testTag("unlock_rollback"),
        )
    } else if (p.softwareUpdated) {
        NoticeCard(
            NoticeKind.WARNING,
            stringResource(R.string.unlock_updated_title),
            stringResource(R.string.unlock_updated_body, p.routed.number.toInt(), p.routed.fingerprint, p.lastNumber.toInt()),
            modifier = Modifier.testTag("software_updated"),
            actions = if (!updateAcknowledged) {
                { TextButton(onClick = onAcknowledgeUpdate) { Text(stringResource(R.string.unlock_updated_ack)) } }
            } else {
                null
            },
        )
    }
    if (p.routed.status == "deprecated" || p.routed.status == "retired") {
        val ends = p.routed.endsAt?.let {
            DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(it) }
        NoticeCard(
            if (p.routed.status == "retired") NoticeKind.URGENT else NoticeKind.WARNING,
            stringResource(R.string.unlock_status_title, p.routed.number.toInt(), p.routed.status),
            ends?.let { stringResource(R.string.unlock_status_body_ends, it) } ?: stringResource(R.string.unlock_status_body),
            modifier = Modifier.testTag("unlock_release_status"),
        )
    }
}

/** A day in seconds: the idle lock's "1 day". */
private const val SECONDS_PER_DAY = 86_400L

/**
 * How the unlock screen shows a failed unlock: a warning for what passes (the service paused or not there yet, a lock that
 * came first), an urgent notice for everything else.
 */
internal fun unlockFailedNotice(kind: FailureKind, code: String?): NoticeKind = when {
    kind == FailureKind.SERVICE_PAUSED || kind == FailureKind.VAULT_UNAVAILABLE -> NoticeKind.WARNING
    openedThenLocked(kind, code) -> NoticeKind.WARNING
    else -> NoticeKind.URGENT
}
