package com.vettid.feature.onboarding

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.HapticFeedbackConstants
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.WaitingCounts
import com.vettid.core.data.vault.messageRes
import com.vettid.core.data.vault.titleRes
import com.vettid.core.data.vault.vaultCode
import com.vettid.core.ui.components.WithoutApprovalsIndicator
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.SecretField
import com.vettid.core.ui.components.TopBarTextAction
import com.vettid.core.ui.format.LocalTimeScale
import com.vettid.core.ui.format.RECOVERY_QUIET_S
import com.vettid.core.ui.format.StagingTimeNote
import com.vettid.core.ui.format.Times
import com.vettid.core.ui.format.durationText
import com.vettid.core.ui.format.failureText
import com.vettid.core.ui.format.scaledDurationText
import com.vettid.core.ui.format.stagingNoteSuffix
import com.vettid.core.ui.theme.Spacing
import com.vettid.core.ui.theme.VettIdTheme
import java.time.Instant
import kotlinx.coroutines.delay

/**
 * The owner-check screen for [mode], driven by [OwnerCheckViewModel]. [onDone] after a passed check; [onCancel]
 * (VOLUNTARY and HOLD_OFF only: a gated check is never dismissible, §3.6.5).
 */
@Composable
fun OwnerCheckRoute(
    mode: OwnerCheckMode,
    onDone: () -> Unit,
    onCancel: () -> Unit,
    /** False while a call screen is over the shell: Back is the call screen's then. */
    backEnabled: Boolean = true,
    /**
     * (ANDROID-PLAN 0.1.124) True while the "Check passed" tick is held: the shell keeps the check in front for it, even once the
     * vault no longer says the check is due.
     */
    onTickShowing: (Boolean) -> Unit = {},
    viewModel: OwnerCheckViewModel = hiltViewModel(),
) {
    LaunchedEffect(mode) { viewModel.start(mode) }
    // The screen leaving for good (not a rotation) forgets what it shows, so that the next one starts afresh.
    val context = LocalContext.current
    val activity = context.findActivity()
    DisposableEffect(Unit) { onDispose { if (activity?.isChangingConfigurations != true) viewModel.cancel() } }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(state.passed) {
        if (state.passed) {
            viewModel.cancel() // nothing of this check stays for the next one
            onDone()
        }
    }
    // (ANDROID-PLAN 0.1.124) A pass: a light success haptic, the tick held 1 s (3 s with a screen reader), then the screen closes.
    val view = LocalView.current
    LaunchedEffect(state.passedTick) {
        onTickShowing(state.passedTick)
        if (!state.passedTick) return@LaunchedEffect
        // Once per pass, and what is left of the hold: a rotation repeats neither.
        if (viewModel.tick.takeHaptic()) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        delay(viewModel.tick.remainingMs(passedTickMillis(context.screenReaderOn())))
        viewModel.tickShown()
    }
    DisposableEffect(Unit) { onDispose { onTickShowing(false) } }
    val cancel = {
        viewModel.cancel()
        onCancel()
    }
    // Back leaves a voluntary check; past the deadline it does nothing (the check is never dismissible). (ANDROID-PLAN 0.1.124)
    // While a check is with the vault, or its tick shows, Back is ignored: the request cannot be taken back.
    BackHandler(enabled = backEnabled) { if (backLeaves(mode, state)) cancel() }
    OwnerCheckContent(state.copy(mode = mode), viewModel, onCancel = cancel)
}

/** The owner-check screen for [state] (stateless). */
@Composable
fun OwnerCheckContent(state: OwnerCheckUiState, actions: OwnerCheckActions, onCancel: () -> Unit) {
    // The gate: never the approvals indicator over it (ANDROID-PLAN §4 "The approvals indicator" 2), whatever provides it.
    WithoutApprovalsIndicator { OwnerCheckBody(state, actions, onCancel) }
}

@Suppress("LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OwnerCheckBody(state: OwnerCheckUiState, actions: OwnerCheckActions, onCancel: () -> Unit) {
    val v = state.view
    // STAGING-TIME-SCALE: the interval as it runs (the setting divided by the vault's time scale), from seconds.
    val interval = durationText(state.timeScale.scaledSeconds(v?.intervalSeconds ?: OwnerCheckView.MAX_INTERVAL_S))
    val (title, body) = when (state.mode) {
        OwnerCheckMode.GATED -> stringResource(R.string.ownercheck_title_gated) to stringResource(R.string.ownercheck_body_gated, interval)
        OwnerCheckMode.VOLUNTARY -> stringResource(R.string.ownercheck_title_voluntary) to
            stringResource(R.string.ownercheck_body_voluntary, interval)
        OwnerCheckMode.HOLD_OFF -> stringResource(R.string.ownercheck_title_hold_off) to stringResource(R.string.ownercheck_body_hold_off)
    }
    if (state.passedUnrecorded) {
        PresenceAfterCheck(title, actions)
        return
    }
    if (state.passedTick) {
        PassedTick(title)
        return
    }
    val lockOffered = lockOffered(state.mode, state.watch)
    val cancelBesideLock = cancelBesideLock(state.mode, state.watch)
    // (ANDROID-PLAN 0.1.124) While the vault verifies: no Check and no Cancel; Lock vault, where it is offered (a gated check),
    // stays enabled throughout.
    val checking = state.checking
    FormScaffold(
        title = title,
        body = body,
        primaryLabel = if (checking) {
            null
        } else {
            stringResource(
                when {
                    state.watch == LockWatch.SILENT -> R.string.ownercheck_check_again
                    state.pinKept -> R.string.unlock_check_in
                    state.mode == OwnerCheckMode.HOLD_OFF -> R.string.ownercheck_submit_hold_off
                    else -> R.string.ownercheck_submit
                },
            )
        },
        onPrimary = if (state.watch == LockWatch.SILENT) actions::checkAgain else actions::submit,
        primaryEnabled = state.submitAllowed || (state.watch == LockWatch.SILENT && !state.locking),
        busy = if (checking) state.locking else state.busy || state.locking,
        // While the vault is probably locked "Lock vault" stays offered in every mode (VAULT-MESSAGING 0.73.0); it takes the
        // place of Cancel there, which comes back when the reads end.
        secondaryLabel = when {
            lockOffered -> stringResource(R.string.ownercheck_lock)
            checking -> null
            else -> stringResource(R.string.ownercheck_cancel)
        },
        onSecondary = if (lockOffered) actions::lockVault else onCancel,
        modifier = Modifier.testTag("owner_check"),
        // Cancel stays beside Lock vault while the vault is probably locked (a voluntary check or the hold-off can be left).
        onBack = if (cancelBesideLock) onCancel else null,
        topActions = if (cancelBesideLock) {
            { TopBarTextAction(stringResource(R.string.ownercheck_cancel), onCancel, Modifier.testTag("owner_check_cancel")) }
        } else {
            null
        },
        header = {
            Spacer(Modifier.height(Spacing.l))
            Icon(
                Icons.Outlined.VerifiedUser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.height(40.dp),
            )
        },
    ) {
        if (checking) {
            CheckingWithVault()
            return@FormScaffold
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            if (state.timeScale.stagingNote) StagingTimeNote()
            if (state.presenceUnrecorded) PresenceNotice()
            waitingCardOf(state.mode, v, Instant.now())?.let { WaitingCard(it) }
            // (ANDROID-PLAN 0.1.93) After an unlock whose check failed: directly under the counts, the approved lines.
            // The tenth failure locked the vault: the existing lock text, no retry.
            // (ANDROID-PLAN 0.1.95) A lock found without a known cause shows the locked screen, not this text.
            if (state.locked && !state.lockCauseUnknown) {
                NoticeCard(
                    NoticeKind.URGENT,
                    stringResource(R.string.unlock_owner_check_locked_title),
                    stringResource(R.string.unlock_owner_check_locked_body),
                    modifier = Modifier.testTag("owner_check_locked"),
                )
            }
            // A lock found by a read, cause unknown: the existing "locked" line, not the ten-checks text.
            if (state.locked && state.lockCauseUnknown) {
                Text(
                    stringResource(R.string.unlock_lock_confirmed),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("owner_check_locked_unknown"),
                )
            }
            // (ANDROID-PLAN 0.1.95) Probably locked: the approved lines; the fields are not offered.
            if (state.watch != LockWatch.NONE && !state.locked) {
                Text(
                    stringResource(
                        if (state.watch == LockWatch.CHECKING) {
                            R.string.ownercheck_probably_locked_checking
                        } else {
                            R.string.ownercheck_probably_locked_silent
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }.testTag("owner_check_probably_locked"),
                )
            }
            state.unlockedWrong?.takeIf { !state.locked }?.let {
                Text(
                    pluralStringResource(R.plurals.unlock_check_password_wrong, it, it),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }.testTag("owner_check_unlocked_wrong"),
                )
            }
            if (state.unlockedOpen) {
                Text(
                    stringResource(R.string.unlock_check_open_waiting),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("owner_check_unlocked_open"),
                )
            }
            // (Release L, §3.6.8) The held and daily-check screens say when the vault locks itself.
            idleLockAtOf(state.mode, v, Instant.now())?.let {
                Text(
                    stringResource(R.string.ownercheck_idle_lock_at, Times.full(it)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("owner_check_idle_lock_at"),
                )
            }
            if (state.mode == OwnerCheckMode.HOLD_OFF) {
                NoticeCard(
                    NoticeKind.WARNING,
                    stringResource(R.string.ownercheck_hold_off_warning_title),
                    stringResource(R.string.ownercheck_hold_off_warning),
                    modifier = Modifier.testTag("hold_off_warning"),
                )
                HoldOffChoices(state.holdOff, actions::setHoldOff)
            }
            val m = state.message
            val left = when (m) {
                is OwnerCheckMessage.BadPin -> m.checksLeft
                is OwnerCheckMessage.BadPassword -> m.checksLeft
                else -> v?.takeIf { it.failures > 0 }?.checksLeft
            }.takeIf { state.unlockedWrong == null && !state.locked && state.watch == LockWatch.NONE }
            // Locked: the lock text only, no fields (§3.6.5: not a retry).
            val fields = !state.locked && state.watch == LockWatch.NONE
            // The fields come after the waiting card and the lock lines, so on a short screen (a fold's outer one) they can be
            // below the fold under a disabled Check: scroll them into view when they appear (R33), and when a check's answer
            // comes (a wrong check's error and the checks left are in the group; a line under it is brought itself). Not when
            // a message clears (the member typing again), and not when holding off: the warning and its choices above the
            // fields are what the member reads first, and must not be scrolled away.
            val fieldsInView = remember { BringIntoViewRequester() }
            val messageInView = remember { BringIntoViewRequester() }
            val bringFields = fields && state.mode != OwnerCheckMode.HOLD_OFF
            // A failure is brought into view whenever it shows, a wait running or the vault probably locked (no fields), once
            // per failed Lock vault (lockFailures), not again at each second of a wait. Holding off, only a failed Lock vault
            // (the member's own tap): the warning stays where the member reads it first when the screen opens.
            val bringFailed = m is OwnerCheckMessage.Failed && (state.mode != OwnerCheckMode.HOLD_OFF || state.lockFailures > 0)
            var fieldsBrought by remember { mutableStateOf(false) }
            LaunchedEffect(bringFields, bringFailed, m?.let { it::class }, state.lockFailures) {
                if (bringFailed) {
                    withFrameNanos { }
                    messageInView.bringIntoView()
                    fieldsBrought = bringFields
                    return@LaunchedEffect
                }
                if (!bringFields) {
                    fieldsBrought = false
                    return@LaunchedEffect
                }
                if (m == null && fieldsBrought) return@LaunchedEffect
                withFrameNanos { }
                // The wait line takes the "maybe counted" line's place during a backoff: then the fields are brought instead.
                if (m is OwnerCheckMessage.MaybeCounted && state.waitSeconds == 0L) {
                    messageInView.bringIntoView()
                } else {
                    fieldsInView.bringIntoView()
                }
                fieldsBrought = true
            }
            if (!state.pinKept && fields) SecretField(
                value = state.pin,
                onValueChange = actions::setPin,
                label = stringResource(R.string.ownercheck_pin_label),
                isPin = true,
                enabled = !state.busy && !state.locking && state.waitSeconds == 0L,
                error = if (m is OwnerCheckMessage.BadPin) stringResource(R.string.ownercheck_bad_pin) else null,
                imeAction = ImeAction.Next,
                modifier = Modifier.testTag("owner_check_pin"),
            )
            if (fields) SecretField(
                value = state.password,
                onValueChange = actions::setPassword,
                label = stringResource(R.string.ownercheck_password_label),
                enabled = !state.busy && !state.locking && state.waitSeconds == 0L,
                error = if (m is OwnerCheckMessage.BadPassword) stringResource(R.string.ownercheck_bad_password) else null,
                onImeAction = actions::submit,
                // The last of the group is brought into view: the checks-left line when it shows, else this field.
                modifier = Modifier.testTag("owner_check_password").then(
                    if (left == null) Modifier.bringIntoViewRequester(fieldsInView) else Modifier,
                ),
            )
            if (left != null) {
                Text(
                    pluralStringResource(R.plurals.ownercheck_checks_left, left, left),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (left <= WARN_LEFT) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("owner_check_left").bringIntoViewRequester(fieldsInView),
                )
            }
            // A running backoff's wait takes the place of the backoff and "maybe counted" lines, never of a failure: the
            // member's Lock vault may fail during the wait, and that shows at once (as iOS, vettid-ios#399).
            if (state.waitSeconds > 0) {
                Text(
                    stringResource(R.string.ownercheck_backoff_wait, formatWait(state.waitSeconds)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("owner_check_wait"),
                )
            }
            when {
                m is OwnerCheckMessage.Failed -> NoticeCard(
                    NoticeKind.URGENT,
                    // (ANDROID-PLAN 0.1.57) "Not the holder" under "Your vault moved to a new phone"; an unmapped code named.
                    if (m.kind == FailureKind.NOT_HOLDER) stringResource(m.kind.titleRes(0)) else title,
                    failureText(m.kind.messageRes(), m.kind.vaultCode(m.shownCode)),
                    modifier = Modifier.testTag("owner_check_failed").bringIntoViewRequester(messageInView),
                    // Read out when it appears: a failure is never silent, on the screen or to a screen reader.
                    announce = LiveRegionMode.Assertive,
                )
                state.waitSeconds > 0 -> Unit
                m is OwnerCheckMessage.MaybeCounted -> Text(
                    pluralStringResource(R.plurals.unlock_check_maybe_counted, m.atLeast, m.atLeast),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }.testTag("owner_check_maybe_counted")
                        .bringIntoViewRequester(messageInView),
                )
                m is OwnerCheckMessage.Backoff ->
                    Text(stringResource(R.string.ownercheck_backoff), style = MaterialTheme.typography.bodyMedium)
                else -> Unit
            }
        }
    }
}

private const val WARN_LEFT = 3

/** (ANDROID-PLAN 0.1.124) In place of the entries while the vault verifies: a centered progress indicator and its line. */
@Composable
private fun CheckingWithVault() {
    val text = stringResource(R.string.ownercheck_checking)
    // A pane title is announced when the block appears (as FormScaffold's for a screen change nobody tapped for): a live
    // region on a node that is new is not reliably read.
    Column(
        Modifier.fillMaxWidth().padding(vertical = Spacing.xl).semantics { paneTitle = text }.testTag("owner_check_checking"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.l),
    ) {
        CircularProgressIndicator()
        Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
    }
}

/**
 * (ANDROID-PLAN 0.1.124) A pass: the green tick and "Check passed", no actions. The tick says nothing by itself (its meaning is
 * the text, not its color); the route holds it and then closes the screen.
 */
@Composable
private fun PassedTick(title: String) {
    FormScaffold(
        title = title,
        primaryLabel = null,
        onPrimary = {},
        modifier = Modifier.testTag("owner_check_passed"),
    ) {
        val text = stringResource(R.string.ownercheck_passed)
        // Announced as the block appears (a pane title), as "Checking with your vault" is.
        Column(
            Modifier.fillMaxWidth().padding(vertical = Spacing.xl).semantics { paneTitle = text },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            Icon(
                Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = VettIdTheme.colors.success,
                modifier = Modifier.size(64.dp),
            )
            Text(
                text,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("owner_check_passed_text"),
            )
        }
    }
}

/** How long the "Check passed" tick is held: 1 s, 3 s while a screen reader is on (ANDROID-PLAN 0.1.124; no wait on the announcement). */
fun passedTickMillis(screenReaderOn: Boolean): Long = if (screenReaderOn) PASSED_TICK_READER_MS else PASSED_TICK_MS

internal const val PASSED_TICK_MS = 1_000L
internal const val PASSED_TICK_READER_MS = 3_000L

/** Whether a screen reader (touch exploration: TalkBack and the like) is on. */
private fun Context.screenReaderOn(): Boolean {
    val am = getSystemService(AccessibilityManager::class.java) ?: return false
    return am.isEnabled && am.isTouchExplorationEnabled
}

/**
 * Whether Back leaves the check: only one that can be left (not gated), and (ANDROID-PLAN 0.1.124) not while its check is with
 * the vault or its tick shows. Otherwise Back is taken and ignored.
 */
fun backLeaves(mode: OwnerCheckMode, state: OwnerCheckUiState): Boolean =
    mode != OwnerCheckMode.GATED && !state.checking && !state.passedTick

/** "Lock vault" is the secondary action when gated, and in every mode while the vault is probably locked (0.73.0). */
fun lockOffered(mode: OwnerCheckMode, watch: LockWatch): Boolean = mode == OwnerCheckMode.GATED || watch != LockWatch.NONE

/** A check that can be left (not gated) keeps its Cancel, in the top bar, beside "Lock vault" while the watch runs. */
fun cancelBesideLock(mode: OwnerCheckMode, watch: LockWatch): Boolean = mode != OwnerCheckMode.GATED && watch != LockWatch.NONE

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * The presence notice's body: in real time (production, and every vault at scale 1) the approved words ("three days");
 * on a vault with a time scale the quiet period as it runs there (STAGING-TIME-SCALE S7; owner decision 2026-10-19).
 */
@Composable
fun presenceBody(): String = if (LocalTimeScale.current.scale <= 1) {
    stringResource(R.string.ownercheck_presence_body)
} else {
    stringResource(R.string.ownercheck_presence_body_scaled, scaledDurationText(RECOVERY_QUIET_S))
}

/** ANDROID-PLAN "Owner check and status" (release R): the vault could not record that the member was here. */
@Composable
private fun PresenceNotice() {
    NoticeCard(
        NoticeKind.WARNING,
        stringResource(R.string.ownercheck_presence_title),
        presenceBody() + stagingNoteSuffix(),
        modifier = Modifier.testTag("owner_check_presence"),
        announce = androidx.compose.ui.semantics.LiveRegionMode.Polite,
    )
}

/** The check passed, but the presence was not recorded: the notice, then the member goes on. */
@Composable
private fun PresenceAfterCheck(title: String, actions: OwnerCheckActions) {
    FormScaffold(
        title = title,
        primaryLabel = stringResource(R.string.onboarding_continue),
        onPrimary = actions::acknowledgePresence,
        modifier = Modifier.testTag("owner_check_passed_unrecorded"),
    ) {
        PresenceNotice()
    }
}

/**
 * What the gated check shows of what is waiting (§3.6.5). [counts] null: the vault has not said yet (no `vault.held`
 * and no `owner_check.waiting` in `vault.status` so far), which is never shown as zero. [held] null: the hold is not
 * known either.
 */
data class WaitingCardModel(val counts: WaitingCounts?, val held: Boolean?)

/**
 * (Release L, VAULT-MESSAGING 0.29.0 §3.6.8) When the vault locks itself if no check is passed, as it last said: on the
 * gated check (held, or due with the hold off) only; null for a vault before L, and once that time has passed (a call
 * in progress delays the lock; the line would name a time gone by).
 */
fun idleLockAtOf(mode: OwnerCheckMode, v: OwnerCheckView?, now: Instant): Instant? =
    v?.idleLockAt?.takeIf { mode == OwnerCheckMode.GATED && now.isBefore(it) }

/**
 * The waiting card whenever the check gates the app ([OwnerCheckMode.GATED]), also while the phone's clock has passed
 * the deadline before the vault said so (`state` still `ok`); never for a voluntary check or the hold-off.
 */
fun waitingCardOf(mode: OwnerCheckMode, v: OwnerCheckView?, now: Instant): WaitingCardModel? {
    if (mode != OwnerCheckMode.GATED) return null
    val held = when (v?.state) {
        null -> null
        OwnerCheckState.HELD -> true
        OwnerCheckState.DUE -> false
        OwnerCheckState.OK -> v?.holdOff(now) == false
    }
    return WaitingCardModel(v?.waiting, held)
}

/** `vault.held`'s counts (§3.6.5: "3 new messages waiting"): no names, no content; or that they are not known yet. */
@Composable
private fun WaitingCard(m: WaitingCardModel) {
    val w = m.counts
    val counts = if (w == null) {
        stringResource(R.string.ownercheck_waiting_unknown)
    } else {
        val lines = buildList {
            if (w.messages > 0) add(pluralStringResource(R.plurals.ownercheck_waiting_messages, w.messages, w.messages))
            if (w.requests > 0) add(pluralStringResource(R.plurals.ownercheck_waiting_requests, w.requests, w.requests))
            if (w.calls > 0) add(pluralStringResource(R.plurals.ownercheck_waiting_calls, w.calls, w.calls))
            if (w.other > 0) add(pluralStringResource(R.plurals.ownercheck_waiting_other, w.other, w.other))
        }
        if (lines.isEmpty()) stringResource(R.string.ownercheck_waiting_none) else lines.joinToString("\n")
    }
    val note = m.held?.let { stringResource(if (it) R.string.ownercheck_held_note else R.string.ownercheck_due_note) }
    NoticeCard(
        NoticeKind.INFO,
        stringResource(R.string.ownercheck_waiting_title),
        if (note == null) counts else "$counts\n\n$note",
        modifier = Modifier.testTag("owner_check_waiting"),
    )
}

@Composable
private fun HoldOffChoices(selected: HoldOffChoice, onPick: (HoldOffChoice) -> Unit) {
    Text(stringResource(R.string.ownercheck_hold_off_until), style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        HoldOffChoice.entries.forEach { c ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = Spacing.touchTarget)
                    .selectable(selected = c == selected, role = Role.RadioButton, onClick = { onPick(c) })
                    .testTag("hold_off_${c.name.lowercase()}"),
            ) {
                RadioButton(selected = c == selected, onClick = null)
                Spacer(Modifier.width(Spacing.m))
                Text(holdOffLabel(c), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun holdOffLabel(c: HoldOffChoice): String = stringResource(
    when (c) {
        HoldOffChoice.UNTIL_TURNED_ON -> R.string.ownercheck_hold_off_never
        HoldOffChoice.ONE_DAY -> R.string.ownercheck_hold_off_1d
        HoldOffChoice.THREE_DAYS -> R.string.ownercheck_hold_off_3d
        HoldOffChoice.ONE_WEEK -> R.string.ownercheck_hold_off_1w
        HoldOffChoice.THIRTY_DAYS -> R.string.ownercheck_hold_off_30d
    },
)
