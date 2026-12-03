package com.vettid.feature.items

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Scan to add items: a rotation (the activity recreated) is not the screen leaving, so it wipes nothing. */
@RunWith(RobolectricTestRunner::class)
class SnackRotationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aRotationIsNotLeaving() {
        val seen = mutableListOf<Boolean>()
        compose.setContent { SnackImportScreen(SnackStep.Preview(emptyList()), SnackActions(onShown = { seen += it }), camera = {}) }
        compose.waitForIdle()
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        assertEquals(listOf(true), seen)
    }
}
