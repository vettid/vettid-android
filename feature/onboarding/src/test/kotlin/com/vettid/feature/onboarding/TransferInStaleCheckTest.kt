package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.TransferInWaiting
import com.vettid.core.testing.FakeVault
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
        val vm = waitingFor(120)
        // The screen's first read-back answers while the check holds the busy mark, so it is skipped (left to the check);
        // the check's own read of the waiting transfer is held.
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit))
        vault.waitingGates.addLast(held)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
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

    /** The wait behind the screen a stale check leaves runs: an approval that lands ends the move. */
    @Test
    fun aStaleCheckOnANewScanStillWaitsBehindTheTransfer() = runTest {
        val vm = waitingFor(120)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit))
        vault.waitingGates.addLast(held)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vm.scan()
        held.complete(Unit)
        advanceTimeBy(100)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(1500)
        assertEquals("the approval behind the new scan was not waited for", TransferInStep.DONE, vm.uiState.value.step)
    }

    /** An expired code's check that stays current tells the stopped move it owes when it starts nothing. */
    @Test
    fun aCurrentExpiredCheckTellsTheStoppedMove() = runTest {
        vault.transferStopped = true
        val stopped = CompletableDeferred<Unit>()
        vault.stoppedGate = stopped
        val vm = waitingFor(0)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.paste()
        vm.setInput(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        stopped.complete(Unit)
        advanceTimeBy(100)
        vault.openCodeGate = null
        own.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.SESSION_ENDED, vm.uiState.value.step)
    }

    /**
     * An expired code's check that turns stale while it reads (a new scan): it compares again after the read, so a stopped
     * move it owes is not shown over the new scan; Back then tells it.
     */
    @Test
    fun anExpiredCheckStaleAfterItsReadLeavesTheStoppedMoveToBack() = runTest {
        vault.transferStopped = true
        val stopped = CompletableDeferred<Unit>()
        vault.stoppedGate = stopped
        val vm = waitingFor(0)
        vault.waitingTransfer = null
        advanceTimeBy(100) // the read-back finds nothing; the stopped move's read waits
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.paste()
        vm.setInput(expiredOther)
        vm.submitInput() // the check holds the busy mark at its own-code question
        advanceTimeBy(100)
        stopped.complete(Unit) // read while the check is busy: owed
        advanceTimeBy(100)
        val read = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(read)
        vault.openCodeGate = null
        own.complete(Unit) // not its own: "expired", then its read of a waiting transfer, held
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        vm.scan() // a new input while it reads
        read.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the stopped move was shown over the new scan", TransferInStep.SCAN, vm.uiState.value.step)
        vm.back()
        advanceTimeBy(100)
        assertEquals("Back did not tell the stopped move", TransferInStep.SESSION_ENDED, vm.uiState.value.step)
    }

    /** A changed pasted text is a new input: a check of the old one writes nothing on it; an unchanged one is the same. */
    @Test
    fun anEditedPasteIsANewInput() = runTest {
        for (edited in listOf(true, false)) {
            val vm = waitingFor(0)
            vault.waitingTransfer = null
            advanceTimeBy(100)
            val own = CompletableDeferred<Unit>()
            vault.openCodeGate = own
            vm.paste()
            vm.setInput(expiredOther)
            vm.submitInput()
            advanceTimeBy(100)
            vm.setInput(if (edited) "${expiredOther}x" else expiredOther)
            vault.openCodeGate = null
            own.complete(Unit)
            advanceTimeBy(100)
            val want = if (edited) null else FailureKind.INVITE_EXPIRED
            assertEquals("edited $edited", want, vm.uiState.value.inputProblem)
        }
    }

    /** A transfer a stale check saw waiting whose second read fails keeps Back's way to it. */
    @Test
    fun aFailedRereadKeepsBacksWayToATransferSeen() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100) // the read-back finds nothing (nothing skipped)
        vault.waitingTransfer = TransferInWaiting("042817", start.minusSeconds(120)) // one starts waiting
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vault.waitingGates.addLast(second)
        vm.paste()
        vm.setInput(other)
        vm.submitInput() // the check's read, held
        advanceTimeBy(100)
        vm.scan()
        first.complete(Unit) // it sees the transfer waiting; stale, it reads again (held)
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.OTHER, "x") // its second read fails
        second.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        vault.waitingFailure = null
        vm.back()
        advanceTimeBy(100)
        assertEquals("Back lost the way to the transfer seen waiting", TransferInStep.COMPARE, vm.uiState.value.step)
    }
}

