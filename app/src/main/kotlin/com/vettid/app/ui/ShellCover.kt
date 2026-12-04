package com.vettid.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.DialogProperties
import com.vettid.core.ui.components.GuardedRootDialog
import com.vettid.core.ui.components.InputGuard
import com.vettid.feature.onboarding.FinishMovePane
import com.vettid.feature.onboarding.FinishMoveUiState
import com.vettid.feature.onboarding.FinishMoveViewModel

/**
 * (#19922) The shell's input guard, made by the app's root and handed to the shell, so that a window the root draws outside
 * the shell (the "Finish the move" dialog, [FinishMoveDialog]) has it from its first frame, before the shell exists. When the
 * last shell leaves (the vault locked, the app lock, the move's own lock and unlock) the guard stops covering: with no shell
 * there is no check, and the dialog is drawn again.
 */
@Stable
class ShellCover {
    val guard = InputGuard()
    private var shells = 0

    /**
     * (#492 pair, the lead's ruling) A "Finish the move" is running: the daily check waits until it ends, on any screen (the
     * finish is short and bounded by its own timeout, and the vault still enforces the check).
     */
    var finishing: Boolean by mutableStateOf(false)

    fun shellIn() {
        shells += 1
    }

    fun shellOut() {
        shells = (shells - 1).coerceAtLeast(0)
        if (shells == 0) guard.uncover()
    }
}

/**
 * The "Finish the move" dialog, drawn at the root (it stays open through the lock and unlock it sends, while no shell is
 * composed). (#19922, VAULT-MESSAGING §3.6.5) It follows the shell's guard: its PIN is input the daily check waits for, it is
 * blanked as the check covers (the field's own wipe) and whenever the dialog closes, and the dialog is not drawn while the
 * check covers.
 * Never dismissed while busy.
 */
@Composable
internal fun FinishMoveDialog(
    shellCover: ShellCover,
    shown: Boolean,
    state: FinishMoveUiState,
    vm: FinishMoveViewModel,
    onClose: () -> Unit,
) {
    // While shown, the PIN field's own wipe runs as the check covers (it registers with the guard GuardedRootDialog hands it).
    // (#492 pair) Taken out of the composition (the app lock drops the whole content, with `shown` still true): the PIN goes too,
    // and so does a digit typed between the check's cover and the dialog leaving.
    DisposableEffect(vm) {
        onDispose {
            vm.wipePin()
            shellCover.finishing = false
        }
    }
    SideEffect { shellCover.finishing = shown && state.busy }
    // (#492 pair) Closed however it closes ("Later", a dismissal, the vault's lock, the app lock): the PIN goes with it, and the
    // dialog never comes back prefilled. A finish running keeps the dialog shown, and holds its PIN in hand already.
    LaunchedEffect(shown) { if (!shown) vm.wipePin() }
    if (!shown) return
    val busy = state.busy
    GuardedRootDialog(
        shellCover.guard,
        onDismissRequest = { if (!busy) onClose() },
        properties = DialogProperties(dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
    ) {
        Surface(shape = MaterialTheme.shapes.large) {
            FinishMovePane(state, vm, onDone = { if (!busy) onClose() })
        }
    }
}
