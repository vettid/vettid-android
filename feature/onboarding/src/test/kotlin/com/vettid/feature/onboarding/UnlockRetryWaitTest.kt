package com.vettid.feature.onboarding

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.ReleaseView
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

/**
 * (Owner a, #28178) The vault's relay refused its registration and asked to wait: the screen keeps the generic text, adds
 * the existing "Try again in …" line as a countdown, and leaves the PIN field usable (the wait is advice).
 */
@RunWith(RobolectricTestRunner::class)
class UnlockRetryWaitTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = Proxy.newProxyInstance(UnlockActions::class.java.classLoader, arrayOf(UnlockActions::class.java)) { _, _, _ ->
        null
    } as UnlockActions

    private val release = ReleaseView(3, "aa".repeat(48), "active", null, "")
    private val ok = UnlockUiState(loading = false, preflight = PreflightInfo(release, 3, false, false, null))

    @Test
    fun theWaitIsCountedDownBesideTheGenericTextAndThePinStaysUsable() {
        val s = ok.copy(message = UnlockMessage.Failed(FailureKind.RETRY, "retry"), retryWaitSeconds = 120)
        rule.setContent { UnlockContent(s, actions) }
        rule.onNodeWithTag("unlock_failed").assertExists()
        rule.onNodeWithText("The service was too slow just now. Nothing was used or changed. Try again.").assertExists()
        rule.onNodeWithTag("unlock_retry_wait").assertExists()
        rule.onNodeWithText("Try again in", substring = true).assertExists()
        rule.onNodeWithTag("unlock_pin").assertIsEnabled()
    }

    /** Not beside another message, and not alone once typing cleared the RETRY text. */
    @Test
    fun theLineGoesWithTheRetryText() {
        rule.setContent { UnlockContent(ok.copy(message = null, retryWaitSeconds = 120), actions) }
        rule.onNodeWithTag("unlock_retry_wait").assertDoesNotExist()
    }

    @Test
    fun notBesideAnotherFailure() {
        val s = ok.copy(message = UnlockMessage.Failed(FailureKind.OTHER, "return_not_started"), retryWaitSeconds = 120)
        rule.setContent { UnlockContent(s, actions) }
        rule.onNodeWithTag("unlock_retry_wait").assertDoesNotExist()
    }

    @Test
    fun noWaitNoLine() {
        rule.setContent { UnlockContent(ok.copy(message = UnlockMessage.Failed(FailureKind.RETRY, "retry")), actions) }
        rule.onNodeWithTag("unlock_retry_wait").assertDoesNotExist()
    }
}
