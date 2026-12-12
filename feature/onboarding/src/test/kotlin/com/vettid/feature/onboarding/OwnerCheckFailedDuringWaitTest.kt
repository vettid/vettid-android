package com.vettid.feature.onboarding

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/**
 * ANDROID-PLAN 0.1.124 "A `vault.lock` that fails shows today's notice": a failure shows at once, a backoff counting down
 * included (the member's Lock vault may fail during the wait), as on iOS. The wait still takes the place of the backoff and
 * "maybe counted" lines.
 */
@RunWith(RobolectricTestRunner::class)
class OwnerCheckFailedDuringWaitTest {
    @get:Rule
    val rule = createComposeRule()

    private val view = OwnerCheckView(OwnerCheckState.HELD, Instant.now().minusSeconds(60), 86_400, 0, hold = true, holdOffUntil = null)

    private val actions = object : OwnerCheckActions {
        override fun setPin(v: String) = Unit
        override fun setPassword(v: String) = Unit
        override fun setHoldOff(choice: HoldOffChoice) = Unit
        override fun submit() = Unit
        override fun lockVault() = Unit
    }

    private val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun show(m: OwnerCheckMessage?, waitSeconds: Long) = rule.setContent {
        OwnerCheckContent(
            OwnerCheckUiState(mode = OwnerCheckMode.GATED, view = view, message = m, waitSeconds = waitSeconds),
            actions,
            onCancel = {},
        )
    }

    @Test
    fun aLockThatFailedDuringTheWaitShowsBesideIt() {
        show(OwnerCheckMessage.Failed(FailureKind.NETWORK, null), waitSeconds = 30)
        rule.onNodeWithTag("owner_check_failed").assertExists()
        rule.onNodeWithTag("owner_check_wait").assertExists()
    }

    @Test
    fun aFailureWithNoWaitShowsAlone() {
        show(OwnerCheckMessage.Failed(FailureKind.NETWORK, null), waitSeconds = 0)
        rule.onNodeWithTag("owner_check_failed").assertExists()
        rule.onNodeWithTag("owner_check_wait").assertDoesNotExist()
    }

    @Test
    fun theWaitStillTakesTheBackoffLinesPlace() {
        show(OwnerCheckMessage.Backoff, waitSeconds = 30)
        rule.onNodeWithTag("owner_check_wait").assertExists()
        rule.onNodeWithText(ctx.getString(R.string.ownercheck_backoff)).assertDoesNotExist()
    }

    @Test
    fun theWaitStillTakesMaybeCountedsPlace() {
        show(OwnerCheckMessage.MaybeCounted(2), waitSeconds = 30)
        rule.onNodeWithTag("owner_check_wait").assertExists()
        rule.onNodeWithTag("owner_check_maybe_counted").assertDoesNotExist()
    }

    /** During a wait with a failure shown: Check and both fields are off, and Lock vault is on. */
    @Test
    fun duringAWaitWithAFailureOnlyLockVaultIsOffered() {
        rule.setContent {
            OwnerCheckContent(
                OwnerCheckUiState(
                    mode = OwnerCheckMode.GATED, view = view, message = OwnerCheckMessage.Failed(FailureKind.NETWORK, null),
                    waitSeconds = 30, pin = "40281795", password = "correct horse",
                ),
                actions,
                onCancel = {},
            )
        }
        rule.onNodeWithTag("owner_check_failed").assertExists()
        rule.onNodeWithText(ctx.getString(R.string.ownercheck_submit)).assertIsNotEnabled()
        rule.onNodeWithTag("owner_check_pin").assertIsNotEnabled()
        rule.onNodeWithTag("owner_check_password").assertIsNotEnabled()
        rule.onNodeWithText(ctx.getString(R.string.ownercheck_lock)).assertIsEnabled()
    }

    /** The failure card is a live region: read out by a screen reader when it appears. */
    @Test
    fun theFailureIsAnnounced() {
        show(OwnerCheckMessage.Failed(FailureKind.NETWORK, null), waitSeconds = 30)
        rule.onNodeWithTag("owner_check_failed").assertExists()
        // The live region is the card's text column, a child of the tagged card.
        val card = rule.onAllNodesWithTag("owner_check_failed", useUnmergedTree = true).fetchSemanticsNodes().first()
        val regions = generateSequence(listOf(card)) { level -> level.flatMap { it.children }.takeIf { it.isNotEmpty() } }
            .flatten().filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive }.toList()
        assertTrue(regions.isNotEmpty())
    }

    @Test
    fun withNoWaitTheBackoffLineShows() {
        show(OwnerCheckMessage.Backoff, waitSeconds = 0)
        rule.onNodeWithText(ctx.getString(R.string.ownercheck_backoff)).assertExists()
        rule.onNodeWithTag("owner_check_wait").assertDoesNotExist()
    }
}
