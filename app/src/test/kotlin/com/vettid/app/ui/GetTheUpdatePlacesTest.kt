package com.vettid.app.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vettid.core.data.vault.CanaryManifestRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.ui.components.LocalUpdateLink
import com.vettid.core.ui.components.UpdateLink
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * (ANDROID-PLAN 0.1.153 §4) "Get the update" goes with `release_log_update_app` in the app's own places (the release
 * gate's failed check and the canary manifest's refusal), and with no other failure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class GetTheUpdatePlacesTest {
    @get:Rule
    val rule = createComposeRule()

    private var opened = 0
    private val link = UpdateLink {
        opened++
        null
    }

    private fun gate(failure: FailureKind) = rule.setContent {
        CompositionLocalProvider(LocalUpdateLink provides link) {
            ReleaseRequiredGate(
                screen = OpenAppScreen.RELEASE_CHECK,
                failure = failure,
                onTryAgain = {},
                onAccount = {},
                alarm = null,
                relayRefused = false,
                vaultKeys = com.vettid.core.vault.VaultDevice.VaultKeys.FINE,
                deletionBanner = { false },
            )
        }
    }

    private fun canary(code: String?) = rule.setContent {
        CompositionLocalProvider(LocalUpdateLink provides link) {
            CanaryManifestDialog(CanaryManifestPrompt.Refused(code), {}, {})
        }
    }

    @Test
    fun theGatesUpdateTheAppHasTheButtonAndTryAgain() {
        gate(FailureKind.RELEASE_LOG_UPDATE_APP)
        rule.onNodeWithTag("release_check_retry").assertExists()
        rule.onNodeWithText("Get the update").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun theGatesOtherFailuresHaveNoButton() {
        gate(FailureKind.RELEASE_LOG_FAILED)
        rule.onNodeWithTag("release_check_failed").assertExists()
        rule.onNodeWithTag("get_the_update").assertDoesNotExist()
    }

    @Test
    fun theCanaryRefusalOfUpdateTheAppHasTheButton() {
        canary(CanaryManifestRepository.CODE_RELEASE_LOG_UPDATE_APP)
        rule.onNodeWithText("Get the update").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun theCanaryRefusalsOtherwiseHaveNoButton() {
        canary(CanaryManifestRepository.CODE_RELEASE_LOG)
        rule.onNodeWithTag("canary_refused").assertExists()
        rule.onNodeWithTag("get_the_update").assertDoesNotExist()
    }
}
