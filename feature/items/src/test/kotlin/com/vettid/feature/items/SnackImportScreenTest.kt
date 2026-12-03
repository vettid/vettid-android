package com.vettid.feature.items

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vettid.core.data.items.ClaimResult
import com.vettid.core.data.items.FieldKinds
import com.vettid.core.data.items.Sensitivity
import com.vettid.core.data.items.SnackBundle
import com.vettid.core.data.items.SnackBundles
import com.vettid.core.data.items.SnackClaim
import com.vettid.core.data.items.SnackClaims
import com.vettid.core.data.items.SnackLinkInbox
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeItems
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Scan to add items (GC #22684), the screens: FLAG_SECURE, the texts, the wiring to the shell's guard. */
@RunWith(RobolectricTestRunner::class)
class SnackImportScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val gpu = "GPU key · snacks.vettid.org/s/aBczWMxIaG8LkEMy2akStg"

    private fun secureOn(step: SnackStep): Boolean {
        var activity: android.app.Activity? = null
        compose.setContent {
            activity = LocalActivity.current
            SnackImportScreen(step, SnackActions(), camera = {})
        }
        compose.waitForIdle()
        return activity!!.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    @Test
    fun theConfirmScreenIsSecure() {
        assertTrue(secureOn(SnackStep.Confirm))
        compose.onNodeWithText("Add items from snacks.vettid.org?").assertExists()
        compose.onNodeWithText("This code works once.").assertExists()
        compose.onNodeWithText("Get items").assertExists()
    }

    @Test
    fun thePreviewIsSecureAndShowsNoValue() {
        val p = SnackStep.Preview(listOf(SnackPreviewItem(gpu, listOf("gpu", "snack"), listOf("Key"))))
        assertTrue(secureOn(p))
        compose.onNodeWithText("Add these items?").assertExists()
        compose.onNodeWithText("From snacks.vettid.org. Values stay hidden. Sharing rules that use these items' tags apply to them.")
            .assertExists()
        compose.onNodeWithText(gpu).assertExists() // whole, not cut
        compose.onNodeWithText("gpu · snack").assertExists()
        compose.onNodeWithText("Key ••••").assertExists()
        compose.onNodeWithText("Add to vault").assertExists()
        compose.onNodeWithText("Don't add").assertExists()
    }

    @Test
    fun aFailedCreateIsSaidAboveTheRest() {
        compose.setContent {
            SnackImportScreen(
                SnackStep.Preview(listOf(SnackPreviewItem("Root key", listOf("root"), listOf("Key"))), FailureKind.NETWORK),
                SnackActions(),
                camera = {},
            )
        }
        compose.onNodeWithTag("items_snack_add_failed").assertExists()
        compose.onNodeWithText("Root key").assertExists()
    }

    @Test
    fun aPartialAddSaysWhatIsIn() {
        compose.setContent {
            SnackImportScreen(
                SnackStep.Preview(listOf(SnackPreviewItem("Root key", listOf("root"), listOf("Key"))), FailureKind.NETWORK, added = 1),
                SnackActions(),
                camera = {},
            )
        }
        compose.onNodeWithText("Added 1 item.").assertExists()
        compose.onNodeWithTag("items_snack_add_failed").assertExists()
    }

    @Test
    fun cancelDropsTheValues() {
        var dropped = 0
        var back = 0
        val actions = SnackActions(onDontAdd = { dropped++ }, onBack = { back++ })
        compose.setContent { SnackImportScreen(SnackStep.Confirm, actions, camera = {}) }
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(1, dropped)
        assertEquals(1, back)
    }

    /** The shell's guard: the preview holds input, and the check covering calls the screen's wipe. */
    @Test
    fun thePreviewHoldsInputAndIsWipedOnCover() {
        val guard = com.vettid.core.ui.components.InputGuard()
        var covered = 0
        var step by androidx.compose.runtime.mutableStateOf<SnackStep>(SnackStep.Preview(emptyList()))
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalInputGuard provides guard) {
                SnackImportScreen(step, SnackActions(onCovered = { covered++ }), camera = {})
            }
        }
        compose.waitForIdle()
        assertTrue(guard.active)
        guard.cover()
        assertEquals(1, covered)
        step = SnackStep.Done(2)
        compose.waitForIdle()
        assertTrue(!guard.active)
    }

    /** Leaving the composition reports not shown; a rotation does not. */
    @Test
    fun theScreenReportsWhenItIsShown() {
        val seen = mutableListOf<Boolean>()
        var on by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent {
            if (on) SnackImportScreen(SnackStep.Preview(emptyList()), SnackActions(onShown = { seen += it }), camera = {})
        }
        compose.waitForIdle()
        on = false
        compose.waitForIdle()
        assertEquals(listOf(true, false), seen)
    }

    @Test
    fun theNotAllowedLine() {
        compose.setContent { SnackImportScreen(SnackStep.Scanning(notAllowed = true), SnackActions(), camera = {}) }
        compose.onNodeWithText("Only codes from snacks.vettid.org can be added.").assertExists()
    }

    /** Done after the values went: what was added, and no app-wide failure text (the owner-check one says "kept"). */
    @Test
    fun doneWithAFailureSaysOnlyWhatWasAdded() {
        val step = SnackStep.Done(1, FailureKind.OWNER_CHECK_REQUIRED, incomplete = true)
        compose.setContent { SnackImportScreen(step, SnackActions(), camera = {}) }
        compose.onNodeWithText("Added 1 item.").assertExists()
        compose.onNodeWithText("The rest weren't added. Scan a new code to try again.").assertExists()
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val texts = listOf(
            com.vettid.core.data.R.string.data_failure_owner_check_required,
            com.vettid.core.data.R.string.data_failure_network,
        )
        for (res in texts) {
            compose.onNodeWithText(app.getString(res)).assertDoesNotExist()
        }
    }

    @Test
    fun doneSaysHowMany() {
        compose.setContent { SnackImportScreen(SnackStep.Done(2), SnackActions(), camera = {}) }
        compose.onNodeWithText("The rest weren't added. Scan a new code to try again.").assertDoesNotExist()
        compose.onNodeWithText("Added 2 items.").assertExists()
    }

    @Test
    fun spentSaysSo() {
        compose.setContent { SnackImportScreen(SnackStep.Failed(SnackProblem.SPENT), SnackActions(), camera = {}) }
        compose.onAllNodesWithText("This code was already used or has expired.")[0].assertExists()
        compose.onNodeWithTag("items_snack_failed").assertExists()
    }
}
