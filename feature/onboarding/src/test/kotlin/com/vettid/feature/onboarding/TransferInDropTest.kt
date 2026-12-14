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
        vault.abandonGate = CompletableDeferred()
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
        vault.abandonGate = CompletableDeferred()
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
        vault.abandonGate = CompletableDeferred()
        vm.cancel()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x") // every read from now fails
        held.complete(Unit)
        advanceTimeBy(100)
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
}
