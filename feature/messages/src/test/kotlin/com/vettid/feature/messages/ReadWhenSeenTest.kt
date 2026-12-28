package com.vettid.feature.messages

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.vault.CredentialRequired
import com.vettid.core.data.vault.vaultGuard
import com.vettid.core.testing.FakeAttachments
import com.vettid.core.testing.FakeSocial
import com.vettid.core.ui.components.LocalCallScreenShown
import com.vettid.core.ui.components.LocalCheckComing
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

/**
 * (GC #36521) A message is marked read, which tells its sender, only while the chat can be seen: on the screen, the app in the
 * foreground, nothing over it. What came meanwhile is marked once it can be seen again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp")
class ReadWhenSeenTest {
    @get:Rule
    val main = MainDispatcherRule()

    @get:Rule
    val rule = createComposeRule()

    private val social = FakeSocial()
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
    private lateinit var vm: ConversationViewModel
    private var composed by mutableStateOf(true)
    private var call by mutableStateOf(false)
    private var check by mutableStateOf(false)
    private var focus by mutableStateOf(true)
    private val window = object : WindowInfo {
        override val isWindowFocused get() = focus
    }
    private var last = 0

    @After
    fun clear() = CredentialRequired.clear()

    private fun open() {
        social.seed(listOf(FakeSocial.connection("c1", "Sam")), mapOf("c1" to emptyList()))
        vm = ConversationViewModel(SavedStateHandle(mapOf(ConversationRoute.ARG to "c1")), social, social, FakeAttachments())
        rule.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalCallScreenShown provides call,
                LocalCheckComing provides check,
                LocalWindowInfo provides window,
            ) {
                val s by vm.uiState.collectAsState()
                if (composed) ConversationScreen(s, ConversationActions(onSeeable = vm::setSeeable))
            }
        }
        settle()
    }

    private fun settle() {
        main.dispatcher.scheduler.advanceUntilIdle()
        rule.waitForIdle()
        main.dispatcher.scheduler.advanceUntilIdle()
        rule.waitForIdle()
    }

    /** A message of Sam's arrives; whether it is read afterwards. */
    private fun arrives(): Boolean {
        last++
        val at = Instant.ofEpochSecond(1_000L + last)
        val m = MessageInfo("c1", "m$last", outgoing = false, text = "Message $last", sentAt = at, delivered = true, read = false)
        social.messageMap.value = mapOf("c1" to social.messageMap.value["c1"].orEmpty() + m)
        settle()
        return read()
    }

    private fun read() = social.messageMap.value["c1"].orEmpty().last().read

    private fun check(name: String, away: () -> Unit, back: () -> Unit) {
        assertEquals("$name: seen before", true, arrives())
        away()
        settle()
        assertEquals("$name: not while it can't be seen", false, arrives())
        back()
        settle()
        assertEquals("$name: once it can be seen again", true, read())
    }

    @Test
    fun onlyWhileTheChatCanBeSeen() {
        open()
        val life = owner.lifecycle
        check("the background", { life.currentState = Lifecycle.State.CREATED }, { life.currentState = Lifecycle.State.RESUMED })
        // The app is still in the foreground (resumed, or paused) under these; only the window's focus goes.
        check("the notification shade", { focus = false }, { focus = true })
        check(
            "the photo picker or a system dialog",
            { focus = false; life.currentState = Lifecycle.State.STARTED },
            { life.currentState = Lifecycle.State.RESUMED; focus = true },
        )
        check("another screen or the app lock", { composed = false }, { composed = true })
        check("a call's screen", { call = true }, { call = false })
        check("the daily check", { check = true }, { check = false })
        check("the camera", { vm.startCapture() }, { vm.stopCapture() })
        check(
            "This phone can't use your vault",
            { runBlocking { runCatching { vaultGuard { throw VaultOpException("item.list", "credential_required", "") } } } },
            { CredentialRequired.clear() },
        )
    }

    /** The vault is slow to mark one, more come, and the member leaves the app: nothing after that is marked. */
    @Test
    fun aSlowMarkDoesNotTakeWhatCameAfterTheMemberLeft() {
        open()
        val gate = CompletableDeferred<Unit>()
        social.markReadGate = gate
        repeat(3) { arrives() }
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        settle()
        arrives()
        gate.complete(Unit)
        settle()
        val read = social.messageMap.value["c1"].orEmpty().map { it.read }
        assertEquals("only the one it was asked for", listOf(true, false, false, false), read)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        settle()
        assertEquals(true, social.messageMap.value["c1"].orEmpty().all { it.read })
    }

    /** The app's own chat route hands the screen's word to the view model (else nothing would ever be marked). */
    @Test
    fun theRouteTellsTheViewModel() {
        val code = File("src/main/kotlin/com/vettid/feature/messages/MessagesScreen.kt").readLines().map { it.substringBefore("//").trim() }
        assertEquals(1, code.count { it == "onSeeable = vm::setSeeable," })
    }

    /** The window's focus says whether something lies over the app, not that it is paused. */
    @Test
    fun aPausedAppWithTheFocusIsStillSeen() {
        open()
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        settle()
        assertEquals(true, arrives())
    }
}
