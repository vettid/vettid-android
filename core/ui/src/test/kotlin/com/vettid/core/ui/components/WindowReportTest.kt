package com.vettid.core.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** (#17918) A shell window's report ends when its wrapper leaves the composition, also before its content ran. */
@RunWith(RobolectricTestRunner::class)
class WindowReportTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun aWindowTakenAwayBeforeItShowsIsNoLongerOpening() {
        val guard = InputGuard()
        var shown by mutableStateOf(true)
        rule.setContent {
            CompositionLocalProvider(LocalInputGuard provides guard) {
                // Its content (WindowShown) never runs: only the wrapper's own report.
                if (shown) rememberWindowReport()
            }
        }
        rule.waitForIdle()
        assertTrue(guard.windowsOpening)
        shown = false
        rule.waitForIdle()
        assertFalse(guard.windowsOpening)
    }
}
