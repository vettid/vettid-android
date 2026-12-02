// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.devices

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.vettid.core.crypto.invite.InviteKind
import com.vettid.core.crypto.invite.InviteQr
import com.vettid.core.data.devices.PairRole
import com.vettid.core.data.devices.PairingCode
import com.vettid.core.data.devices.PairingStage
import com.vettid.core.data.devices.PairingState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/** The short code's screen (ANDROID-PLAN 0.1.143 AA2; texts owner-approved, GC #17983), as the member sees it. */
@RunWith(RobolectricTestRunner::class)
class PairCodeScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.parse("2026-12-02T12:00:00Z")
    private val exp = now.plusSeconds(581)
    private val calls = mutableListOf<String>()

    private fun short(relay: String? = null) = PairingCode("p1", link = null, exp = exp, short = "7K3QM9P2", relay = relay)

    private fun show(code: PairingCode, role: PairRole = PairRole.AGENT) = rule.setContent {
        PairScreen(
            PairUiState(PairingState(PairingStage.Code(code), role = role)),
            PairActions(onShowLink = { calls += "link" }, onCancel = { calls += "cancel" }, onCopied = { calls += "copied" }),
            now = { now },
        )
    }

    @Test
    fun theCodeIsShownInTwoHalvesWithTheApprovedBodyAndNoQr() {
        show(short())
        rule.onNodeWithText("Type this code into the agent on your computer. It works once and expires in 10 minutes.").assertIsDisplayed()
        rule.onNodeWithTag("pair_short_code").assertTextEquals("7K3Q-M9P2")
        rule.onNodeWithTag("pair_qr").assertDoesNotExist()
        rule.onNodeWithTag("pair_link").assertDoesNotExist()
        // The built-in relay: no relay line.
        rule.onNodeWithTag("pair_relay").assertDoesNotExist()
        rule.onNodeWithTag("pair_countdown").assertExists()
        rule.onNodeWithTag("pair_copy").assertExists()
        rule.onNodeWithTag("pair_share").assertExists()
    }

    @Test
    fun aDesktopHasItsOwnBody() {
        show(short(), PairRole.DESKTOP)
        rule.onNodeWithText("Type this code into VettID on your computer. It works once and expires in 10 minutes.").assertIsDisplayed()
    }

    @Test
    fun anotherRelayIsShownUnderTheCode() {
        show(short(relay = "relay.example.org:8443"))
        rule.onNodeWithTag("pair_relay").assertTextEquals("Relay: relay.example.org:8443")
    }

    @Test
    fun talkBackReadsTheCodeSymbolBySymbol() {
        show(short())
        val said = rule.onNodeWithTag("pair_short_code").fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        assertEquals(listOf("7 K 3 Q, M 9 P 2"), said)
        assertEquals("A B C D, E F G H", shortCodeSpoken("ABCD-EFGH"))
    }

    @Test
    fun showALinkInsteadIsATextButton() {
        show(short())
        rule.onNodeWithText("Show a link instead").performScrollTo().performClick()
        assertEquals(listOf("link"), calls)
    }

    @Test
    fun theLinkScreenHasNoShowALinkButton() {
        val link = InviteQr(InviteKind.AGENT, "https://relay.vettid.test", "abcdefghijklmnopqrstuvwxyz", ByteArray(32) { 1 }, ByteArray(32) { 2 }, exp.epochSecond).link()
        show(PairingCode("p1", link, exp))
        rule.onNodeWithTag("pair_qr").assertExists()
        rule.onNodeWithTag("pair_short_code").assertDoesNotExist()
        rule.onNodeWithTag("pair_show_link").assertDoesNotExist()
    }
}
