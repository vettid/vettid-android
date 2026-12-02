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
     * (GC #22482) Nor in any other code that goes into an app: every module's source sets other than the tests' (`main`, `debug`,
     * `debugTools`, a flavour's, a build type's), so a copy of the hook in a debug-only source folder is caught too.
     */
    @Test
    fun theWindowHookIsInNoSourceSetThatBuildsAnApp() {
        val root = File("../..").canonicalFile
        val sources = root.walk()
            .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".git" && !testSourceSet(it) }
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") && inSrc(it) }
            .toList()
        assertTrue("sources read", sources.size > 100)
        val debugTools = "${File.separator}src${File.separator}debugTools${File.separator}"
        assertTrue("debug-only source sets read", sources.any { debugTools in it.path })
        assertEquals(emptyList<String>(), sources.filter { "openWindowThatNeverShows" in it.readText() }.map { it.relativeTo(root).path })
    }

    private fun inSrc(f: File) = "${File.separator}src${File.separator}" in f.path

    /** A source set of tests: `src/test*` or `src/androidTest*` (the test fixtures are `src/testFixtures`). */
    private fun testSourceSet(dir: File): Boolean =
        dir.parentFile?.name == "src" && (dir.name.startsWith("test") || dir.name.startsWith("androidTest"))

    /**
     * The hook could come back into the app through a build file: a test-fixtures dependency on a configuration the app's
     * code compiles against. Every `testFixtures(` dependency in the repository is on a test configuration, read statement
     * by statement (a line may hold several, joined by `;`); and no build file asks for the fixtures by their capability
     * (`requireCapability`, or the `-test-fixtures` capability name), which the rule above would not see.
     */
    @Test
    fun testFixturesAreDependedOnByTestsOnly() {
        val root = File("../..").canonicalFile
        val builds = root.walk()
            .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".git" }
            .filter { it.isFile && it.name.endsWith(".gradle.kts") }
            .toList()
        assertTrue("build files read", builds.size > 10)
        assertEquals(emptyList<String>(), builds.flatMap { f -> wrongStatements(f.readText()).map { "${f.relativeTo(root)}: $it" } })
    }

    /** The statements of a build file that could put the test fixtures into an app's code. */
    @Test
    fun theBuildFileRuleCatchesEachWay() {
        val fine = "testImplementation(testFixtures(project(\":core:ui\")))\n// implementation(testFixtures(x))"
        assertEquals(emptyList<String>(), wrongStatements(fine))
        for (bad in listOf(
            "implementation(testFixtures(project(\":core:ui\")))",
            "testImplementation(libs.junit); implementation(testFixtures(project(\":core:ui\")))",
            "implementation(project(\":core:ui\")) { capabilities { requireCapability(\"vettid:ui-test-fixtures\") } }",
            "debugImplementation(\"com.vettid:ui-test-fixtures:1\")",
        )) {
            assertEquals(bad, 1, wrongStatements(bad).size)
        }
    }

    private fun wrongStatements(text: String): List<String> {
        val tests = listOf("testImplementation(", "androidTestImplementation(", "testFixturesImplementation(", "testFixturesApi(")
        return text.lines().map { it.trim() }.filter { !it.startsWith("//") }
            .flatMap { line -> line.split(';').map { it.trim() } }
            .filter { s ->
                ("testFixtures(" in s && tests.none { s.startsWith(it) }) || "requireCapability" in s || "test-fixtures" in s
            }
    }
}
