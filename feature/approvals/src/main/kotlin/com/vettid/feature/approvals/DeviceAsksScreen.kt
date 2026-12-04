package com.vettid.feature.approvals

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.currentStateAsState
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.DataView
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.announced
import com.vettid.core.ui.format.Times
import com.vettid.core.ui.theme.Spacing
import java.time.Instant
import java.time.ZoneId
import com.vettid.core.ui.text.ShownString

/** The wall clock for "Waiting for 8 more minutes": read again every 20 seconds while shown. */
@Composable
internal fun rememberNow(): Instant {
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(NOW_TICK_MS)
            now = Instant.now()
        }
    }
    return now
}

private const val NOW_TICK_MS = 20_000L

/** "15 minutes", "1 hour", "4 hours", "90 minutes"; whole hours as hours. */
@Composable
internal fun durationText(seconds: Int): String = when {
    seconds < SECONDS_PER_MINUTE -> stringResource(R.string.approvals_duration_seconds, seconds)
    seconds % SECONDS_PER_HOUR == 0 ->
        (seconds / SECONDS_PER_HOUR).let { pluralStringResource(R.plurals.approvals_duration_hours, it, it) }
    else -> (seconds / SECONDS_PER_MINUTE).let { pluralStringResource(R.plurals.approvals_duration_minutes, it, it) }
}

private const val SECONDS_PER_MINUTE = 60
private const val SECONDS_PER_HOUR = 3_600

/** "Waiting for 8 more minutes" (to [exp]); the request's `exp`, at most 10 minutes, 5 for a held request. */
@Composable
internal fun waitingText(exp: Instant?, now: Instant): String? {
    if (exp == null) return null
    val m = Times.minutesLeft(exp, now).toInt()
    return if (m <= 0) stringResource(R.string.approvals_waiting_less) else pluralStringResource(R.plurals.approvals_waiting_minutes, m, m)
}

/** The kind of device: Agent, Desktop, else Device. */
@Composable
internal fun kindWord(a: Approval.DeviceRequest): String = when (AccountNames.cleaned(a.role)?.lowercase()) {
    "agent" -> stringResource(R.string.approvals_kind_agent)
    "desktop" -> stringResource(R.string.approvals_kind_desktop)
    else -> stringResource(R.string.approvals_kind_device)
}

/** A device request's title (the row's and the screen's). */
@Composable
@Suppress("CyclomaticComplexMethod")
internal fun deviceTitle(
    a: Approval.DeviceRequest,
    items: List<com.vettid.core.data.items.ItemSummary>,
    itemsLoaded: Boolean = true,
): String {
    val who = deviceSentenceStart(a)
    return when {
        a.isPairing -> a.deviceName?.let { AccountNames.isolateOrNull(it) }
            ?.let { stringResource(R.string.approvals_pair_title_named, it) } ?: stringResource(R.string.approvals_pair_title)
        a.isSession -> stringResource(if (a.fromFeed) R.string.approvals_session_title_feed else R.string.approvals_session_title, who)
        else -> when (val h = DeviceAsks.show(a, items, itemsLoaded)) {
            is HeldShow.Use -> stringResource(R.string.approvals_held_use_title, who, AccountNames.isolate(h.item))
            is HeldShow.Get -> stringResource(R.string.approvals_held_get_title, who, AccountNames.isolate(h.item))
            HeldShow.Catalog -> stringResource(R.string.approvals_held_catalog_title, who)
            is HeldShow.NoItem -> stringResource(
                if (h.use) R.string.approvals_held_use_title else R.string.approvals_held_get_title,
                who,
                stringResource(if (h.loading) R.string.approvals_loading else R.string.approvals_held_no_item),
            )
            is HeldShow.Later -> stringResource(
                R.string.approvals_held_later_title,
                who,
                h.item?.let { AccountNames.isolate(it) }
                    ?: stringResource(if (h.loading) R.string.approvals_loading else R.string.approvals_held_no_item),
            )
            is HeldShow.Run -> stringResource(R.string.approvals_run_title, who, AccountNames.isolate(h.item))
            is HeldShow.Proxy -> stringResource(
                R.string.approvals_proxy_title,
                who,
                AccountNames.isolate(h.item),
                ShownString.inline(h.proxy.host, stringResource(com.vettid.core.ui.R.string.core_ui_string_empty)),
                proxyLength(h.proxy.seconds),
            )
            is HeldShow.DesktopConnection -> stringResource(
                if (h.remove) R.string.approvals_desktop_remove_title else R.string.approvals_desktop_block_title,
                who,
                desktopTargetName(h.connection, h.connectedOn),
            )
            HeldShow.Desktop, HeldShow.Other, HeldShow.Gone -> stringResource(R.string.approvals_held_other_title, who)
        }
    }
}

/** A proxy's length (AA8): hours, minutes and seconds, as many as it has ("15 minutes", "1 minute 30 seconds", "1 hour"). */
@Composable
internal fun proxyLength(seconds: Int): String {
    val h = seconds / SECONDS_PER_HOUR
    val m = seconds % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
    val s = seconds % SECONDS_PER_MINUTE
    val parts = buildList {
        if (h > 0) add(pluralStringResource(R.plurals.approvals_duration_hours, h, h))
        if (m > 0) add(pluralStringResource(R.plurals.approvals_duration_minutes, m, m))
        if (s > 0 || isEmpty()) add(pluralStringResource(R.plurals.approvals_way_seconds, s, s))
    }
    return parts.joinToString(" ")
}

/** A device request's row line under the title: "Agent · for 1 hour · Waiting for 8 more minutes". */
@Composable
internal fun deviceSupporting(a: Approval.DeviceRequest, now: Instant): String {
    val kind = kindWord(a)
    // The length as the screen offers it (DeviceAsks.offered), so the row and the preselected choice agree; none for a
    // length the screen does not offer (above 24 hours).
    val offered = DeviceAsks.offered(a.seconds)
    val first = if (a.isSession && offered != null && !a.fromFeed) {
        stringResource(R.string.approvals_session_for, kind, durationText(offered))
    } else {
        kind
    }
    return listOfNotNull(first, waitingText(a.exp, now)).joinToString(" · ")
}

/** The screen of a device request: an access request, a held approval or a pairing known from its feed item. */
@Composable
@Suppress("CyclomaticComplexMethod", "LongMethod")
internal fun DeviceRequestScreen(
    a: Approval.DeviceRequest,
    state: ApprovalDetailUiState,
    actions: DecisionActions,
    modifier: Modifier = Modifier,
) {
    state.outcome?.let { o ->
        DeviceOutcomeScreen(a, o, actions, modifier)
        return
    }
    val now = rememberNow()
    val who = deviceSentenceStart(a)
    val held = state.heldShow
    val body: String? = when {
        a.isPairing -> stringResource(
            when {
                !state.pairingHeld -> R.string.approvals_pair_body
                state.pairingDesktop -> R.string.approvals_pair_compare_body_desktop
                else -> R.string.approvals_pair_compare_body
            },
        )
        a.isSession -> null
        else -> when (held) {
            is HeldShow.Use -> stringResource(R.string.approvals_held_use_body, AccountNames.isolate(held.field))
            is HeldShow.Get -> null
            HeldShow.Catalog -> stringResource(R.string.approvals_held_catalog_body)
            is HeldShow.NoItem -> stringResource(if (held.loading) R.string.approvals_loading else R.string.approvals_held_no_item_body)
            is HeldShow.Later -> stringResource(R.string.approvals_held_later_body)
            // Shown on AA8's own screen (AgentWayScreen).
            is HeldShow.Run, is HeldShow.Proxy -> null
            HeldShow.Desktop -> stringResource(R.string.approvals_held_desktop_body)
            is HeldShow.DesktopConnection -> stringResource(
                if (held.remove) R.string.approvals_desktop_remove_body else R.string.approvals_desktop_block_body,
                desktopTargetName(held.connection, held.connectedOn),
            )
            HeldShow.Gone -> stringResource(R.string.approvals_held_gone_body, who)
            HeldShow.Other, null -> stringResource(R.string.approvals_held_other_body)
        }
    }
    val pairing = a.isPairing
    FormScaffold(
        title = deviceTitle(if (pairing) a.copy(deviceName = state.pairingName ?: a.deviceName) else a, state.items, state.itemsLoaded),
        body = body,
        primaryLabel = when {
            pairing -> if (state.pairingHeld) stringResource(R.string.approvals_pair_compare) else null
            !state.canApprove -> null
            a.isSession -> stringResource(R.string.approvals_session_allow)
            else -> stringResource(R.string.approvals_approve)
        },
        onPrimary = if (pairing) actions.onOpenPairing else actions.onApprove,
        primaryEnabled = (pairing || state.canApprove) && !state.settling,
        busy = state.busy,
        secondaryLabel = when {
            // The pairing this phone can't check is rejected (owner decision 2026-11-03); the held one is compared.
            pairing -> if (state.pairingHeld) null else stringResource(R.string.approvals_pair_reject)
            else -> stringResource(R.string.approvals_deny)
        },
        onSecondary = actions.onDeny,
        tertiaryLabel = if (state.renewalUntil != null) stringResource(R.string.approvals_deny_end_access) else null,
        onTertiary = actions.onAskEndAccess,
        actionsEnabled = !state.settling,
        onBack = actions.onBack,
        modifier = modifier.testTag("approval_detail"),
    ) {
        // A service named in the title carries the label beside its name (ANDROID-PLAN 0.1.90), first under the title,
        // before the "Desktop" kind word, so it cannot be read as the desktop's.
        (held as? HeldShow.DesktopConnection)?.takeIf { it.service }?.let {
            DesktopServiceLine(it.connection, it.connectedOn)
            Spacer(Modifier.height(Spacing.m))
        }
        waitingText(a.exp, now)?.takeIf { !pairing }?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("device_waiting"))
            Spacer(Modifier.height(Spacing.m))
        }
        if (a.isSession) SessionFacts(a, who, state, actions)
        if (a.isHeld) {
            // The kind of device, so that an agent calling itself "Work desktop" still shows "Agent".
            Text(kindWord(a), style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("device_kind"))
            HeldFacts(held, who)
        }
        RenewalNotices(state, a, actions)
        state.error?.let {
            Spacer(Modifier.height(Spacing.m))
            Text(
                failureText(it, state.retryUntil, state.limit, state.errorCode),
                color = MaterialTheme.colorScheme.error,
                // A wait that counts down is not announced: it would be read out every second (as A28).
                modifier = Modifier.testTag("failure").let { m -> if (state.retryUntil == null) m.announced() else m },
            )
        }
    }
    if (state.confirmEnd) EndAccessDialog(a, actions)
}

@Composable
private fun SessionFacts(a: Approval.DeviceRequest, who: String, state: ApprovalDetailUiState, actions: DecisionActions) {
    Text(kindWord(a), style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("device_kind"))
    if (a.fromFeed) {
        Text(
            stringResource(R.string.approvals_session_length_unknown),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("length_unknown"),
        )
    }
    Spacer(Modifier.height(Spacing.l))
    if (!state.canApprove) {
        Text(stringResource(R.string.approvals_session_not_listed, who), style = MaterialTheme.typography.bodyLarge)
        return
    }
    Text(stringResource(R.string.approvals_session_allow_for, who), style = MaterialTheme.typography.bodyLarge)
    Column(Modifier.selectableGroup().testTag("session_choices")) {
        val requested = a.seconds?.takeIf { !a.fromFeed }
        DeviceAsks.choices(requested).forEach { secs ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = Spacing.touchTarget)
                    .selectable(selected = state.allowSeconds == secs, role = Role.RadioButton, onClick = { actions.onChooseSeconds(secs) })
                    .testTag("session_$secs"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = state.allowSeconds == secs, onClick = null)
                Text(durationText(secs), modifier = Modifier.padding(start = Spacing.m), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    if (AccountNames.cleaned(a.role)?.lowercase() == "agent") {
        Spacer(Modifier.height(Spacing.m))
        Text(stringResource(R.string.approvals_session_agent_note), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun HeldFacts(held: HeldShow?, who: String) {
    when (held) {
        is HeldShow.DesktopConnection -> {
            // The desktop's own words, labeled (0.1.146) and in their own box apart from the body (0.1.145), so they cannot
            // pass for the app's.
            held.note?.let { note ->
                Spacer(Modifier.height(Spacing.m))
                Text(
                    stringResource(R.string.approvals_desktop_note_from, who),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.testTag("desktop_note_label"),
                )
                Spacer(Modifier.height(Spacing.xs))
                Text(
                    // Cleaned with its lines kept (DeviceAsks), each line isolated.
                    AccountNames.isolateLines(note),
                    style = MaterialTheme.typography.bodyLarge,
                    // The tag first, so the node is the whole box with its border.
                    modifier = Modifier
                        .testTag("desktop_note")
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
                        .padding(Spacing.m),
                )
            }
        }
        is HeldShow.Use -> {
            Spacer(Modifier.height(Spacing.m))
            // In a box with its label and length, so that the agent's text cannot pass for one of the app's own lines.
            Column(
                Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
                    .padding(Spacing.m)
                    // One node: the label, the length and the agent's text are read together, as the agent's data (A6 audit A36).
                    .semantics(mergeDescendants = true) {}
                    .testTag("use_data_box"),
            ) {
                Label(stringResource(R.string.approvals_held_use_data))
                Text(
                    pluralStringResource(R.plurals.approvals_held_use_bytes, held.bytes, held.bytes),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.testTag("use_data_bytes"),
                )
                when (val d = held.data) {
                    is DataView.Text -> Text(
                        d.text,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.testTag("use_data_text"),
                    )
                    is DataView.Hex -> {
                        Text(stringResource(R.string.approvals_held_use_data_hex), style = MaterialTheme.typography.bodySmall)
                        Text(
                            d.hex,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("use_data_hex"),
                        )
                    }
                }
            }
        }
        is HeldShow.Get -> {
            val fields = held.fields?.joinToString(", ") { AccountNames.isolate(it) }
            Text(
                fields?.let { stringResource(R.string.approvals_held_get_fields, it) } ?: stringResource(R.string.approvals_held_get_all),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("get_fields"),
            )
            Spacer(Modifier.height(Spacing.m))
            // Always, with or without the `history` flag (since 0.42.0 every item.get is a reveal).
            Text(
                stringResource(R.string.approvals_held_get_history),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("get_history"),
            )
        }
        else -> Unit
    }
}

/** How a decision on a device request ended; [DeviceOutcome.NoLongerWaiting] is the entry going. */
@Composable
@Suppress("CyclomaticComplexMethod")
private fun DeviceOutcomeScreen(a: Approval.DeviceRequest, o: DeviceOutcome, actions: DecisionActions, modifier: Modifier) {
    FinishWhenLeft(actions.onFinish)
    LeaveAfterConfirmation(o.leavesByItself, actions.onFinish)
    val who = deviceSentenceInline(a)
    val text = when (o) {
        is DeviceOutcome.Allowed ->
            o.until?.let { stringResource(R.string.approvals_session_allowed, untilText(it)) }
                ?: stringResource(R.string.approvals_session_allowed_plain)
        DeviceOutcome.Denied -> stringResource(R.string.approvals_held_denied)
        DeviceOutcome.NoLongerWaiting -> stringResource(R.string.approvals_no_longer_waiting)
        DeviceOutcome.Referred -> stringResource(R.string.approvals_way_referred)
        is DeviceOutcome.Approved -> if (o.way != null) wayResult(o, who) else when (val r = o.result) {
            // The vault did not say whether it was done: not "Approved".
            null -> stringResource(R.string.approvals_held_no_result)
            "ok" -> stringResource(R.string.approvals_held_approved)
            // `not_found` as a result reads as any other code (owner a #18392); the error form is NoLongerWaiting.
            "forbidden" -> stringResource(R.string.approvals_held_forbidden, who)
            "session_required", "denied" -> stringResource(R.string.approvals_held_session_ended, who)
            "way_not_allowed" -> stringResource(R.string.approvals_held_way_not_allowed)
            else -> {
                val code = AccountNames.isolateOrNull(AccountNames.cleanedCapped(r, MAX_CODE)) ?: "?"
                stringResource(R.string.approvals_held_other_result, code)
            }
        }
    }
    FormScaffold(
        title = text,
        primaryLabel = stringResource(R.string.approvals_ok),
        onPrimary = actions.onFinish,
        onBack = actions.onFinish,
        modifier = modifier.testTag("device_outcome"),
    ) {
        if (o is DeviceOutcome.Approved && o.pinRecorded && o.item != null) {
            Text(
                stringResource(R.string.approvals_run_pin_recorded, AccountNames.isolate(o.item)),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("device_pin_recorded"),
            )
        }
    }
}

/**
 * A plain success is shown for [CONFIRMATION_MS], then the screen leaves ([onLeave]: the member's prior screen). The second runs
 * only while the screen is in front (resumed, no overlay or call screen, not under the daily check), so a result that lands
 * unseen waits to be seen. The delay is the accessibility timeout when the system sets one; with touch exploration (no timeout)
 * the screen does not leave by itself and OK stays. The title is announced by the screen's pane title. The button stays: a tap
 * leaves at once.
 */
@Composable
internal fun LeaveAfterConfirmation(leaves: Boolean, onLeave: () -> Unit) {
    val leave by androidx.compose.runtime.rememberUpdatedState(onLeave)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val overlay by ApprovalsDeciding.overlayCovers.collectAsState()
    val inFront = !overlay && state.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
        !com.vettid.core.ui.components.LocalCheckCovered.current && !com.vettid.core.ui.components.LocalCheckComing.current &&
        !com.vettid.core.ui.components.LocalCallScreenShown.current
    val accessibility = androidx.compose.ui.platform.LocalAccessibilityManager.current
    val delayMs = accessibility?.calculateRecommendedTimeoutMillis(
        CONFIRMATION_MS, containsIcons = false, containsText = true, containsControls = true,
    ) ?: CONFIRMATION_MS
    LaunchedEffect(leaves, inFront, delayMs) {
        if (leaves && inFront && delayMs != Long.MAX_VALUE) {
            kotlinx.coroutines.delay(delayMs)
            leave()
        }
    }
}

private const val MAX_CODE = 64

/** AA8 "Refused or expired": a run's or a proxy's answer; the codes AA5 has keep its texts. */
@Composable
private fun wayResult(o: DeviceOutcome.Approved, who: String): String {
    val run = o.way == AgentWay.RUN
    return when (val r = o.result) {
        null -> stringResource(R.string.approvals_held_no_result)
        "ok" -> stringResource(R.string.approvals_way_approved)
        "not_found" -> stringResource(if (run) R.string.approvals_run_not_found else R.string.approvals_proxy_not_found)
        "forbidden" -> stringResource(R.string.approvals_way_forbidden, who)
        "program_not_allowed" -> stringResource(R.string.approvals_run_program_not_allowed)
        "env_not_allowed" -> stringResource(R.string.approvals_run_env_not_allowed)
        "cwd_not_allowed" -> stringResource(R.string.approvals_run_cwd_not_allowed)
        "session_required", "denied" -> stringResource(R.string.approvals_held_session_ended, who)
        "way_not_allowed" -> stringResource(R.string.approvals_held_way_not_allowed)
        else -> stringResource(
            R.string.approvals_held_other_result,
            AccountNames.isolateOrNull(AccountNames.cleanedCapped(r, MAX_CODE)) ?: "?",
        )
    }
}

/** The time of day when [until] is on the same day as [now] in [zone], else the date and time (as `DevicesText.access`). */
internal fun untilText(until: Instant, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val sameDay = until.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()
    return if (sameDay) Times.time(until, zone) else Times.full(until, zone)
}

/**
 * The connection a desktop's block or removal names, isolated, with (0.1.146) "(connected <date>)" after it when [connectedOn]
 * is set (a namesake is listed): the date in the phone's medium format, with its year.
 */
@Composable
internal fun desktopTargetName(name: String, connectedOn: java.time.LocalDate?): String {
    val shown = AccountNames.isolate(name)
    if (connectedOn == null) return shown
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val format = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
    val date = format.withLocale(locale).format(connectedOn)
    return stringResource(R.string.approvals_desktop_namesake, shown, date)
}

/** (0.1.145) A service a desktop's block or removal names: its name (and any date) with the "Service" label after it. */
@Composable
internal fun DesktopServiceLine(name: String, connectedOn: java.time.LocalDate? = null, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Row(
        modifier.testTag("desktop_service"),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(desktopTargetName(name, connectedOn), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(Spacing.s))
        com.vettid.core.ui.components.ServiceTag()
    }
}
