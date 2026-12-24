package com.vettid.feature.messages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.vettid.core.data.social.AttachmentInfo
import com.vettid.core.data.social.AttachmentState
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.vault.FailureKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * (VAULT-MESSAGING 0.100.30 §10.4, GC #33605) A message without a `delivered` receipt shows "Not confirmed", never "Sent", while its
 * connection is out of reach or the vault holds messages to it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp")
class NotConfirmedStatusScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val sam = ConnectionInfo("c1", "Sam", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")
    private val stale = sam.copy(state = ConnectionState.STALE)
    private val outOfReach =
        "Sam Lee is out of reach. Messages marked \"Not confirmed\" may not have arrived."

    private val inactive = "Sam Lee cannot receive messages right now: the connection is not active."

    private fun note(delivered: Boolean = false, read: Boolean = false) = MessageInfo(
        connectionId = "c1", messageId = "m1", outgoing = true, text = "On my way",
        sentAt = Instant.parse("2026-12-24T09:00:00Z"), delivered = delivered, read = read,
    )

    private var state by mutableStateOf(ConversationUiState("c1", sam, listOf(note()), loading = false))

    private fun show(c: ConnectionInfo, m: MessageInfo = note()) {
        state = ConversationUiState("c1", c, listOf(m), loading = false)
        rule.waitForIdle()
    }

    /** The line with exactly this text, the marks that isolate a name's direction left out. */
    private fun line(text: String) = rule.onNode(
        SemanticsMatcher("reads \"$text\"") { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty()
                .any { it.text.filterNot { c -> c in "\u2066\u2067\u2068\u2069" } == text }
        },
    )

    private fun status(s: String) = rule.onNode(hasContentDescription(", $s", substring = true))

    @Test
    fun aMessageOnAConnectionOutOfReachIsNotConfirmedUntilItsReceipt() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        status("Sent").assertExists()
        rule.onNodeWithTag("composer").assertIsDisplayed()

        show(stale)
        status("Not confirmed").assertExists()
        status("Sent").assertDoesNotExist()
        line(outOfReach).assertIsDisplayed()
        rule.onNodeWithTag("composer").assertDoesNotExist()

        show(stale, note(delivered = true))
        status("Delivered").assertExists()
        status("Not confirmed").assertDoesNotExist()
        // No message is marked: the usual text of an inactive connection.
        line(outOfReach).assertDoesNotExist()
        line(inactive).assertExists()
        show(stale, note(delivered = true, read = true))
        status("Read").assertExists()

        // The connection works again: the usual state.
        show(sam)
        status("Sent").assertExists()
        line(outOfReach).assertDoesNotExist()
    }

    @Test
    fun whileTheVaultHoldsMessagesTheyAreNotConfirmedAndTheComposerStays() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        rule.onNodeWithTag("relay_held").assertDoesNotExist()
        show(sam.copy(relayHeld = true))
        status("Not confirmed").assertExists()
        line("Waiting to reach Sam Lee at their vault's new address.").assertIsDisplayed()
        rule.onNodeWithTag("composer").assertIsDisplayed()

        // No message is marked: no line, the composer stays.
        show(sam.copy(relayHeld = true), note(delivered = true))
        rule.onNodeWithTag("relay_held").assertDoesNotExist()
        rule.onNodeWithTag("composer").assertIsDisplayed()

        // Both: the line of the connection out of reach.
        show(stale.copy(relayHeld = true))
        rule.onNodeWithTag("relay_held").assertDoesNotExist()
        line(outOfReach).assertIsDisplayed()
    }

    @Test
    fun anotherInactiveStateKeepsItsText() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        show(sam.copy(state = ConnectionState.PENDING))
        status("Sent").assertExists()
        line(inactive).assertIsDisplayed()
    }

    @Test
    fun onlyAPhotoOnItsWayGivesTheLine() {
        fun shown(s: AttachmentState, delivered: Boolean = false): Boolean {
            val photo = note(delivered).copy(attachment = AttachmentInfo("a1", s))
            return ConversationUiState("c1", stale, listOf(photo), loading = false).outOfReachLine
        }
        assertEquals(true, shown(AttachmentState.PREPARING))
        // The message arrived, its photo not yet.
        assertEquals(true, shown(AttachmentState.SENDING, delivered = true))
        assertEquals(false, shown(AttachmentState.DELIVERED))
        assertEquals(false, shown(AttachmentState.FAILED))
    }

    @Test
    fun aPhotoOnItsWayAndTheLineAgreeOnTheScreen() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        fun photo(s: AttachmentState) = note(delivered = true).copy(attachment = AttachmentInfo("a1", s))
        for (s in listOf(AttachmentState.PREPARING, AttachmentState.SENDING)) {
            show(stale, photo(s))
            rule.onNodeWithText("Not confirmed").assertExists()
            line(outOfReach).assertIsDisplayed()
            show(sam.copy(relayHeld = true), photo(s))
            rule.onNodeWithText("Not confirmed").assertExists()
            rule.onNodeWithTag("relay_held").assertIsDisplayed()
        }
        show(stale, photo(AttachmentState.DELIVERED))
        rule.onNodeWithText("Not confirmed").assertDoesNotExist()
        line(outOfReach).assertDoesNotExist()
    }

    @Test
    fun whenTheLineComesTheNewestMessageStaysInView() = newestStaysInView(note())

    /** Higher than the list: its end, with the status, stays in view, not its start. */
    @Test
    fun whenTheLineComesTheEndOfALongMessageStaysInView() =
        newestStaysInView(note().copy(text = List(100) { "Line $it" }.joinToString("\n")))

    /** As tall as the vault lets a message be: 16 KB of one-character lines. */
    @Test
    fun whenTheLineComesTheEndOfTheTallestMessageStaysInView() =
        newestStaysInView(note().copy(text = List(8_000) { "x" }.joinToString("\n")))

    /** Opened from the page of someone out of reach: no "Say hello" where nothing can be sent, and nothing over a failed load. */
    @Test
    fun anEmptyChatOutOfReachSaysOnlyThatThereAreNoMessages() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        state = ConversationUiState("c1", sam.copy(state = ConnectionState.STALE), emptyList(), loading = false)
        rule.waitForIdle()
        rule.onNodeWithText("No messages yet").assertIsDisplayed()
        rule.onNodeWithText("Say hello").assertDoesNotExist()
        state = state.copy(error = FailureKind.OTHER)
        rule.waitForIdle()
        rule.onNodeWithText("No messages yet").assertDoesNotExist()
        rule.onNodeWithText("Say hello").assertDoesNotExist()
        state = state.copy(error = null, connection = sam)
        rule.waitForIdle()
        rule.onNodeWithText("Say hello").assertIsDisplayed()
    }

    /** Reading the start of a tall last message is not being at the end: the member keeps their place. */
    @Test
    fun whenTheLineComesTheStartOfALongMessageKeepsItsPlace() {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        show(sam, note().copy(text = List(100) { "Line $it" }.joinToString("\n")))
        rule.onNodeWithTag("messages").performTouchInput { repeat(5) { swipeDown() } }
        rule.waitForIdle()
        fun top() = status(if (state.unconfirmedSends) "Not confirmed" else "Sent").fetchSemanticsNode().positionInRoot.y
        val before = top()
        state = state.copy(connection = sam.copy(relayHeld = true))
        rule.waitForIdle()
        rule.onNodeWithTag("relay_held").assertIsDisplayed()
        assertEquals(before, top(), 1f)
    }

    private fun newestStaysInView(newest: MessageInfo) {
        rule.setContent { ConversationScreen(state, ConversationActions()) }
        val many = List(40) { note(delivered = true).copy(messageId = "m$it", text = "Message $it") } +
            newest.copy(messageId = "last")
        state = ConversationUiState("c1", sam, many, loading = false)
        rule.waitForIdle()
        rule.onNodeWithTag("messages").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 1_000_000f) } // to the end
        rule.waitForIdle()
        fun hidden(): Boolean {
            val list = rule.onNodeWithTag("messages").fetchSemanticsNode().boundsInRoot
            val last = status(if (state.unconfirmedSends) "Not confirmed" else "Sent").fetchSemanticsNode()
            return last.positionInRoot.y + last.size.height > list.bottom + 1
        }
        assertEquals(false, hidden())
        state = ConversationUiState("c1", sam.copy(relayHeld = true), many, loading = false)
        rule.waitForIdle()
        rule.onNodeWithTag("relay_held").assertIsDisplayed()
        assertEquals(false, hidden())
    }

    @Test
    fun onlyTheMembersOwnUnreadMessagesAwaitAReceipt() {
        assertEquals(true, note().awaitsReceipt)
        assertEquals("theirs", false, note().copy(outgoing = false).awaitsReceipt)
        assertEquals("a read receipt alone is enough", false, note(read = true).awaitsReceipt)
    }

    @Test
    fun aPhotoOnItsWayIsNotConfirmedToo() {
        fun text(s: AttachmentState, outgoing: Boolean, unconfirmed: Boolean) =
            photoStatus(AttachmentInfo("a1", s), outgoing, unconfirmed)?.text
        for (s in listOf(AttachmentState.PREPARING, AttachmentState.SENDING)) {
            assertEquals("$s", R.string.messages_status_not_confirmed, text(s, outgoing = true, unconfirmed = true))
            assertEquals("$s", R.string.messages_photo_sending, text(s, outgoing = true, unconfirmed = false))
        }
        assertEquals(R.string.messages_photo_delivered, text(AttachmentState.DELIVERED, outgoing = true, unconfirmed = true))
        assertEquals(R.string.messages_photo_receiving, text(AttachmentState.FETCHING, outgoing = false, unconfirmed = true))
        assertEquals(R.string.messages_photo_not_delivered, text(AttachmentState.FAILED, outgoing = true, unconfirmed = true))
    }
}
