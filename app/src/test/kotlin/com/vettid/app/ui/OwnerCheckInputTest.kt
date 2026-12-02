package com.vettid.app.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.ui.components.DatePickerDialog
import com.vettid.core.ui.components.HoldsInput
import com.vettid.core.ui.components.AlertDialog
import com.vettid.core.ui.components.InputGuard
import com.vettid.core.ui.components.ModalBottomSheet
import com.vettid.core.ui.components.WINDOW_WAIT_MS
import com.vettid.core.ui.components.LocalCheckComing
import com.vettid.core.ui.components.LocalCheckCovered
import com.vettid.core.ui.components.LocalInputGuard
import com.vettid.core.ui.components.SecretField
import com.vettid.core.ui.components.openWindowThatNeverShows
import com.vettid.feature.onboarding.OwnerCheckMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * The daily owner check and input in progress (VAULT-MESSAGING §3.6.5, owner decision 2026-11-03): due, it comes at once
 * everywhere except over a screen holding unsent input or an operation in progress, where it waits until the member leaves or
 * five minutes after the deadline; a call defers it without a limit. Then it is drawn over the screen, which keeps what was typed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
class OwnerCheckInputTest {
    @get:Rule
    val rule = createComposeRule()

    private enum class Screen {
        READ_ONLY, EDITOR, DRAWER, OPEN_REQUEST, CREDENTIAL_PROMPT, SECRET_DIALOG, SECRET_SHEET, SECRET_DATE, STUCK_WINDOW, NONE,
    }

    private var gate by mutableStateOf(OwnerCheckGateState())
    private var screen by mutableStateOf(Screen.READ_ONLY)
    private var pin by mutableStateOf("")
    private var callUp by mutableStateOf(false)
    private var tickShowing by mutableStateOf(false)

    private var cover: OwnerCheckCover? = null

    /** (GC #20021) A check the member asked for ("Check now", or the hold's), as AppShell passes it. */
    private var asked by mutableStateOf<OwnerCheckMode?>(null)
    private var shellGuard: InputGuard? = null

    /** How many times the dialog's content was composed: a dialog that comes back for a frame counts. */
    private var dialogFrames = 0

    private fun due(overdue: Boolean = false, deadline: Instant? = null) {
        gate = OwnerCheckGateState(gated = true, overdue = overdue, deadline = deadline)
        // With the clock held by hand nothing else tells the composition that state changed.
        Snapshot.sendApplyNotifications()
    }

    /** The check is passed: the vault says so (`gated` false) and the shell lets go of the covering after its debounce. */
    private fun passCheck() {
        gate = OwnerCheckGateState()
        rule.mainClock.advanceTimeBy(OWNER_CHECK_UNLATCH_MS + 100)
        rule.waitForIdle()
    }

    /** The shell in small: the screens under the guard, and the check over them as [rememberOwnerCheckMode] says. */
    private fun show() = rule.setContent { Shell() }

    @Composable
    private fun Shell() {
        val guard = remember { InputGuard() }
        shellGuard = guard
        val covering = rememberOwnerCheckMode(gate, onList = screen == Screen.DRAWER, guard = guard, asked = asked, holds = { tickShowing })
        cover = covering
        val mode = covering.mode
        Box {
            // The shell's own expressions (AppShell), so that these tests pin what the app provides.
            CompositionLocalProvider(
                LocalInputGuard provides guard,
                LocalCheckCovered provides covering.covered,
                LocalCheckComing provides covering.coming,
            ) {
                when (screen) {
                    Screen.READ_ONLY, Screen.DRAWER -> Text("content", Modifier.testTag("content"))
                    Screen.EDITOR -> Editor()
                    // An approval open for a decision: nothing typed.
                    Screen.OPEN_REQUEST -> {
                        HoldsInput(true)
                        Text("request", Modifier.testTag("content"))
                    }
                    // A credential prompt: a PIN field with nothing typed.
                    Screen.CREDENTIAL_PROMPT -> SecretField(pin, { pin = it }, "PIN", isPin = true)
                    // The same prompt in a dialog, which the shell hides when the check covers it.
                    Screen.SECRET_DIALOG -> AlertDialog(
                        onDismissRequest = {},
                        confirmButton = {},
                        text = {
                            SideEffect { dialogFrames++ }
                            SecretField(pin, { pin = it }, "PIN", isPin = true, modifier = Modifier.testTag("dialog_pin"))
                        },
                    )
                    // The same prompt in a sheet, and in a date picker's body: the shell's other windows.
                    Screen.SECRET_SHEET -> ModalBottomSheet(onDismissRequest = {}) { DialogPin() }
                    Screen.SECRET_DATE -> DatePickerDialog(onDismissRequest = {}, confirmButton = {}) { DialogPin() }
                    // A window whose content never runs (the wait's bound).
                    Screen.STUCK_WINDOW -> {
                        DisposableEffect(guard) {
                            val end = guard.openWindowThatNeverShows()
                            onDispose { end() }
                        }
                        Text("content", Modifier.testTag("content"))
                    }
                    Screen.NONE -> Unit
                }
            }
            if (mode == OwnerCheckMode.GATED) Text("check", Modifier.testTag("check"))
            if (mode == OwnerCheckMode.VOLUNTARY || mode == OwnerCheckMode.HOLD_OFF) Text("asked", Modifier.testTag("asked"))
            // The call screen is drawn after the shell, above everything in it (CallOverlay).
            if (callUp) Text("call", Modifier.testTag("call"))
        }
    }

    @Composable
    private fun DialogPin() = SecretField(pin, { pin = it }, "PIN", isPin = true, modifier = Modifier.testTag("dialog_pin"))

    @Composable
    private fun Editor() {
        var text by rememberSaveable { mutableStateOf("") }
        HoldsInput(text.isNotEmpty())
        BasicTextField(text, { text = it }, Modifier.testTag("editor"))
    }

    private fun checkShown() = rule.onNodeWithTag("check").assertExists()

    private fun checkNotShown() = rule.onNodeWithTag("check").assertDoesNotExist()

    @Test
    fun `due on a read-only pushed screen the check comes at once`() {
        show()
        due()
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `due on a drawer screen the check comes at once`() {
        screen = Screen.DRAWER
        show()
        due()
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `due on an editor with no input yet the check comes at once`() {
        screen = Screen.EDITOR
        show()
        due()
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `due on an editor with input the check waits, and comes when the member leaves`() {
        screen = Screen.EDITOR
        show()
        rule.onNodeWithTag("editor").performTextInput("draft")
        rule.waitForIdle()
        due()
        rule.waitForIdle()
        checkNotShown()
        screen = Screen.NONE
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `an editor with input is covered after the deadline plus five minutes and the input is kept`() {
        screen = Screen.EDITOR
        show()
        rule.onNodeWithTag("editor").performTextInput("draft")
        rule.waitForIdle()
        due()
        rule.waitForIdle()
        checkNotShown()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        // The check passes: the same screen is there, with its input.
        passCheck()
        checkNotShown()
        assertEquals("draft", rule.onNodeWithTag("editor").fetchSemanticsNode().config.editableText())
    }

    @Test
    fun `input that appears under the check does not take it away`() {
        screen = Screen.EDITOR
        show()
        due()
        rule.waitForIdle()
        checkShown()
        rule.onNodeWithTag("editor").performTextInput("typed under the check")
        rule.waitForIdle()
        checkShown()
        passCheck()
        checkNotShown()
    }

    @Test
    fun `an approval open with nothing typed waits, then is covered at the deadline`() {
        screen = Screen.OPEN_REQUEST
        show()
        due()
        rule.waitForIdle()
        checkNotShown()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `a credential prompt with nothing typed waits, then is covered at the deadline`() {
        screen = Screen.CREDENTIAL_PROMPT
        show()
        due()
        rule.waitForIdle()
        checkNotShown()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `a call does not defer the check, whose cover stays under the call screen`() {
        screen = Screen.DRAWER
        callUp = true
        show()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        rule.onNodeWithTag("call").assertExists()
    }

    @Test
    fun `a typed password is gone when the check covers, and a draft message is kept`() {
        screen = Screen.CREDENTIAL_PROMPT
        pin = "1234"
        show()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        assertEquals("", pin)
        passCheck()
        checkNotShown()
        // A draft is not a secret.
        screen = Screen.EDITOR
        rule.waitForIdle()
        rule.onNodeWithTag("editor").performTextInput("draft")
        rule.waitForIdle()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        assertEquals("draft", rule.onNodeWithTag("editor").fetchSemanticsNode().config.editableText())
    }

    /**
     * (GC #20021) A check the member asks for covers the shell as a due one does: a PIN typed in a dialog is wiped before the
     * dialog is hidden, for "Check now" and for the hold's check alike; the guard covers while it shows and lets go after.
     */
    @Test
    fun `a check the member asks for wipes a PIN in a dialog first`() {
        for (mode in listOf(OwnerCheckMode.VOLUNTARY, OwnerCheckMode.HOLD_OFF)) {
            asked = null
            screen = Screen.SECRET_DIALOG
            pin = "1234"
            if (mode == OwnerCheckMode.VOLUNTARY) show()
            rule.waitForIdle()
            rule.onNodeWithTag("dialog_pin").assertExists()
            asked = mode
            rule.waitForIdle()
            rule.onNodeWithTag("asked").assertExists()
            assertEquals("$mode: wiped", "", pin)
            rule.onNodeWithTag("dialog_pin").assertDoesNotExist()
            assertEquals("$mode: the guard covers while it shows", true, shellGuard!!.covering)
            assertEquals(mode, cover!!.mode)
            // The member's check ends: the dialog is back, and what is typed now is kept.
            asked = null
            rule.waitForIdle()
            rule.onNodeWithTag("asked").assertDoesNotExist()
            assertEquals("$mode: the guard lets go", false, shellGuard!!.covering)
            rule.onNodeWithTag("dialog_pin").assertExists()
            pin = "5678"
            rule.waitForIdle()
            assertEquals("5678", pin)
        }
    }

    /** (GC #20021) A state restore while the member's check shows keeps it shown: the dialog does not come back. */
    @Test
    fun `a restore keeps the member's check shown and the dialog away`() {
        screen = Screen.SECRET_DIALOG
        pin = "1234"
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        restore.setContent { Shell() }
        rule.waitForIdle()
        asked = OwnerCheckMode.VOLUNTARY
        rule.waitForIdle()
        rule.onNodeWithTag("asked").assertExists()
        val frames = dialogFrames
        restore.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        rule.onNodeWithTag("asked").assertExists()
        assertEquals("the dialog did not come back", frames, dialogFrames)
        assertEquals(true, shellGuard!!.covering)
        assertEquals("", pin)
    }

    /**
     * (GC #20021) A new composition (a rotation's restore) with the member's check asked and not yet shown: it waits for the
     * composition's first frame as a due one does, so the PIN of a dialog that runs late is wiped before it shows.
     */
    @Test
    fun `a new composition with the member's check asked wipes a dialog's PIN before it shows`() = askedWipesFirst(Screen.SECRET_DIALOG)

    @Test
    fun `a new composition with the member's check asked wipes a sheet's PIN before it shows`() = askedWipesFirst(Screen.SECRET_SHEET)

    @Test
    fun `a new composition with the member's check asked wipes a date picker's PIN before it shows`() =
        askedWipesFirst(Screen.SECRET_DATE)

    private fun askedWipesFirst(window: Screen) {
        screen = window
        pin = "1234"
        asked = OwnerCheckMode.VOLUNTARY
        rule.mainClock.autoAdvance = false
        show()
        rule.mainClock.advanceTimeBy(WINDOW_WAIT_MS / 2)
        rule.waitForIdle()
        rule.onNodeWithTag("asked").assertExists()
        assertEquals("", pin)
        rule.onNodeWithTag("dialog_pin").assertDoesNotExist()
        assertEquals(true, shellGuard!!.covering)
    }

    /** (GC #20021) "Check now" over a screen's own PIN field (the banner's, not a dialog): wiped too, as a due check wipes it. */
    @Test
    fun `a check the member asks for wipes a PIN typed in the screen`() {
        screen = Screen.CREDENTIAL_PROMPT
        pin = "1234"
        show()
        rule.waitForIdle()
        asked = OwnerCheckMode.VOLUNTARY
        rule.waitForIdle()
        rule.onNodeWithTag("asked").assertExists()
        assertEquals("", pin)
    }

    /** (GC #20021) A due check latching over the member's check already shown: it takes over, then the member's shows again. */
    @Test
    fun `a due check over the member's shown check takes over and gives it back`() {
        screen = Screen.SECRET_DIALOG
        pin = "1234"
        show()
        rule.waitForIdle()
        asked = OwnerCheckMode.VOLUNTARY
        rule.waitForIdle()
        rule.onNodeWithTag("asked").assertExists()
        val frames = dialogFrames
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        assertEquals(OwnerCheckMode.GATED, cover!!.mode)
        assertEquals(true, shellGuard!!.covering)
        passCheck()
        rule.onNodeWithTag("asked").assertExists()
        assertEquals("the dialog never came back", frames, dialogFrames)
        assertEquals(true, shellGuard!!.covering)
    }

    /** (GC #20021) The member's check asked for under a due one: when the due one lets go, it shows at once. */
    @Test
    fun `a member's check under a due one shows when the due one lets go`() {
        screen = Screen.SECRET_DIALOG
        pin = "1234"
        show()
        rule.waitForIdle()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        assertEquals("", pin)
        asked = OwnerCheckMode.VOLUNTARY
        rule.waitForIdle()
        val frames = dialogFrames
        // `gated` false long enough lets the due one go (the unlatch path); the member's is still asked.
        passCheck()
        rule.onNodeWithTag("asked").assertExists()
        assertEquals("the dialog did not come back", frames, dialogFrames)
        assertEquals(true, shellGuard!!.covering)
    }

    @Test
    fun `a password typed in a dialog is wiped before the dialog is hidden`() {
        screen = Screen.SECRET_DIALOG
        pin = "1234"
        show()
        rule.waitForIdle()
        due(overdue = true)
        rule.waitForIdle()
        checkShown()
        assertEquals("", pin)
        rule.onNodeWithTag("dialog_pin").assertDoesNotExist()
    }

    /** ANDROID-PLAN 0.1.124: the "Check passed" tick (3 s with a screen reader) is not cut off when the vault stops saying due. */
    @Test
    fun `while the tick shows the check is not let go, and goes when it ends`() {
        show()
        due()
        rule.waitForIdle()
        checkShown()
        rule.mainClock.autoAdvance = false
        tickShowing = true
        gate = OwnerCheckGateState()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(OWNER_CHECK_UNLATCH_MS + 500)
        checkShown()
        tickShowing = false
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(100)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        checkNotShown()
    }

    @Test
    fun `a short dip of gated does not let the check go, a pass does`() {
        show()
        due()
        rule.waitForIdle()
        checkShown()
        // By hand, frame by frame: with the clock running by itself the whole wait would pass in waitForIdle.
        rule.mainClock.autoAdvance = false
        gate = OwnerCheckGateState()
        rule.mainClock.advanceTimeBy(500)
        checkShown()
        due()
        rule.mainClock.advanceTimeBy(OWNER_CHECK_UNLATCH_MS + 100)
        checkShown()
        rule.mainClock.autoAdvance = true
        passCheck()
        checkNotShown()
    }

    @Test
    fun `a pass keeps the check off for ten seconds while gated stays true, and not for a new deadline`() {
        show()
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        due(deadline = Instant.parse("2026-11-03T08:00:00Z"))
        rule.mainClock.advanceTimeBy(500)
        checkShown()
        rule.runOnUiThread {
            cover!!.release()
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(500)
        checkNotShown()
        // The vault still says gated: the check comes back after OWNER_CHECK_PASSED_MS.
        rule.mainClock.advanceTimeBy(OWNER_CHECK_PASSED_MS + 200)
        checkShown()
        // A new deadline (the next check came due) is covered at once, not after the ten seconds.
        rule.runOnUiThread {
            cover!!.release()
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(500)
        checkNotShown()
        due(deadline = Instant.parse("2026-11-04T08:00:00Z"))
        rule.mainClock.advanceTimeBy(500)
        checkShown()
    }

    @Test
    fun `the keys of the phone pass the check's layer, the others do not`() {
        listOf(
            Key.Back, Key.VolumeUp, Key.VolumeDown, Key.VolumeMute, Key.HeadsetHook, Key.MediaPlayPause, Key.MediaPlay,
            Key.MediaPause, Key.MediaNext, Key.MediaPrevious, Key.Call, Key.EndCall,
        ).forEach { assertEquals("$it", false, ownerCheckLayerEats(it)) }
        listOf(Key.A, Key.Five, Key.Enter, Key.Backspace, Key.Tab, Key.DirectionDown).forEach {
            assertEquals("$it", true, ownerCheckLayerEats(it))
        }
    }

    /**
     * (#17918) A new composition (a rotation's restore) decides as the one before it did: a PIN typed in a dialog keeps a
     * waiting check waiting, although the dialog's window runs only after the shell's first frame.
     */
    @Test
    fun `a dialog's PIN keeps a waiting check waiting across a new composition`() = keepsWaiting(Screen.SECRET_DIALOG)

    /** (#17918) As a dialog's: a sheet's PIN, and one in a date picker's body. */
    @Test
    fun `a sheet's PIN keeps a waiting check waiting across a new composition`() = keepsWaiting(Screen.SECRET_SHEET)

    @Test
    fun `a date picker's PIN keeps a waiting check waiting across a new composition`() = keepsWaiting(Screen.SECRET_DATE)

    private fun keepsWaiting(window: Screen) {
        screen = window
        pin = "1234"
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        restore.setContent { Shell() }
        rule.waitForIdle()
        due()
        rule.waitForIdle()
        checkNotShown()
        restore.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        checkNotShown()
        assertEquals("1234", pin)
        rule.onNodeWithTag("dialog_pin").assertExists()
    }

    /** (#17918) A new composition that finds the check overdue covers, and wipes first the PIN of a dialog that runs late. */
    @Test
    fun `a new composition with the check overdue wipes a dialog's PIN before it covers`() = wipesFirst(Screen.SECRET_DIALOG)

    @Test
    fun `a new composition with the check overdue wipes a sheet's PIN before it covers`() = wipesFirst(Screen.SECRET_SHEET)

    @Test
    fun `a new composition with the check overdue wipes a date picker's PIN before it covers`() = wipesFirst(Screen.SECRET_DATE)

    private fun wipesFirst(window: Screen) {
        screen = window
        pin = "1234"
        due(overdue = true)
        rule.mainClock.autoAdvance = false
        show()
        // Well within the wait's bound: the dialog's window reported ready, the check did not sit out its second.
        rule.mainClock.advanceTimeBy(WINDOW_WAIT_MS / 2)
        rule.waitForIdle()
        checkShown()
        assertEquals("", pin)
        rule.onNodeWithTag("dialog_pin").assertDoesNotExist()
    }

    /** (#17918) A window that never shows its content holds the check off for [WINDOW_WAIT_MS], and not a moment longer. */
    @Test
    fun `a window that never shows holds an overdue check off for the wait's bound only`() {
        // The bound itself, a second: the check is held off past its deadline plus five minutes by this at most.
        assertEquals(1_000L, WINDOW_WAIT_MS)
        screen = Screen.STUCK_WINDOW
        due(overdue = true)
        rule.mainClock.autoAdvance = false
        show()
        rule.mainClock.advanceTimeBy(800)
        checkNotShown()
        rule.mainClock.advanceTimeBy(400)
        checkShown()
    }

    /**
     * (GC #20021) The member's check waits for a window that never shows, as a due one does, and meanwhile the shell counts as
     * coming (what is shown once is not taken as seen), then it shows.
     */
    @Test
    fun `the member's check waits for an opening window, coming meanwhile`() {
        screen = Screen.STUCK_WINDOW
        rule.mainClock.autoAdvance = false
        show()
        rule.mainClock.advanceTimeBy(100)
        asked = OwnerCheckMode.VOLUNTARY
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(500)
        assertEquals(null, cover!!.mode)
        assertEquals("coming while it waits", true, cover!!.coming)
        rule.mainClock.advanceTimeBy(700)
        assertEquals(OwnerCheckMode.VOLUNTARY, cover!!.mode)
    }

    /** (#17918) Once a check has passed, a PIN typed in a window that opens then is the member's: it is kept. */
    @Test
    fun `a PIN in a window opened after a passed check is kept`() {
        screen = Screen.NONE
        show()
        due()
        rule.waitForIdle()
        checkShown()
        passCheck()
        checkNotShown()
        pin = "1234"
        screen = Screen.SECRET_DIALOG
        rule.waitForIdle()
        rule.onNodeWithTag("dialog_pin").assertExists()
        assertEquals("1234", pin)
    }

    /** (#17918) A latch restored from saved state covers the new guard: a secret field that registers under it is wiped. */
    @Test
    fun `a restored latch wipes a field that registers under it`() {
        screen = Screen.NONE
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        restore.setContent { Shell() }
        due()
        rule.waitForIdle()
        checkShown()
        restore.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        checkShown()
        pin = "1234"
        screen = Screen.CREDENTIAL_PROMPT
        rule.waitForIdle()
        assertEquals("", pin)
    }

    @Test
    fun `the covering survives a new composition`() {
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        restore.setContent { Shell() }
        due()
        rule.waitForIdle()
        checkShown()
        restore.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        checkShown()
    }

    @Test
    fun `a new composition with a draft does not cover it before the screen reports its input`() {
        screen = Screen.EDITOR
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        restore.setContent { Shell() }
        rule.onNodeWithTag("editor").performTextInput("draft")
        rule.waitForIdle()
        due()
        rule.waitForIdle()
        checkNotShown()
        restore.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        checkNotShown()
        assertEquals("draft", rule.onNodeWithTag("editor").fetchSemanticsNode().config.editableText())
    }

    @Test
    fun `the gate's clock wakes at the next boundary, so overdue turns true at deadline plus 300 seconds`() {
        val deadline = Instant.parse("2026-11-03T08:00:00Z")
        val v = view(deadline)
        fun wake(now: String, scale: Long = 1) = nextWakeMillis(v, Instant.parse(now), scale, 15_000)
        // Far from any mark: the tick.
        assertEquals(15_000L, wake("2026-11-03T03:00:00Z"))
        // Just before the deadline, the deadline; just after it, the end of the deferral, capped at the tick.
        assertEquals(1_001L, wake("2026-11-03T07:59:59Z"))
        assertEquals(15_000L, wake("2026-11-03T08:00:01Z"))
        // Five seconds before the end of the deferral the clock sleeps exactly until it.
        val before = Instant.parse("2026-11-03T08:04:55Z")
        val sleep = nextWakeMillis(v, before, 1, 15_000)
        assertEquals(5_001L, sleep)
        assertEquals(false, OwnerCheckGateState.of(v, emptyList(), before).overdue)
        assertEquals(true, OwnerCheckGateState.of(v, emptyList(), before.plusMillis(sleep)).overdue)
        // After the end of the deferral, and with no deadline, the tick.
        assertEquals(15_000L, wake("2026-11-03T08:06:00Z"))
        assertEquals(15_000L, nextWakeMillis(null, before, 1, 15_000))
        // On a staging vault of scale 60 the deferral ends after 5 seconds.
        assertEquals(4_001L, wake("2026-11-03T08:00:01Z", 60))
    }

    private fun view(deadline: Instant?, state: OwnerCheckState = OwnerCheckState.OK) =
        OwnerCheckView(state, deadline, 86_400, 0, true, null)

    @Test
    fun `the five minutes count from the vault's deadline, not from when the shell saw it`() {
        val deadline = Instant.parse("2026-11-03T08:00:00Z")
        fun at(now: String, scale: Long = 1) = OwnerCheckGateState.of(view(deadline), emptyList(), Instant.parse(now), timeScale = scale)
        assertEquals(false, at("2026-11-03T07:59:00Z").gated)
        assertEquals(true, at("2026-11-03T08:00:01Z").gated)
        assertEquals(false, at("2026-11-03T08:00:01Z").overdue)
        assertEquals(false, at("2026-11-03T08:04:59Z").overdue)
        // Back after hours: a new process, an unlock, the foreground: overdue at once.
        assertEquals(true, at("2026-11-03T08:05:00Z").overdue)
        assertEquals(true, at("2026-11-03T14:00:00Z").overdue)
        // On a staging vault of time scale 60 the five minutes are five seconds.
        assertEquals(false, at("2026-11-03T08:00:04Z", 60).overdue)
        assertEquals(true, at("2026-11-03T08:00:05Z", 60).overdue)
    }

    @Test
    fun `a check that is due without a deadline has nothing to wait from`() {
        val s = OwnerCheckGateState.of(view(null, OwnerCheckState.HELD), emptyList(), Instant.parse("2026-11-03T08:00:00Z"))
        assertEquals(true, s.gated)
        assertEquals(true, s.overdue)
    }

    @Test
    fun `the rule in one place`() {
        fun mode(gated: Boolean, onList: Boolean, busy: Boolean, overdue: Boolean, asked: OwnerCheckMode? = null) =
            ownerCheckMode(gated, onList, busy, overdue, asked)
        assertEquals(OwnerCheckMode.GATED, mode(gated = true, onList = true, busy = true, overdue = false))
        assertEquals(OwnerCheckMode.GATED, mode(gated = true, onList = false, busy = false, overdue = false))
        assertEquals(OwnerCheckMode.GATED, mode(gated = true, onList = false, busy = true, overdue = true))
        assertEquals(null, mode(gated = true, onList = false, busy = true, overdue = false))
        assertEquals(null, mode(gated = false, onList = true, busy = true, overdue = true))
        assertEquals(
            OwnerCheckMode.VOLUNTARY,
            mode(gated = false, onList = false, busy = false, overdue = false, asked = OwnerCheckMode.VOLUNTARY),
        )
    }
}

private fun SemanticsConfiguration.editableText(): String = this[SemanticsProperties.EditableText].text
