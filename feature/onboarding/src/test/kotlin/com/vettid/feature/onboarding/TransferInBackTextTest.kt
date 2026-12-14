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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull("the first step showed Back's old failure", vm.uiState.value.error)
    }
}
