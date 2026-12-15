package com.vettid.feature.onboarding

import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.TransferInWaiting
import com.vettid.core.testing.FakeVault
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
        val listed = vault.waitingTransfer
        vault.calls.clear()
        vm.cancel() // dropped to the first step; the abandon ends and its read-back finds nothing
        advanceTimeBy(100)
        assertFalse("the drop's own read-back waited", "awaitTransferIn" in vault.calls)
        vault.waitingTransfer = listed // still listed when the check reads after the drop: its since keeps it unwaited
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
        val listed = vault.waitingTransfer
        vm.cancel() // dropped to the first step while the check reads; the abandon ends and its read-back finds nothing
        advanceTimeBy(100)
        vault.waitingTransfer = listed // the check's read began before the drop and still sees the transfer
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
        val listed = vault.waitingTransfer
        vm.cancel()
        advanceTimeBy(100)
        vault.waitingTransfer = listed // as the reads begun before the drop see it
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x") // every read from now fails
        val madeUp = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(madeUp) // the made-up read-back's own read
        held.complete(Unit)
        advanceTimeBy(100)
        // The fake takes a gate off the queue as a read starts waiting on it: the made-up read-back's read has begun.
        assertTrue("the made-up read-back did not read", vault.waitingGates.isEmpty())
        madeUp.complete(Unit) // its read fails
        advanceTimeBy(100) // and its failure is delivered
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
        assertEquals("the cancel's refusal said nothing", CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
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

    /** A refused drop whose read is still out, then a scan and a second drop that took: the first does not revive it. */
    @Test
    fun aSecondDropIsNotRevivedByTheFirstsRestore() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        val restoreRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(restoreRead)
        vm.cancel() // the first drop: refused, its read held
        advanceTimeBy(100)
        vm.scan()
        vault.abandonFailure = null
        val listed = vault.waitingTransfer
        vm.cancel() // the second drop takes; its own read-back finds nothing
        advanceTimeBy(100)
        vault.waitingTransfer = listed // the first drop's held read still sees the transfer
        vault.calls.clear()
        restoreRead.complete(Unit)
        advanceTimeBy(100)
        assertEquals("a second drop was revived", TransferInStep.INTRO, vm.uiState.value.step)
        assertFalse("a dropped transfer was waited for", "awaitTransferIn" in vault.calls)
    }

    /** A refused drop whose read is still out, then a new start of the steps (a confirmation turn): no revival. */
    @Test
    fun aNewStartIsNotOverriddenByARestore() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        val restoreRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(restoreRead)
        vm.cancel()
        advanceTimeBy(100)
        vm.again() // a new start: a read from before writes nothing over it
        vault.calls.clear()
        restoreRead.complete(Unit)
        advanceTimeBy(100)
        assertFalse("the restore overrode a new start", vm.uiState.value.step == TransferInStep.COMPARE)
        assertFalse("a transfer was waited for over a new start", "awaitTransferIn" in vault.calls)
    }

    /** (R3) A refused drop whose own read fails: Back's way to the transfer is kept. */
    @Test
    fun aRefusedDropWhoseReadFailsKeepsBacksWay() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        vm.cancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        vault.waitingFailure = null
        vm.scan()
        vm.back()
        advanceTimeBy(100)
        assertEquals("Back's way to the transfer was lost", TransferInStep.COMPARE, vm.uiState.value.step)
    }

    /** (R5) A refused drop that lands while a check is busy on the first step: the check keeps its screen. */
    @Test
    fun aRefusedDropKeepsABusyChecksScreen() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        vault.openCodeGate = CompletableDeferred()
        vm.scanned(expiredOther) // a check, held busy
        advanceTimeBy(100)
        vm.back() // to the first step, the check still busy
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        abandon.complete(Unit) // refused
        advanceTimeBy(100)
        assertEquals("the restore took a busy check's screen", TransferInStep.INTRO, vm.uiState.value.step)
    }

    /** Cancel while connecting with nothing read waiting, its drop refused: the transfer found then comes back. */
    @Test
    fun aRefusedDropFromConnectingBringsTheTransferBack() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferHsResp = CompletableDeferred()
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(TransferInStep.CONNECTING, vm.uiState.value.step)
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.cancel() // nothing read waiting: dropped
        advanceTimeBy(100)
        vault.waitingTransfer = TransferInWaiting("042817", start.minusSeconds(120)) // the connection's transfer, listed
        abandon.complete(Unit) // refused
        advanceTimeBy(100)
        assertEquals("a transfer the abandon refused was lost", TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    /** An expired code's check, then Cancel refused: the transfer comes back with its wait. */
    @Test
    fun aRefusedDropAfterAnExpiredCheckBringsTheTransferBack() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vm.scanned(expiredOther)
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.cancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    /**
     * (D) A stopped move owed while a stale read-back saw a live transfer: that read supersedes it, so it is never told.
     * The one order that owes it there: a stale check sees the transfer and its reread fails (Back's way, no wait); the
     * screen's first read then fails, so its stopped-move read starts after that check's supersede; the stopped move
     * answers while a second check is busy (owed). Then Back's read sees the transfer while a new paste makes it stale.
     */
    @Test
    fun aStaleReadBackThatSawATransferSupersedesAnOwedStoppedMove() = runTest {
        vault.transferStopped = true
        val stopped = CompletableDeferred<Unit>()
        vault.stoppedGate = stopped
        val vm = waitingFor(120)
        val first = CompletableDeferred<Unit>() // the screen's first read
        val checkRead = CompletableDeferred<Unit>()
        val reread = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vault.waitingGates.addLast(checkRead)
        vault.waitingGates.addLast(reread)
        vm.paste()
        vm.setInput(other)
        vm.submitInput() // check A, its read held
        advanceTimeBy(100)
        vm.scan() // A is stale
        checkRead.complete(Unit) // A sees the transfer: Back's way kept, its reread held
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        reread.complete(Unit) // the reread fails: no wait behind
        advanceTimeBy(100)
        first.complete(Unit) // the first read fails now: the stopped move is read after A's supersede
        advanceTimeBy(100)
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.scanned(expiredOther) // check B, busy
        advanceTimeBy(100)
        stopped.complete(Unit) // answered while B is busy: owed
        advanceTimeBy(100)
        vault.waitingFailure = null
        val backRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(backRead)
        vm.back() // Back's read, held
        advanceTimeBy(100)
        vm.paste() // a new input: Back's read is stale
        backRead.complete(Unit) // it sees the transfer: staleReadBack, the supersede
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        vault.openCodeGate = null
        own.complete(Unit) // B ends stale, reading nothing
        advanceTimeBy(100)
        vault.waitingFailure = null
        vault.waitingTransfer = null
        vm.setInput(expiredOther)
        vm.submitInput() // a current check that finds nothing waiting would tell an owed stopped move
        advanceTimeBy(100)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
        assertFalse("a superseded stopped move was told", vm.uiState.value.step == TransferInStep.SESSION_ENDED)
    }

    /** Cancel while connecting, nothing read waiting: the drop's save fails and stops the device. The screen says so. */
    @Test
    fun aDropWhoseSaveFailsFromConnectingShowsTheStoppedDevice() = runTest {
        val vm = connecting()
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vault.transferDeviceStopped = true
        vm.cancel() // nothing read waiting: dropped
        advanceTimeBy(100)
        val s = vm.uiState.value
        assertEquals("a stopped device left a silent first step", CancelNotice.STOPPED, s.cancelNotice)
        assertTrue(s.cancelUnknown && s.cancelStopped)
        assertEquals(TransferInStep.COMPARE, s.step)
        val abandons = vault.calls.count { it == "abandonTransferIn" }
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull(vm.uiState.value.cancelNotice)
        assertEquals("leaving abandons nothing more", abandons, vault.calls.count { it == "abandonTransferIn" })
        assertTrue("the stopped session ends, the device not forgotten", "endStoppedTransferSession" in vault.calls)
    }

    /** The same failed save after the drop's read fails: still said, not a silent first step. */
    @Test
    fun aDropWhoseSaveFailsAndReadFailsShowsTheStoppedDevice() = runTest {
        val vm = connecting()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vault.transferDeviceStopped = true
        vm.cancel()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals(CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
        assertTrue(vm.uiState.value.cancelStopped)
        assertTrue(vm.back()) // leaves the stopped state, claiming nothing: no way back to a transfer is kept
        advanceTimeBy(100)
        vm.scan()
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull("Back read for a transfer after the stopped state was left", vm.uiState.value.error)
    }

    /** A stopped device a drop did not stop (its abandon went) is not this drop's to tell: the first step, no notice. */
    @Test
    fun aDropThatWentSaysNothingOfAStoppedDevice() = runTest {
        val vm = connecting()
        vault.transferDeviceStopped = true
        vm.cancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull(vm.uiState.value.cancelNotice)
        assertFalse(vm.uiState.value.cancelStopped)
    }

    /** A failed save that lands while a check is busy: the check keeps its screen (its own answer is shown). */
    @Test
    fun aDropWhoseSaveFailsKeepsABusyChecksScreen() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.scanned(expiredOther) // a check, held busy
        advanceTimeBy(100)
        vm.back()
        advanceTimeBy(100)
        vault.transferDeviceStopped = true
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals("the stopped notice took a busy check's screen", TransferInStep.INTRO, vm.uiState.value.step)
        assertFalse(vm.uiState.value.cancelStopped)
        vault.openCodeGate = null
        own.complete(Unit) // the check ends having started nothing: the stopped device is told now
        advanceTimeBy(100)
        assertEquals("a stopped device was left silent", CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
        assertTrue(vm.uiState.value.cancelStopped)
    }

    /** A drop that went but whose read-back failed keeps Back's way: a transfer paired just then is found by Back. */
    @Test
    fun aDropThatWentWhoseReadFailsKeepsBacksWay() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonKeepsPaired = true
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        abandon.complete(Unit) // went; its read-back fails
        advanceTimeBy(100)
        vault.waitingFailure = null
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals("Back lost its way to a transfer still listed", TransferInStep.COMPARE, vm.uiState.value.step)
    }

    /** Back's read to the first step after a failed save stopped the device: the stopped device is told. */
    @Test
    fun backsReadAfterAFailedSaveShowsTheStoppedDevice() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.scanned(expiredOther) // a check, held busy: the drop's end says nothing over it
        advanceTimeBy(100)
        vault.transferDeviceStopped = true
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        abandon.complete(Unit) // its read fails: Back's way kept
        advanceTimeBy(100)
        vm.scan() // a new input: the check ends stale on it and makes nothing up there
        vault.openCodeGate = null
        own.complete(Unit) // its read fails too
        advanceTimeBy(100)
        assertFalse("told over a new input", vm.uiState.value.cancelStopped)
        vault.waitingFailure = null
        assertTrue(vm.back()) // Back reads (its way kept) and finds nothing
        advanceTimeBy(100)
        assertEquals("a stopped device was left silent", CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
    }

    /** Cancel on the first step whose abandon went while the transfer was paired just then (kept): it is waited for. */
    @Test
    fun aDropThatWentWhilePairedComesBackWithItsWait() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vault.abandonKeepsPaired = true
        vault.calls.clear()
        vm.cancel()
        advanceTimeBy(100)
        assertEquals("a paired transfer was left behind a first step", TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue("its approval is not waited for", "awaitTransferIn" in vault.calls)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    /** The same, after a new input meanwhile: that input keeps its screen and the approval is waited for behind it. */
    @Test
    fun aDropThatWentWhilePairedBehindANewInputIsWaitedFor() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonKeepsPaired = true
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        vault.calls.clear()
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertTrue("its approval is not waited for", "awaitTransferIn" in vault.calls)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(1500)
        assertEquals("the approval went unnoticed", TransferInStep.DONE, vm.uiState.value.step)
    }

    /** On the connecting step (nothing waiting read), with the connection held. */
    private fun TestScope.connecting(): TransferInViewModel {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferHsResp = CompletableDeferred()
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(TransferInStep.CONNECTING, vm.uiState.value.step)
        return vm
    }
}
