package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.TransferInWaiting
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The text a failed Back read shows: gone when the member types or leaves, never written beside a running check. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInBackTextTest : TransferInWaitingFixture() {
    /**
     * A stale check saw the waiting transfer and its reread failed, so Back's way to it is kept; the member is on [step]
     * of a new input, and the vault's reads fail from now on.
     */
    private fun TestScope.backWayKeptOn(step: TransferInStep): TransferInViewModel {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.waitingTransfer = TransferInWaiting("042817", start.minusSeconds(120))
        val first = CompletableDeferred<Unit>()
        val reread = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vault.waitingGates.addLast(reread)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        if (step == TransferInStep.SCAN) vm.scan() else vm.setInput(other + "x")
        first.complete(Unit)
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        reread.complete(Unit)
        advanceTimeBy(100)
        assertEquals(step, vm.uiState.value.step)
        return vm
    }

    @Test
    fun anEditAfterAFailedBackClearsItsText() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.back()
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vm.setInput(vm.uiState.value.input) // unchanged: the text stays
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vm.setInput(vm.uiState.value.input + "y")
        val s = vm.uiState.value
        assertNull("the failure stayed while the member typed", s.error)
        assertNull(s.errorCode)
        assertNull(s.errorShown)
    }

    @Test
    fun aBackReadFailingBesideASubmittedCheckWritesNothing() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.setInput(expiredOther)
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.submitInput() // the same input: a check that holds the busy mark
        advanceTimeBy(100)
        backRead.complete(Unit) // Back's read fails beside it
        advanceTimeBy(100)
        assertNull("Back's failure landed beside the running check", vm.uiState.value.error)
        vault.openCodeGate = null
        own.complete(Unit)
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        assertNull(vm.uiState.value.error)
    }

    /**
     * Back pressed while an older check holds the busy mark: that check is stale (Back moved the attempt on) and says
     * nothing, so Back's failure is shown. A Submit meanwhile that starts nothing (the busy mark stops it) does not silence it.
     */
    @Test
    fun aBackReadFailingBesideAnOlderCheckIsShown() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.setInput(expiredOther)
        val old = CompletableDeferred<Unit>()
        vault.openCodeGate = old
        vm.submitInput() // the older check, held
        advanceTimeBy(100)
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back()
        advanceTimeBy(100)
        vm.submitInput() // starts nothing: the older check is still busy
        advanceTimeBy(100)
        backRead.complete(Unit)
        advanceTimeBy(100)
        assertEquals("Back failed with nothing said", FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vault.openCodeGate = null
        old.complete(Unit) // the stale check ends
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        assertNull(vm.uiState.value.inputProblem)
    }

    /** A failed Back, then the same invalid text submitted again: only the check's text shows. */
    @Test
    fun aResubmitAfterAFailedBackShowsOnlyTheChecksText() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.setInput("not a transfer code")
        vm.back()
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vm.submitInput() // unchanged text
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_INVALID, vm.uiState.value.inputProblem)
        assertNull("Back's failure stayed beside the check's text", vm.uiState.value.error)
    }

    /** A failed Back, then the same expired code submitted again: the check clears Back's failure and says "expired". */
    @Test
    fun aResubmittedExpiredCodeAfterAFailedBackShowsOnlyItsText() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.setInput(expiredOther)
        vm.back()
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vm.submitInput() // unchanged text, asked of the vault
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        assertNull("Back's failure stayed beside \"expired\"", vm.uiState.value.error)
    }

    /** A failed Back, then the open transfer's own code scanned, then a confirmed cancel: the first step shows no failure. */
    @Test
    fun theFirstStepAfterOwnCodeAndCancelShowsNoOldFailure() = runTest {
        val vm = backWayKeptOn(TransferInStep.SCAN)
        vm.back()
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vault.waitingFailure = null
        vault.openTransferCode = expiredOther
        vm.scanned(expiredOther)
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull("the first step showed Back's old failure", vm.uiState.value.error)
    }

    /** A check of [code] that starts and ends while Back's read is out keeps its own text: Back's is not written over it. */
    private fun TestScope.aCheckEndsBeforeBacksReadFails(code: String) {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.setInput(code)
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vm.submitInput() // checked and ended meanwhile
        advanceTimeBy(100)
        val problem = vm.uiState.value.inputProblem
        assertNotNull("the check said nothing", problem)
        backRead.complete(Unit)
        advanceTimeBy(100)
        assertNull("Back's failure was written over the check's text", vm.uiState.value.error)
        assertEquals(problem, vm.uiState.value.inputProblem)
    }

    @Test
    fun aLocallyRefusedCodeKeepsItsTextOverAFailedBack() = runTest { aCheckEndsBeforeBacksReadFails("not a transfer code") }

    @Test
    fun anExpiredCodeKeepsItsTextOverAFailedBack() = runTest { aCheckEndsBeforeBacksReadFails(expiredOther) }

    @Test
    fun leavingAfterAFailedBackShowsTheFirstStepWithoutIt() = runTest {
        val vm = backWayKeptOn(TransferInStep.SCAN)
        vm.back()
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        vm.cancel()
        advanceTimeBy(100)
        // The drop took, but its reads fail as Back's did: whether a transfer still waits is not known (the unknown state).
        assertTrue(vm.uiState.value.cancelUnknown)
        assertNull("Back's old failure was kept", vm.uiState.value.error)
    }

    /** An input's own text, then Back with a failed read: Back's failure replaces it, never both at once. */
    @Test
    fun backsFailureReplacesTheInputsText() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vm.setInput("not a transfer code")
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_INVALID, vm.uiState.value.inputProblem)
        vm.back()
        advanceTimeBy(100)
        assertEquals(FailureKind.NO_RESPONSE, vm.uiState.value.error)
        assertNull("both texts shown", vm.uiState.value.inputProblem)
    }

    /** Back's read in flight, then Cancel: the read finding the transfer does not bring the comparison back. */
    @Test
    fun aLateBackReadDoesNotReviveADroppedTransfer() = runTest {
        val vm = backWayKeptOn(TransferInStep.SCAN)
        vault.waitingFailure = null
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vault.abandonGate = CompletableDeferred() // the abandon is held: the transfer is still listed
        vm.cancel() // dropped to the first step
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        backRead.complete(Unit) // the read finds the transfer
        advanceTimeBy(100)
        assertEquals("a dropped transfer came back", TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** A connection refused from the paste step, then Back: the first step without its failure. */
    @Test
    fun backFromAConnectFailureShowsTheFirstStepWithoutIt() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferInFailure = FakeVault.failure(FailureKind.OTHER, "x")
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
        assertEquals(FailureKind.OTHER, vm.uiState.value.error)
        vm.back()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull("the first step showed the connection's failure", vm.uiState.value.error)
    }

    /** Back's read in flight, then a new paste: the screen stays the paste's, and a later Back still reaches the transfer. */
    @Test
    fun aNewInputDuringBacksReadKeepsBacksWay() = runTest {
        val vm = backWayKeptOn(TransferInStep.SCAN)
        vault.waitingFailure = null
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vm.paste() // a new input meanwhile
        backRead.complete(Unit) // the read finds the transfer
        advanceTimeBy(100)
        assertEquals("the read took the screen from the new input", TransferInStep.PASTE, vm.uiState.value.step)
        vm.back()
        advanceTimeBy(100)
        assertEquals("Back's way to the transfer was lost", TransferInStep.COMPARE, vm.uiState.value.step)
    }

    /** A code refused here during Back's read: the read finding the transfer leaves "invalid" up, and Back still reaches it. */
    @Test
    fun aLocalRefusalDuringBacksReadKeepsItsText() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vault.waitingFailure = null
        vm.setInput("not a transfer code")
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vm.submitInput() // refused here, during the read
        advanceTimeBy(100)
        backRead.complete(Unit) // the read finds the transfer
        advanceTimeBy(100)
        assertEquals("the read took the screen from the check", TransferInStep.PASTE, vm.uiState.value.step)
        assertEquals(FailureKind.INVITE_INVALID, vm.uiState.value.inputProblem)
        vm.back()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
    }

    /** A scanned code asked of the vault during Back's read: the read finding the transfer does not drop that check. */
    @Test
    fun aScanDuringBacksReadIsNotDropped() = runTest {
        val vm = backWayKeptOn(TransferInStep.SCAN)
        vault.waitingFailure = null
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.scanned(expiredOther) // a check held behind Back's read
        advanceTimeBy(100)
        backRead.complete(Unit) // the read finds the transfer
        advanceTimeBy(100)
        assertEquals("the read took the screen from the scanned code", TransferInStep.SCAN, vm.uiState.value.step)
        vault.openCodeGate = null
        own.complete(Unit)
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
    }

    /** An edit during Back's read that finds the transfer: its approval is waited for, and ends the move. */
    @Test
    fun anEditDuringBacksReadStillWaitsForTheApproval() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vault.waitingFailure = null
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vm.setInput(vm.uiState.value.input + "y") // an edit meanwhile
        backRead.complete(Unit) // the read finds the transfer
        advanceTimeBy(100)
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the approval went unnoticed", TransferInStep.DONE, vm.uiState.value.step)
    }

    /** Back's late read that finds nothing never clears a way to the transfer that a check set meanwhile. */
    @Test
    fun anEmptyLateReadKeepsAWayAnotherCheckSet() = runTest {
        val vm = backWayKeptOn(TransferInStep.PASTE)
        vault.waitingFailure = null
        val waiting = vault.waitingTransfer
        vm.setInput(expiredOther)
        val old = CompletableDeferred<Unit>()
        vault.openCodeGate = old
        vm.submitInput() // an older check, held
        advanceTimeBy(100)
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vault.openCodeGate = null
        old.complete(Unit) // the older check ends stale: it saw the transfer and keeps Back's way to it
        advanceTimeBy(100)
        vm.scan() // a new input: Back's read is stale too
        vault.waitingTransfer = null
        backRead.complete(Unit) // Back's read finds nothing
        advanceTimeBy(100)
        vault.waitingTransfer = waiting
        vm.back()
        advanceTimeBy(100)
        assertEquals("the way the check kept was cleared", TransferInStep.COMPARE, vm.uiState.value.step)
    }

    /** Back's read in flight, then Cancel and a new scan: the late read waits for no dropped transfer. */
    @Test
    fun aLateReadAfterADropAndAScanWaitsForNothing() = runTest {
        val vm = backWayKeptOn(TransferInStep.SCAN)
        vault.waitingFailure = null
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vault.abandonGate = CompletableDeferred() // the abandon is held: the transfer is still listed
        vm.cancel() // dropped to the first step
        advanceTimeBy(100)
        vm.scan() // a new input
        vault.calls.clear()
        backRead.complete(Unit) // the read finds the dropped transfer
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertFalse("a dropped transfer was waited for", "awaitTransferIn" in vault.calls)
    }

    /** A wait behind the screen already running when Back's late read lands: Back's way to the transfer is still kept. */
    @Test
    fun aLateReadBesideARunningWaitKeepsBacksWay() = runTest {
        val vm = waitingFor(120)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit))
        vault.waitingGates.addLast(held)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vm.scan()
        held.complete(Unit) // the stale check waits behind the new scan
        advanceTimeBy(100)
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // its read is held
        advanceTimeBy(100)
        vm.paste() // a new input: Back's read is stale
        backRead.complete(Unit) // it finds the transfer; the wait behind already runs
        advanceTimeBy(100)
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
        vm.back()
        advanceTimeBy(100)
        assertEquals("Back's way to the transfer was lost", TransferInStep.COMPARE, vm.uiState.value.step)
    }
}
