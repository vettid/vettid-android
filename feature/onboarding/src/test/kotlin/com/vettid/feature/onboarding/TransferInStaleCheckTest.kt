package com.vettid.feature.onboarding

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A code check whose input attempt passed, on a new input's step: it makes nothing up there (the skipped read-back, a
 * stopped move), so it never takes the screen from the new input; the waiting transfer is still reached by Back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInStaleCheckTest : TransferInWaitingFixture() {
    @Test
    fun aStaleCheckOnANewScanLeavesTheScreenToIt() = runTest {
        val vm = readBackFailedThenPasted(other) // the first read-back failed: a transfer may wait (it does)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vm.submitInput() // the check's read of the waiting transfer, held
        advanceTimeBy(100)
        vm.scan() // a new input
        vault.calls.clear()
        held.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the new scan keeps the screen", TransferInStep.SCAN, vm.uiState.value.step)
        assertFalse("no \"Cancel the move?\" for the old code", vm.uiState.value.confirmCancel)
        assertFalse("the old code was started", "transferIn" in vault.calls)
        vm.back() // Back still goes to the waiting transfer
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
    }
}
