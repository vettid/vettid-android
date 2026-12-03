package com.vettid.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vettid.core.ui.components.InputGuard

/**
 * (#19922) The shell's input guard and whether the daily check covers it, for a window the root draws outside the shell (the
 * "Finish the move" dialog): it takes the guard into its window (its PIN is held input, wiped as the check covers) and is not
 * drawn while the check covers. Set by the shell while it is composed; with no shell (the move's own lock and unlock) there
 * is no guard and no cover. One activity, main thread only.
 */
internal object ShellCover {
    var guard: InputGuard? by mutableStateOf(null)
    var covered: Boolean by mutableStateOf(false)

    fun clear() {
        guard = null
        covered = false
    }
}

/** Whether the "Finish the move" dialog is drawn: asked for, the move to finish showing, and the daily check not covering. */
internal fun finishMoveDialogShown(open: Boolean, show: Boolean, covered: Boolean): Boolean = open && show && !covered
