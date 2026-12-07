package com.vettid.core.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.DatePickerColors
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/*
 * Drop-in versions of Material's dialogs, sheet and dropdown menu that are not composed while the daily owner check covers the shell
 * ([LocalCheckCovered]): a dialog is its own window, above the check. Every screen under the shell imports these, not
 * Material's; a dialog's state must therefore live in the view model (or `rememberSaveable` above the call), which is
 * where it already is. Each dialog and sheet reports to the shell's guard while its window opens ([rememberWindowReport]), so that
 * the check does not decide over a window whose fields have not reported yet.
 */

@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    properties: DialogProperties = DialogProperties(),
    /** The body scrolls (A6 audit A14). False for a body that scrolls by itself (a `LazyColumn`): a scroll around it throws. */
    scrollBody: Boolean = true,
) {
    if (LocalCheckCovered.current) return
    val report = rememberWindowReport()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            WindowShown(report)
            confirmButton()
        },
        modifier = modifier,
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        // The body scrolls (A6 audit A14, A41): a long body at 200% font must not push the buttons off the screen.
        text = if (scrollBody) text?.let { body -> { Box(Modifier.verticalScroll(rememberScrollState())) { body() } } } else text,
        shape = shape,
        containerColor = containerColor,
        properties = properties,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalCheckCovered.current) return
    val report = rememberWindowReport()
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        containerColor = containerColor,
        content = {
            WindowShown(report)
            content()
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DatePickerDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    colors: DatePickerColors = DatePickerDefaults.colors(),
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalCheckCovered.current) return
    val report = rememberWindowReport()
    androidx.compose.material3.DatePickerDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            WindowShown(report)
            confirmButton()
        },
        modifier = modifier,
        dismissButton = dismissButton,
        colors = colors,
        content = content,
    )
}

@Composable
fun DropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalCheckCovered.current) return
    androidx.compose.material3.DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        content = content,
    )
}

/**
 * (#19922) A dialog the app's root draws outside the shell (the "Finish the move" dialog) that still follows the shell's daily
 * check (VAULT-MESSAGING §3.6.5): its window takes the shell's [guard] (its fields report their input and register their
 * wipe), reports while it opens as the shell's own windows do, and is not composed while the guard covers. [guard] is made by
 * the root and handed to the shell, so it is there from the first frame of both; with no shell composed it never covers.
 */
@Composable
fun GuardedRootDialog(
    guard: InputGuard,
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) {
    if (guard.covering) return
    androidx.compose.runtime.CompositionLocalProvider(LocalInputGuard provides guard) {
        val report = rememberWindowReport()
        androidx.compose.ui.window.Dialog(onDismissRequest = onDismissRequest, properties = properties) {
            content()
            // After the content: its fields have reported their input and registered their wipe when the window says it is shown.
            WindowShown(report)
        }
    }
}
