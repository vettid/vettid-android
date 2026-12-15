package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A drop whose end comes after Back's bound (the unknown state), the screen's startup read against later drops and
 * confirmations, and the guards of Back's wait for a drop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInLateDropTest : TransferInWaitingFixture() {
    /** (#511 review, codex) Back's bound passed, then the drop's save fails: the unknown state says the device stopped. */
    @Test
    fun aLateFailedSaveAfterBacksBoundTellsTheStoppedDevice() = runTest {
        val vm = connecting()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertEquals(CancelNotice.UNKNOWN, vm.uiState.value.cancelNotice)
        vault.transferDeviceStopped = true
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals("a late stopped device was not told", CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
        assertTrue(vm.uiState.value.cancelStopped)
    }

    /** (#511 review, codex) Back's bound passed, then the drop goes while the transfer was paired: it is waited for. */
    @Test
    fun aLateDropThatWentWhilePairedComesBackWithItsWait() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonKeepsPaired = true
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertTrue(vm.uiState.value.cancelUnknown)
        vault.calls.clear()
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse("still not known", vm.uiState.value.cancelUnknown)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue("a paired transfer is not waited for", "awaitTransferIn" in vault.calls)
    }

    /** The retry's dialog (the unknown state's Cancel) is open: the first drop's late end does not change the screen under it. */
    @Test
    fun aLateDropEndWaitsWhileTheRetryDialogIsOpen() = runTest {
        val vm = connecting()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        vm.cancel() // the unknown state's Cancel: its confirmation
        assertTrue(vm.uiState.value.confirmCancel)
        vault.transferDeviceStopped = true
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse("a late drop end changed the screen under the retry's dialog", vm.uiState.value.cancelStopped)
        assertTrue(vm.uiState.value.confirmCancel)
    }

    /** (N2, N18) The startup read, then a drop alone (no confirmation): the read brings nothing back, and Back works after it. */
    @Test
    fun aStartupReadFromBeforeADropRevivesNothing() = runTest {
        val first = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        val vm = waitingFor(120)
        advanceTimeBy(100)
        val listed = vault.waitingTransfer
        vm.cancel() // dropped from the first step
        advanceTimeBy(100)
        vault.waitingTransfer = listed // as the startup read saw it
        vault.calls.clear()
        first.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertFalse("a dropped transfer was waited for", "awaitTransferIn" in vault.calls)
        assertFalse("the stale read left the screen reading", vm.uiState.value.reading)
        vm.scan()
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back was held after a stale startup read", TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** (N3, N18) The startup read, then a new start alone: the read takes nothing over, and Back works after it. */
    @Test
    fun aStartupReadFromBeforeANewStartTakesNothingOver() = runTest {
        val first = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.again() // a new start of the steps: the scan step
        first.complete(Unit)
        advanceTimeBy(100)
        assertEquals("a stale startup read took the new start over", TransferInStep.SCAN, vm.uiState.value.step)
        assertFalse("the stale read left the screen reading", vm.uiState.value.reading)
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back was held after a stale startup read", TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** (N7) Back's wait is for the drop it saw: a newer drop meanwhile owns the screen when the bound passes. */
    @Test
    fun backsBoundSaysNothingAfterANewerDrop() = runTest {
        val vm = connecting()
        vault.abandonGate = CompletableDeferred() // never ends
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(100)
        vm.scan()
        vm.cancel() // a newer drop
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertFalse("an older drop's bound spoke over a newer one", vm.uiState.value.cancelUnknown)
    }

    /** (N11) Back's bound passes while a code check is busy: the check says its own, no unknown state over it. */
    @Test
    fun backsBoundKeepsABusyChecksScreen() = runTest {
        val vm = connecting()
        vault.abandonGate = CompletableDeferred() // never ends
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        vm.scan()
        vault.openCodeGate = CompletableDeferred()
        vm.scanned(expiredOther) // a check, held busy
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertFalse("the unknown state took a busy check's screen", vm.uiState.value.cancelUnknown)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
    }

    /** (N15) Left, the stopped session ends: a later stopped device is told again. */
    @Test
    fun aLaterStoppedDeviceIsToldAgain() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferDeviceStopped = true
        vm.paste()
        vm.setInput("not a transfer code")
        vm.submitInput()
        assertTrue(vm.uiState.value.cancelStopped)
        assertTrue(vm.back()) // left: the session ends (the fake's end clears the stop)
        advanceTimeBy(100)
        vault.transferDeviceStopped = true // stopped again, a new session
        vm.paste()
        vm.setInput("not a transfer code")
        vm.submitInput()
        assertTrue("a new stopped session was not told", vm.uiState.value.cancelStopped)
    }
}
