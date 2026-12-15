package com.vettid.feature.onboarding

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A drop whose end comes after Back's bound (the unknown state), while the retry's "Cancel the move?" is open or after
 * its "Not now"; and the late ends the earlier round left untested.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInNotNowTest : TransferInWaitingFixture() {
    /** Waiting for a transfer, Cancel's drop held; Back's bound passes: the unknown state. The drop's gate is returned. */
    private fun TestScope.timedOutDrop(paired: Boolean): Pair<TransferInViewModel, CompletableDeferred<Unit>> {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonKeepsPaired = paired
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertTrue(vm.uiState.value.cancelUnknown)
        return vm to abandon
    }

    /**
     * (#511 review, codex) The retry's dialog is open when the timed-out drop ends with the transfer paired meanwhile; "Not
     * now" then settles it: the transfer comes back with its approval wait, said refused.
     */
    @Test
    fun notNowSettlesALateEndThatCameWhileTheDialogWasOpen() = runTest {
        val (vm, abandon) = timedOutDrop(paired = true)
        vm.cancel() // the unknown state's Cancel: its confirmation
        assertTrue(vm.uiState.value.confirmCancel)
        vault.calls.clear()
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the dialog's screen changed under it", vm.uiState.value.confirmCancel)
        vm.dismissCancel()
        advanceTimeBy(100)
        assertFalse("still not known after Not now", vm.uiState.value.cancelUnknown)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
        assertTrue("a paired transfer is not waited for", "awaitTransferIn" in vault.calls)
    }

    /** "Not now" before the timed-out drop ends: its end, later, still settles the unknown state. */
    @Test
    fun aLateEndAfterNotNowStillSettles() = runTest {
        val (vm, abandon) = timedOutDrop(paired = true)
        vm.cancel()
        vm.dismissCancel()
        advanceTimeBy(100)
        vault.calls.clear()
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals("(L7) a late restore is said refused", CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
        assertTrue("awaitTransferIn" in vault.calls)
    }

    /** A confirmed retry wins: the end kept while its dialog was open is dropped, and no "Not now" brings it back. */
    @Test
    fun aConfirmedRetryDropsTheKeptEnd() = runTest {
        val (vm, abandon) = timedOutDrop(paired = true)
        vm.cancel()
        abandon.complete(Unit)
        advanceTimeBy(100)
        vault.abandonGate = CompletableDeferred() // the retry's own abandon, held
        vm.confirmCancel()
        advanceTimeBy(100)
        vault.calls.clear()
        vm.dismissCancel() // nothing open: does nothing
        advanceTimeBy(100)
        assertFalse("the first drop's kept end came back after a retry", "awaitTransferIn" in vault.calls)
    }

    /** (L5) A late drop that took: the first step, nothing unknown. */
    @Test
    fun aLateDropThatTookGoesToTheFirstStep() = runTest {
        val (vm, abandon) = timedOutDrop(paired = false)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertNull(vm.uiState.value.cancelNotice)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** (Opus Info) A late drop that did not go, with nothing listed (read): the first step, as one that took. */
    @Test
    fun aLateDropThatDidNotGoWithNothingListedGoesToTheFirstStep() = runTest {
        val (vm, abandon) = timedOutDrop(paired = false)
        vault.abandonFailure = com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.OTHER, "x")
        vault.waitingTransfer = null
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** (L6) The bound passed while a code check was busy (no unknown state): the late end says nothing over it. */
    @Test
    fun aLateEndAfterABusyChecksBoundShowsNothing() = runTest {
        val vm = connecting()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        vm.scan()
        vault.openCodeGate = CompletableDeferred()
        vm.scanned(expiredOther) // a check, held busy
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        vault.transferDeviceStopped = true
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertFalse("a late end spoke over a busy check", vm.uiState.value.cancelStopped)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
    }
}
