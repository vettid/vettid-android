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
 * (owner a, GC #20806, GC #20854) A confirmed "Cancel the move" that did not cancel says why on the comparison screen: refused
 * from minute 10, or not reached (the abandon, or its read-back, failed). A cancel that took says nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInCancelNoticeTest : TransferInWaitingFixture() {
    @Test
    fun refusedFromMinuteTen() = runTest {
        val vm = waitingFor(595)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    @Test
    fun notReachedWhenTheAbandonFails() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
    }

    /** The abandon went, but neither read-back could say whether it took: the screen stays, and says so. */
    @Test
    fun notReachedWhenTheReadBackFailsTwice() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vm.confirmCancel()
        vault.waitingFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.UNKNOWN, vm.uiState.value.cancelNotice)
        // (#491 pair, M1) Not the old code with a frozen countdown: whether it took is not known, so no code is shown.
        assertTrue(vm.uiState.value.cancelUnknown)
        assertEquals(null, vm.uiState.value.sas)
    }

    /** (#491 pair, M1) A read failing with another error (the session, the fallback read) is no answer either: unknown. */
    @Test
    fun aReadBackThatThrowsIsUnknown() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vm.confirmCancel()
        vault.waitingThrows = IllegalStateException("no session")
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue(vm.uiState.value.cancelUnknown)
    }

    /** (#491 pair) A waiting transfer read again (Cancel's retry finding it) ends the unknown, its code shown again. */
    @Test
    fun theUnknownEndsWhenTheTransferIsReadAgain() = runTest {
        val vm = waitingFor(60)
        val waiting = vault.waitingTransfer
        advanceTimeBy(100)
        vm.cancel()
        vm.confirmCancel()
        vault.waitingFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.cancelUnknown)
        // The retry finds the transfer still waiting (its abandon refused from minute 10): its code is shown again.
        vault.waitingFailure = null
        vault.waitingTransfer = waiting
        vault.abandonFailure = FakeVault.failure(FailureKind.BUSY, MoveRepository.CODE_TRANSFER_SETTLING)
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(false, vm.uiState.value.cancelUnknown)
        assertEquals(waiting?.sas, vm.uiState.value.sas)
    }

    /** (Review M1, M2) The first read-back fails, the second finds the transfer kept (an approval landed): the move goes on. */
    @Test
    fun aSecondReadThatFindsTheTransferIsRefused() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vault.waitingGates.addLast(second)
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        first.complete(Unit) // the first read-back fails
        advanceTimeBy(100)
        vault.waitingFailure = null
        second.complete(Unit) // the second finds the transfer
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    /** (Review M1) The first read-back fails, the second finds nothing: the cancel took, and the waiting code starts. */
    @Test
    fun aSecondReadThatFindsNothingStartsTheWaitingCode() = runTest {
        val vm = waitingFor(120)
        pasteBeforeTheReadBack(vm, other)
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(first)
        vault.waitingGates.addLast(second)
        vm.confirmCancel()
        advanceTimeBy(100)
        vault.waitingFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        first.complete(Unit)
        advanceTimeBy(100)
        vault.waitingFailure = null
        second.complete(Unit)
        advanceTimeBy(100)
        assertEquals(other, vault.lastTransferCode)
        assertNull(vm.uiState.value.cancelNotice)
    }

    /** (Review L2) A drop whose save failed (not a vault failure): not reached. */
    @Test
    fun aFailedSaveIsNotReached() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        // As the device: a drop whose save failed has cleared memory first (VaultDevice.saveDropOrStop), so a read-back finds
        // nothing, while the file still holds the transfer.
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved") // as the guard hands on the device's
        vault.abandonFailureDrops = true
        vm.confirmCancel()
        advanceTimeBy(100)
        val s = vm.uiState.value
        assertEquals(CancelNotice.UNKNOWN, s.cancelNotice)
        assertEquals("never read as cancelled", TransferInStep.COMPARE, s.step)
        assertTrue(s.cancelUnknown)
        assertEquals("no code shown", null, s.sas)
    }

    /** (Review L1) "Couldn't cancel… try again" turns into "can't be stopped now" once the settlement window begins. */
    @Test
    fun notReachedTurnsRefusedWhenSettling() = runTest {
        val vm = waitingFor(590)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
        advanceTimeBy(15_000)
        assertTrue(vm.uiState.value.settling)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    /** An approval that landed during the abandon is kept, and the move goes on: it can't be stopped now. */
    @Test
    fun anApprovalKeptDuringTheAbandonIsRefused() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vault.abandonKeepsPaired = true
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(CancelNotice.REFUSED, vm.uiState.value.cancelNotice)
    }

    @Test
    fun aCancelThatTookSaysNothing() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull(vm.uiState.value.cancelNotice)
    }

    /** The notice goes when the transfer ends (here: approved), and a new cancel starts without it. */
    @Test
    fun theNoticeGoesWhenTheTransferEndsOrAnotherCancelStarts() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
        val gate = CompletableDeferred<Unit>()
        vault.abandonGate = gate
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertNull("a new cancel starts without it", vm.uiState.value.cancelNotice)
        gate.complete(Unit)
        advanceTimeBy(100)
        assertEquals(CancelNotice.NOT_REACHED, vm.uiState.value.cancelNotice)
        vault.transferApproval.complete(Unit)
        advanceTimeBy(100)
        assertEquals(TransferInStep.DONE, vm.uiState.value.step)
        assertNull(vm.uiState.value.cancelNotice)
    }

    /** Into the unknown state: the abandon went, both read-backs failed. */
    private fun kotlinx.coroutines.test.TestScope.unknown(): TransferInViewModel {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vm.confirmCancel()
        vault.waitingFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.cancelUnknown)
        vault.waitingFailure = null
        return vm
    }

    /** (#491 pair, M1) A retry from the unknown state whose drop is not saved (as on the device) stays unknown. */
    @Test
    fun aRetryFromUnknownThatFailsStaysUnknown() = runTest {
        val vm = unknown()
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
        vault.abandonFailureDrops = true
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue(vm.uiState.value.cancelUnknown)
    }

    /** (#491 pair, M1) Back out of the unknown state asks first, and a failed cancel then stays unknown too. */
    @Test
    fun backOutOfUnknownStaysUnknownWhenItFails() = runTest {
        val vm = unknown()
        assertTrue(vm.back())
        assertTrue(vm.uiState.value.confirmCancel)
        vault.abandonFailure = FakeVault.failure(FailureKind.NETWORK, "network")
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue(vm.uiState.value.cancelUnknown)
    }

    /** Only an abandon that went and a read-back that found nothing is cancelled: then the first step. */
    @Test
    fun aRetryThatGoesAndFindsNothingIsCancelled() = runTest {
        val vm = unknown()
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
    }

    /**
     * (#491 pair, the lead's ruling) A drop not saved stopped this phone's transfer device: the unknown state says so, and its
     * way out (its button, and Back) goes to the first step, claiming nothing.
     */
    @Test
    fun aStoppedDeviceSaysSoAndLeavesClaimingNothing() = runTest {
        for (byBack in listOf(false, true)) {
            vault.abandonFailure = null
            vault.abandonFailureDrops = false
            vault.transferDeviceStopped = false
            val vm = waitingFor(60)
            advanceTimeBy(100)
            vm.cancel()
            vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "drop_not_saved")
            vault.abandonFailureDrops = true
            vault.transferDeviceStopped = true
            vm.confirmCancel()
            advanceTimeBy(100)
            val s = vm.uiState.value
            assertEquals(CancelNotice.STOPPED, s.cancelNotice)
            assertTrue(s.cancelUnknown && s.cancelStopped)
            val abandons = vault.calls.count { it == "abandonTransferIn" }
            if (byBack) assertTrue(vm.back()) else vm.leaveStopped()
            advanceTimeBy(100)
            val after = vm.uiState.value
            assertEquals(TransferInStep.INTRO, after.step)
            assertEquals(null, after.cancelNotice)
            assertEquals(false, after.cancelStopped)
            assertEquals("leaving abandons nothing more", abandons, vault.calls.count { it == "abandonTransferIn" })
            assertTrue("the stopped session ends, the device not forgotten", "endStoppedTransferSession" in vault.calls)
        }
    }

    /** Not stopped, the way out does nothing: Cancel is the only way on from the unknown state. */
    @Test
    fun leaveStoppedDoesNothingUnlessStopped() = runTest {
        val vm = unknown()
        vm.leaveStopped()
        assertEquals(TransferInStep.COMPARE, vm.uiState.value.step)
        assertTrue(vm.uiState.value.cancelUnknown)
    }

    /**
     * (#491 last look, Low) The drop saved, but settling the dropped transfer failed to save (it throws out of the abandon, not
     * stopping the device): the unknown state, and a retry that goes and finds nothing is then truly cancelled.
     */
    @Test
    fun aFailedSettleSaveIsUnknownThenARetryCancels() = runTest {
        val vm = waitingFor(60)
        advanceTimeBy(100)
        vm.cancel()
        vault.abandonFailure = FakeVault.failure(FailureKind.OTHER, "settle_not_saved")
        vault.abandonFailureDrops = true
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(CancelNotice.UNKNOWN, vm.uiState.value.cancelNotice)
        assertFalse(vm.uiState.value.cancelStopped)
        vault.abandonFailure = null
        vm.cancel()
        vm.confirmCancel()
        advanceTimeBy(100)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertEquals(null, vm.uiState.value.cancelNotice)
    }
}
