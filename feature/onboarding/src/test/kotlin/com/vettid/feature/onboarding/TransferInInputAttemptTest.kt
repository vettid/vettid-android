package com.vettid.feature.onboarding

import com.vettid.core.crypto.invite.InviteKind
import com.vettid.core.crypto.invite.InviteQr
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.SetupStage
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * A code check's result is bound to the input attempt it was made for: a check that outlives Back from a first step, a
 * new scan or paste, or [TransferInViewModel.again] writes nothing on the new step and starts nothing; a current check
 * still shows its text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferInInputAttemptTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val vault = FakeVault(AppPhase.Setup(SetupStage.VAULT_ELSEWHERE))

    private fun qr(exp: Instant = Instant.now().plusSeconds(600)) = String(
        InviteQr(
            InviteKind.APP, "https://relay.vettid.test", "abcdefghijklmnopqrstuvwxyz", ByteArray(32) { 1 }, ByteArray(32) { 2 },
            exp.epochSecond,
        ).marshal(),
    )

    private val expired = qr(exp = Instant.now().minusSeconds(60))

    /** A view model past its first read-back, with an expired code's check held at its own-code question. */
    private fun TestScope.expiredCheckHeld(onPaste: Boolean = false): Pair<TransferInViewModel, CompletableDeferred<Unit>> {
        val vm = TransferInViewModel(vault, vault, vault)
        advanceUntilIdle()
        val held = CompletableDeferred<Unit>()
        vault.openCodeGate = held
        if (onPaste) {
            vm.paste()
            vm.setInput(expired)
            vm.submitInput()
        } else {
            vm.scan()
            vm.scanned(expired)
        }
        advanceTimeBy(100)
        return vm to held
    }

    private fun TestScope.release(held: CompletableDeferred<Unit>) {
        vault.openCodeGate = null
        held.complete(Unit)
        advanceTimeBy(100)
    }

    @Test
    fun anExpiredCodeCheckedAcrossBackWritesNothingOnTheFirstStep() = runTest {
        val (vm, held) = expiredCheckHeld()
        vm.back()
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        release(held)
        assertEquals(TransferInStep.INTRO, vm.uiState.value.step)
        assertNull("no \"expired\" on the first step", vm.uiState.value.inputProblem)
    }

    @Test
    fun anExpiredCodeCheckedAcrossBackAndANewScanWritesNothingOnIt() = runTest {
        val (vm, held) = expiredCheckHeld()
        vm.back()
        vm.scan()
        release(held)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertNull("no \"expired\" on the fresh scan", vm.uiState.value.inputProblem)
        assertFalse(vm.uiState.value.busy)
    }

    @Test
    fun anExpiredCodeCheckedAcrossANewScanWritesNothingOnIt() = runTest {
        val (vm, held) = expiredCheckHeld(onPaste = true)
        vm.scan()
        release(held)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertNull(vm.uiState.value.inputProblem)
    }

    @Test
    fun anExpiredCodeCheckedAcrossANewPasteWritesNothingOnIt() = runTest {
        val (vm, held) = expiredCheckHeld()
        vm.paste()
        release(held)
        assertEquals(TransferInStep.PASTE, vm.uiState.value.step)
        assertNull(vm.uiState.value.inputProblem)
    }

    /** The current check still shows its text. */
    @Test
    fun aCurrentExpiredCodeCheckShowsItsText() = runTest {
        val (vm, held) = expiredCheckHeld()
        release(held)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertEquals(FailureKind.INVITE_EXPIRED, vm.uiState.value.inputProblem)
    }

    /** The open transfer's own expired code, checked across Back and a new scan, starts nothing for the old code. */
    @Test
    fun anOwnExpiredCodeCheckedAcrossBackAndANewScanStartsNothing() = runTest {
        vault.openTransferCode = expired
        val (vm, held) = expiredCheckHeld()
        vm.back()
        vm.scan()
        vault.calls.clear()
        release(held)
        assertFalse("the old code was started", "transferIn" in vault.calls)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertNull(vm.uiState.value.inputProblem)
    }

    /** A valid code's check that outlives Back and a new scan starts nothing for the old code. */
    @Test
    fun aValidCodeCheckedAcrossBackAndANewScanStartsNothing() = runTest {
        val vm = TransferInViewModel(vault, vault, vault)
        advanceUntilIdle()
        val held = CompletableDeferred<Unit>()
        vault.waitingGates.addLast(held) // the check's read of a waiting transfer
        vm.scan()
        vm.scanned(qr())
        advanceTimeBy(100)
        vm.back()
        vm.scan()
        vault.calls.clear()
        held.complete(Unit)
        advanceTimeBy(100)
        assertFalse("the old code was started", "transferIn" in vault.calls)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.inputProblem)
    }

    /** A connection's refusal that comes after the steps started again writes nothing on the new step. */
    @Test
    fun aRefusalAfterAgainWritesNothingOnTheNewStep() = runTest {
        val vm = TransferInViewModel(vault, vault, vault)
        advanceUntilIdle()
        val resp = CompletableDeferred<String>()
        vault.transferHsResp = resp
        vm.scan()
        vm.scanned(qr())
        advanceTimeBy(100)
        assertEquals(TransferInStep.CONNECTING, vm.uiState.value.step)
        vm.again()
        resp.completeExceptionally(FakeVault.failure(FailureKind.INVITE_INVALID))
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertNull("no refusal text on the new step", vm.uiState.value.inputProblem)
    }

    /** A current connection's refusal still shows its text. */
    @Test
    fun aCurrentRefusalShowsItsText() = runTest {
        val vm = TransferInViewModel(vault, vault, vault)
        advanceUntilIdle()
        val resp = CompletableDeferred<String>()
        vault.transferHsResp = resp
        vm.scan()
        vm.scanned(qr())
        advanceTimeBy(100)
        resp.completeExceptionally(FakeVault.failure(FailureKind.INVITE_INVALID))
        advanceTimeBy(100)
        assertEquals(TransferInStep.SCAN, vm.uiState.value.step)
        assertEquals(FailureKind.INVITE_INVALID, vm.uiState.value.inputProblem)
    }
}
