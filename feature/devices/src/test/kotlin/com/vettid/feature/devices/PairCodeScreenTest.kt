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
import org.junit.Assert.assertTrue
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
        // Drawn as `shown` (7K3Q-M9P2, PairingCode's own test); its semantics are what TalkBack reads.
        rule.onNodeWithTag("pair_short_code").assertTextEquals("7 K 3 Q, M 9 P 2")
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
        val said = rule.onNodeWithTag("pair_short_code").fetchSemanticsNode().config[SemanticsProperties.Text]
        assertEquals(listOf("7 K 3 Q, M 9 P 2"), said.map { it.text })
        val spoken = shortCodeSpoken("ABCD-EFGH")
        assertEquals("A B C D, E F G H", spoken.text)
        // Each half is read verbatim, symbol by symbol.
        assertEquals(listOf("ABCD", "EFGH"), spoken.getTtsAnnotations(0, spoken.length).map { (it.item as androidx.compose.ui.text.VerbatimTtsAnnotation).verbatim })
    }

    @Test
    fun showALinkInsteadIsATextButton() {
        show(short())
        rule.onNodeWithText("Show a link instead").performScrollTo().performClick()
        assertEquals(listOf("link"), calls)
    }

    /** A copied short code is cleared from the clipboard once another pairing's code is shown (Show a link instead). */
    @Test
    fun aCopiedCodeIsClearedWhenTheLinkReplacesIt() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
        val link = InviteQr(InviteKind.AGENT, "https://relay.vettid.test", "abcdefghijklmnopqrstuvwxyz", ByteArray(32) { 1 }, ByteArray(32) { 2 }, exp.epochSecond).link()
        val stage = androidx.compose.runtime.mutableStateOf<PairingStage>(PairingStage.Code(short()))
        rule.setContent { PairScreen(PairUiState(PairingState(stage.value)), PairActions(), now = { now }) }
        rule.onNodeWithTag("pair_copy").performScrollTo().performClick()
        assertEquals("7K3Q-M9P2", cm.primaryClip?.getItemAt(0)?.text?.toString())
        stage.value = PairingStage.Creating
        rule.waitForIdle()
        assertEquals("not while the link is made", "7K3Q-M9P2", cm.primaryClip?.getItemAt(0)?.text?.toString())
        stage.value = PairingStage.Code(PairingCode("p2", link, exp))
        rule.waitForIdle()
        assertEquals(null, cm.primaryClip?.getItemAt(0)?.text?.toString())
    }

    /** The whole pairing flow keeps the window out of screenshots and the recent-apps preview (`FLAG_SECURE`). */
    @Test
    fun theCodeScreenIsSecure() {
        lateinit var activity: android.app.Activity
        rule.setContent {
            activity = androidx.activity.compose.LocalActivity.current!!
            PairScreen(PairUiState(PairingState(PairingStage.Code(short()))), PairActions(), now = { now })
        }
        rule.waitForIdle()
        assertTrue(activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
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
