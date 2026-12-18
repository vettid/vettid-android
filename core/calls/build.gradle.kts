// Calls (CALLS-PLAN 0.1.1 §4, §6.4; phase C1): the media stack behind an interface and the call state machine. No UI.
//
// In every build, release included (owner decision 2026-11-14): `:app:check<Variant>Calls` checks the media stack in
// each APK against the pinned bytes. Both distributions have it: libwebrtc is BSD-3-Clause (with the patent grant),
// the frame cryptor is LiveKit's (Apache-2.0), and nothing of Google Play services or Firebase is in the artifact
// (`:app:checkFossReleaseApk` reads its classes and its native libraries).
import java.security.MessageDigest

plugins {
    id("vettid.android.library")
}

// The media stack is a prebuilt binary from Maven Central (four native libraries in an AAR). A pinned version is not
// a pinned file: the build refuses any other bytes than the ones that were inspected (150.7871.01: C0 spike, draft
// PR #123; 150.7871.04, built from webrtc-sdk/webrtc a545de45: the PR that moved to it). The four native libraries
// inside it are pinned again in the APK (app/build.gradle.kts, CallsApkCheck).
val webrtcAarSha256 = "1872dda4e3bf7d6ea6f7c6e11861332081c57081a1e62fc82fab72415c69c84c"
val webrtcAar = configurations.detachedConfiguration(
    dependencies.create(libs.webrtc.sdk.get().let { "${it.module}:${it.version}@aar" }),
).apply { isTransitive = false }

val checkWebrtcArtifact = tasks.register("checkWebrtcArtifact") {
    val files = webrtcAar.incoming.files
    val expected = webrtcAarSha256
    inputs.files(files)
    inputs.property("sha256", expected)
    val marker = layout.buildDirectory.file("checks/webrtc-aar.sha256")
    outputs.file(marker)
    doLast {
        val aar = files.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        aar.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual == expected) { "${aar.name}: sha256 $actual, expected $expected (the pinned media stack changed)" }
        marker.get().asFile.writeText("$actual\n")
    }
}
tasks.named("preBuild") { dependsOn(checkWebrtcArtifact) }

dependencies {
    // The call message types the state machine speaks (CallCandidate, CallReason, CallLimits, CallWire.IceServer).
    api(projects.core.vault)
    // CallAccess (what every build knows of calls) and the vault manager whose client the calls use.
    api(projects.core.data)
    // The notification channel of calls.
    implementation(projects.core.notify)
    implementation(libs.androidx.core.ktx)
    // libwebrtc with the built-in frame cryptor (CALLS-PLAN D2, option A).
    implementation(libs.webrtc.sdk)
    // The artifact's POM declares no dependencies, but its classes carry androidx.annotation annotations.
    implementation(libs.androidx.annotation)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlinx.coroutines.test)
    // (C3) CallService's notifications under Robolectric.
    testImplementation(libs.robolectric)

    // FrameFormatDeviceTest: the native frame cryptor against CallFrames, on a phone (its own test APK).
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

android {
    testOptions.unitTests {
        isIncludeAndroidResources = true
        // Robolectric's API 36 runtime reaches into the JDK's file descriptor internals.
        all { it.jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED") }
    }
}
