package com.vettid.app.calls

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * (C3, CALLS-PLAN 0.1.11) A ringing call's full-screen intent opens the app's launcher activity, which never shows over
 * the lock screen: a locked phone shows the notification, whose public version names nobody. So no activity of the app
 * (the main source sets and every manifest the app merges) asks to show when locked or to turn the screen on. The
 * debug tools' own activity (`src/debugTools`) is not in any build a member gets.
 */
class NothingOverTheLockScreenTest {
    private val root = File("..").canonicalFile

    private val forbidden = listOf(
        "showWhenLocked",
        "turnScreenOn",
        "setShowWhenLocked",
        "setTurnScreenOn",
        "FLAG_SHOW_WHEN_LOCKED",
        "FLAG_TURN_SCREEN_ON",
    )

    private val skipped = setOf("build", ".gradle", "debugTools", "androidTest", "test")

    @Test
    fun noActivityShowsOverTheLockScreen() {
        val files = root.walkTopDown()
            .onEnter { it.name !in skipped }
            .filter { it.isFile && (it.extension == "kt" || it.name == "AndroidManifest.xml") }
            .filter { "/src/" in it.path }
            .toList()
        assertTrue("the scan found the app's sources", files.any { it.name == "MainActivity.kt" })
        assertTrue("the scan found the manifests", files.count { it.name == "AndroidManifest.xml" } > 5)
        val hits = files.flatMap { f -> forbidden.filter { it in f.readText() }.map { "${f.relativeTo(root)}: $it" } }
        assertTrue("shown over the lock screen: $hits", hits.isEmpty())
    }
}
