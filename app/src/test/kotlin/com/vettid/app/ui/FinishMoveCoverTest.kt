package com.vettid.app.ui

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.testing.FakeVault
import com.vettid.feature.onboarding.FinishMoveViewModel
import com.vettid.feature.onboarding.OwnerCheckMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * (#19922, VAULT-MESSAGING §3.6.5) The root's "Finish the move" dialog under the daily check: its typed PIN keeps a waiting check
 * waiting, a covering check blanks it and takes the dialog away, also across a new composition, and with no shell the dialog is
 * drawn again. The root in small: the dialog first (the root composes it before the shell), then the shell's check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FinishMoveCoverTest {
    @get:Rule
    val rule = createComposeRule()

    private val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
    private var gate by mutableStateOf(OwnerCheckGateState())
    private var shellUp by mutableStateOf(true)
    private var shown by mutableStateOf(true)
    private var onList by mutableStateOf(false)
    private var present by mutableStateOf(true)
    private var busy by mutableStateOf(false)

    /** The disposal is a configuration change (a rotation): the restore tests' recreation. */
    private var recreating = false

    private fun due(overdue: Boolean) {
        gate = OwnerCheckGateState(gated = true, overdue = overdue, deadline = java.time.Instant.EPOCH)
        Snapshot.sendApplyNotifications()
    }

    @Composable
    private fun Root() {
        val shellCover = remember { ShellCover() }
        val state by vm.uiState.collectAsState()
        if (present) {
            FinishMoveDialog(
                shellCover, shown = shown, state = state.copy(busy = busy || state.busy), vm = vm, onClose = {},
                changingConfigurations = { recreating },
            )
        }
        if (shellUp) Shell(shellCover)
    }

    @Composable
    private fun Shell(shellCover: ShellCover) {
        DisposableEffect(shellCover) {
            shellCover.shellIn()
            onDispose { shellCover.shellOut() }
        }
        val cover = rememberOwnerCheckMode(gate, onList = onList, guard = shellCover.guard, asked = null, heldOff = shellCover.finishing)
        if (cover.mode == OwnerCheckMode.GATED) Text("check", Modifier.testTag("check"))
    }

    private fun pin() = rule.onNodeWithTag("finish_move_pin")

    @Test
    fun aTypedPinKeepsAWaitingCheckWaiting() {
        rule.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        due(overdue = false)
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertDoesNotExist()
        pin().assertExists()
        assertEquals("975310", vm.uiState.value.pin)
    }

    @Test
    fun aCoveringCheckBlanksThePinAndTakesTheDialogAway() {
        rule.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        due(overdue = true)
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertExists()
        pin().assertDoesNotExist()
        assertEquals("", vm.uiState.value.pin)
    }

    @Test
    fun aTypedPinKeepsAWaitingCheckWaitingAcrossANewComposition() {
        val restore = StateRestorationTester(rule)
        restore.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        due(overdue = false)
        rule.waitForIdle()
        recreating = true
        restore.emulateSavedInstanceStateRestore()
        recreating = false
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertDoesNotExist()
        pin().assertExists()
        assertEquals("975310", vm.uiState.value.pin)
    }

    @Test
    fun aNewCompositionWithTheCheckOverdueBlanksThePinAndCovers() {
        vm.setPin("975310")
        due(overdue = true)
        rule.mainClock.autoAdvance = false
        rule.setContent { Root() }
        rule.mainClock.advanceTimeBy(com.vettid.core.ui.components.WINDOW_WAIT_MS / 2)
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertExists()
        pin().assertDoesNotExist()
        assertEquals("", vm.uiState.value.pin)
    }

    /** With no shell (the move's own lock and unlock) there is no check: the dialog is drawn again and takes a PIN. */
    @Test
    fun withNoShellTheDialogIsDrawnAgain() {
        rule.setContent { Root() }
        due(overdue = true)
        rule.waitForIdle()
        pin().assertDoesNotExist()
        shellUp = false
        rule.waitForIdle()
        pin().assertExists()
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        assertEquals("975310", vm.uiState.value.pin)
    }

    /** (#492 pair) A closed dialog ("Later", a dismissal, a lock) takes its PIN with it: it never comes back prefilled. */
    @Test
    fun aClosedDialogTakesItsPin() {
        rule.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        shown = false
        rule.waitForIdle()
        assertEquals("", vm.uiState.value.pin)
        shown = true
        rule.waitForIdle()
        assertEquals("", vm.uiState.value.pin)
    }

    /** (#492 pair) On a list screen the check comes at once, a typed PIN in the dialog or not: it is blanked and the dialog goes. */
    @Test
    fun onAListTheCheckComesAtOnceAndBlanksThePin() {
        onList = true
        rule.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        due(overdue = false)
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertExists()
        pin().assertDoesNotExist()
        assertEquals("", vm.uiState.value.pin)
    }

    /** A PIN left in the view model by "Later" (the dialog closed, no field to wipe it) is blanked as the check covers too. */
    @Test
    fun aPinLeftByLaterIsBlankedWhenTheCheckCovers() {
        rule.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        shown = false
        rule.waitForIdle()
        due(overdue = true)
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertExists()
        assertEquals("", vm.uiState.value.pin)
    }

    /** (#492 pair, High) Taken out of the composition with `shown` still true (the app lock drops the content): the PIN goes. */
    @Test
    fun aDialogTakenOutOfTheCompositionTakesItsPin() {
        rule.setContent { Root() }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        present = false
        rule.waitForIdle()
        assertEquals("", vm.uiState.value.pin)
    }

    /**
     * (#492 pair, the lead's ruling) A finish running holds the check off on any screen, a list screen and an overdue check
     * included, and the dialog stays; once it ends, the check comes.
     */
    @Test
    fun aFinishRunningHoldsTheCheckOnAListScreen() {
        onList = true
        busy = true
        rule.setContent { Root() }
        rule.waitForIdle()
        due(overdue = true)
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertDoesNotExist()
        pin().assertExists()
        busy = false
        rule.waitForIdle()
        rule.onNodeWithTag("check").assertExists()
    }

    /** (#492 pair) The app lock, at the root, takes the PIN; unlocked or with the lock off it stays. */
    @Test
    fun theAppLockTakesThePin() {
        var lock by mutableStateOf(com.vettid.core.data.lock.AppLockState.UNLOCKED)
        rule.setContent { FinishPinGoesAtTheAppLock(lock, vm) }
        rule.runOnIdle { vm.setPin("975310") }
        rule.waitForIdle()
        assertEquals("975310", vm.uiState.value.pin)
        lock = com.vettid.core.data.lock.AppLockState.LOCKED
        rule.waitForIdle()
        assertEquals("", vm.uiState.value.pin)
    }

    /**
     * (#492 pair) A digit typed between the check's cover and the frame that takes the dialog away (the field's wipe already ran
     * at the cover) is wiped too, and does not come back when the check passes.
     */
    @Test
    fun aDigitTypedAsTheCheckCoversIsWiped() {
        lateinit var cover: ShellCover
        rule.setContent {
            cover = remember { ShellCover() }
            val state by vm.uiState.collectAsState()
            FinishMoveDialog(cover, shown = true, state = state, vm = vm, onClose = {}, changingConfigurations = { false })
        }
        rule.waitForIdle()
        rule.runOnIdle {
            cover.guard.cover() // the field's wipe runs here
            vm.setPin("5") // typed before the next frame
        }
        rule.waitForIdle()
        assertEquals("", vm.uiState.value.pin)
    }
}
