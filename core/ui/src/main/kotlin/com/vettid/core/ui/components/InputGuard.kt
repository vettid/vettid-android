package com.vettid.core.ui.components

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Whether the screen in front holds input the member has typed and not sent (an editor with changes, a draft, a form with
 * a PIN typed). The shell reads it for the daily owner check (VAULT-MESSAGING §3.6.5): only where input is in progress
 * does the check wait (with a time limit); everywhere else it comes at once. A screen reports with [HoldsInput]; a
 * [SecretField] with text reports by itself. Each holder counts once, and leaving the screen releases it.
 */
@Stable
class InputGuard {
    private var holders by mutableIntStateOf(0)

    /** True while at least one composed screen reports unsent input. */
    val active: Boolean get() = holders > 0

    private var opening by mutableIntStateOf(0)

    /**
     * (#17918) A shell dialog or sheet is composed but its window's content has not run yet: its fields have not reported
     * their input or registered their wipe. The check does not decide over it until it has (at most [WINDOW_WAIT_MS]).
     */
    val windowsOpening: Boolean get() = opening > 0

    internal fun windowOpening() { opening += 1 }

    internal fun windowReady() { opening = (opening - 1).coerceAtLeast(0) }

    /**
     * Tests only: a shell window that opened and whose content never runs, so that the check's bound on the wait
     * ([WINDOW_WAIT_MS]) can be held to. The call returned is the window's end.
     */
    @VisibleForTesting
    fun openWindowThatNeverShows(): () -> Unit {
        val report = WindowReport(this)
        report.opening()
        return report::ready
    }

    internal fun acquire() { holders += 1 }

    internal fun release() { holders = (holders - 1).coerceAtLeast(0) }

    private val wipers = mutableListOf<() -> Unit>()

    /**
     * (#17918) True from the check's wipe until it lets go ([cover], [uncover]). A secret field that registers meanwhile is
     * blanked at once: on a new composition (a state restore) a dialog's field may register only after the wipe that
     * latched the check, and would otherwise keep what was typed under it.
     */
    var covering: Boolean = false
        private set

    internal fun addWiper(w: () -> Unit) {
        wipers += w
        if (covering) w()
    }

    internal fun removeWiper(w: () -> Unit) { wipers -= w }

    /**
     * The check is about to cover the shell (VAULT-MESSAGING §3.6.5, the zeroize rule): every secret typed and not sent (a PIN
     * or password, the words of a recovery phrase) is blanked where it lives, through the screen's own setter. Drafts that are
     * not secrets stay.
     */
    fun wipeSecrets() { wipers.toList().forEach { it() } }

    /** The check covers now: every secret registered is blanked ([wipeSecrets]), and every one registered from now on too. */
    fun cover() {
        covering = true
        wipeSecrets()
    }

    /** The check no longer covers: secrets typed from now on are kept until it covers again. */
    fun uncover() {
        covering = false
    }
}

/**
 * Registers [wipe] with the shell's guard while this is composed: it blanks a secret the screen holds (it calls the screen's
 * own setter with an empty value) when the owner check covers the shell. Dialogs and sheets are hidden when it covers, so
 * this runs first, while they still compose.
 */
@Composable
fun WipesOnCover(wipe: () -> Unit) {
    val guard = LocalInputGuard.current ?: return
    val latest by rememberUpdatedState(wipe)
    DisposableEffect(guard) {
        val w = { latest() }
        guard.addWiper(w)
        onDispose { guard.removeWiper(w) }
    }
}

/**
 * (#17918) One shell window's report to the guard ([InputGuard.windowsOpening]): opening from when the wrapper composes in the
 * shell (its own composition), ready once the window's content has run ([WindowShown]) or the window has gone.
 */
@Stable
internal class WindowReport(private val guard: InputGuard) {
    private var open = false

    fun opening() {
        if (!open) {
            open = true
            guard.windowOpening()
        }
    }

    fun ready() {
        if (open) {
            open = false
            guard.windowReady()
        }
    }
}

/** A shell window's report, opening while this is composed in the shell; null outside the shell. */
@Composable
internal fun rememberWindowReport(): WindowReport? {
    val guard = LocalInputGuard.current ?: return null
    val report = remember(guard) { WindowReport(guard) }
    DisposableEffect(report) {
        report.opening()
        onDispose { report.ready() }
    }
    return report
}

/** Composed inside the window's content: the window has run, so its fields have reported. */
@Composable
internal fun WindowShown(report: WindowReport?) {
    if (report == null) return
    DisposableEffect(report) {
        report.ready()
        onDispose { }
    }
}

/** The longest the daily check waits for a shell window's content to run before it decides anyway. */
const val WINDOW_WAIT_MS = 1_000L

/** The shell's guard; null outside the shell (reporting then does nothing). */
val LocalInputGuard = staticCompositionLocalOf<InputGuard?> { null }

/** Reports, while [active], that this screen holds input not yet sent. */
@Composable
fun HoldsInput(active: Boolean) {
    val guard = LocalInputGuard.current ?: return
    DisposableEffect(guard, active) {
        if (active) guard.acquire()
        onDispose { if (active) guard.release() }
    }
}

/**
 * True while the daily owner check covers the shell (VAULT-MESSAGING §3.6.5). Dialogs and sheets are windows of their own,
 * drawn above anything the shell draws, so while this is true the wrappers in `ShellOverlays.kt` do not compose them; their
 * state lives in the screens' view models and comes back when the check has passed.
 */
val LocalCheckCovered = compositionLocalOf { false }

/**
 * True while the daily owner check covers the shell or is about to: [LocalCheckCovered], and the frames before it decides
 * (the content drawn at alpha 0). A result on screen counts that as being left. Not for dialogs and sheets: they stay
 * composed on those frames so that the check's wipe still reaches their secret fields.
 */
val LocalCheckComing = compositionLocalOf { false }

/**
 * True while a call screen is drawn over the shell (`CallOverlay` provides it around the shell). Back then belongs to the call
 * screen, which is above the owner check: the check's own Back handler stays off so that it does not take the call's.
 */
val LocalCallScreenShown = compositionLocalOf { false }
