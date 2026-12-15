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

    /**
     * A confirmed retry that ended before the first drop did: the first drop's later end (paired meanwhile) is not the
     * screen's any more, and brings no wait back.
     */
    @Test
    fun aRetryConfirmedBeforeTheLateEndWins() = runTest {
        val (vm, first) = timedOutDrop(paired = false)
        vm.cancel()
        val retry = CompletableDeferred<Unit>()
        vault.abandonGate = retry
        vault.abandonFailure = com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.OTHER, "x")
        vm.confirmCancel()
        retry.complete(Unit)
        advanceTimeBy(100)
        val before = vm.uiState.value
        vault.abandonFailure = null
        vault.abandonKeepsPaired = true
        vault.calls.clear()
        first.complete(Unit)
        advanceTimeBy(100)
        assertFalse("the first drop's end came back after a confirmed retry", "awaitTransferIn" in vault.calls)
        assertEquals(before.step, vm.uiState.value.step)
        assertEquals(before.cancelUnknown, vm.uiState.value.cancelUnknown)
        assertEquals(before.cancelNotice, vm.uiState.value.cancelNotice)
    }

    /**
     * A confirmed retry that ended still unknown (it went, but its reads failed): the first drop's later end is not the
     * screen's, even though the unknown state is up again.
     */
    @Test
    fun aRetryThatEndedUnknownKeepsItsStateOverTheFirstDropsEnd() = runTest {
        val (vm, first) = timedOutDrop(paired = false)
        vm.cancel()
        val retry = CompletableDeferred<Unit>()
        vault.abandonGate = retry
        vault.waitingFailure = com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.NETWORK, "net")
        vm.confirmCancel()
        retry.complete(Unit)
        advanceTimeBy(100)
        assertTrue("setup: the retry did not end unknown", vm.uiState.value.cancelUnknown)
        vault.waitingFailure = null
        first.complete(Unit) // it went: nothing listed (TOOK), which would leave the unknown state
        advanceTimeBy(100)
        assertTrue("the first drop's end overrode the retry's unknown state", vm.uiState.value.cancelUnknown)
    }

    /** (L5) A late drop that took: the first step, nothing unknown, and Back reads nothing more (no way back to keep). */
    @Test
    fun aLateDropThatTookGoesToTheFirstStep() = runTest {
        val (vm, abandon) = timedOutDrop(paired = false)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertNull(vm.uiState.value.cancelNotice)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        val read = CompletableDeferred(Unit) // taken by a read, if Back makes one
        vault.waitingGates.addLast(read)
        vm.scan()
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back read again after a late drop that took", 1, vault.waitingGates.size)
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

    /**
     * A late drop that did not go, with nothing listed, stays unknown when that is not known: the read failed, or the
     * drop's save failed (a stopped device's own case, #491).
     */
    @Test
    fun aLateDropThatDidNotGoStaysUnknownWhenNotKnown() = runTest {
        for (case in listOf("read failed", "save failed")) {
            val (vm, abandon) = timedOutDrop(paired = false)
            vault.abandonFailure = if (case == "save failed") {
                IllegalStateException("the drop's save failed") // (#491 pair) not a VaultFailure: UNSAVED
            } else {
                com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.OTHER, "x")
            }
            vault.abandonFailureDrops = case == "save failed"
            if (case == "read failed") {
                vault.waitingTransfer = null
                vault.waitingFailure = com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.NETWORK, "net")
            }
            abandon.complete(Unit)
            advanceTimeBy(100)
            assertTrue("$case: the unknown state went", vm.uiState.value.cancelUnknown)
            vault.waitingFailure = null
            if (case == "read failed") {
                // Not known whether a transfer waits: Back's way is kept, so Back from the scan step reads again.
                val read = CompletableDeferred(Unit)
                vault.waitingGates.addLast(read)
                vm.scan()
                assertTrue(vm.back())
                advanceTimeBy(100)
                assertTrue("Back did not read again after a late drop whose read failed", vault.waitingGates.isEmpty())
            }
            vault.abandonFailure = null
            vault.abandonFailureDrops = false
        }
    }

    /**
     * (#513 review, codex) The timed-out drop's end reads as cancelled (it went, nothing listed) while the move had
     * completed meanwhile (a paired transfer's abandon answers as done; completion clears the record): "Not now" leads to
     * the move's end, not the first step. The genuine cancellation is [aLateDropThatTookGoesToTheFirstStep].
     */
    @Test
    fun aLateEndOnAFinishedMoveLeadsToItsEnd() = runTest {
        vault.phoneSecret = true // the move's end keeps it (the mutant that drops it fails here)
        val (vm, abandon) = timedOutDrop(paired = false)
        vm.cancel()
        vault.phaseAfterRefresh = com.vettid.core.data.vault.AppPhase.Setup(com.vettid.core.data.vault.SetupStage.FINISHING)
        abandon.complete(Unit)
        advanceTimeBy(100)
        vm.dismissCancel()
        advanceTimeBy(100)
        assertEquals("a finished move was shown as cancelled", TransferInStep.DONE, vm.uiState.value.step)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertTrue("the move's end lost the phone secret", vm.uiState.value.phoneSecret)
    }

    /**
     * The completed-move check of a late cancel answers after the member opened the retry's dialog and tapped "Not now":
     * a dismissal is no confirmed cancel, so the answer still settles the unknown state (the move's end).
     */
    @Test
    fun aDismissalDuringTheFinishedMoveCheckKeepsItsAnswer() = runTest {
        val (vm, abandon) = timedOutDrop(paired = false)
        val refresh = CompletableDeferred<Unit>()
        vault.refreshGate = refresh
        vault.phaseAfterRefresh = com.vettid.core.data.vault.AppPhase.Setup(com.vettid.core.data.vault.SetupStage.FINISHING)
        abandon.complete(Unit) // it went, nothing listed: the check of a completed move starts and is held
        advanceTimeBy(100)
        repeat(2) { // once and twice
            vm.cancel()
            vm.dismissCancel()
            advanceTimeBy(100)
        }
        refresh.complete(Unit)
        advanceTimeBy(100)
        assertEquals("a dismissal threw the check's answer away", TransferInStep.DONE, vm.uiState.value.step)
        assertFalse(vm.uiState.value.cancelUnknown)
    }

    /**
     * The retry's dialog is open when the completed-move check answers: the screen does not move under it; "Not now" then
     * settles it from the kept answer.
     */
    @Test
    fun anOpenDialogKeepsTheFinishedMoveChecksAnswer() = runTest {
        val (vm, abandon) = timedOutDrop(paired = false)
        val refresh = CompletableDeferred<Unit>()
        vault.refreshGate = refresh
        vault.phaseAfterRefresh = com.vettid.core.data.vault.AppPhase.Setup(com.vettid.core.data.vault.SetupStage.FINISHING)
        abandon.complete(Unit)
        advanceTimeBy(100)
        vm.cancel()
        assertTrue(vm.uiState.value.confirmCancel)
        refresh.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the dialog was closed under the member", vm.uiState.value.confirmCancel)
        assertTrue(vm.uiState.value.cancelUnknown)
        vm.dismissCancel()
        advanceTimeBy(100)
        assertEquals("Not now did not settle the kept answer", TransferInStep.DONE, vm.uiState.value.step)
    }

    /** A confirmed retry during the completed-move check wins: the check's answer does not end the move under it. */
    @Test
    fun aConfirmedRetryDuringTheFinishedMoveCheckWins() = runTest {
        val (vm, abandon) = timedOutDrop(paired = false)
        val refresh = CompletableDeferred<Unit>()
        vault.refreshGate = refresh
        abandon.complete(Unit)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonGate = CompletableDeferred() // the retry's own abandon, held
        vm.confirmCancel()
        advanceTimeBy(100)
        vault.phaseAfterRefresh = com.vettid.core.data.vault.AppPhase.Setup(com.vettid.core.data.vault.SetupStage.FINISHING)
        refresh.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the retry's abandon was overridden", vm.uiState.value.abandoning)
        assertFalse(vm.uiState.value.step == TransferInStep.DONE)
    }

    /** (L4) A late drop that took clears Back's way that a failed startup read had set: Back reads nothing more. */
    @Test
    fun aLateDropThatTookClearsAnEarlierBacksWay() = runTest {
        vault.waitingFailure = com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.NETWORK, "net")
        val vm = waitingFor(120)
        advanceTimeBy(100) // the startup read failed: Back's way is kept
        vault.waitingFailure = null
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vm.scan()
        vm.cancel() // a drop from the scan step: the first step
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertTrue("setup: no unknown state", vm.uiState.value.cancelUnknown)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        val read = CompletableDeferred(Unit)
        vault.waitingGates.addLast(read)
        vm.scan()
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back read again: the late drop did not clear its way", 1, vault.waitingGates.size)
    }

    /** (#513 review, item 3) While Back waits for a drop on the first step, the screen says it is cancelling; then not. */
    @Test
    fun backsWaitIsShown() = runTest {
        val vm = connecting()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vm.cancel()
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.backWaiting)
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertTrue("Back's wait is not shown", vm.uiState.value.backWaiting)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse("Back's wait still shown after the drop's end", vm.uiState.value.backWaiting)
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
        vault.abandonFailure = com.vettid.core.testing.FakeVault.failure(com.vettid.core.data.vault.FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vault.transferDeviceStopped = true // the late end is STOPPED
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertFalse(vm.uiState.value.cancelUnknown)
        assertFalse("a late end spoke over a busy check", vm.uiState.value.cancelStopped)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
    }
}
