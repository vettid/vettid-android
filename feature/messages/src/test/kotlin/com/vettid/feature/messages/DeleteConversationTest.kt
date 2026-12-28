package com.vettid.feature.messages

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.SavedStateHandle
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.vault.CredentialRequired
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.vaultGuard
import com.vettid.core.testing.FakeAttachments
import com.vettid.core.testing.FakeSocial
import com.vettid.core.ui.components.LocalCallScreenShown
import com.vettid.core.ui.components.LocalCheckComing
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** "Delete conversation" from the chat's menu (owner-approved 2026-12-28, GC #35969), screen and view model together. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp")
class DeleteConversationTest {
    @get:Rule(order = 0)
    val main = MainDispatcherRule()

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private val sam: ConnectionInfo = FakeSocial.connection("c1", "Sam")
    private val social = FakeSocial()

    private fun note(n: Int) = MessageInfo(
        "c1", "m$n", outgoing = false, text = "Message $n", sentAt = Instant.ofEpochSecond(1_000L + n), delivered = true, read = true,
    )

    private fun hold(ids: Iterable<Int>) = social.seed(listOf(sam), mapOf("c1" to ids.map(::note)))

    private lateinit var vm: ConversationViewModel

    private fun open(ids: Iterable<Int>) {
        hold(ids)
        vm = ConversationViewModel(SavedStateHandle(mapOf(ConversationRoute.ARG to "c1")), social, social, FakeAttachments())
        rule.setContent {
            val s by vm.uiState.collectAsState()
            ConversationScreen(
                s,
                ConversationActions(
                    onDisplayed = vm::onDisplayed,
                    onLookedAt = vm::onLookedAt,
                    onDeleteAll = vm::askDeleteAll,
                    onConfirmDeleteAll = vm::confirmDeleteAll,
                    onCancelDeleteAll = vm::cancelDeleteAll,
                    onDismissError = vm::dismissError,
                ),
            )
        }
        settle()
    }

    private fun settle() {
        main.dispatcher.scheduler.advanceUntilIdle()
        rule.waitForIdle()
        main.dispatcher.scheduler.advanceUntilIdle()
        rule.waitForIdle()
    }

    private fun ask() {
        rule.onNodeWithTag("conversation_more").performClick()
        rule.onNodeWithText("Delete conversation").assertIsDisplayed().performClick()
        settle()
    }

    private val held get() = social.messageMap.value["c1"].orEmpty().map { it.messageId }

    @Test
    fun theMenuTheQuestionAndTheDelete() {
        open(1..3)
        rule.onNodeWithContentDescription("More options").assertIsDisplayed()
        ask()
        rule.onNodeWithText("Delete this conversation?").assertIsDisplayed()
        val name = "\u2068${sam.displayName}\u2069"
        rule.onNodeWithText("All messages and photos are removed from your vault only; $name keeps their copy. This can't be undone.")
            .assertIsDisplayed()
        rule.onNodeWithText("Cancel").assertIsDisplayed()
        assertTrue("nothing yet", social.deletedConversations.isEmpty())
        rule.onNodeWithText("Delete").performClick()
        settle()
        assertEquals(setOf("m1", "m2", "m3"), social.deletedConversations.single().seen)
        rule.onNodeWithText("Delete this conversation?").assertDoesNotExist()
        rule.onNodeWithText("Say hello").assertIsDisplayed()
        // Nothing is left to delete: no menu.
        rule.onNodeWithTag("conversation_more").assertDoesNotExist()
    }

    @Test
    fun cancelDoesNothing() {
        open(1..3)
        ask()
        rule.onNodeWithText("Cancel").performClick()
        settle()
        rule.onNodeWithText("Delete this conversation?").assertDoesNotExist()
        vm.confirmDeleteAll() // with no question open
        settle()
        assertTrue(social.deletedConversations.isEmpty())
        assertEquals(listOf("m1", "m2", "m3"), held)
    }

    @Test
    fun aMessageThatArrivesWhileTheDialogIsOpenIsNotInIt() {
        open(1..3)
        ask()
        hold(1..4)
        settle() // it shows, under the dialog
        rule.onNodeWithText("Delete").performClick()
        settle()
        assertEquals(setOf("m1", "m2", "m3"), social.deletedConversations.single().seen)
        assertEquals(listOf("m4"), held)
    }

    /** Read to its end, the long conversation goes to its last message; one the chat has not displayed is not seen. */
    @Test
    fun seenIsWhatTheChatDisplayed() {
        open(1..60)
        rule.onNodeWithTag("messages").performScrollToIndex(60)
        settle()
        rule.onNodeWithText("Message 60", substring = true, useUnmergedTree = true).assertIsDisplayed()
        // Held by the app, and not on the screen yet: the rule stops the frames that would show it.
        rule.mainClock.autoAdvance = false
        hold(1..61)
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.askDeleteAll()
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.confirmDeleteAll()
        main.dispatcher.scheduler.advanceUntilIdle()
        assertEquals((1..60).map { "m$it" }.toSet(), social.deletedConversations.single().seen)
        assertEquals(listOf("m61"), held)
    }

    /** Until the chat has displayed a message (calls can fill the screen) nothing is seen: no menu that could do nothing. */
    @Test
    fun noMenuBeforeAMessageWasDisplayed() {
        hold(1..3)
        vm = ConversationViewModel(SavedStateHandle(mapOf(ConversationRoute.ARG to "c1")), social, social, FakeAttachments())
        rule.setContent { vm.uiState.collectAsState().value } // keeps the state collected
        settle()
        vm.onDisplayed(listOf("day-1", "call-1"))
        settle()
        assertEquals(3, vm.uiState.value.messages.size)
        assertFalse(vm.uiState.value.canDeleteAll)
        vm.onDisplayed(listOf("m2"))
        settle()
        assertTrue(vm.uiState.value.canDeleteAll)
        vm.askDeleteAll()
        settle()
        assertEquals("m3 is held and was not displayed", setOf("m1", "m2"), vm.uiState.value.deletingAll?.seen)
        // The delete leaves m3 alone, which was not displayed: no entry again, until it is.
        vm.confirmDeleteAll()
        settle()
        assertEquals(listOf("m3"), held)
        assertFalse(vm.uiState.value.canDeleteAll)
        vm.onDisplayed(listOf("m3"))
        settle()
        assertTrue(vm.uiState.value.canDeleteAll)
    }

    /** The first load runs or failed: a message that came by itself is no conversation to delete. The load brings the menu. */
    @Test
    fun noMenuUntilTheConversationIsLoaded() {
        social.unread.value = setOf("c1")
        open(1..1)
        rule.onNodeWithTag("conversation_more").assertDoesNotExist()
        social.unread.value = emptySet()
        settle()
        rule.onNodeWithTag("conversation_more").assertIsDisplayed()
    }

    /** A row of which less than half shows at the list's end is not displayed yet; one with more than half is. */
    @Test
    fun aRowOfWhichOnlyAnEdgeShowsIsNotDisplayed() {
        hold(1..30)
        val displayed = mutableSetOf<String>()
        val state = ConversationUiState("c1", sam, (1..30).map(::note), loading = false)
        rule.setContent { ConversationScreen(state, ConversationActions(onDisplayed = { displayed += it })) }
        settle()
        var edges = 0
        var halves = 0
        repeat(60) {
            rule.onNodeWithTag("messages").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 7f) }
            settle()
            val last = rule.onAllNodes(hasContentDescription("Message ", substring = true)).fetchSemanticsNodes()
                .maxBy { it.positionInRoot.y }
            val said = last.config[SemanticsProperties.ContentDescription].joinToString()
            val id = "m" + Regex("Message (\\d+)").find(said)!!.groupValues[1]
            val part = last.boundsInRoot.height / last.size.height
            if (part < 0.4f) {
                edges++
                assertFalse("$id shows $part", id in displayed)
            } else if (part > 0.6f) {
                halves++
                assertTrue("$id shows $part", id in displayed)
            }
        }
        assertTrue("$edges $halves", edges > 3 && halves > 3)
    }

    /** Rows laid out under a cover are not seen: they count once it goes. */
    @Test
    fun rowsUnderACoverAreDisplayedOnlyOnceItGoes() {
        hold(1..3)
        val open = ConversationUiState("c1", sam, (1..3).map(::note), loading = false)
        val displayed = mutableSetOf<String>()
        var state by mutableStateOf(open)
        var check by mutableStateOf(false)
        var call by mutableStateOf(false)
        var shade by mutableStateOf(false)
        val window = object : WindowInfo {
            override val isWindowFocused get() = !shade
        }
        val covers = listOf<Pair<String, (Boolean) -> Unit>>(
            "the camera" to { on -> state = open.copy(capturing = on) },
            "the photo draft" to { on -> state = open.copy(photoDraft = PhotoDraft(preparing = true).takeIf { on }) },
            "the daily check" to { on -> check = on },
            "a call's screen" to { on -> call = on },
            "the notification shade" to { on -> shade = on },
            "This phone can't use your vault" to { on -> if (on) refuse() else CredentialRequired.clear() },
        )
        covers.first().second(true)
        rule.setContent {
            CompositionLocalProvider(
                LocalCheckComing provides check,
                LocalCallScreenShown provides call,
                LocalWindowInfo provides window,
            ) {
                ConversationScreen(state, ConversationActions(onDisplayed = { displayed += it }))
            }
        }
        for ((name, cover) in covers) {
            state = state.copy(messages = open.messages) // without the message of the cover before
            cover(true)
            settle()
            displayed.clear()
            state = state.copy(messages = open.messages + note(4)) // a message comes under the cover
            settle()
            assertEquals(name, emptySet<String>(), displayed)
            cover(false)
            state = state.copy(messages = open.messages + note(4)) // the camera's and the draft's state above had it not
            settle()
            assertEquals(name, setOf("m1", "m2", "m3", "m4"), displayed.filter { it.startsWith("m") }.toSet())
        }
    }

    /** The vault answers `credential_required`: its screen comes over the app. */
    private fun refuse() {
        runBlocking { runCatching { vaultGuard { throw VaultOpException("item.list", "credential_required", "") } } }
    }

    @Test
    fun aFailureKeepsEverythingAndSaysSo() {
        open(1..3)
        social.fail["deleteConversation"] = VaultFailure(FailureKind.NO_RESPONSE)
        ask()
        rule.onNodeWithText("Delete").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        rule.onNodeWithTag("conversation_error").assertIsDisplayed()
        rule.onNodeWithText("Your vault did not answer in time. Try again.").assertExists()
        assertEquals(listOf("m1", "m2", "m3"), held)
        // And it can be asked for again.
        rule.onNodeWithTag("conversation_more").assertIsDisplayed()
    }

    @Test
    fun anEmptyChatHasNoMenu() {
        open(IntRange.EMPTY)
        rule.onNodeWithTag("conversation_more").assertDoesNotExist()
    }

    private val changed = "This changed on another device. Look again and retry."

    /** A later read brings m30, far above what is on the screen. */
    private fun putAbove() {
        social.above += "m30"
        hold(1..60)
        settle()
    }

    /** A read put m30 above what was displayed: the tap says that the chat changed and goes there; then the question comes. */
    @Test
    fun aMessagePutAboveIsLookedAtFirst() {
        open((1..60) - 30)
        rule.onNodeWithTag("messages").performScrollToIndex(59)
        settle()
        putAbove()
        vm.askDeleteAll()
        settle()
        rule.onNodeWithText("Delete this conversation?").assertDoesNotExist()
        rule.onNodeWithText(changed).assertExists()
        rule.onNodeWithText("Message 30", substring = true, useUnmergedTree = true).assertIsDisplayed()
        assertTrue("it is displayed now", social.above.isEmpty())
        assertEquals("the scroll was once", null, vm.uiState.value.lookAt)
        ask()
        rule.onNodeWithText("Delete this conversation?").assertIsDisplayed()
        rule.onNodeWithText("Delete").performClick()
        settle()
        assertEquals(60, social.deletedConversations.single().seen.size)
    }

    /** The vault's list had such a message only when the delete was asked for: the conflict's text and the same scroll. */
    @Test
    fun afterAConflictTheChatGoesToWhatIsNew() {
        open((1..60) - 30)
        rule.onNodeWithTag("messages").performScrollToIndex(59)
        settle()
        social.fail["deleteConversation"] = VaultFailure(FailureKind.CONFLICT)
        ask()
        putAbove()
        rule.onNodeWithText("Delete").performClick()
        settle()
        rule.onNodeWithText(changed).assertExists()
        rule.onNodeWithText("Message 30", substring = true, useUnmergedTree = true).assertIsDisplayed()
        assertEquals(60, held.size)
        assertTrue(social.deletedConversations.isEmpty())
    }
}
