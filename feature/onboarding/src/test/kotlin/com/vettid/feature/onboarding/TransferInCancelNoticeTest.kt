package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * (owner a, GC #20806, GC #20854) A confirmed "Cancel the move" that did not cancel says why on the comparison screen: refused
 * from minute 10, or not reached (the abandon, or its read-back, failed). A cancel that took says nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInCancelNoticeTest : TransferInWaitingFixture() {
    @Test
    fun refusedFromMinuteTen() = runTest {
        val vm = waitingFor(595)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    @Test
    fun notReachedWhenTheAbandonFails() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
    }

    /** The abandon went, but its read-back failed: whether it took is not known, and the transfer still waits. */
    @Test
    fun notReachedWhenTheReadBackFails() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vault.waitingGates.addLast(second)
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        first.complete(Unit) // the read-back after the abandon fails
        advanceTimeBy(100)
        vault.waitingFailure = null
        second.complete(Unit) // the screen's own read of what still waits
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
    }

    /** An approval that landed during the abandon is kept, and the move goes on: it can't be stopped now. */
    @Test
    fun anApprovalKeptDuringTheAbandonIsRefused() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    @Test
    fun aCancelThatTookSaysNothing() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull(vm.uiState.value.cancelNotice)
    }

    /** The notice goes when the transfer ends (here: approved), and a new cancel starts without it. */
    @Test
    fun theNoticeGoesWhenTheTransferEndsOrAnotherCancelStarts() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
        val gate = CompletableDeferred<Unit>()
        vault.abandonGate = gate
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertNull("a new cancel starts without it", vm.uiState.value.cancelNotice)
        gate.complete(Unit)
        advanceTimeBy(100)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
        assertNull(vm.uiState.value.cancelNotice)
    }
}
