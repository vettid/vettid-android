package com.vettid.feature.messages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.social.AttachmentInfo
import com.vettid.core.data.social.AttachmentState
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.social.MessageOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** VAULT-MESSAGING 0.101.4 §8.3 "What is shown": a message's own outcome, between its receipts and the connection's state. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp")
class MessageOutcomeScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val sam = ConnectionInfo("c1", "Sam", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")
    private val stale = sam.copy(state = ConnectionState.STALE)

    private fun note(outcome: MessageOutcome?, delivered: Boolean = false, read: Boolean = false) = MessageInfo(
        "c1", "m1", outgoing = true, text = "On my way", sentAt = Instant.parse("2026-12-24T09:00:00Z"),
        delivered = delivered, read = read, outcome = outcome,
    )

    private var state by mutableStateOf(ConversationUiState("c1", sam, listOf(note(null)), loading = false))

    /** The one bubble says [text], to the eye and to TalkBack. */
    private fun says(text: String, m: MessageInfo, c: ConnectionInfo = sam) {
        state = ConversationUiState("c1", c, listOf(m), loading = false)
        rule.waitForIdle()
        rule.onNode(hasText(" · $text", substring = true), useUnmergedTree = true).assertExists()
        rule.onNode(hasContentDescription("You: On my way. ", substring = true) and hasContentDescription(", $text", substring = true))
            .assertExists()
    }

    @Test
    fun eachOutcomeAndItsPlaceInTheOrder() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        says("Sent", note(null))
        says("Couldn't be delivered", note(MessageOutcome.NOT_DELIVERED))
        says("Not confirmed", note(MessageOutcome.NOT_CONFIRMED))
        // Before what the connection's state gives.
        says("Couldn't be delivered", note(MessageOutcome.NOT_DELIVERED), stale)
        says("Not confirmed", note(null), stale)
        // Never over a receipt.
        for (o in MessageOutcome.entries) {
            says("Delivered", note(o, delivered = true), stale)
            says("Read", note(o, delivered = true, read = true), stale)
        }
    }

    /** The line speaks of messages marked "Not confirmed": it needs one, and an outcome of its own is one. */
    @Test
    fun theLineOfAConnectionOutOfReachNeedsAMessageMarkedNotConfirmed() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        says("Couldn't be delivered", note(MessageOutcome.NOT_DELIVERED), stale)
        rule.onNode(hasText("Messages marked", substring = true)).assertDoesNotExist()
        says("Not confirmed", note(MessageOutcome.NOT_CONFIRMED), stale)
        rule.onNode(hasText("Messages marked", substring = true)).assertIsDisplayed()
        says("Couldn't be delivered", note(MessageOutcome.NOT_DELIVERED), sam.copy(relayHeld = true))
        rule.onNodeWithTag("relay_held").assertDoesNotExist()
        // On a connection that works, a message not confirmed has no line.
        says("Not confirmed", note(MessageOutcome.NOT_CONFIRMED))
        rule.onNode(hasText("Messages marked", substring = true)).assertDoesNotExist()
        rule.onNodeWithTag("composer").assertIsDisplayed()
    }

    /** §10.5.1: a photo goes by its own state and keeps its own text (GC #33612); one refused for room says no reason. */
    @Test
    fun aPhotoKeepsItsOwnText() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        val photo = AttachmentInfo("a1", AttachmentState.FAILED, reason = "undelivered")
        state = ConversationUiState("c1", sam, listOf(note(null).copy(attachment = photo)), loading = false)
        rule.waitForIdle()
        rule.onNodeWithText("Not delivered: couldn't be delivered").assertExists()
        val plain = photoStatus(photo.copy(reason = "refused"), outgoing = true, unconfirmed = false)
        assertEquals("as a photo refused for another reason", plain, photoStatus(photo, outgoing = true, unconfirmed = false))
    }

    @Test
    fun anIncomingMessageHasNoStatus() = assertNull(messageStatus(note(null).copy(outgoing = false), unconfirmed = true))
}
