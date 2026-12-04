package com.vettid.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** (#19922) The root's holder of the shell's guard. */
class ShellCoverTest {
    @Test
    fun theGuardStopsCoveringWhenTheLastShellLeaves() {
        val c = ShellCover()
        c.shellIn()
        c.guard.cover()
        c.shellIn()
        // Two shells for a moment (a transition): the old one leaving keeps the new one's cover.
        c.shellOut()
        assertTrue(c.guard.covering)
        c.shellOut()
        assertFalse(c.guard.covering)
        // One more leave than came in changes nothing.
        c.shellOut()
        c.shellIn()
        c.guard.cover()
        c.shellOut()
        assertFalse(c.guard.covering)
    }

    /** The root draws the dialog through [FinishMoveDialog], with the holder it hands the shell. */
    @Test
    fun theRootAndTheShellShareTheHolder() {
        val root = java.io.File("src/main/kotlin/com/vettid/app/ui/VettIdApp.kt").readLines().map { it.trim() }
        val shell = java.io.File("src/main/kotlin/com/vettid/app/ui/AppShell.kt").readLines().map { it.trim() }
        assertTrue("val shellCover = remember { ShellCover() }" in root)
        assertTrue(root.count { it == "shellCover = shellCover," } == 2)
        assertTrue(root.any { it.startsWith("FinishMoveDialog(shellCover, finishMoveOpen && showFinishMove,") })
        assertTrue("val inputGuard = shellCover.guard" in shell)
        // (#492 pair) The check waits while a finish runs, and the app lock takes the PIN, outside its gate.
        assertTrue(shell.any { it.startsWith("val cover = rememberOwnerCheckMode(") && it.endsWith("heldOff = shellCover.finishing)") })
        assertTrue("FinishPinGoesAtTheAppLock(lock, finishVm)" in root)
        // One view model, the root's, for the dialog and the app lock's wipe.
        assertEquals(1, root.count { it == "val finishVm: FinishMoveViewModel = hiltViewModel()" })
        assertTrue("finishVm = finishVm," in root)
        assertTrue("shellCover.shellIn()" in shell && "onDispose { shellCover.shellOut() }" in shell)
    }
}
