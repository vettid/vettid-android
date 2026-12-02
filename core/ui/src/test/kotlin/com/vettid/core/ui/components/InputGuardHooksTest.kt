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

    /**
     * The hook could come back into the app through a build file: a test-fixtures dependency on a configuration the app's
     * code compiles against. Every `testFixtures(` dependency in the repository is on a test configuration.
     */
    @Test
    fun testFixturesAreDependedOnByTestsOnly() {
        val root = File("../..").canonicalFile
        val builds = root.walk()
            .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".git" }
            .filter { it.isFile && it.name.endsWith(".gradle.kts") }
            .toList()
        assertTrue("build files read", builds.size > 10)
        val tests = listOf("testImplementation(", "androidTestImplementation(", "testFixturesImplementation(", "testFixturesApi(")
        val wrong = builds.flatMap { f ->
            f.readLines().map { it.trim() }
                .filter { "testFixtures(" in it && tests.none { t -> it.startsWith(t) } && !it.startsWith("//") }
                .map { "${f.relativeTo(root)}: $it" }
        }
        assertEquals(emptyList<String>(), wrong)
    }
}
