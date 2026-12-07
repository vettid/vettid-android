package com.vettid.core.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** (GC #20071) The daily check's test-only window hook is never in the app's code: only the test fixtures have it. */
class InputGuardHooksTest {
    @get:Rule
    val tmp = TemporaryFolder()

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
        val sources = appSources(root)
        assertTrue("sources read", sources.size > 100)
        val debugTools = "${File.separator}src${File.separator}debugTools${File.separator}"
        assertTrue("debug-only source sets read", sources.any { debugTools in it.path })
        assertEquals(emptyList<String>(), sources.filter { "openWindowThatNeverShows" in it.readText() }.map { it.relativeTo(root).path })
    }

    private fun inSrc(f: File) = "${File.separator}src${File.separator}" in f.path

    /** The repository's own folders only: no build output, and nothing untracked a developer's machine may hold. */
    private fun ours(root: File, dir: File): Boolean =
        dir == root ||
            (dir.name !in NOT_OURS && !(dir.name == "local" && dir.parentFile == root) && !File(dir, ".git").exists())

    /** Every source file of a source set that can build an app. */
    private fun appSources(root: File): List<File> = root.walk()
        .onEnter { ours(root, it) && !testSourceSet(it) }
        .filter { it.isFile && (it.extension == "kt" || it.extension == "java") && inSrc(it) }
        .toList()

    /** Every build file of the repository. */
    private fun buildFiles(root: File): List<File> = root.walk()
        .onEnter { ours(root, it) }
        .filter { it.isFile && it.name.endsWith(".gradle.kts") }
        .toList()

    /**
     * Folders that are not the repository's on a developer's machine (a tool's worktrees, local work, a nested checkout) are not
     * read: a copy of the hook or of a build file there is no part of any app, and would fail the test for nothing.
     */
    @Test
    fun untrackedFoldersAreNotRead() {
        val root = tmp.newFolder("repo")
        fun put(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }
        put("app/src/main/kotlin/A.kt", "class A")
        // A package folder named local is the repository's: read.
        put("app/src/main/kotlin/x/local/C.kt", "class C")
        put("app/build.gradle.kts", "dependencies { }")
        for (dir in listOf(".claude/worktrees/w1", "local/scratch", "nested")) {
            put("$dir/app/src/main/kotlin/B.kt", "fun x() = openWindowThatNeverShows()")
            put("$dir/app/build.gradle.kts", "implementation(testFixtures(project(\":core:ui\")))")
        }
        File(root, "nested/.git").writeText("gitdir: elsewhere")
        assertEquals(
            listOf("app/src/main/kotlin/A.kt", "app/src/main/kotlin/x/local/C.kt"),
            appSources(root).map { it.relativeTo(root).invariantSeparatorsPath }.sorted(),
        )
        assertEquals(listOf("app/build.gradle.kts"), buildFiles(root).map { it.relativeTo(root).invariantSeparatorsPath })
    }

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
        val builds = buildFiles(root)
        assertTrue("build files read", builds.size > 10)
        assertEquals(emptyList<String>(), builds.flatMap { f -> wrongStatements(f.readText()).map { "${f.relativeTo(root)}: $it" } })
    }

    /** The statements of a build file that could put the test fixtures into an app's code. */
    @Test
    fun theBuildFileRuleCatchesEachWay() {
        val fine = "testImplementation(testFixtures(project(\":core:ui\")))\n// implementation(testFixtures(x))\n" +
            "getByName(\"debug\").kotlin.srcDir(\"src/debugTools/kotlin\")\n" +
            "getByName(\"release\").kotlin.srcDir(\n    \"src/noWallet/kotlin\",\n)\n" +
            "getByName(\"testDebug\").kotlin.srcDir(\"src/testShared/kotlin\")\n" +
            "// getByName(\"main\").kotlin.srcDir(\"src/test/kotlin\")"
        assertEquals(emptyList<String>(), wrongStatements(fine))
        for (bad in listOf(
            "implementation(testFixtures(project(\":core:ui\")))",
            "testImplementation(libs.junit); implementation(testFixtures(project(\":core:ui\")))",
            "implementation(project(\":core:ui\")) { capabilities { requireCapability(\"vettid:ui-test-fixtures\") } }",
            "debugImplementation(\"com.vettid:ui-test-fixtures:1\")",
            // Chained after a test configuration.
            "testImplementation(libs.junit).also { implementation(testFixtures(project(\":core:ui\"))) }",
            // A test folder added to a source set that builds an app.
            "getByName(\"main\").kotlin.srcDir(\"../core/ui/src/testFixtures/kotlin\")",
            "getByName(\"debug\").java.srcDirs(\"src/test/java\")",
            "android.sourceSets[\"release\"].kotlin.setSrcDirs(listOf(\"src/androidTest/kotlin\"))",
            "getByName(\"release\").kotlin.srcDir(\n    \"src/testDebug/kotlin\",\n)",
        )) {
            assertEquals(bad, 1, wrongStatements(bad).size)
        }
    }

    private fun wrongStatements(text: String): List<String> {
        val tests = listOf("testImplementation(", "androidTestImplementation(", "testFixturesImplementation(", "testFixturesApi(")
        val code = text.lines().filter { !it.trim().startsWith("//") }
        val statements = code.map { it.trim() }
            .flatMap { line -> line.split(';').map { it.trim() } }
            .filter { s ->
                val config = tests.firstOrNull { s.startsWith(it) }
                // A test configuration's own call is fine; anything chained after it is judged on its own.
                val rest = if (config == null) s else s.substring(callEnd(s, config.length - 1))
                ("testFixtures(" in rest) || "requireCapability" in s || "test-fixtures" in s
            }
        return statements + testFolderSourceDirs(code.joinToString("\n"))
    }

    /** The index just after the parenthesis that closes the one at [open] (or the end of [s]). */
    private fun callEnd(s: String, open: Int): Int {
        var depth = 0
        for (i in open until s.length) {
            when (s[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return i + 1
            }
        }
        return s.length
    }

    /**
     * Every `srcDir` / `srcDirs` / `setSrcDirs` call (its arguments read across lines) naming a test folder (`test`,
     * `test<Variant>`, `androidTest…`, `testFixtures`) for a source set that is not itself a test one.
     */
    private fun testFolderSourceDirs(code: String): List<String> =
        SRC_DIR.findAll(code).mapNotNull { m ->
            val open = code.indexOf('(', m.range.first)
            val args = code.substring(open, callEnd(code, open))
            val lineStart = code.lastIndexOf('\n', m.range.first) + 1
            val receiver = code.substring(lineStart, m.range.first)
            (receiver + args).takeIf { TEST_FOLDER.containsMatchIn(args) && !TEST_SET.containsMatchIn(receiver) }
        }.toList()

    private companion object {
        /** Skipped at any depth; `local` (a developer's own folder) only at the repository's root. */
        val NOT_OURS = setOf("build", ".gradle", ".git", ".claude")
        val SRC_DIR = Regex("""\b(?:srcDirs?|setSrcDirs)\s*\(""")
        val TEST_FOLDER = Regex("""(?:^|[/"'])(?:testFixtures|androidTest(?:[A-Z]\w*)?|test(?:[A-Z]\w*)?)(?:[/"']|$)""")
        val TEST_SET = Regex("""["'](?:test|androidTest)\w*["']""")
    }
}
