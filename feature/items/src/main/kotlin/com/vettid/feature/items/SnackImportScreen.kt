package com.vettid.feature.items

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.vettid.core.data.items.SnackLinks
import com.vettid.core.data.vault.messageRes
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.HoldsInput
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.QrScanner
import com.vettid.core.ui.components.SecureWindow
import com.vettid.core.ui.components.WipesOnCover
import com.vettid.core.ui.components.rememberCameraPermission
import com.vettid.core.ui.theme.Spacing
import com.vettid.core.ui.theme.VettIdShape

/** What the scan-to-add screen can ask for. */
data class SnackActions(
    val onBack: () -> Unit = {},
    val onScanned: (String) -> Unit = {},
    val onGet: () -> Unit = {},
    val onAdd: () -> Unit = {},
    val onDontAdd: () -> Unit = {},
    /** The daily owner check covers the shell: the values go (the zeroize rule). */
    val onCovered: () -> Unit = {},
    /** The screen is composed (true) or left the composition other than for a rotation (false). */
    val onShown: (Boolean) -> Unit = {},
)

/**
 * Scan to add items (GC #22684). The whole flow is `FLAG_SECURE` ([SecureWindow]): the preview names items whose
 * values are secret, and the values themselves are never drawn.
 */
@Composable
fun SnackImportScreen(
    step: SnackStep,
    actions: SnackActions,
    modifier: Modifier = Modifier,
    camera: @Composable (Modifier) -> Unit = { m -> QrScanner(onText = actions.onScanned, modifier = m) },
) {
    SecureWindow()
    HoldsInput(step.holdsInput)
    WipesOnCover(actions.onCovered)
    val activity = androidx.activity.compose.LocalActivity.current
    val onShown by androidx.compose.runtime.rememberUpdatedState(actions.onShown)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onShown(true)
        onDispose { if (activity?.isChangingConfigurations != true) onShown(false) }
    }
    // While a claim or a create is under way, Back waits for it: leaving would end it midway with the code spent.
    BackHandler(enabled = step.busy) {}
    val leave = {
        actions.onDontAdd()
        actions.onBack()
    }
    when (step) {
        is SnackStep.Scanning -> Scanner(step, leave, camera, modifier)
        SnackStep.Confirm, SnackStep.Fetching -> FormScaffold(
            title = stringResource(R.string.items_snack_confirm_title, SnackLinks.HOST),
            body = stringResource(R.string.items_snack_confirm_once),
            primaryLabel = stringResource(R.string.items_snack_get),
            onPrimary = actions.onGet,
            busy = step == SnackStep.Fetching,
            secondaryLabel = stringResource(R.string.items_cancel),
            onSecondary = leave,
            actionsEnabled = step == SnackStep.Confirm,
            onBack = leave.takeIf { step == SnackStep.Confirm },
            modifier = modifier.testTag("items_snack_confirm"),
        ) {}
        is SnackStep.Preview, SnackStep.Adding -> Preview(step as? SnackStep.Preview, leave, actions, modifier)
        is SnackStep.Done -> FormScaffold(
            title = pluralStringResource(R.plurals.items_snack_added, step.added, step.added),
            // The values went before the rest could be added: said so (owner-approved). Never an app-wide failure text
            // here: the owner-check one says what was entered is kept, which is false.
            body = if (step.incomplete) stringResource(R.string.items_snack_rest_not_added) else null,
            primaryLabel = stringResource(R.string.items_snack_done),
            onPrimary = actions.onBack,
            onBack = actions.onBack,
            modifier = modifier.testTag("items_snack_done"),
        ) {}
        is SnackStep.Failed -> FormScaffold(
            title = stringResource(
                when (step.problem) {
                    SnackProblem.SPENT -> R.string.items_snack_spent
                    SnackProblem.REFUSED -> R.string.items_snack_refused
                    SnackProblem.NETWORK -> com.vettid.core.data.vault.FailureKind.NETWORK.messageRes()
                },
            ),
            primaryLabel = stringResource(R.string.items_snack_done),
            onPrimary = actions.onBack,
            onBack = actions.onBack,
            modifier = modifier.testTag("items_snack_failed"),
        ) {}
    }
}

@Composable
private fun Scanner(step: SnackStep.Scanning, leave: () -> Unit, camera: @Composable (Modifier) -> Unit, modifier: Modifier) {
    val permission = rememberCameraPermission()
    FormScaffold(
        title = stringResource(R.string.items_snack_scan),
        primaryLabel = if (permission.granted) null else stringResource(R.string.items_snack_allow_camera),
        onPrimary = permission.request,
        onBack = leave,
        modifier = modifier.testTag("items_snack_scan"),
    ) {
        if (permission.granted) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(SCANNER_HEIGHT.dp)
                    .border(2.dp, MaterialTheme.colorScheme.primary, VettIdShape.card)
                    .padding(2.dp)
                    .clip(VettIdShape.card),
            ) { camera(Modifier.fillMaxSize()) }
        } else {
            NoticeCard(
                kind = NoticeKind.INFO,
                title = stringResource(R.string.items_snack_camera_title),
                body = stringResource(R.string.items_snack_camera_body),
            )
        }
        if (step.notAllowed) {
            Text(
                stringResource(R.string.items_snack_not_allowed, SnackLinks.HOST),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(top = Spacing.m)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("items_snack_not_allowed"),
            )
        }
    }
}

@Composable
private fun Preview(step: SnackStep.Preview?, leave: () -> Unit, actions: SnackActions, modifier: Modifier) {
    val items = step?.items
    FormScaffold(
        title = stringResource(R.string.items_snack_preview_title),
        body = stringResource(R.string.items_snack_preview_body),
        primaryLabel = stringResource(R.string.items_snack_add),
        onPrimary = actions.onAdd,
        busy = items == null,
        secondaryLabel = stringResource(R.string.items_snack_dont_add),
        onSecondary = leave,
        actionsEnabled = items != null,
        onBack = leave.takeIf { items != null },
        modifier = modifier.testTag("items_snack_preview"),
    ) {
        // A create that failed: what is already in, then why, above the items not added yet (Add to vault tries them again).
        step?.takeIf { it.failure != null && it.added > 0 }?.let {
            Text(
                pluralStringResource(R.plurals.items_snack_added, it.added, it.added),
                modifier = Modifier.padding(bottom = Spacing.s).testTag("items_snack_added_so_far"),
            )
        }
        step?.failure?.let {
            Text(
                stringResource(it.messageRes()),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(bottom = Spacing.m)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("items_snack_add_failed"),
            )
        }
        items.orEmpty().forEach { item ->
            Column(Modifier.padding(vertical = Spacing.s)) {
                Text(item.name, style = MaterialTheme.typography.titleMedium)
                if (item.tags.isNotEmpty()) {
                    Text(item.tags.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                }
                item.labels.forEach {
                    Text(stringResource(R.string.items_snack_preview_field, it), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

private const val SCANNER_HEIGHT = 320
