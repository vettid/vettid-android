package com.vettid.core.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** (GC #20071) The daily check's test-only window hook is never in the app's code: only the test fixtures have it. */
class InputGuardHooksTest {
    @Test
    fun theWindowHookIsNotInTheAppsCode() {
        val main = File("src/main/kotlin").walk().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("main sources read", main.isNotEmpty())
        assertEquals(emptyList<String>(), main.filter { "openWindowThatNeverShows" in it.readText() }.map { it.name })
        assertTrue(InputGuard::class.java.methods.none { it.name == "openWindowThatNeverShows" })
        val fixture = File("src/testFixtures/kotlin/com/vettid/core/ui/components/InputGuardTesting.kt").readText()
        assertTrue(fixture.contains("fun InputGuard.openWindowThatNeverShows()"))
    }
}
