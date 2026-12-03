package com.vettid.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** (#19922) The "Finish the move" dialog, drawn at the root, follows the shell's guard and the daily check's cover. */
class ShellCoverTest {
    @Test
    fun theDialogIsNotDrawnWhileTheCheckCovers() {
        assertTrue(finishMoveDialogShown(open = true, show = true, covered = false))
        assertFalse(finishMoveDialogShown(open = true, show = true, covered = true))
        assertFalse(finishMoveDialogShown(open = false, show = true, covered = false))
        assertFalse(finishMoveDialogShown(open = true, show = false, covered = false))
    }

    @Test
    fun clearLeavesNoGuardAndNoCover() {
        ShellCover.guard = com.vettid.core.ui.components.InputGuard()
        ShellCover.covered = true
        ShellCover.clear()
        assertNull(ShellCover.guard)
        assertFalse(ShellCover.covered)
    }

    /** The wiring: the shell publishes its guard and cover; the root's dialog takes the guard, hides and blanks its PIN. */
    @Test
    fun theShellAndTheRootAreWired() {
        val shell = java.io.File("src/main/kotlin/com/vettid/app/ui/AppShell.kt").readLines().map { it.trim() }
        val root = java.io.File("src/main/kotlin/com/vettid/app/ui/VettIdApp.kt").readLines().map { it.trim() }
        val published = listOf(
            "ShellCover.guard = inputGuard",
            "ShellCover.covered = covered",
            "DisposableEffect(Unit) { onDispose { ShellCover.clear() } }",
        )
        for (line in published) {
            assertTrue(line, line in shell)
        }
        for (line in listOf(
            "val covered = ShellCover.covered",
            "LaunchedEffect(covered) { if (covered) finishVm.setPin(\"\") }",
            "if (finishMoveDialogShown(finishMoveOpen, showFinishMove, covered)) {",
        )) {
            assertTrue(line, line in root)
        }
        assertTrue(root.any { "LocalInputGuard provides ShellCover.guard" in it })
    }
}
