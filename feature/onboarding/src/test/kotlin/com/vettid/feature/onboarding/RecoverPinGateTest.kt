package com.vettid.feature.onboarding

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import com.vettid.core.data.vault.PreflightInfo
import com.vettid.core.data.vault.ReleaseView
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

/**
 * (#17934) The recovery's PIN step: Unlock is enabled only for a PIN of the vault's form (6 to 32 ASCII digits) while the
 * PIN may be sent now (the release check passed, no wait, nothing in flight).
 */
@RunWith(RobolectricTestRunner::class)
class RecoverPinGateTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = Proxy.newProxyInstance(RecoverActions::class.java.classLoader, arrayOf(RecoverActions::class.java)) { _, m, _ ->
        if (m.returnType == Boolean::class.javaPrimitiveType) false else null
    } as RecoverActions

    private val release = ReleaseView(3, "aa".repeat(48), "active", null, "")
    private val step = RecoverUiState(step = RecoverStep.PIN, preflight = PreflightInfo(release, 0, false, false, null))

    private fun unlock(state: RecoverUiState) = rule.run {
        setContent { RecoverContent(state, actions, {}, {}, {}) }
        onNode(hasText("Unlock") and hasClickAction())
    }

    @Test
    fun aPinOfTheVaultsFormMaySendIt() {
        unlock(step.copy(pin = "975310")).assertIsEnabled()
    }

    @Test
    fun aShortPinMayNot() {
        unlock(step.copy(pin = "97531")).assertIsNotEnabled()
    }

    /** Not only the length: a PIN with a character other than 0-9, or over 32 digits, may not be sent. */
    @Test
    fun aPinOfAnotherFormMayNot() {
        unlock(step.copy(pin = "97531a")).assertIsNotEnabled()
    }

    @Test
    fun aPinOver32DigitsMayNot() {
        unlock(step.copy(pin = "1".repeat(33))).assertIsNotEnabled()
    }

    @Test
    fun aWellFormedPinWaitsForTheBackoff() {
        unlock(step.copy(pin = "975310", waitSeconds = 30)).assertIsNotEnabled()
    }
}
