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
 * A drop whose save fails stops this phone's transfer device (the stopped notice, once no check is busy), a drop that went
 * is read back, and Back waits for a drop still on its way.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInStoppedDeviceTest : TransferInWaitingFixture() {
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

    /** A drop that went whose read-back fails twice: whether a transfer still waits is not known (the unknown state). */
    @Test
    fun aDropThatWentWhoseReadFailsIsNotKnown() = runTest {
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
        abandon.complete(Unit) // went; both reads fail
        advanceTimeBy(100)
        assertTrue("a drop that went with its reads failed left a silent first step", vm.uiState.value.cancelUnknown)
        assertEquals(CancelNotice.UNKNOWN, vm.uiState.value.cancelNotice)
    }

    /** A drop that went whose first read fails is read once more: a transfer paired just then is still waited for. */
    @Test
    fun aDropThatWentReadsOnceMoreWhenItsReadFails() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonKeepsPaired = true
        vm.cancel()
        advanceTimeBy(100)
        vm.scan()
        val read1 = CompletableDeferred<Unit>()
        val read2 = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(read1)
        vault.waitingGates.addLast(read2)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        abandon.complete(Unit)
        advanceTimeBy(100)
        read1.complete(Unit) // fails
        advanceTimeBy(100)
        vault.waitingFailure = null
        vault.calls.clear()
        read2.complete(Unit) // succeeds: still listed
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertTrue("a transfer paired just then is not waited for", "awaitTransferIn" in vault.calls)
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

    /**
     * (#511 review, codex 1) The screen's startup read saw the transfer; meanwhile the member took a new code (confirmed,
     * the transfer abandoned) and cancelled it: that old read brings nothing back.
     */
    @Test
    fun aStaleStartupReadRevivesNothing() = runTest {
        val first = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first) // the screen's startup read, held
        val vm = waitingFor(120)
        advanceTimeBy(100)
        val listed = vault.waitingTransfer
        vault.transferHsResp = CompletableDeferred()
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.confirmCancel)
        vm.confirmCancel() // the transfer abandoned, the new code connecting
        advanceTimeBy(100)
        assertEquals(TransferInStep.CONNECTING, vm.uiState.value.step)
        vm.cancel() // nothing waiting: dropped
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        vault.waitingTransfer = listed // as the startup read saw it
        vault.calls.clear()
        first.complete(Unit)
        advanceTimeBy(100)
        assertEquals("a stale startup read revived a discarded transfer", TransferInStep.INTRO, vm.uiState.value.step)
        assertFalse("a discarded transfer was waited for", "awaitTransferIn" in vault.calls)
    }

    /** (#511 review, codex 2) Back on the first step while a drop's abandon runs is held: the stopped device is then told. */
    @Test
    fun backDuringAnUnresolvedDropWaitsForIt() = runTest {
        val vm = connecting()
        val abandon = CompletableDeferred<Unit>()
        vault.abandonGate = abandon
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vm.cancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertTrue("Back left the screen during an unresolved drop", vm.back())
        vault.transferDeviceStopped = true
        abandon.complete(Unit)
        advanceTimeBy(100)
        assertEquals(CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
    }

    /** The same hold is bounded: an abandon that does not end leaves the unknown state (Cancel tries again). */
    @Test
    fun backDuringAStuckDropIsBounded() = runTest {
        val vm = connecting()
        vault.abandonGate = CompletableDeferred() // never ends
        vm.cancel()
        advanceTimeBy(100)
        assertTrue(vm.back())
        advanceTimeBy(TransferDrops.WAIT_MS + 100)
        assertTrue("a stuck drop left a silent first step", vm.uiState.value.cancelUnknown)
        assertEquals(CancelNotice.UNKNOWN, vm.uiState.value.cancelNotice)
    }

    /** (Fable M7) The stopped device is told only on a first step: a new code's comparison keeps its screen. */
    @Test
    fun aStoppedDeviceIsNotToldOverANewCodesComparison() = runTest {
        val first = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first) // the screen's startup read, held
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vm.paste()
        vm.setInput(other)
        vm.submitInput()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertFalse(vm.uiState.value.busy)
        vault.transferDeviceStopped = true
        first.complete(Unit) // nothing waits: the startup read looks for a stopped device
        advanceTimeBy(100)
        assertFalse("the stopped notice took a new code's comparison", vm.uiState.value.cancelStopped)
        assertNull(vm.uiState.value.cancelNotice)
    }

    /** (Fable M11) A drop that took clears Back's way: Back from a new scan reads nothing for the dropped transfer. */
    @Test
    fun aDropThatTookClearsBacksWay() = runTest {
        val vm = waitingFor(120)
        advanceTimeBy(100)
        vm.scan()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vault.waitingFailure = FakeVault.failure(FailureKind.NO_RESPONSE, "x")
        vm.cancel() // refused, its read failed: Back's way kept
        advanceTimeBy(100)
        vault.abandonFailure = null
        vault.waitingFailure = null
        vm.scan()
        vm.cancel() // this one took
        advanceTimeBy(100)
        vm.scan()
        val gate = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(gate)
        assertTrue(vm.back())
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertEquals("Back read for a dropped transfer", 1, vault.waitingGates.size)
    }

    /** The screen opens with nothing waiting on a stopped device: the startup read tells it. */
    @Test
    fun theStartupReadTellsAStoppedDevice() = runTest {
        vault.transferDeviceStopped = true
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        assertEquals(CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
    }

    /** A code refused here (not a transfer code) on a stopped device: told then too. */
    @Test
    fun aLocallyRefusedCodeTellsAStoppedDevice() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferDeviceStopped = true
        vm.paste()
        vm.setInput("not a transfer code")
        vm.submitInput()
        assertEquals(CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
    }

    /** Told once per stopped session: left, and a code refused before the session's end is through, it is not told again. */
    @Test
    fun aStoppedDeviceIsToldOncePerSession() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        vault.transferDeviceStopped = true
        vm.paste()
        vm.setInput("not a transfer code")
        vm.submitInput()
        assertTrue(vm.uiState.value.cancelStopped)
        assertTrue(vm.back()) // leaves it; the session's end is on its way
        vm.paste()
        vm.setInput("not a transfer code")
        vm.submitInput() // before that end
        assertFalse("the stopped device was told again", vm.uiState.value.cancelStopped)
        assertEquals(FailureKind.INVITE_INVALID, vm.uiState.value.inputProblem)
    }

    /** A valid code's check that ends stale on a new input, on a stopped device: told at its end. */
    @Test
    fun aStaleCheckTellsAStoppedDevice() = runTest {
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100)
        val checkRead = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(checkRead)
        vm.paste()
        vm.setInput(other)
        vm.submitInput() // its read held
        advanceTimeBy(100)
        vm.scan() // a new input: the check is stale
        vault.transferDeviceStopped = true
        checkRead.complete(Unit)
        advanceTimeBy(100)
        assertEquals(CancelNotice.STOPPED, vm.uiState.value.cancelNotice)
    }

    /**
     * Leaving the stopped state claims nothing, a stopped move owed meanwhile included: a later check that starts nothing
     * does not show "The move stopped on this phone".
     */
    @Test
    fun leavingTheStoppedStateDropsAnOwedStoppedMove() = runTest {
        vault.transferStopped = true
        val stopped = CompletableDeferred<Unit>()
        vault.stoppedGate = stopped
        val vm = waitingFor(120)
        vault.waitingTransfer = null
        advanceTimeBy(100) // nothing waits: the stopped move is read, held
        val own = CompletableDeferred<Unit>()
        vault.openCodeGate = own
        vm.paste()
        vm.setInput(expiredOther)
        vm.submitInput() // a check, busy
        advanceTimeBy(100)
        stopped.complete(Unit) // answered while the check is busy: owed
        advanceTimeBy(100)
        vault.transferDeviceStopped = true
        vault.openCodeGate = null
        own.complete(Unit) // the check starts nothing: the stopped device is told first
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.cancelStopped)
        assertTrue(vm.back()) // left
        advanceTimeBy(100)
        vm.paste()
        vm.setInput(expiredOther)
        vm.submitInput() // a later check that starts nothing
        advanceTimeBy(100)
        assertFalse("an owed stopped move outlived leaving the stopped state", vm.uiState.value.step == TransferInStep.SESSION_ENDED)
    }
}

