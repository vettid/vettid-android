package com.vettid.feature.approvals

import com.vettid.core.data.social.AnswerOutcome
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.items.ItemCategories
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.AuthContext
import com.vettid.core.data.social.AuthPurpose
import com.vettid.core.data.social.RequestState
import com.vettid.core.data.social.needsDecision
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.message
import com.vettid.core.data.vault.messageRes
import com.vettid.core.data.vault.vaultCode
import com.vettid.core.ui.R as UiR
import com.vettid.core.ui.components.HoldsInput
import com.vettid.core.ui.components.ConfirmDialog
import com.vettid.core.ui.components.EmptyState
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.SafetyCode
import com.vettid.core.ui.components.SecretField
import com.vettid.core.ui.components.ServiceRequestLine
import com.vettid.core.ui.components.ShellChrome
import com.vettid.core.ui.components.TopLevelScaffold
import com.vettid.core.ui.components.VettIdListRow
import com.vettid.core.ui.format.Times
import com.vettid.core.ui.format.failureText
import com.vettid.core.ui.theme.Spacing
import com.vettid.core.ui.theme.VettIdShape
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/** Type-safe navigation route of the Approvals screen. */
@Serializable
data object ApprovalsRoute

/**
 * One approval, by its [Approval.key]. [swapped]: the shell opened it after a wait, so it settles a second first: in place of a
 * request screen whose answer it waited for (a held tap, ApprovalOpener; owner decision a, GC #20745), or once the app lock or
 * the daily check it waited for lifted (owner decision b, GC #21519). Any other opening is live at once.
 */
@Serializable
data class ApprovalDetailRoute(val key: String, val swapped: Boolean = false) {
    companion object {
        const val ARG = "key"
    }
}

/**
 * (ANDROID-PLAN §4 "The approvals indicator" 9, "Navigation") The requests whose screen holds a tap for another request, by
 * [Approval.key]: while its answer is on its way (an answer, a share, an end of access, a mute: anything the screen sends, and
 * the phone's own location prompt). Replacing it would end its view model, and with it that answer. So the shell opens another
 * request once the answer has settled. Memory only; counted per screen, so two screens of one request do not release each
 * other.
 */
object ApprovalsDeciding {
    private val counts = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val shown = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** The screens holding taps, per key. */
    val held: StateFlow<Map<String, Int>> = counts.asStateFlow()

    /** Whether a screen of [key] holds taps now. */
    fun isHeld(key: String): Boolean = (counts.value[key] ?: 0) > 0

    /** A screen of [key] begins to hold taps. */
    fun hold(key: String) = counts.update { it.bump(key, +1) }

    /** That screen no longer holds them (its answer settled, or it went). */
    fun release(key: String) = counts.update { it.bump(key, -1) }

    /**
     * Whether a screen of [key] shows what its answer came to (a failure, a critical use's result, "no longer waiting"): a
     * request opened then goes over it, not in its place, so that Back shows that outcome.
     */
    fun showsOutcome(key: String): Boolean = (shown.value[key] ?: 0) > 0

    /** A screen of [key] begins ([on]) or stops showing its answer's outcome. */
    fun outcomeShown(key: String, on: Boolean) = shown.update { it.bump(key, if (on) +1 else -1) }

    private val random = java.security.SecureRandom()
    private val epochFlow = MutableStateFlow(random.nextLong())

    /**
     * (owner decision GC #21550, 2) Changes each time a cover comes up over the shell: the app lock, the vault's unlock,
     * the daily check. A request screen keeps the value it was opened under (saved with it, so a screen restored after
     * the lock still has it); when they differ, a cover came up since, and the screen settles before its decisions go
     * live. Random, so that no value repeats after a process restart.
     */
    val coverEpoch: StateFlow<Long> = epochFlow.asStateFlow()

    private val overlayFlow = MutableStateFlow(false)

    /**
     * (#21958 1) "This phone can't use your vault" is drawn over the shell: a request screen under it is not in front (its
     * second does not run unseen), as under the daily check.
     */
    val overlayCovers: StateFlow<Boolean> = overlayFlow.asStateFlow()

    @Volatile
    private var coverChangingFlag = false

    /**
     * A cover the shell sees changed and its bump has not run yet: set by [CoverChangeEffect] during the composition that sees
     * the change, cleared by [coverUp] (the bump, a frame later) or [coverChangeSeen]. A request screen composed for the first
     * time while it is set starts armed.
     */
    val coverChanging: Boolean get() = coverChangingFlag

    /** Marks [coverChanging] (only [CoverChangeEffect], during composition). */
    fun markCoverChanging() {
        coverChangingFlag = true
    }

    /** Clears [coverChanging] with no bump: the change it marked was undone before its effect ran, or the effect went. */
    fun coverChangeSeen() {
        coverChangingFlag = false
    }

    /** The overlay is drawn ([up]) or gone. */
    fun overlay(up: Boolean) {
        overlayFlow.value = up
    }

    /**
     * (owner a, GC #21755, 2) A request screen closes itself (its answer landed, or its outcome was read): the screen it reveals
     * appears under the member's finger, so it settles as after a cover.
     */
    fun revealing() = coverUp()

    /**
     * A cover is coming up, or going (the app calls it as the lock engages, the vault's unlock shows, the daily check covers,
     * a call's screen, the release gate or "This phone can't use your vault" comes up or goes).
     */
    fun coverUp() {
        coverChangingFlag = false
        var next = random.nextLong()
        while (next == epochFlow.value) next = random.nextLong()
        epochFlow.value = next
    }

    private fun Map<String, Int>.bump(key: String, by: Int): Map<String, Int> {
        val n = (this[key] ?: 0) + by
        return if (n > 0) this + (key to n) else this - key
    }
}

/**
 * A cover the shell can see ([up]: a call's screen, the release gate, "This phone can't use your vault") came up or went:
 * [ApprovalsDeciding.coverUp] on each change, never on the first composition (a rotation changes nothing). The value seen
 * last is saved, so a cover that came up or went while the activity was recreated still counts as a change.
 *
 * The shell composes it before its NavHost, through [ShellCovers]: in the pass where [up] changes it marks the
 * change at once ([ApprovalsDeciding.coverChanging]), so a request screen composed for the first time in that same pass starts
 * armed; the epoch's bump comes a frame later. That is the case for every request screen when the release gate lifts: the
 * NavHost is not composed under the gate, so each one is composed afresh in the pass the gate goes. "This phone can't use
 * your vault" composes its effect after the shell, so its mark comes too late for that pass; a fresh screen is armed there by
 * the overlay's own `overlayCovers` (set in a SideEffect, so still up when that screen composes) instead.
 */
@Composable
fun CoverChangeEffect(up: Boolean) {
    var last by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(up) }
    if (up != last) ApprovalsDeciding.markCoverChanging()
    LaunchedEffect(up) {
        if (up != last) {
            last = up
            ApprovalsDeciding.coverUp()
        } else {
            // Marked and flipped back before the bump ran: nothing changed, so the mark goes (it would arm screens opened later).
            ApprovalsDeciding.coverChangeSeen()
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { ApprovalsDeciding.coverChangeSeen() } }
}

/**
 * The shell's two covers, [gated] (the release gate) and [call] (a call's screen), each a [CoverChangeEffect], composed before
 * [content], which holds the shell and its NavHost: so a request screen composed for the first time in the pass a cover goes
 * starts armed (`DecisionRevealTest.theShellsCoversArmARequestComposedInThePassEitherGoes`). [content] fills the screen.
 */
@Composable
fun ShellCovers(gated: Boolean, call: Boolean, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    CoverChangeEffect(gated)
    CoverChangeEffect(call)
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), content = content)
}

/**
 * (owner a, GC #21755, 2) Closes a request screen so that the one it reveals settles a second first: only when the closing entry is
 * the one in front ([inFront]); one closing behind another reveals nothing, so the screen in use is not armed.
 */
internal fun closeRevealing(inFront: Boolean, leave: () -> Unit) {
    if (inFront) ApprovalsDeciding.revealing()
    leave()
}

/** The destination's revealing close for the back stack entry [entryId]: it reveals only while [isFront] says that entry is in front. */
internal fun revealingClose(entryId: String, isFront: (entryId: String) -> Boolean, leave: () -> Unit): () -> Unit =
    { closeRevealing(isFront(entryId), leave) }

/** Whether the back stack entry [entryId] is the one in front: the navigation's own, at once, during a transition's fade too. */
fun androidx.navigation.NavHostController.isFrontEntry(entryId: String): Boolean = currentBackStackEntry?.id == entryId

/** Registers the Approvals destinations. */
fun NavGraphBuilder.approvalsDestination(
    chrome: ShellChrome,
    navigate: (Any) -> Unit,
    onBack: () -> Unit,
    /** Leaves the approval screen of the back stack entry with this id (only if it is still the one in front). */
    onLeaveDetail: (entryId: String) -> Unit = { onBack() },
    /**
     * Whether the back stack entry with this id is the one in front (the navigation's own, not the entry's lifecycle: during the
     * transition's fade an entering entry is only STARTED, and a system dialog pauses it).
     */
    isFront: (entryId: String) -> Boolean,
    /** (AA5) Opens the comparison of the pairing this phone holds (Devices & agents). */
    onOpenPairing: () -> Unit = {},
    /** **Share for a while…** on a location request: the connection's share sheet with the request's id (connection, request). */
    onShareLocation: (String, String) -> Unit = { _, _ -> },
) {
    composable<ApprovalsRoute> {
        val vm: ApprovalsViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        // A sleep does not run in deep sleep: read the time again whenever the list is back in front.
        LifecycleResumeEffect(vm) {
            vm.tick()
            onPauseOrDispose {}
        }
        ApprovalsScreen(
            state,
            chrome,
            onOpen = { navigate(ApprovalDetailRoute(it, swapped = false)) }, // the member's own choice from the list: live (GC #20745)
            onRetry = vm::refresh,
            onDismissPeerDecline = vm::dismissPeerDecline,
            paused = PausedActions(onResume = vm::resumeAsks, onAskRemove = vm::askRemove, onRemove = vm::remove),
        )
    }
    composable<ApprovalDetailRoute> { entry ->
        val vm: ApprovalDetailViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        // A sleep does not run in deep sleep: read the time again whenever the screen is back in front.
        LifecycleResumeEffect(vm) {
            vm.tick()
            onPauseOrDispose {}
        }
        // The share items this composition shows: a tap decides these, not a question a later batch changed (§10.12).
        val shown = (state.approval as? Approval.ShareDecision)?.items?.map { it.itemId }
        // (owner decisions GC #20668, #20745, #21519) Opened by a tap that waited (for a screen whose answer settled, or for the app
        // lock or daily check to lift), for a second no decision is taken, so a tap meant for what was there cannot land on this
        // one. Any other opening is live at once.
        val settled by rememberDecisionSettled(swapped = entry.toRoute<ApprovalDetailRoute>().swapped)
        ApprovalDetailScreen(
            shownWhile(state, settled),
            guarded({ settled }, DecisionActions(
                onBack = { onLeaveDetail(entry.id) },
                onCloseRevealing = revealingClose(entry.id, isFront) { onLeaveDetail(entry.id) },
                onPassword = vm::setPassword,
                onApprove = { vm.approve(shown) },
                onDeny = { vm.deny(shown) },
                onToggleShareItem = vm::toggleShareItem,
                onToggleGrant = vm::toggleGrantEntry,
                onAnswerGrant = vm::answerGrantEntry,
                onGrantUses = vm::setGrantUses,
                onGrantExpiresIn = vm::setGrantExpiresIn,
                onFinish = vm::finish,
                onAskEndAccess = vm::askEndAccess,
                onEndAccess = vm::endAccess,
                onDismissEndAccess = vm::dismissEndAccess,
                onDismissEndFailure = vm::dismissEndFailure,
                onAskMute = vm::askMute,
                onMute = vm::mute,
                onDismissMute = vm::dismissMute,
                onChooseSeconds = vm::chooseSeconds,
                onOpenPairing = onOpenPairing,
                onShareOnce = vm::shareOnce,
                onPermissionAsked = vm::permissionAsked,
                onPermissionNowGranted = vm::permissionNowGranted,
                onPermissionAnswered = vm::permissionAnswered,
                onShareWhile = { vm.shareWhileTarget()?.let { onShareLocation(it.connectionId, it.requestId) } },
                onNotNow = vm::notNow,
                onRetryDocument = vm::retryDocument,
                onDocumentSeen = vm::documentSeen,
            )),
        )
    }
}

/** What a paused connection's notice can ask for (0.23.0 §10.4.1): resume its asks, or remove it (confirmed). */
data class PausedActions(
    val onResume: (String) -> Unit = {},
    val onAskRemove: (com.vettid.core.data.social.ConnectionInfo?) -> Unit = {},
    val onRemove: () -> Unit = {},
)

/**
 * Approvals (ANDROID-PLAN §4): one typed row per request; a connection's asks within 10 minutes are one row ("Dr Lee
 * asks for 3 things", 0.23.0 §10.4.1) that lists them; a connection whose asks are paused after several declines is
 * a notice with "Resume requests" and "Remove connection".
 */
@Composable
@Suppress("LongParameterList", "CyclomaticComplexMethod")
fun ApprovalsScreen(
    state: ApprovalsUiState,
    chrome: ShellChrome,
    modifier: Modifier = Modifier,
    onOpen: (String) -> Unit = {},
    onRetry: () -> Unit = {},
    onDismissPeerDecline: (String) -> Unit = {},
    paused: PausedActions = PausedActions(),
) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(emptyList<String>()) }
    TopLevelScaffold(title = stringResource(R.string.approvals_title), chrome = chrome, modifier = modifier) {
        val error = state.error
        val nothing = state.approvals.isEmpty() && state.peerDeclines.isEmpty() && state.paused.isEmpty()
        when {
            state.loading && nothing -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            nothing && error != null -> Column(
                Modifier.fillMaxSize().padding(Spacing.xl),
                verticalArrangement = Arrangement.Center,
            ) {
                NoticeCard(
                    kind = NoticeKind.WARNING,
                    title = stringResource(R.string.approvals_error_title),
                    body = failureText(error.messageRes(), error.vaultCode(state.errorCode)),
                    actions = { TextButton(onClick = onRetry) { Text(stringResource(R.string.approvals_retry)) } },
                )
            }
            nothing -> Column(Modifier.fillMaxSize()) {
                OpenAsksNotice(state.openAsksError, state.openAsksCode, onRetry, Modifier.padding(Spacing.gutter))
                EmptyState(
                    icon = Icons.Outlined.TaskAlt,
                    title = stringResource(R.string.approvals_empty_title),
                    body = stringResource(R.string.approvals_empty_body),
                )
            }
            else -> LazyColumn(Modifier.fillMaxSize().testTag("approvals"), contentPadding = PaddingValues(bottom = Spacing.xxl)) {
                // §10.4.2: the open asks could not be read; the list below is what this phone knows.
                state.openAsksError?.let { k ->
                    item(key = "open-asks-error") {
                        OpenAsksNotice(k, state.openAsksCode, onRetry, Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s))
                    }
                }
                // The other member declined a request (0.10.5): it has left the list; told once.
                items(state.peerDeclines, key = { "declined-${it.requestId}" }) { d ->
                    PeerDeclineNotice(
                        d,
                        onDismiss = { onDismissPeerDecline(d.requestId) },
                        modifier = Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s),
                    )
                }
                // 0.23.0 §10.4.1: paused after several declines, with the actions that end it.
                items(state.paused, key = { "paused-${it.id}" }) { c ->
                    PausedNotice(c, state.busy, paused, Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s))
                }
                items(state.entries, key = { it.key }) { e ->
                    when (e) {
                        is ApprovalEntry.One -> ApprovalRow(
                            e.approval, onOpen, items = state.items, itemsLoaded = state.itemsLoaded,
                            outcome = state.outcomes[e.approval.key],
                        )
                        is ApprovalEntry.Batch -> BatchRow(e, e.key in expanded, onOpen, state.outcomes) {
                            expanded = if (e.key in expanded) expanded - e.key else expanded + e.key
                        }
                    }
                }
            }
        }
    }
    state.confirmRemove?.let { c ->
        val name = AccountNames.isolateOrNull(c.displayName) ?: stringResource(R.string.approvals_a_connection)
        ConfirmDialog(
            title = stringResource(R.string.approvals_remove_title, name),
            text = stringResource(R.string.approvals_remove_body),
            confirmLabel = stringResource(R.string.approvals_paused_remove),
            onConfirm = paused.onRemove,
            onDismiss = { paused.onAskRemove(null) },
            destructive = true,
        )
    }
}

/** The open asks (`pending.list`, §10.4.2) could not be read: a held vault is said to be held, not failed. */
@Composable
private fun OpenAsksNotice(error: FailureKind?, code: String?, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    if (error == null) return
    val held = error == FailureKind.OWNER_CHECK_REQUIRED
    NoticeCard(
        kind = if (held) NoticeKind.INFO else NoticeKind.WARNING,
        title = stringResource(if (held) R.string.approvals_open_asks_held_title else R.string.approvals_open_asks_error_title),
        body = failureText(error.messageRes(), error.vaultCode(code)),
        // Held: the list reads again by itself when the daily check passes, so there is nothing to retry.
        actions = if (held) null else ({ TextButton(onClick = onRetry) { Text(stringResource(R.string.approvals_retry)) } }),
        modifier = modifier.testTag("open_asks_notice"),
    )
}

@Composable
private fun ApprovalRow(
    a: Approval,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
    items: List<com.vettid.core.data.items.ItemSummary> = emptyList(),
    itemsLoaded: Boolean = true,
    /** (GC #20099) What its last answer came to, said under the row; null: nothing to say. */
    outcome: AnswerOutcome? = null,
) {
    val who = whoOf(a)
    // (0.1.145) A desktop's block or removal of a service: the label beside the service's name, not the desktop's.
    val service = (a as? Approval.DeviceRequest)
        ?.takeIf { it.heldService && it.held is com.vettid.core.data.social.HeldRequest.DesktopConnection }
        ?.heldConnection?.let { name -> name to (a as Approval.DeviceRequest).heldConnectedOn }
    VettIdListRow(
        title = titleOf(a, items, itemsLoaded),
        supporting = if (a is Approval.DeviceRequest) {
            deviceSupporting(a, rememberNow())
        } else {
            listOfNotNull(who, serviceLabelOf(a), summaryOf(a)).joinToString(" · ")
        },
        meta = Times.short(a.receivedAt),
        tileName = AccountNames.cleaned(who) ?: "?",
        emphasized = a.needsDecision,
        onClick = { onOpen(a.key) },
        modifier = modifier.testTag("approval_${a.key}"),
        below = if (service == null && outcome == null) {
            null
        } else {
            {
                Column {
                    service?.let { (name, on) -> DesktopServiceLine(name, on) }
                    outcome?.let { AnswerOutcomeLine(it, Modifier.testTag("approval_outcome_${a.key}")) }
                }
            }
        },
    )
}

/** (GC #20099, owner-approved texts #22416) What a request's last answer came to, under its row. */
@Composable
internal fun AnswerOutcomeLine(outcome: AnswerOutcome, modifier: Modifier = Modifier) {
    Text(
        stringResource(
            when (outcome) {
                AnswerOutcome.NOT_SENT -> R.string.approvals_row_not_sent
                AnswerOutcome.NOT_ACCEPTED -> R.string.approvals_row_not_accepted
                AnswerOutcome.ASKED_AGAIN -> R.string.approvals_row_asked_again
            },
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error.takeIf { outcome != AnswerOutcome.ASKED_AGAIN } ?: MaterialTheme.colorScheme.primary,
        modifier = modifier,
    )
}

/** One entry for a batch of a connection's asks (§10.4.1): "Dr Lee asks for 3 things", listing them when opened. */
@Composable
private fun BatchRow(
    b: ApprovalEntry.Batch,
    open: Boolean,
    onOpen: (String) -> Unit,
    outcomes: Map<String, AnswerOutcome> = emptyMap(),
    onToggle: () -> Unit,
) {
    val who = AccountNames.isolateOrNull(b.connectionName) ?: stringResource(R.string.approvals_a_connection)
    Column(Modifier.testTag("approval_${b.key}")) {
        VettIdListRow(
            title = pluralStringResource(R.plurals.approvals_batch_title, b.asks.size, who, b.asks.size),
            supporting = b.asks.map { titleOf(it) }.distinct().joinToString(" · "),
            meta = Times.short(b.receivedAt),
            tileName = AccountNames.cleaned(who) ?: "?",
            emphasized = true,
            onClick = onToggle,
        )
        TextButton(
            onClick = onToggle,
            modifier = Modifier
                .padding(start = Spacing.gutter)
                .heightIn(min = Spacing.touchTarget)
                .testTag("approval_batch_toggle_${b.key}"),
        ) { Text(stringResource(if (open) R.string.approvals_batch_hide else R.string.approvals_batch_show)) }
        if (open) {
            b.asks.forEach { a -> ApprovalRow(a, onOpen, Modifier.padding(start = Spacing.xl), outcome = outcomes[a.key]) }
        }
    }
}

/** "<First>'s requests are paused" (§10.4.1): resume them, or remove the connection (confirmed). */
@Composable
private fun PausedNotice(
    c: com.vettid.core.data.social.ConnectionInfo,
    busy: Boolean,
    actions: PausedActions,
    modifier: Modifier = Modifier,
) {
    val name = AccountNames.isolateOrNull(c.displayName)
    NoticeCard(
        kind = NoticeKind.WARNING,
        title = if (name != null) {
            stringResource(R.string.approvals_paused_title, name)
        } else {
            stringResource(R.string.approvals_paused_title_unnamed)
        },
        body = stringResource(R.string.approvals_paused_body),
        modifier = modifier.testTag("paused_${c.id}"),
        actions = {
            TextButton(onClick = { actions.onResume(c.id) }, enabled = !busy, modifier = Modifier.testTag("paused_resume_${c.id}")) {
                Text(stringResource(R.string.approvals_paused_resume))
            }
            TextButton(onClick = { actions.onAskRemove(c) }, enabled = !busy, modifier = Modifier.testTag("paused_remove_${c.id}")) {
                Text(stringResource(R.string.approvals_paused_remove), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

/** The kind of request, as a row title. */
@Composable
fun titleOf(a: Approval, items: List<com.vettid.core.data.items.ItemSummary> = emptyList(), itemsLoaded: Boolean = true): String {
    val name = (a as? Approval.Authentication)?.connectionName?.let { AuthContext.isolatedName(it) }
    val inline = stringResource(R.string.approvals_a_connection_inline)
    return when {
        a is Approval.DeviceRequest -> deviceTitle(a, items, itemsLoaded)
        a is Approval.LocationRequest -> locationTitle(a)
        (a as? Approval.Authentication)?.purpose == AuthPurpose.SIGNIN ->
            stringResource(R.string.approvals_auth_signin_title, name ?: inline)
        (a as? Approval.Authentication)?.purpose == AuthPurpose.APPROVAL ->
            stringResource(R.string.approvals_auth_approval_title, name ?: inline)
        else -> stringResource(kindTitleRes(a))
    }
}

private fun kindTitleRes(a: Approval): Int =
    when (a) {
        is Approval.ConnectionRequest -> if (a.remote) R.string.approvals_type_connection_remote else R.string.approvals_type_connection
        is Approval.OutgoingRequest -> R.string.approvals_type_outgoing
        is Approval.Authentication -> R.string.approvals_type_authentication
        is Approval.GrantRequest -> R.string.approvals_type_grant
        is Approval.CriticalUse -> R.string.approvals_type_critical
        is Approval.ShareDecision -> R.string.approvals_type_share
        is Approval.DeviceRequest -> R.string.approvals_held_other_title
        is Approval.LocationRequest -> R.string.approvals_a_connection // titled by [locationTitle], never reached
    }

@Composable
private fun whoOf(a: Approval): String? = when (a) {
    is Approval.ConnectionRequest -> AccountNames.isolateOrNull(a.name) ?: stringResource(R.string.approvals_name_not_shared)
    is Approval.OutgoingRequest -> AccountNames.isolateOrNull(a.name) ?: stringResource(R.string.approvals_name_not_shared)
    is Approval.DeviceRequest -> deviceWho(a)
    is Approval.LocationRequest -> AccountNames.isolateOrNull(a.connectionName) ?: stringResource(R.string.approvals_a_connection)
    is Approval.ShareDecision -> AccountNames.isolateOrNull(a.connectionName)
        ?: a.subjectAgentId?.let { stringResource(R.string.approvals_an_agent) }
    else -> AccountNames.isolateOrNull(a.connectionName) ?: stringResource(R.string.approvals_a_connection)
}

/** "Service" beside the name of a row that names a service connection (ANDROID-PLAN 0.1.90). */
@Composable
internal fun serviceLabelOf(a: Approval): String? {
    val named = if (a is Approval.OutgoingRequest) a.name else a.connectionName
    return if (a.connectionService && AccountNames.isolateOrNull(named) != null) stringResource(UiR.string.service_label) else null
}

@Composable
@Suppress("CyclomaticComplexMethod")
private fun summaryOf(a: Approval): String? = when (a) {
    is Approval.ConnectionRequest -> stringResource(
        if (a.state == RequestState.APPROVED) R.string.approvals_summary_waiting_peer else R.string.approvals_summary_sas,
        a.sas,
    )
    is Approval.OutgoingRequest -> {
        val sas = a.sas
        when {
            sas == null -> stringResource(R.string.approvals_summary_handshake)
            a.state == RequestState.APPROVED -> stringResource(R.string.approvals_summary_waiting_peer, sas)
            else -> stringResource(R.string.approvals_summary_sas, sas)
        }
    }
    is Approval.Authentication -> a.context?.let { AuthContext.firstLineIsolated(it) }
    is Approval.GrantRequest -> pluralStringResource(R.plurals.approvals_summary_items, a.entries.size, a.entries.size)
    is Approval.CriticalUse -> criticalItem(a)
    is Approval.ShareDecision -> pluralStringResource(R.plurals.approvals_summary_items, a.items.size, a.items.size)
    is Approval.DeviceRequest -> a.requestType?.let { AccountNames.firstLineIsolated(it) }
    is Approval.LocationRequest -> a.note?.let { AccountNames.firstLineIsolated(it) }
}

/** The kind of a desktop or agent request ("A desktop", "An agent"), or null for a kind this app does not name (§10.8). */
@Composable
internal fun deviceKind(a: Approval.DeviceRequest): String? = when (AccountNames.cleaned(a.role)?.lowercase()) {
    "agent" -> stringResource(R.string.approvals_an_agent)
    "desktop" -> stringResource(R.string.approvals_a_desktop)
    else -> null
}

/** The name a desktop or agent gave itself, isolated; its kind when it gave none (§10.8). Starts the row's second line. */
@Composable
internal fun deviceWho(a: Approval.DeviceRequest): String? = AccountNames.isolateOrNull(a.deviceName) ?: deviceKind(a)

/** "item · field", each cleaned and isolated; null when neither shows anything. */
private fun criticalItem(a: Approval.CriticalUse): String? =
    listOfNotNull(AccountNames.isolateOrNull(a.itemName), AccountNames.isolateOrNull(a.fieldLabel)).joinToString(" · ").ifEmpty { null }

/** What the decision screen can ask for. */
data class DecisionActions(
    val onBack: () -> Unit = {},
    val onPassword: (String) -> Unit = {},
    val onApprove: () -> Unit = {},
    val onDeny: () -> Unit = {},
    /** Ticks or unticks an item of a share decision. */
    val onToggleShareItem: (String) -> Unit = {},
    /** A grant request (§10.12): tick an entry, answer a category entry with an item, set uses and lifetime. */
    val onToggleGrant: (Int) -> Unit = {},
    val onAnswerGrant: (Int, String) -> Unit = { _, _ -> },
    val onGrantUses: (Int?) -> Unit = {},
    val onGrantExpiresIn: (Long?) -> Unit = {},
    /** Leaves a critical use's result. */
    val onFinish: () -> Unit = {},
    /** A renewal request (0.78.0 §6.8 step 3): "Deny and end access now" asks the confirmation; it ends access; it closes. */
    val onAskEndAccess: () -> Unit = {},
    val onEndAccess: () -> Unit = {},
    val onDismissEndAccess: () -> Unit = {},
    val onDismissEndFailure: () -> Unit = {},
    /** A withdrawn request (0.80.0): "Mute requests from …" (a service asks first), its confirmation, and its dismissal. */
    val onAskMute: () -> Unit = {},
    val onMute: () -> Unit = {},
    val onDismissMute: () -> Unit = {},
    /** (AA5) The length of access chosen for a session request, in seconds. */
    val onChooseSeconds: (Int) -> Unit = {},
    /** (AA5) Opens the comparison of the pairing this phone holds. */
    val onOpenPairing: () -> Unit = {},
    /** A location request (L1b): **Share once** (the screen asks the phone's permission first), **Share for a while…**, **Not now**. */
    val onShareOnce: () -> Unit = {},
    val onPermissionAsked: () -> Boolean = { true },
    val onPermissionNowGranted: () -> Unit = {},
    val onPermissionAnswered: (Boolean) -> Unit = {},
    val onShareWhile: () -> Unit = {},
    val onNotNow: () -> Unit = {},
    /** An approval's document (VAULT-MESSAGING 0.89.0 §10.4): its fetch again after a failure. */
    val onRetryDocument: () -> Unit = {},
    /** The whole of the document of that hash, in that showing, has (true) or has not (false) been on screen. */
    val onDocumentSeen: (String, Int, Boolean) -> Unit = { _, _, _ -> },
    /**
     * Closes the screen so that a request it reveals settles a second first (owner a, GC #21755, 2): the screen's own close when
     * its answer landed, and the in-place Close / Back primary of the withdrawn and gone screens, which sits where Approve was
     * (the lead's ruling, under owner a #21755). The destination gives it, revealing only while its entry is the one in front;
     * null: Back. The system Back gesture stays [onBack], live.
     */
    val onCloseRevealing: (() -> Unit)? = null,
)

/** One approval: what is asked and by whom, then approve or deny (the password when it is a critical action). */
@Composable
@Suppress("CyclomaticComplexMethod", "ReturnCount")
fun ApprovalDetailScreen(state: ApprovalDetailUiState, actions: DecisionActions, modifier: Modifier = Modifier) {
    HoldsInput(state.holdsCheck)
    LaunchedEffect(state.done) {
        // (owner a, GC #21755, 2) The screen closes itself: a request screen it reveals settles a second first (only while this
        // entry is the one in front: the destination's onCloseRevealing).
        if (state.done) (actions.onCloseRevealing ?: actions.onBack)()
    }
    // A restored entry already done (its result read and left before): nothing is drawn while it closes, so the result is not
    // shown again for the length of the transition (R33). One that becomes done here keeps its screen while it closes.
    val doneWhenShown = remember { state.done }
    if (doneWhenShown) return
    val a = state.approval
    // A critical-use result first: a withdrawal told after it was shown does not replace it (and so close it unread).
    if (a != null && state.criticalResult != null) {
        CriticalResult(state.criticalResult, a, actions.onFinish, modifier)
        return
    }
    if (a != null && state.withdrawn) {
        WithdrawnScreen(a, state, actions, modifier)
        return
    }
    // AA8 "Refused or expired": a run or a proxy that expired while open says so on its own screen, with no buttons.
    val way = state.heldShow?.takeIf { it is HeldShow.Run || it is HeldShow.Proxy }
    val expiredWay = a is Approval.DeviceRequest && state.gone && state.outcome == null && a.expiredAt(java.time.Instant.now())
    if (expiredWay && way != null) {
        AgentWayScreen(a as Approval.DeviceRequest, way, state, actions, modifier)
        return
    }
    if (a == null || state.gone) {
        GoneScreen(a, state, actions, modifier)
        return
    }
    if (a is Approval.DeviceRequest) {
        val held = state.heldShow
        // AA8: a run or a proxy is decided on its own screen (an outcome is said as for every device request).
        if (state.outcome == null && (held is HeldShow.Run || held is HeldShow.Proxy)) {
            AgentWayScreen(a, held, state, actions, modifier)
        } else {
            DeviceRequestScreen(a, state, actions, modifier)
        }
        return
    }
    if (a is Approval.LocationRequest) {
        LocationRequestScreen(a, state, actions, modifier)
        return
    }
    // (0.89.0 §10.4 "Approval documents") Approved only from its document's screen.
    if (a is Approval.Authentication && a.hasDocument) {
        DocumentApprovalScreen(a, state, actions, modifier)
        return
    }
    FormScaffold(
        title = titleOf(a),
        body = bodyOf(a),
        primaryLabel = approveLabel(a),
        onPrimary = actions.onApprove,
        primaryEnabled = state.canApprove && !state.settling,
        busy = state.busy,
        secondaryLabel = stringResource(denyLabelRes(a)),
        onSecondary = actions.onDeny,
        tertiaryLabel = if (state.renewalUntil != null) stringResource(R.string.approvals_deny_end_access) else null,
        onTertiary = actions.onAskEndAccess,
        actionsEnabled = !state.settling,
        onBack = actions.onBack,
        modifier = modifier.testTag("approval_detail"),
    ) {
        when (a) {
            is Approval.ShareDecision -> ShareFacts(a, state.shareExcluded, actions.onToggleShareItem)
            is Approval.GrantRequest -> GrantFacts(a, state, actions)
            else -> Facts(a, peerFingerprint = state.peerFingerprint)
        }
        if (state.needs == Needs.PASSWORD) {
            Spacer(Modifier.height(Spacing.l))
            SecretField(
                value = state.password,
                onValueChange = actions.onPassword,
                label = stringResource(R.string.approvals_password),
                supporting = stringResource(R.string.approvals_password_hint),
                onImeAction = actions.onApprove,
                modifier = Modifier.testTag("approval_password"),
            )
        }
        RenewalNotices(state, a, actions)
        state.error?.let {
            Spacer(Modifier.height(Spacing.m))
            Text(
                failureText(it, state.retryUntil, state.limit, state.errorCode),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("failure"),
            )
        }
    }
    if (state.confirmEnd) EndAccessDialog(a, actions)
}

/**
 * The challenger withdrew this sign-in or approval (VAULT-MESSAGING 0.80.0, ANDROID-PLAN 0.1.101): the screen stays under
 * the member's finger, the countdown stops, and Approve / Not me give way to the notice and Close. Nothing is red.
 */
@Composable
private fun WithdrawnScreen(a: Approval, state: ApprovalDetailUiState, actions: DecisionActions, modifier: Modifier) {
    FormScaffold(
        title = titleOf(a),
        body = null,
        primaryLabel = stringResource(R.string.approvals_withdrawn_close),
        onPrimary = actions.onCloseRevealing ?: actions.onBack, // where Approve was: it reveals as a self-close does
        onBack = actions.onBack,
        modifier = modifier.testTag("approval_detail"),
    ) {
        Facts(a, withdrawn = true)
        WithdrawnNotice(a, state.canMute, state.busy || state.settling, actions.onAskMute)
        // Only a failed mute is said here; a decision that failed meanwhile is moot.
        state.muteError?.let {
            Spacer(Modifier.height(Spacing.m))
            Text(
                failureText(it.messageRes(), it.vaultCode(state.muteErrorCode)),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("failure"),
            )
        }
    }
    if (state.confirmMute) MuteConfirm(a, actions.onMute, actions.onDismissMute)
}

/** "Already decided … or it expired"; a confirmation already open stays and still ends access (0.78.0 §6.8), except while held. */
@Composable
private fun GoneScreen(a: Approval?, state: ApprovalDetailUiState, actions: DecisionActions, modifier: Modifier) {
    FormScaffold(
        // A sign-in or approval that is not waiting any more is not "decided on another device" (it may be withdrawn).
        title = stringResource(if (a is Approval.Authentication) R.string.approvals_gone_authn else R.string.approvals_gone_title),
        body = if (a is Approval.Authentication) null else stringResource(R.string.approvals_gone_body),
        primaryLabel = stringResource(R.string.approvals_back),
        onPrimary = actions.onCloseRevealing ?: actions.onBack, // where Approve was: it reveals as a self-close does
        onBack = actions.onBack,
        modifier = modifier,
    ) {
        // A failed end is said here too (never silent), with Try again while the session is live; not while held.
        val f = state.endFailure
        if (a != null && f != null && !state.held) {
            EndFailureNotice(f, deviceSentenceInline(a), actions, canRetry = state.renewalUntil != null, settling = state.settling)
        }
    }
    if (a == null || state.held) return
    // A confirmation already open stays and still ends access.
    if (state.confirmEnd) EndAccessDialog(a, actions)
}

/** The Devices page's confirmation, its words reused (core:ui strings). */
@Composable
internal fun EndAccessDialog(a: Approval, actions: DecisionActions) {
    ConfirmDialog(
        title = stringResource(UiR.string.devices_end_access_title, deviceSentenceInline(a)),
        text = stringResource(UiR.string.devices_end_access_body),
        confirmLabel = stringResource(UiR.string.devices_end_access),
        onConfirm = actions.onEndAccess,
        onDismiss = actions.onDismissEndAccess,
        destructive = true,
    )
}

/** A renewal request's notice above the choices (0.78.0 §6.8 step 3), and why ending access failed. */
@Composable
internal fun RenewalNotices(state: ApprovalDetailUiState, a: Approval, actions: DecisionActions) {
    state.renewalUntil?.let { until ->
        Spacer(Modifier.height(Spacing.l))
        Text(
            stringResource(R.string.approvals_renewal_notice, deviceSentenceStart(a), Times.full(until)),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag("renewal_notice"),
        )
    }
    state.endFailure?.let { f ->
        Spacer(Modifier.height(Spacing.m))
        EndFailureNotice(f, deviceSentenceInline(a), actions, canRetry = state.renewalUntil != null, settling = state.settling)
    }
}

/** The device's name inside a sentence ("a desktop", "an agent" when it gave none, §10.8). */
@Composable
internal fun deviceSentenceInline(a: Approval): String {
    val d = a as? Approval.DeviceRequest
    val agent = AccountNames.cleaned(d?.role)?.lowercase() == "agent"
    return AccountNames.isolateOrNull(d?.deviceName)
        ?: stringResource(if (agent) R.string.approvals_an_agent_inline else R.string.approvals_a_desktop_inline)
}

/** The device's name starting a sentence ("A desktop", "An agent" when it gave none, §10.8). */
@Composable
internal fun deviceSentenceStart(a: Approval): String {
    val d = a as? Approval.DeviceRequest
    val agent = AccountNames.cleaned(d?.role)?.lowercase() == "agent"
    return AccountNames.isolateOrNull(d?.deviceName)
        ?: stringResource(if (agent) R.string.approvals_an_agent else R.string.approvals_a_desktop)
}

/** Ending access failed (the Devices page's words): the request stays open; Try again asks the confirmation again. */
@Composable
private fun EndFailureNotice(f: EndFailure, name: String, actions: DecisionActions, canRetry: Boolean, settling: Boolean = false) {
    // A refused daily check says why in the vault's words; anything else says what did not happen.
    val body = if (f.kind == com.vettid.core.data.vault.FailureKind.OWNER_CHECK_REQUIRED) {
        failureText(f.kind.messageRes(), f.kind.vaultCode(f.code))
    } else {
        stringResource(UiR.string.devices_end_failed, name)
    }
    NoticeCard(
        kind = NoticeKind.WARNING,
        title = stringResource(UiR.string.devices_end_failed_title),
        body = body,
        modifier = Modifier.testTag("end_failure"),
        actions = {
            // Nothing to retry once the session has passed.
            if (canRetry) {
                TextButton(onClick = actions.onAskEndAccess, enabled = !settling, modifier = Modifier.testTag("end_retry")) {
                    Text(stringResource(R.string.approvals_retry))
                }
            }
            TextButton(onClick = actions.onDismissEndFailure) { Text(stringResource(R.string.approvals_ok)) }
        },
    )
}

/** The decline button: "Not me" for a sign-in challenge (it sends the plain deny), "Decline" for a share, else "Deny". */
private fun denyLabelRes(a: Approval): Int = when {
    a is Approval.ShareDecision -> R.string.approvals_share_decline
    a is Approval.Authentication && a.purpose == AuthPurpose.SIGNIN -> R.string.approvals_auth_signin_deny
    else -> R.string.approvals_deny
}

/** A refusal in words; a password backoff counts down to its end; a named limit (0.21.0 §10.1) says which. */
@Composable
internal fun failureText(
    kind: com.vettid.core.data.vault.FailureKind,
    retryUntil: java.time.Instant?,
    limit: com.vettid.core.data.vault.VaultLimit? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names, or null. */
    shownCode: String? = null,
): String {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val named = limit?.takeIf { kind == com.vettid.core.data.vault.FailureKind.LIMIT }?.message(resources)
    if (named != null || kind != com.vettid.core.data.vault.FailureKind.BACKOFF || retryUntil == null) {
        return named ?: failureText(kind.messageRes(), kind.vaultCode(shownCode))
    }
    var now by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retryUntil) {
        while (now < retryUntil.toEpochMilli()) {
            kotlinx.coroutines.delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val left = maxOf(0L, (retryUntil.toEpochMilli() - now + 999) / 1000)
    return if (left > 0) stringResource(R.string.approvals_backoff, left) else stringResource(R.string.approvals_backoff_over)
}

/** What a critical-item use came to (§10.13 `status`), shown before the screen closes. */
@Composable
internal fun CriticalResult(status: String, a: Approval, onFinish: () -> Unit, modifier: Modifier) {
    FinishWhenLeft(onFinish)
    LeaveAfterConfirmation(criticalLeavesByItself(status), onFinish)
    val who = themOf(a.connectionName)
    FormScaffold(
        title = stringResource(if (status == "ok") R.string.approvals_critical_done_title else R.string.approvals_critical_failed_title),
        body = when (status) {
            CRITICAL_NO_STATUS -> stringResource(R.string.approvals_held_no_result)
            "ok" -> stringResource(R.string.approvals_critical_done_body, who)
            "unsuitable" -> stringResource(R.string.approvals_critical_unsuitable)
            else -> stringResource(R.string.approvals_critical_unavailable)
        },
        primaryLabel = stringResource(R.string.approvals_back),
        onPrimary = onFinish,
        onBack = onFinish,
        modifier = modifier.testTag("critical_result"),
    ) {}
}

/**
 * A grant request (§10.12): each entry ticked or not — a named item if it exists, a category ("your insurance card")
 * once the member picks one of their items — and the uses and lifetime the grant gets.
 */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
private fun GrantFacts(a: Approval.GrantRequest, state: ApprovalDetailUiState, actions: DecisionActions) {
    Label(stringResource(R.string.approvals_from))
    Value(fromName(a))
    a.reason?.let { AuthContext.isolated(it) }?.let {
        Label(stringResource(R.string.approvals_reason))
        Value(it)
    }
    Label(stringResource(R.string.approvals_items_asked))
    val chosen = state.grantIndexes
    a.entries.forEachIndexed { i, e ->
        // The member's own item as their vault names it (0.21.0: name, category, labels on the entry); an older vault
        // sends only the id, which the item list names.
        val local = if (e.kind == "item" && e.name == null) state.items.firstOrNull { it.itemId == e.ref } else null
        val itemName = AccountNames.isolateOrNull(e.name ?: local?.name)
        // The asker's own words (§10.8 "Showing received text"): cleaned and isolated before they sit in a sentence.
        val theirs = AccountNames.isolateOrNull(e.label)
        val answer = state.grantAnswers[i]?.let { id -> state.items.firstOrNull { it.itemId == id } }
        val grantable = (e.kind == "item" && e.available) || answer != null
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = Spacing.touchTarget)
                .toggleable(value = i in chosen, enabled = grantable, role = Role.Checkbox, onValueChange = { actions.onToggleGrant(i) })
                .testTag("grant_entry_$i"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = i in chosen, onCheckedChange = null, enabled = grantable)
            Spacer(Modifier.width(Spacing.m))
            Column(Modifier.weight(1f)) {
                val title = when {
                    // A category is the asker's label, or its identifier as the vault names it (a custom one humanized, §10.7).
                    e.kind == "category" -> stringResource(
                        R.string.approvals_grant_category,
                        theirs ?: AccountNames.isolate(ItemCategories.humanize(e.ref)),
                    )
                    e.available && itemName != null -> itemName
                    else -> stringResource(R.string.approvals_grant_item_missing, theirs ?: AccountNames.isolate(e.ref))
                }
                Text(title, style = MaterialTheme.typography.bodyLarge)
                val named = e.kind == "item" && e.available && itemName != null
                if (named && theirs != null) {
                    Text(stringResource(R.string.approvals_grant_their_words, theirs), style = MaterialTheme.typography.bodySmall)
                }
                val fields = e.labels?.mapNotNull { AccountNames.isolateOrNull(it.label) }
                if (e.kind == "item" && e.available && !fields.isNullOrEmpty()) {
                    Text(
                        stringResource(
                            R.string.approvals_grant_fields,
                            fields.joinToString(", "),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("grant_fields_$i"),
                    )
                }
                if (e.kind == "category") {
                    AnswerPicker(i, e.ref, answer?.name, state, actions)
                }
            }
        }
    }
    Spacer(Modifier.height(Spacing.s))
    Label(stringResource(R.string.approvals_grant_uses_label))
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Spacing.s)) {
        val requested = a.uses ?: 1
        listOf<Int?>(null, 1, 3, 10).distinctBy { it ?: requested }.forEach { u ->
            androidx.compose.material3.FilterChip(
                selected = state.grantUses == u || (u == null && state.grantUses == null),
                onClick = { actions.onGrantUses(u) },
                label = { Text(pluralStringResource(R.plurals.approvals_grant_uses, u ?: requested, u ?: requested)) },
            )
        }
    }
    Label(stringResource(R.string.approvals_grant_expiry_label))
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Spacing.s)) {
        val requested = a.expiresIn ?: DEFAULT_GRANT_SECONDS
        listOf<Long?>(null, DAY_SECONDS, WEEK_SECONDS, MONTH_SECONDS).distinctBy { it ?: requested }.forEach { x ->
            androidx.compose.material3.FilterChip(
                selected = state.grantExpiresIn == x || (x == null && state.grantExpiresIn == null),
                onClick = { actions.onGrantExpiresIn(x) },
                label = {
                    val days = ((x ?: requested) / DAY_SECONDS).toInt().coerceAtLeast(1)
                    Text(pluralStringResource(R.plurals.approvals_grant_days, days, days))
                },
            )
        }
    }
    Spacer(Modifier.height(Spacing.s))
    Text(
        stringResource(R.string.approvals_grant_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AnswerPicker(index: Int, category: String, chosen: String?, state: ApprovalDetailUiState, actions: DecisionActions) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    // The asked category first, then the member's other items (§10.12: the member picks the item).
    val options = state.answerable.sortedBy { if (it.category == category) 0 else 1 }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag("grant_answer_$index")) {
            Text(
                chosen?.let { stringResource(R.string.approvals_grant_answer_chosen, it) }
                    ?: stringResource(R.string.approvals_grant_answer),
            )
        }
        com.vettid.core.ui.components.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (options.isEmpty()) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(stringResource(R.string.approvals_grant_answer_none)) },
                    onClick = { open = false },
                )
            }
            options.forEach { i ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(AccountNames.isolateOrNull(i.name) ?: stringResource(R.string.approvals_share_unnamed)) },
                    onClick = {
                        open = false
                        actions.onAnswerGrant(index, i.itemId)
                    },
                )
            }
        }
    }
}

private const val DAY_SECONDS = 86_400L
private const val WEEK_SECONDS = 7 * DAY_SECONDS
private const val MONTH_SECONDS = 30 * DAY_SECONDS

/** §10.12: a one-off grant lasts 7 days unless the request says otherwise. */
private const val DEFAULT_GRANT_SECONDS = WEEK_SECONDS

/**
 * A share rule's items waiting for the member (§10.12 `share.pending`): ticked items are shared, unticked ones
 * declined (and not asked again until they gain the rule again); the rule's tags say why they were asked.
 */
@Composable
private fun ShareFacts(a: Approval.ShareDecision, excluded: Set<String>, onToggle: (String) -> Unit) {
    val names = com.vettid.core.data.items.RuleNames.of(a.rules)
    val who = AccountNames.isolateOrNull(a.connectionName)
        ?: a.subjectAgentId?.let { stringResource(R.string.approvals_an_agent_inline) }
        ?: stringResource(R.string.approvals_a_connection_inline)
    val tags = a.tags.mapNotNull { AccountNames.isolateOrNull(it) }
    if (tags.isNotEmpty()) {
        Label(stringResource(R.string.approvals_share_tags))
        Value(tags.joinToString(", "))
    }
    a.reason?.let {
        Text(
            stringResource(if (it == "rule") R.string.approvals_share_reason_rule else R.string.approvals_share_reason_tagged),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.s))
    }
    Label(stringResource(R.string.approvals_share_items))
    a.items.forEach { i ->
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = Spacing.touchTarget)
                .toggleable(value = i.itemId !in excluded, role = Role.Checkbox, onValueChange = { onToggle(i.itemId) })
                .testTag("share_item_${i.itemId}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = i.itemId !in excluded, onCheckedChange = null)
            Spacer(Modifier.width(Spacing.m))
            Column {
                Text(
                    AccountNames.isolateOrNull(i.name) ?: stringResource(R.string.approvals_share_unnamed),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (i.sensitivity == "critical") {
                    Text(
                        stringResource(R.string.approvals_share_usable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ShareItemNotes(i, a, names, who)
            }
        }
    }
    Spacer(Modifier.height(Spacing.s))
    Text(
        stringResource(R.string.approvals_share_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (a.items.any { it.alsoIn.isNotEmpty() || it.askRuleId != null || it.shared }) {
        Text(
            stringResource(R.string.approvals_share_one_answer, who),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("share_one_answer"),
        )
    }
}

/** Why an item is asked and what an answer does (0.23.0 §10.12), one line each. */
@Composable
private fun ShareItemNotes(
    i: com.vettid.core.data.social.ShareItem,
    a: Approval.ShareDecision,
    names: Map<String, com.vettid.core.data.items.RuleNames.Name>,
    who: String,
) {
    ShareExplanations.of(i, a).forEach { line ->
        Text(
            shareLine(line, a, names, who),
            style = MaterialTheme.typography.bodySmall,
            color = if (line is ShareExplanations.Line.AlreadyShared) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.testTag("share_item_note_${i.itemId}"),
        )
    }
}

/** One explanation line of a share question's item, in the member's words (§10.12, rules named by their tags). */
@Composable
private fun shareLine(
    line: ShareExplanations.Line,
    a: Approval.ShareDecision,
    names: Map<String, com.vettid.core.data.items.RuleNames.Name>,
    who: String,
): String {
    val id = when (line) {
        is ShareExplanations.Line.AsksFirst -> line.ruleId
        is ShareExplanations.Line.AlsoCovered -> line.ruleId
        ShareExplanations.Line.AlreadyShared -> null
    }
    val rule = id?.let { r -> a.rules.firstOrNull { it.ruleId == r } }
    val named = if (rule != null) ruleNameText(rule, names) else stringResource(R.string.approvals_another_rule)
    return when (line) {
        is ShareExplanations.Line.AsksFirst -> stringResource(R.string.approvals_share_also_asks, named)
        is ShareExplanations.Line.AlsoCovered -> stringResource(R.string.approvals_share_also, named)
        ShareExplanations.Line.AlreadyShared -> stringResource(R.string.approvals_share_already, who)
    }
}

/** "your “medical” rule" (§10.12: a rule is named by its tags), told apart when two of the subject read the same. */
@Composable
private fun ruleNameText(r: com.vettid.core.data.items.ShareRule, names: Map<String, com.vettid.core.data.items.RuleNames.Name>): String {
    val n = names[r.ruleId] ?: com.vettid.core.data.items.RuleNames.Name(com.vettid.core.data.items.RuleNames.text(r))
    return when (val q = n.qualifier) {
        null -> stringResource(R.string.approvals_rule_name, n.text)
        is com.vettid.core.data.items.RuleNames.Qualifier.Mode -> stringResource(
            if (q.mode == com.vettid.core.data.items.ShareMode.ASK) {
                R.string.approvals_rule_name_asks
            } else {
                R.string.approvals_rule_name_auto
            },
            n.text,
        )
        is com.vettid.core.data.items.RuleNames.Qualifier.Ends ->
            q.at?.let { stringResource(R.string.approvals_rule_name_until, n.text, Times.dayLabel(Times.day(it))) }
                ?: stringResource(R.string.approvals_rule_name_no_end, n.text)
    }
}

@Composable
private fun outgoingBody(a: Approval.OutgoingRequest): String = if (a.sas == null) {
    stringResource(R.string.approvals_outgoing_waiting)
} else {
    stringResource(
        if (a.remote) R.string.approvals_outgoing_body_remote else R.string.approvals_outgoing_body,
        themOf(a.name),
    )
}

@Composable
@Suppress("CyclomaticComplexMethod")
private fun bodyOf(a: Approval): String? = when (a) {
    is Approval.ConnectionRequest -> stringResource(
        if (a.remote) R.string.approvals_connection_body_remote else R.string.approvals_connection_body,
        AccountNames.isolateOrNull(a.name) ?: stringResource(R.string.approvals_someone),
    )
    is Approval.OutgoingRequest -> outgoingBody(a)
    is Approval.Authentication -> when (a.purpose) {
        // With a match code the line follows the note instead (Facts), as the iOS screen has it.
        AuthPurpose.SIGNIN -> if (shownMatchCode(a) != null) null else stringResource(R.string.approvals_auth_signin_body)
        // The title says who asks, and their note follows in full (VAULT-MESSAGING 0.65.0 §10.4).
        AuthPurpose.APPROVAL -> null
        AuthPurpose.NONE -> stringResource(
            R.string.approvals_auth_body,
            AccountNames.isolateOrNull(a.connectionName) ?: stringResource(R.string.approvals_a_connection),
        )
    }
    is Approval.GrantRequest -> stringResource(
        R.string.approvals_grant_body,
        AccountNames.isolateOrNull(a.connectionName) ?: stringResource(R.string.approvals_a_connection),
    )
    is Approval.CriticalUse -> stringResource(
        R.string.approvals_critical_body,
        AccountNames.isolateOrNull(a.connectionName) ?: stringResource(R.string.approvals_a_connection),
    )
    is Approval.ShareDecision -> stringResource(
        R.string.approvals_share_body,
        AccountNames.isolateOrNull(a.connectionName)
            ?: a.subjectAgentId?.let { stringResource(R.string.approvals_an_agent_inline) }
            ?: stringResource(R.string.approvals_a_connection_inline),
    )
    is Approval.DeviceRequest -> null
    is Approval.LocationRequest -> null
}

@Composable
private fun approveLabel(a: Approval): String? = when (a) {
    is Approval.ConnectionRequest ->
        if (a.state == RequestState.PENDING) stringResource(R.string.approvals_connection_approve) else null
    is Approval.OutgoingRequest ->
        if (a.state == RequestState.PENDING && a.sas != null) stringResource(R.string.approvals_outgoing_approve) else null
    is Approval.Authentication ->
        stringResource(if (a.purpose == AuthPurpose.NONE) R.string.approvals_auth_approve else R.string.approvals_auth_purpose_approve)
    is Approval.GrantRequest -> stringResource(R.string.approvals_grant_approve)
    is Approval.CriticalUse -> stringResource(R.string.approvals_critical_approve)
    is Approval.ShareDecision -> stringResource(R.string.approvals_share_approve)
    is Approval.DeviceRequest -> null
    is Approval.LocationRequest -> null
}

@Composable
internal fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A requester's name inside a sentence (bidi-isolated, §10.8), or "them". */
@Composable
private fun themOf(name: String?): String = AccountNames.isolateOrNull(name) ?: stringResource(R.string.approvals_them)

/** The "From" value: the connection's name, with "Service" after it for a service (ANDROID-PLAN 0.1.90). */
@Composable
internal fun fromName(a: Approval): String {
    val name = AccountNames.isolateOrNull(a.connectionName) ?: stringResource(R.string.approvals_a_connection_inline)
    return serviceLabelOf(a)?.let { "$name · $it" } ?: name
}

@Composable
internal fun Value(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodyLarge, modifier = modifier.padding(bottom = Spacing.m))
}

@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun Facts(a: Approval, withdrawn: Boolean = false, peerFingerprint: String? = null) {
    when (a) {
        is Approval.ConnectionRequest -> {
            Label(stringResource(R.string.approvals_name_given))
            Text(
                AccountNames.isolateOrNull(a.name) ?: stringResource(R.string.approvals_name_not_shared),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("request_name"),
            )
            if (AccountNames.isolateOrNull(a.name) != null) {
                Text(
                    stringResource(R.string.approvals_names_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AccountNames.isolateOrNull(a.displayName)?.let {
                Spacer(Modifier.height(Spacing.s))
                Text(stringResource(R.string.approvals_display_name, it), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.approvals_self_asserted),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            a.introducedBy?.let {
                Spacer(Modifier.height(Spacing.s))
                Text(stringResource(R.string.approvals_introduced), style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(Spacing.l))
            Label(stringResource(R.string.approvals_safety_code))
            Spacer(Modifier.height(Spacing.s))
            Box(
                Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outline, VettIdShape.card)
                    .padding(vertical = Spacing.l)
                    .testTag("sas"),
                contentAlignment = Alignment.Center,
            ) { SafetyCode(a.sas) }
            Spacer(Modifier.height(Spacing.s))
            Text(
                stringResource(if (a.remote) R.string.approvals_sas_hint_remote else R.string.approvals_sas_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (a.state == RequestState.APPROVED) {
                Spacer(Modifier.height(Spacing.m))
                Text(
                    stringResource(R.string.approvals_waiting_peer, themOf(a.name)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("waiting_peer"),
                )
            }
            a.exp?.let { Text(stringResource(R.string.approvals_expires, Times.full(it)), style = MaterialTheme.typography.bodySmall) }
        }
        is Approval.OutgoingRequest -> {
            // ANDROID-PLAN 0.1.90: a service's request says so under the name, above the code, and the name is its own.
            Label(stringResource(if (a.service) UiR.string.service_name_label else R.string.approvals_outgoing_name))
            Text(
                AccountNames.isolateOrNull(a.name) ?: stringResource(R.string.approvals_name_not_shared),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (a.service) {
                ServiceRequestLine(
                    fingerprint = peerFingerprint,
                    fingerprintLabel = stringResource(UiR.string.core_ui_vault_key_fingerprint),
                )
            }
            a.sas?.let { sas ->
                Spacer(Modifier.height(Spacing.l))
                Label(stringResource(R.string.approvals_safety_code))
                Spacer(Modifier.height(Spacing.s))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, VettIdShape.card)
                        .padding(vertical = Spacing.l)
                        .testTag("sas"),
                    contentAlignment = Alignment.Center,
                ) { SafetyCode(sas) }
            }
            if (a.state == RequestState.APPROVED) {
                Spacer(Modifier.height(Spacing.m))
                Text(
                    stringResource(R.string.approvals_waiting_peer, themOf(a.name)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("waiting_peer"),
                )
            }
            a.exp?.let { Text(stringResource(R.string.approvals_expires, Times.full(it)), style = MaterialTheme.typography.bodySmall) }
        }
        is Approval.Authentication -> {
            // With a match code (0.79.0): the code, the note, then "Only approve if you are signing in right now." (no
            // "From" line: the title names who). Without one: as before.
            // A withdrawn ask shows no code and no "Check that…" line: nothing is left to compare.
            val code = shownMatchCode(a)?.takeIf { !withdrawn }
            if (code != null) {
                // The title names who; a service's sign-in carries the label here (ANDROID-PLAN 0.1.90).
                if (a.connectionService) {
                    com.vettid.core.ui.components.ServiceTag()
                    Spacer(Modifier.height(Spacing.s))
                }
                MatchCodeBlock(code)
            } else {
                Label(stringResource(R.string.approvals_from))
                Value(fromName(a))
            }
            // The connection's own words, in full whatever the purpose, as plain text (no bidi controls, lines kept), isolated.
            // With a document (0.89.0) it is shown with the document instead, as "The service's description".
            val note = if (a.hasDocument) {
                null
            } else {
                a.context?.let { AuthContext.isolated(it) }
                    ?: stringResource(R.string.approvals_auth_no_details).takeIf { a.purpose != AuthPurpose.NONE }
            }
            note?.let {
                Label(stringResource(R.string.approvals_context))
                Value(it, Modifier.testTag("auth_context"))
            }
            if (code != null) {
                Spacer(Modifier.height(Spacing.m))
                Text(
                    stringResource(R.string.approvals_auth_signin_body),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("auth_signin_body"),
                )
            }
            if (!withdrawn) {
                a.exp?.let { Text(stringResource(R.string.approvals_expires, Times.full(it)), style = MaterialTheme.typography.bodySmall) }
            }
        }
        // Shown by GrantFacts.
        is Approval.GrantRequest -> Unit
        is Approval.CriticalUse -> {
            Label(stringResource(R.string.approvals_from))
            Value(fromName(a))
            criticalItem(a)?.let {
                Label(stringResource(R.string.approvals_critical_item))
                Value(it)
            }
            a.kind?.let { k ->
                Label(stringResource(R.string.approvals_critical_kind))
                Value(kindText(k))
            }
            SuitabilityNotice(a)
            Label(stringResource(R.string.approvals_critical_operation))
            Value(stringResource(if (a.operation == "auth") R.string.approvals_operation_auth else R.string.approvals_operation_sign))
            a.context?.let { AuthContext.isolated(it) }?.let {
                Label(stringResource(R.string.approvals_context))
                Value(it)
            }
            // §10.13: the payload is shown only once SHA-256(payload) matches payload_sha256.
            when {
                a.payloadVerified -> {
                    Label(stringResource(R.string.approvals_payload))
                    Surface(
                        shape = VettIdShape.card,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            a.payload,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(Spacing.m).testTag("critical_payload"),
                        )
                    }
                }
                a.payload.isEmpty() -> Text(
                    stringResource(R.string.approvals_payload_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> NoticeCard(
                    kind = NoticeKind.WARNING,
                    title = stringResource(R.string.approvals_payload_mismatch_title),
                    body = stringResource(R.string.approvals_payload_mismatch_body),
                    modifier = Modifier.testTag("payload_mismatch"),
                )
            }
            a.exp?.let { Text(stringResource(R.string.approvals_expires, Times.full(it)), style = MaterialTheme.typography.bodySmall) }
        }
        is Approval.ShareDecision -> {
            Label(stringResource(R.string.approvals_items_asked))
            a.items.forEach {
                val n = AccountNames.isolateOrNull(it.name) ?: stringResource(R.string.approvals_share_unnamed)
                Text("• $n (${AccountNames.isolate(ItemCategories.humanize(it.category))})", style = MaterialTheme.typography.bodyLarge)
            }
        }
        // A device request has its own screen (DeviceRequestScreen, AA5).
        is Approval.DeviceRequest -> Unit
        // A location request has its own screen (LocationRequestScreen, L1b).
        is Approval.LocationRequest -> Unit
    }
}

/**
 * Whether the field can serve the use (VAULT-MESSAGING 0.21.0 §10.13 Suitability), said before the password: a field
 * of another kind cannot hold an Ed25519 seed (a 0.21.0 vault refuses those at once and never asks); a suitable one
 * still works only if it holds a seed, which the vault finds at the use. Nothing from a vault that gives no kind.
 */
@Composable
private fun SuitabilityNotice(a: Approval.CriticalUse) {
    when (a.suitable) {
        false -> NoticeCard(
            kind = NoticeKind.URGENT,
            title = stringResource(R.string.approvals_critical_unsuitable_title),
            body = stringResource(R.string.approvals_critical_unsuitable_kind),
            modifier = Modifier.testTag("critical_unsuitable"),
        )
        true -> Text(
            stringResource(R.string.approvals_critical_suitable_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("critical_suitable"),
        )
        null -> Unit
    }
}

/** A field kind in the member's words (§10.7 kinds). */
@Composable
@Suppress("CyclomaticComplexMethod") // one label per kind
private fun kindText(kind: String): String = stringResource(
    when (kind) {
        "password" -> R.string.approvals_kind_password
        "text" -> R.string.approvals_kind_text
        "multiline" -> R.string.approvals_kind_multiline
        "number" -> R.string.approvals_kind_number
        "date" -> R.string.approvals_kind_date
        "email" -> R.string.approvals_kind_email
        "phone" -> R.string.approvals_kind_phone
        "url" -> R.string.approvals_kind_url
        "otp" -> R.string.approvals_kind_otp
        "address" -> R.string.approvals_kind_address
        else -> R.string.approvals_kind_other
    },
)

/** (owner decisions GC #20668, #20745, #21519) How long a request screen opened after a tap's wait takes no decision. */
const val DECISION_SETTLE_MS = 1_000L

/**
 * For a screen not [swapped] in after a tap's wait, true at once (GC #20745, #21519). Otherwise true once the screen has been in front for
 * [DECISION_SETTLE_MS]: its destination resumed and the app visible (the entry's lifecycle),
 * and not under the daily check's cover. Each time it leaves the front the second starts again, so a held tap that opened it in the
 * background, or behind the check, does not let it settle unseen.
 */
@androidx.compose.runtime.Composable
internal fun rememberDecisionSettled(swapped: Boolean = true): androidx.compose.runtime.State<Boolean> {
    // (GC #21550, 2) A cover that came up since this screen opened (the app lock, the vault's unlock, the daily check) arms
    // the second too, swapped or not, from the first frame after it; a screen opened since, not swapped, is live at once.
    // The value it opened under is saved with it: a screen restored after the lock compares against its own.
    val epoch by ApprovalsDeciding.coverEpoch.collectAsState()
    // (#472 recheck 5) Once a cover's second has passed in front, its epoch is the screen's own: a later return is live,
    // unless another cover came up meanwhile.
    var epochAtOpen by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableLongStateOf(ApprovalsDeciding.coverEpoch.value)
    }
    val settled = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val state = lifecycle.currentStateAsState()
    // A call screen drawn over the shell hides the request too: its second does not run under the call.
    val overlay by ApprovalsDeciding.overlayCovers.collectAsState()
    // (#488 pair, item 2) A call's screen or "This phone can't use your vault" over the screen arms it (it is not in front while
    // either is up): the epoch's bump (CoverChangeEffect) comes a frame after it goes, and Enter or TalkBack can act in that frame.
    // Kept until the screen's own second has passed (as the epoch); saved, as the epoch is.
    val coverNow = overlay || com.vettid.core.ui.components.LocalCallScreenShown.current
    // A screen composed for the first time in the pass a cover goes (the shell's CoverChangeEffect marked it, the bump not yet
    // made) starts armed too.
    var coveredSince by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf(ApprovalsDeciding.coverChanging)
    }
    androidx.compose.runtime.SideEffect { if (coverNow) coveredSince = true }
    // coverNow too: in the pass a call's screen comes up, coveredSince is set only after it (a SideEffect).
    val armed = swapped || epoch != epochAtOpen || coveredSince || coverNow
    val inFront = !overlay && state.value.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
        !com.vettid.core.ui.components.LocalCheckCovered.current && !com.vettid.core.ui.components.LocalCheckComing.current &&
        !com.vettid.core.ui.components.LocalCallScreenShown.current
    val front = androidx.compose.runtime.rememberUpdatedState(inFront)
    val armedNow = androidx.compose.runtime.rememberUpdatedState(armed)
    androidx.compose.runtime.LaunchedEffect(inFront, epoch) {
        settled.value = false
        val at = epoch
        if (inFront) {
            kotlinx.coroutines.delay(DECISION_SETTLE_MS)
            // A cover that came up in the last frame of the second (not yet recomposed) is not taken as the screen's own.
            if (ApprovalsDeciding.coverEpoch.value != at) return@LaunchedEffect
            settled.value = true
            epochAtOpen = at
            coveredSince = false
        }
    }
    // Settled only while in front: leaving the front takes the decisions away at once, before the effect has run again.
    return androidx.compose.runtime.remember {
        androidx.compose.runtime.derivedStateOf { !armedNow.value || settled.value && front.value }
    }
}

/**
 * [actions] with every decision, and every choice that shapes one (share items, grant entries and their limits, a session's length),
 * taking effect only once [settled]: through a button, the keyboard's action or TalkBack alike. Back, the password, the document and
 * the dialogs' dismissals are not decisions.
 */
internal fun guarded(settled: () -> Boolean, actions: DecisionActions): DecisionActions {
    fun g(block: () -> Unit): () -> Unit = { if (settled()) block() }
    fun <T> g1(block: (T) -> Unit): (T) -> Unit = { if (settled()) block(it) }
    return actions.copy(
        onApprove = g(actions.onApprove),
        onDeny = g(actions.onDeny),
        onToggleShareItem = g1(actions.onToggleShareItem),
        onToggleGrant = g1(actions.onToggleGrant),
        onAnswerGrant = { i, id -> if (settled()) actions.onAnswerGrant(i, id) },
        onGrantUses = g1(actions.onGrantUses),
        onGrantExpiresIn = g1(actions.onGrantExpiresIn),
        onAskEndAccess = g(actions.onAskEndAccess),
        onEndAccess = g(actions.onEndAccess),
        onAskMute = g(actions.onAskMute),
        onMute = g(actions.onMute),
        onChooseSeconds = g1(actions.onChooseSeconds),
        onShareOnce = g(actions.onShareOnce),
        onPermissionAsked = { settled() && actions.onPermissionAsked() },
        onShareWhile = g(actions.onShareWhile),
        onNotNow = g(actions.onNotNow),
    )
}

/** The state a request's screen is drawn with: settling until [settled] (its decisions disabled). */
internal fun shownWhile(state: ApprovalDetailUiState, settled: Boolean): ApprovalDetailUiState =
    if (settled) state else state.copy(settling = true)
