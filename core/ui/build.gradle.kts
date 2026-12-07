plugins {
    id("vettid.android.compose")
}

dependencies {
    // QrCode: ZXing's encoder draws the invitation code (VAULT-MESSAGING §6.4).
    implementation(libs.zxing.core)
    // QrScanner: CameraX frames decoded by ZXing (invitations, the transfer and recovery codes).
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    // The test fixtures are compiled with the Compose plugin: they need its runtime (through compose-ui).
    testFixturesImplementation(platform(libs.androidx.compose.bom))
    testFixturesImplementation(libs.androidx.compose.ui)
    testImplementation(libs.junit)
    // SecretFieldAutofillTest: Compose semantics and the host view under Robolectric.
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.compose.ui.test.manifest)
}

android {
    // (GC #20071) Test-only hooks (InputGuardTesting.kt) live in the test fixtures, out of the app's code.
    testFixtures.enable = true
    testOptions.unitTests {
        isIncludeAndroidResources = true
        // Robolectric's API 36 runtime reaches into the JDK's file descriptor internals.
        all { it.jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED") }
    }
}

// (GC #20071, #22482) InputGuardHooksTest reads every build file and every module's sources: a change to one runs it again.
tasks.withType<Test>().configureEach {
    inputs.files(
        rootProject.fileTree(rootProject.projectDir) {
            include("**/*.gradle.kts", "**/src/**/*.kt", "**/src/**/*.java")
            exclude("**/build/**", "**/.gradle/**", "**/.claude/**", "**/local/**")
        },
    ).withPropertyName("buildFiles").withPathSensitivity(PathSensitivity.RELATIVE)
}
