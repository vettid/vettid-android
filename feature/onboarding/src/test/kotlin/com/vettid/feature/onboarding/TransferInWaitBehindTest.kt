package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.TransferInWaiting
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

/**
 * A code check that sees a waiting transfer waits for its approval behind the check's text, whatever the screen's own
 * read-back did, and Back then goes to the transfer; and what a new start of the steps forgets.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInWaitBehindTest : TransferInWaitingFixture() {
    /**
     * The screen's read-back failed, then a code is refused from minute 10: the waiting transfer the check saw is waited for
     * behind the busy text, and an approval that lands ends the move.
     */
    @Test
    fun aRefusalAfterAFailedReadBackWaitsAndAnApprovalEndsTheMove() = runTest {
        val vm = readBackFailedThenPasted(other)
        advanceTimeBy(600_000) // minute 10 of the transfer waiting since 120 s before the start
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(FailureKind.BUSY, vm.uiState.value.error)
        assertEquals("the text stays", TransferInStep.PASTE, vm.uiState.value.step)
        assertEquals("the approval is waited for", 1, vault.calls.count { it == "awaitTransferIn" })
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
        assertNull(vm.uiState.value.error)
    }

    /** The same refusal: Back goes to the waiting transfer, not the first step, and its approval still ends the move. */
    @Test
    fun backAfterARefusalWithAFailedReadBackGoesToTheTransfer() = runTest {
        val vm = readBackFailedThenPasted(other)
        advanceTimeBy(600_000)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back goes to the transfer", TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals("042817", vm.uiState.value.sas)
        assertNull(vm.uiState.value.error)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
    }

    /** After a failed read-back an expired code of another transfer starts the wait too, and Back goes to the transfer. */
    @Test
    fun anExpiredCodeAfterAFailedReadBackWaitsAndBackGoesToTheTransfer() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        assertTrue("awaitTransferIn" in vault.calls)
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
    }

    /**
     * A transfer that lands while another code connects, which the repository then refuses: its approval is waited for
     * behind the refusal's text, and Back goes to it.
     */
    @Test
    fun aTransferThatLandedWhileAnotherCodeConnectedIsWaitedFor() = runTest {
        val vm = waitingFor(0)
        vault.waitingTransfer = null
        advanceTimeBy(100) // read back: nothing waits
        vault.transferHsResp = CompletableDeferred()
        pasteBeforeTheReadBack(vm, other)
        assertEquals(TransferInStep.CONNECTING, vm.uiState.value.step)
        vault.waitingTransfer = TransferInWaiting("042817", start)
        vault.transferHsResp!!.completeExceptionally(FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING))
        advanceTimeBy(100)
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
        assertEquals(FailureKind.BUSY, vm.uiState.value.error)
        assertEquals(1, vault.calls.count { it == "awaitTransferIn" })
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals("042817", vm.uiState.value.sas)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
    }

    /** A refused code with no transfer waiting starts no wait, and Back goes to the first step as before. */
    @Test
    fun aRefusalWithNothingWaitingStartsNoWait() = runTest {
        val vm = waitingFor(0)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferInFailure = FakeVault.failure(FailureKind.INVITE_INVALID, "x")
        pasteBeforeTheReadBack(vm, other)
        assertEquals(FailureKind.INVITE_INVALID, vm.uiState.value.inputProblem)
        assertFalse("awaitTransferIn" in vault.calls)
        assertTrue(vm.back())
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** A new start of the steps forgets a stopped move owed to a check still running: that check then tells nothing. */
    @Test
    fun againForgetsAStoppedMoveOwed() = runTest {
        vault.transferStopped = true
        val gate = CompletableDeferred<Unit>()
        vault.openCodeGate = gate
        val vm = waitingFor(0)
        vault.waitingTransfer = null
        pasteBeforeTheReadBack(vm, expiredOther)
        assertFalse("read", vault.transferStopped)
        vm.again()
        gate.complete(Unit)
        advanceTimeBy(100)
        assertEquals("not told after a new start", TransferInStep.SCAN, vm.uiState.value.step)
    }

    /**
     * A check that sees the waiting transfer only after another code opened "Cancel the move?" starts no wait under that
     * confirmation; keeping the transfer then goes back to it, with one wait.
     */
    @Test
    fun noWaitBehindTheTextUnderTheConfirmation() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        val gate = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(gate)
        vm.submitInput() // the expired code's read of the waiting transfer, held
        advanceTimeBy(100)
        vm.setInput(other)
        vm.submitInput() // a different code before minute 10: "Cancel the move?"
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        gate.complete(Unit)
        advanceTimeBy(100)
        assertFalse("no wait under the confirmation", "awaitTransferIn" in vault.calls)
        assertTrue(vm.uiState.value.confirmCancel)
        vm.dismissCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(1, vault.calls.count { it == "awaitTransferIn" })
    }

    /** A new start of the steps keeps a wait behind the text that still runs: a code checked as the move lands starts nothing. */
    @Test
    fun againKeepsARunningWaitBehindTheText() = runTest {
        val vm = readBackFailedThenPasted(expiredOther)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue("awaitTransferIn" in vault.calls)
        vm.again()
        vault.waitingTransfer = null // the approval landed: the repository cleared the pending transfer
        vault.transferInFailure = FakeVault.failure(FailureKind.VAULT_EXISTS, "vault_exists")
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
        assertFalse("no new connection over the finished move", "transferIn" in vault.calls)
    }
}
