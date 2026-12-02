package com.vettid.feature.wallet

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.vettid.core.ui.components.ConfirmDialog

/**
 * (Owner b, GC #20067) "Discard this payment?" for a typed, unsigned payment, before a way out of Send drops it: Back on Send
 * ([SendScreen]) and the shell's ways out (the drawer, a notification, the approvals indicator). [onDiscard] leaves (and the
 * payment goes with Send); Cancel stays.
 */
@Composable
fun SendLeaveQuestion(onDiscard: () -> Unit, onCancel: () -> Unit) {
    ConfirmDialog(
        title = stringResource(R.string.wallet_send_discard_title),
        text = stringResource(R.string.wallet_send_discard_draft_body),
        confirmLabel = stringResource(R.string.wallet_send_discard),
        onConfirm = onDiscard,
        onDismiss = onCancel,
        destructive = true,
        modifier = Modifier.testTag("wallet_send_leave_confirm"),
    )
}
