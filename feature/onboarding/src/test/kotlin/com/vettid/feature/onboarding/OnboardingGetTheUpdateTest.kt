package com.vettid.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveFailure
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.ReleaseView
import com.vettid.core.data.vault.UpdateProgress
import com.vettid.core.data.vault.UpdateStep
import com.vettid.core.testing.FakeVault
import com.vettid.core.ui.components.LocalUpdateLink
import com.vettid.core.ui.components.UpdateLink
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

/**
 * (ANDROID-PLAN 0.1.153 §4) "Get the update" goes with `release_log_update_app` on each screen that can show it (enroll,
 * recovery and its opening, the move's finish, the update), and with no other failure there.
 */
@RunWith(RobolectricTestRunner::class)
class OnboardingGetTheUpdateTest {
    @get:Rule
    val rule = createComposeRule()

    private var opened = 0

    private inline fun <reified T> proxy(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { p, m, args ->
        when {
            m.name == "equals" -> p === args?.firstOrNull()
            m.name == "hashCode" -> System.identityHashCode(p)
            m.returnType == Boolean::class.javaPrimitiveType -> false
            else -> null
        }
    } as T

    private val release = ReleaseView(3, "aa".repeat(48), "active", null, "")
    private fun rel(n: Long) = ReleaseView(n, "%02d".format(n).repeat(48), "active", null, "https://vettid.org/r/$n")

    private val flowActions = object : ReleaseUpdateFlowActions {
        override fun setPin(v: String) = Unit
        override fun retry() = Unit
        override fun askAbandon() = Unit
        override fun dismissAbandon() = Unit
        override fun confirmAbandon() = Unit
        override fun finish() = Unit
    }

    private fun show(content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(
            LocalUpdateLink provides UpdateLink {
                opened++
                null
            },
            content = content,
        )
    }

    private fun hasButton() {
        val button = rule.onNodeWithTag("get_the_update").assertExists()
        // Into view where the screen scrolls; some panes are hosted by a screen that does the scrolling.
        runCatching { button.performScrollTo() }
        button.performClick()
        assertEquals(1, opened)
    }

    private fun noButton() = rule.onNodeWithTag("get_the_update").assertDoesNotExist()

    private fun enroll(kind: FailureKind) = show { PinCreateScreen(OnboardingUiState(error = kind), proxy()) }

    @Test fun enroll() = enroll(FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun enrollOther() = enroll(FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    private fun recoverCheck(kind: FailureKind) = show {
        RecoverContent(
            RecoverUiState(step = RecoverStep.PIN, preflightError = kind), proxy(), {}, {}, {},
        )
    }

    @Test fun recoveryReleaseCheck() = recoverCheck(FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun recoveryReleaseCheckOther() = recoverCheck(FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    private fun recoverError(kind: FailureKind) = show {
        RecoverContent(
            RecoverUiState(step = RecoverStep.PIN, preflight = PreflightInfo(release, 0, false, false, null), error = kind),
            proxy(), {}, {}, {},
        )
    }

    @Test fun recoveryUnlock() = recoverError(FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun recoveryUnlockOther() = recoverError(FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    private fun open(step: OpenStep, kind: FailureKind) {
        val vault = FakeVault()
        val vm = RecoveryOpenViewModel(vault, vault)
        show { RecoveryOpenPane(RecoveryOpenUiState(step = step, failure = kind), vm, onNewCode = null) }
    }

    @Test fun recoveryOpenNoAnswer() = open(OpenStep.ANSWERED, FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun recoveryOpenNoAnswerOther() = open(OpenStep.ANSWERED, FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    @Test fun recoveryOpenFinish() = open(OpenStep.FINISH, FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun recoveryOpenFinishOther() = open(OpenStep.FINISH, FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    private fun finishMove(kind: FailureKind) {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        show { FinishMovePane(FinishMoveUiState(pin = "975310", failure = kind), vm, onDone = {}) }
    }

    @Test fun finishMove() = finishMove(FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun finishMoveOther() = finishMove(FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    private fun update(step: UpdateStep, kind: FailureKind) {
        val p = UpdateProgress(step, rel(4), rel(5), failure = kind, vaultOpen = false)
        show { ReleaseUpdateFlowContent(ReleaseUpdateFlowUiState(progress = p, required = true), flowActions) }
    }

    @Test fun updateFailed() = update(UpdateStep.FAILED, FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun updateFailedOther() = update(UpdateStep.FAILED, FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    @Test fun updateNewReleaseFailed() = update(UpdateStep.NEW_RELEASE_FAILED, FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun updateNewReleaseFailedOther() = update(UpdateStep.NEW_RELEASE_FAILED, FailureKind.RELEASE_LOG_FAILED).let { noButton() }

    private fun unlockMove(kind: FailureKind) = show {
        UnlockContent(
            UnlockUiState(loading = false, preflight = PreflightInfo(release, 3, false, false, null), moveFailure = MoveFailure(kind)),
            proxy(),
        )
    }

    @Test fun unlockFinishTheMove() = unlockMove(FailureKind.RELEASE_LOG_UPDATE_APP).let { hasButton() }

    @Test fun unlockFinishTheMoveOther() = unlockMove(FailureKind.RELEASE_LOG_FAILED).let { noButton() }
}
