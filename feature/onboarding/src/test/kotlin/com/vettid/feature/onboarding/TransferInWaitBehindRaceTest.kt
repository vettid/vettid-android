package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wait behind the text against what may happen around it: a confirmed abandon, Keep waiting, a rescan, Back. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInWaitBehindRaceTest : TransferInWaitingFixture() {
    /**
     * A code check that returns between the confirmed cancel and the abandon's answer starts no wait: the abandon's end
     * decides the screen, and an approval that lands does not overwrite the unknown state.
     */
    @Test
    fun noWaitStartsDuringAConfirmedAbandon() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vm.submitInput() // the expired code's read of the waiting transfer, held
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput() // a different code before minute 10: "Cancel the move?"
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = IllegalStateException("not saved")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.abandoning)
        held.complete(Unit) // the check's read returns during the abandon
        advanceTimeBy(100)
        assertFalse("no wait during the abandon", "awaitTransferIn" in vault.calls)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.cancelUnknown)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the unknown state stays", TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue(vm.uiState.value.cancelUnknown)
        assertTrue(vm.uiState.value.busy.not())
    }

    /** Keep waiting reads the transfer again; an approval that landed during that read keeps the move's end. */
    @Test
    fun keepWaitingNeverLeavesTheMovesEnd() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput() // the expired code: the wait behind the text starts
        advanceTimeBy(100)
        assertTrue("awaitTransferIn" in vault.calls)
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vm.dismissCancel() // Keep waiting: its read held
        advanceTimeBy(100)
        vault.waitingTransfer = null // the approval landed: the repository cleared the pending transfer
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
        held.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the end stays", TransferInStep.DONE, vm.uiState.value.step)
    }

    /** The waiting transfer's own expired code, rescanned while its move lands behind the text, starts no new connection. */
    @Test
    fun aRescanOfTheOwnExpiredCodeDoesNotInterruptALandingMove() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput() // not recognised yet: the wait behind the text starts
        advanceTimeBy(100)
        assertTrue("awaitTransferIn" in vault.calls)
        vault.openTransferCode = expiredOther
        vault.waitingTransfer = null // the move is landing: nothing pending any more
        vm.setInput(expiredOther)
        vm.submitInput()
        advanceTimeBy(BEHIND_ENDING + 100)
        assertFalse("no new connection over the landing move", "transferIn" in vault.calls)
        assertEquals(FailureKind.BUSY, vm.uiState.value.error)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
    }

    /** Back whose read fails while the wait behind the text runs stays put; the next Back still goes to the transfer. */
    @Test
    fun backAfterAFailedReadKeepsItsWayToTheTransfer() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.OTHER, "x")
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("stays", TransferInStep.PASTE, vm.uiState.value.step)
        vault.waitingFailure = null
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back goes to the transfer", TransferInStep.COMPARE, vm.uiState.value.step)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
    }

    /**
     * A check that sees the waiting transfer after Back took the screen to the first step waits for it, with no new
     * connection and no "Cancel the move?".
     */
    @Test
    fun aCheckReturningAfterBackWaitsForTheTransfer() = runTest {
        val vm = readBackFailedThenPasted(other)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vm.submitInput() // the check's read, held
        advanceTimeBy(100)
        assertTrue(vm.back())
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        held.complete(Unit)
        advanceTimeBy(100)
        assertEquals(1, vault.calls.count { it == "awaitTransferIn" })
        assertFalse("transferIn" in vault.calls)
        assertFalse(vm.uiState.value.confirmCancel)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
    }

    /** Back's read that returns during a confirmed abandon writes nothing: the abandon's unknown outcome stays. */
    @Test
    fun backsReadDuringAnAbandonLeavesTheUnknownOutcome() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput() // the wait behind the text starts; Back now goes to the transfer
        advanceTimeBy(100)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        assertTrue(vm.back()) // Back's read, held
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput() // a different code before minute 10: "Cancel the move?"
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = IllegalStateException("not saved")
        vm.confirmCancel()
        advanceTimeBy(100)
        held.complete(Unit) // Back's read returns during the abandon
        advanceTimeBy(100)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the unknown outcome", vm.uiState.value.cancelUnknown)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertTrue("still the unknown outcome", vm.uiState.value.cancelUnknown)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
    }

    /** Keep waiting's read, held while a new code reopens "Cancel the move?", does not close the new confirmation. */
    @Test
    fun keepWaitingsOldReadLeavesANewConfirmation() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vm.dismissCancel() // Keep waiting: its read held
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput() // the confirmation again
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        held.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the new confirmation stays", vm.uiState.value.confirmCancel)
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
    }

    /**
     * A check from before a new start of the steps writes nothing on the new screen, and leaves the busy mark of the new
     * screen's own check.
     */
    @Test
    fun aCheckFromBeforeAgainLeavesTheNewCheck() = runTest {
        val vm = readBackFailedThenPasted(other)
        val old = CompletableDeferred<Unit>()
        val new = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(old)
        vault.waitingGates.addLast(new)
        vm.submitInput() // the old check's read, held
        advanceTimeBy(100)
        vm.again()
        vm.paste()
        vm.setInput(other)
        vm.submitInput() // the new check's read, held
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.busy)
        old.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the new check's busy mark stays", vm.uiState.value.busy)
        assertFalse("nothing of the old check", vm.uiState.value.confirmCancel)
        new.complete(Unit)
        advanceTimeBy(100)
        assertTrue("the new check's own confirmation", vm.uiState.value.confirmCancel)
        assertFalse(vm.uiState.value.busy)
    }

    /** Keep waiting's read that returns after Try again leaves the new start alone. */
    @Test
    fun keepWaitingsReadAfterTryAgainLeavesTheNewStart() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vm.dismissCancel()
        advanceTimeBy(100)
        vault.transferApproval.completeExceptionally(FakeVault.failure(FailureKind.REJECTED, "rejected"))
        advanceTimeBy(100)
        assertEquals(TransferInStep.REJECTED, vm.uiState.value.step)
        vm.again()
        held.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the new start stays", TransferInStep.SCAN, vm.uiState.value.step)
    }

    /** An expired code's read that returns after its confirmation was kept and ended starts nothing on the new screen. */
    @Test
    fun anExpiredCodesLateReadStartsNothingAfterAConfirmation() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        val first = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vm.submitInput() // "expired" shown, its read of the waiting transfer held
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput() // "Cancel the move?"
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        val keep = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(keep)
        vm.dismissCancel()
        advanceTimeBy(100)
        val w = vault.waitingTransfer
        vault.waitingTransfer = null
        keep.complete(Unit) // Keep waiting finds nothing: the first step
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        vault.waitingTransfer = w
        first.complete(Unit) // the expired code's read, from before the confirmation
        advanceTimeBy(100)
        assertFalse("nothing started by the old check", "awaitTransferIn" in vault.calls)
    }

    /** Back's read that returns after the abandon ended unknown writes nothing: only the turn tells it a confirmation came. */
    @Test
    fun backsReadAfterTheAbandonLeavesTheUnknownOutcome() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        assertTrue(vm.back())
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        vault.abandonFailure = IllegalStateException("not saved")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertTrue("the unknown outcome", vm.uiState.value.cancelUnknown)
        assertFalse(vm.uiState.value.abandoning)
        val waits = vault.calls.count { it == "awaitTransferIn" }
        held.complete(Unit) // Back's read returns after the abandon
        advanceTimeBy(100)
        assertTrue("still the unknown outcome", vm.uiState.value.cancelUnknown)
        assertEquals("no wait started by Back's read", waits, vault.calls.count { it == "awaitTransferIn" })
    }

    /** A check whose screen was left waits only for a transfer that is still waiting when it looks again. */
    @Test
    fun aCheckReturningAfterBackReadsAgainBeforeItWaits() = runTest {
        val vm = readBackFailedThenPasted(other)
        val held = CompletableDeferred<Unit>()
        val again = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        vault.waitingGates.addLast(again)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue(vm.back())
        held.complete(Unit) // the check saw the waiting transfer
        advanceTimeBy(100)
        vault.waitingTransfer = null // it ended meanwhile
        again.complete(Unit)
        advanceTimeBy(100)
        assertFalse("no wait for a transfer gone", "awaitTransferIn" in vault.calls)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** Back's read from before Try again leaves the new start alone. */
    @Test
    fun backsReadFromBeforeTryAgainLeavesTheNewStart() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput() // the wait behind the text starts
        advanceTimeBy(100)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held)
        assertTrue(vm.back()) // Back's read, held
        advanceTimeBy(100)
        vault.transferApproval.completeExceptionally(FakeVault.failure(FailureKind.REJECTED, "rejected"))
        advanceTimeBy(100)
        assertEquals(TransferInStep.REJECTED, vm.uiState.value.step)
        vm.again()
        held.complete(Unit) // the old read still sees the transfer
        advanceTimeBy(100)
        assertEquals("the new start stays", TransferInStep.SCAN, vm.uiState.value.step)
    }

    /** An expired code checked when the steps start again writes no "expired" onto the new screen. */
    @Test
    fun anExpiredCodeCheckedAcrossAgainLeavesTheNewScreen() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        val held = CompletableDeferred<Unit>()
        vault.openCodeGate = held
        vm.submitInput() // the expired code's check, held at its own-code question
        advanceTimeBy(100)
        vm.again()
        vm.paste()
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
        vault.openCodeGate = null
        held.complete(Unit)
        advanceTimeBy(100)
        assertNull("nothing of the old check", vm.uiState.value.inputProblem)
        assertFalse(vm.uiState.value.busy)
    }

    private companion object {
        const val BEHIND_ENDING = TransferInViewModel.BEHIND_ENDING_MS
    }
}
