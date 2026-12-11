package com.vettid.feature.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.ReleaseView
import com.vettid.core.ui.components.LocalUpdateLink
import com.vettid.core.ui.components.UpdateLink
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

/**
 * (ANDROID-PLAN 0.1.153 §4) On the unlock screen, "Get the update" goes with `release_log_update_app`, from the release
 * check before the PIN and from an unlock, and with no other failure; no app for the address keeps the message and button.
 */
@RunWith(RobolectricTestRunner::class)
class UnlockGetTheUpdateTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = Proxy.newProxyInstance(UnlockActions::class.java.classLoader, arrayOf(UnlockActions::class.java)) { p, m, args ->
        when (m.name) {
            "equals" -> p === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(p)
            else -> null
        }
    } as UnlockActions

    private val release = ReleaseView(3, "aa".repeat(48), "active", null, "")
    private val ok = UnlockUiState(loading = false, preflight = PreflightInfo(release, 3, false, false, null))

    private var opened = 0

    private fun show(s: UnlockUiState, address: String? = null) = rule.setContent {
        CompositionLocalProvider(
            LocalUpdateLink provides UpdateLink {
                opened++
                address
            },
        ) { UnlockContent(s, actions) }
    }

    @Test
    fun theReleaseChecksUpdateTheAppHasTheButton() {
        show(UnlockUiState(loading = false, preflightError = FailureKind.RELEASE_LOG_UPDATE_APP))
        rule.onNodeWithTag("unlock_preflight_error").assertExists()
        rule.onNodeWithTag("get_the_update").performScrollTo().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun anUnlocksUpdateTheAppHasTheButtonAndNoAppKeepsIt() {
        show(ok.copy(message = UnlockMessage.Failed(FailureKind.RELEASE_LOG_UPDATE_APP, null)), "https://vettid.org/download/")
        rule.onNodeWithTag("get_the_update").performScrollTo().performClick()
        rule.onNodeWithTag("get_the_update_failed").assertExists()
        rule.onNodeWithTag("unlock_failed").assertExists()
        rule.onNodeWithTag("get_the_update").assertExists()
    }

    @Test
    fun theReleaseChecksOtherFailureHasNoButton() {
        show(UnlockUiState(loading = false, preflightError = FailureKind.RELEASE_LOG_FAILED))
        rule.onNodeWithTag("unlock_preflight_error").assertExists()
        rule.onNodeWithTag("get_the_update").assertDoesNotExist()
    }

    @Test
    fun anUnlocksOtherFailureHasNoButton() {
        show(ok.copy(message = UnlockMessage.Failed(FailureKind.RELEASE_LOG_FAILED, null)))
        rule.onNodeWithTag("unlock_failed").assertExists()
        rule.onNodeWithTag("get_the_update").assertDoesNotExist()
    }
}
