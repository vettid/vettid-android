package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveRepository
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
 * A transfer dropped to the first step (Cancel) while a code check that saw it is still running: nothing that check began
 * waits for that transfer or brings it back, whatever it reads afterwards (the abandon is held, so it is still listed).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInDropTest : TransferInWaitingFixture() {
    /** An expired code's check, then Cancel and a new scan: "expired" or not, it waits for no dropped transfer. */
    @Test
    fun anExpiredCheckWaitsForNoTransferDroppedMeanwhile() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.scanned(expiredOther) // the check holds the busy mark at its own-code question
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true // the abandon ends, but the read that began before it still sees the transfer
        vm.cancel() // dropped to the first step
        advanceTimeBy(100)
        vm.scan() // a new input
        vault.calls.clear()
        vault.openCodeGate = null
        own.complete(Unit) // not its own: its read finds the dropped transfer, still listed
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertFalse("a dropped transfer was waited for", "awaitTransferIn" in vault.calls)
    }

    /**
     * A valid code's check, then Cancel: the check ends on the first step (left meanwhile), and neither its made-up
     * read-back nor its reread brings back or waits for the dropped transfer.
     */
    @Test
    fun aCheckLeftByADropBringsBackNothing() = runTest {
        val vm = waitingFor(120)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit)) // the screen's first read-back: skipped, left to the check
        vault.waitingGates.addLast(held) // the check's own read
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true // the abandon ends; the check's read began before it and still sees the transfer
        vm.cancel() // dropped to the first step while the check reads
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        vault.calls.clear()
        held.complete(Unit) // the check's read finds the dropped transfer, still listed
        advanceTimeBy(100)
        assertEquals("a dropped transfer came back", TransferInStep.INTRO, vm.uiState.value.step)
        assertFalse("a dropped transfer was waited for", "awaitTransferIn" in vault.calls)
    }

    /** (G) A check left by a drop whose made-up read-back fails: the first step shows no failure (only Back's would). */
    @Test
    fun aFailedMadeUpReadBackShowsNoText() = runTest {
        val vm = waitingFor(120)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit))
        vault.waitingGates.addLast(held)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true
        vm.cancel()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x") // every read from now fails
        val madeUp = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(madeUp) // the made-up read-back's own read
        held.complete(Unit)
        advanceTimeBy(100)
        // The fake takes a gate off the queue as a read starts waiting on it: the made-up read-back's read has begun.
        assertTrue("the made-up read-back did not read", vault.waitingGates.isEmpty())
        madeUp.complete(Unit) // its read fails
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull("a made-up read-back's failure was shown", vm.uiState.value.error)
    }

    /** A code checked after Cancel, its abandon still on its way: the check reads after it, so it waits for nothing. */
    @Test
    fun aCheckAfterADropReadsAfterItsAbandon() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vm.cancel() // dropped; the abandon is held, so the transfer is still listed
        advanceTimeBy(100)
        vm.scan()
        vault.calls.clear()
        vm.scanned(expiredOther) // a new check meanwhile
        advanceTimeBy(100)
        assertFalse("the check acted on the transfer being dropped", "awaitTransferIn" in vault.calls)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        assertFalse("a dropped transfer was waited for", "awaitTransferIn" in vault.calls)
    }

    /** Back after Cancel, the abandon still on its way: Back's read comes after it, so it goes to the first step. */
    @Test
    fun backAfterADropReadsAfterItsAbandon() = runTest {
        val vm = waitingFor(120)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit)) // the first read-back, skipped: Back's way is kept
        vault.waitingGates.addLast(held)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vm.scan() // the check is stale: it keeps Back's way to the transfer
        held.complete(Unit)
        advanceTimeBy(100)
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        vm.back() // its read waits for the abandon
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals("Back went to a dropped transfer", TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** Cancel on the first step whose abandon is refused (the move settling): the transfer comes back with its wait. */
    @Test
    fun aRefusedAbandonBringsTheTransferBack() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vault.calls.clear()
        vm.cancel()
        advanceTimeBy(100)
        assertEquals("a transfer the abandon refused was lost", TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue("its approval is not waited for", "awaitTransferIn" in vault.calls)
    }

    /** The same refusal after a new input meanwhile: that input keeps its screen, the transfer is waited for behind it. */
    @Test
    fun aRefusedAbandonBehindANewInputIsWaitedFor() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.cancel()
        advanceTimeBy(100)
        vm.scan() // a new input while the abandon runs
        vault.calls.clear()
        abandon.complete(Unit) // refused
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertTrue("its approval is not waited for", "awaitTransferIn" in vault.calls)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(1500)
        assertEquals("the approval went unnoticed", TransferInStep.DONE, vm.uiState.value.step)
    }

    /** An abandon that does not end: Back's read waits for it at most its bound, then fails and says so. */
    @Test
    fun aStuckAbandonHoldsAReadOnlyItsBound() = runTest {
        val vm = waitingFor(120)
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(CompletableDeferred(Unit)) // the first read-back, skipped: Back's way is kept
        vault.waitingGates.addLast(held)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        vm.scan() // the check is stale: it keeps Back's way to the transfer
        held.complete(Unit)
        advanceTimeBy(100)
        vault.abandonGate = CompletableDeferred() // never ends
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        vm.back() // its read waits for the abandon
        advanceTimeBy(TransferDrops.WAIT_MS - 200)
        assertTrue("Back's read did not wait for the abandon", vm.uiState.value.reading)
        advanceTimeBy(400)
        assertFalse("Back's read waited past the bound", vm.uiState.value.reading)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertEquals("Back said nothing", FailureKind.NO_RESPONSE, vm.uiState.value.error)
    }
}
