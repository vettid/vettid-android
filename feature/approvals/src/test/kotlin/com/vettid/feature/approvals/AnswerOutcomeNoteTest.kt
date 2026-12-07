package com.vettid.feature.approvals

import androidx.lifecycle.SavedStateHandle
import com.vettid.core.data.social.AnswerOutcome
import com.vettid.core.data.social.Approval
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeSocial
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * (ANDROID-PLAN §4 "The approvals indicator" 9, GC #20099) A request's screen notes what its answer came to, for the list's row:
 * a failure where the answer may not have reached the vault, one the vault refused, nothing for a plain success.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnswerOutcomeNoteTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val now = Instant.parse("2026-10-04T12:00:00Z")
    private val auth = Approval.Authentication("a1", "c1", null, now, null, "Sam")
    private val social = FakeSocial().apply { approvals.value = listOf(auth) }
    private val items = com.vettid.core.testing.FakeItems()

    private fun detail() = ApprovalDetailViewModel(
        SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to auth.key)), social, items, com.vettid.core.testing.FakeDevices(), FakeVault(),
        social, com.vettid.core.testing.FakePairing(),
    )

    private suspend fun kotlinx.coroutines.test.TestScope.answered(failure: VaultFailure?): AnswerOutcome? {
        val vm = detail()
        advanceUntilIdle()
        if (failure != null) social.fail["approveAuthentication"] = failure else social.fail.remove("approveAuthentication")
        vm.setPassword("pw")
        vm.approve()
        advanceUntilIdle()
        return social.answerOutcomes.value[auth.key]
    }

    @Test
    fun anAnswerThatMayNotHaveReachedTheVaultIsNotSent() = runTest {
        for (kind in listOf(FailureKind.NETWORK, FailureKind.NO_RESPONSE)) {
            assertEquals(kind.name, AnswerOutcome.NOT_SENT, answered(VaultFailure(kind)))
        }
    }

    @Test
    fun anAnswerTheVaultRefusedIsNotAccepted() = runTest {
        val refused = listOf(FailureKind.BAD_PASSWORD, FailureKind.BACKOFF, FailureKind.CREDENTIAL_LOCKED, FailureKind.OWNER_CHECK_REQUIRED)
        for (kind in refused) {
            assertEquals(kind.name, AnswerOutcome.NOT_ACCEPTED, answered(VaultFailure(kind)))
        }
    }

    @Test
    fun aPlainSuccessClearsWhatWasNoted() = runTest {
        answered(VaultFailure(FailureKind.NETWORK))
        assertEquals(null, answered(null))
        assertEquals(auth.key to null, social.notedAnswers.last())
    }

    /** The list's state carries what is noted, for each row. */
    @Test
    fun theListCarriesTheOutcomes() = runTest {
        val vm = ApprovalsViewModel(social, social, FakeVault(), com.vettid.core.testing.FakeDevices(), items)
        social.noteAnswer(auth.key, AnswerOutcome.NOT_ACCEPTED)
        advanceUntilIdle()
        assertEquals(mapOf(auth.key to AnswerOutcome.NOT_ACCEPTED), vm.uiState.value.outcomes)
    }
}
