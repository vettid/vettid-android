package com.vettid.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * (#17918) What the shell provides for the daily check, read from `AppShell.kt` (`OwnerCheckInputTest`'s harness repeats these
 * expressions; this pins that the app's own are the same). Dialogs and sheets go only once the check covers
 * (`cover.covered`, after the wipe), not while it is deciding (`cover.coming`): with `coming` they would go before their
 * fields were wiped. The check's own layer is outside the guard and never covered.
 */
class AppShellCheckWiringTest {
    private val code: List<String> = File("src/main/kotlin/com/vettid/app/ui/AppShell.kt").readLines()
        .map { it.substringBefore("//").trim() }

    @Test
    fun theShellProvidesTheGuardAndTheCoverOfItsOwnCheck() {
        assertTrue(code.contains("val inputGuard = remember { InputGuard() }"))
        assertEquals(1, code.count { it.startsWith("val cover = rememberOwnerCheckMode(gate, onList, inputGuard,") })
        assertTrue(code.contains("LocalInputGuard provides inputGuard,"))
        assertTrue(code.contains("LocalCheckCovered provides cover.covered,"))
        assertTrue(code.contains("LocalCheckComing provides cover.coming,"))
    }

    @Test
    fun theChecksOwnLayerIsOutsideTheGuard() {
        assertTrue(code.contains("CompositionLocalProvider(LocalInputGuard provides null, LocalCheckCovered provides false) {"))
        // Nothing else provides either.
        assertEquals(2, code.count { it.contains("LocalInputGuard provides") })
        assertEquals(2, code.count { it.contains("LocalCheckCovered provides") })
    }
}
