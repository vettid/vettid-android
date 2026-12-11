package com.vettid.app.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import com.vettid.core.data.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * "Get the update" on the phone (ANDROID-PLAN 0.1.153 §4): the installer as the system records it picks the address, and
 * an address no app can open is handed back for the notice.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidUpdateLinkTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** The app hands it MainActivity: an activity context, so no new task is needed. */
    private val activity: Activity by lazy { Robolectric.buildActivity(Activity::class.java).setup().get() }

    @Before
    fun strictActivities() {
        shadowOf(app).checkActivities(true)
    }

    private fun browser() {
        val pm = shadowOf(app.packageManager)
        val c = ComponentName("org.example.browser", "org.example.browser.Main")
        pm.addActivityIfNotPresent(c)
        pm.addIntentFilterForActivity(
            c,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
            },
        )
    }

    private fun installedBy(installer: String?) = shadowOf(app.packageManager).setInstallSourceInfo(app.packageName, installer, installer)

    private fun opened(): String? = shadowOf(activity).nextStartedActivity?.let {
        assertEquals(Intent.ACTION_VIEW, it.action)
        it.dataString
    }

    @Test
    fun aProductionBuildFromFdroidOpensTheFdroidPage() {
        browser()
        for (by in listOf("org.fdroid.fdroid", "org.fdroid.basic")) {
            installedBy(by)
            assertNull(AndroidUpdateLink(activity, Endpoints.PRODUCTION).open())
            assertEquals("https://f-droid.org/packages/com.vettid.app/", opened())
        }
    }

    @Test
    fun aProductionBuildFromAnotherInstallerOrNoneOpensTheDownloadPage() {
        browser()
        for (by in listOf("com.android.vending", null)) {
            installedBy(by)
            assertNull(AndroidUpdateLink(activity, Endpoints.PRODUCTION).open())
            assertEquals("https://vettid.org/download/", opened())
        }
    }

    @Test
    fun aLookupThatThrowsOpensTheDownloadPage() {
        // Nothing recorded for the package: getInstallSourceInfo throws NameNotFoundException.
        browser()
        assertNull(AndroidUpdateLink(activity, Endpoints.PRODUCTION).open())
        assertEquals("https://vettid.org/download/", opened())
    }

    @Test
    fun aStagingBuildOpensTheStagingPageEvenFromFdroid() {
        browser()
        installedBy("org.fdroid.fdroid")
        assertNull(AndroidUpdateLink(activity, Endpoints.STAGING).open())
        assertEquals("https://vettid.org/download/staging/", opened())
    }

    @Test
    fun aStartTheSystemRefusesIsHandedBack() {
        // The app that would open it needs a permission, or a work profile's policy refuses it.
        browser()
        val refusing = object : ContextWrapper(activity) {
            override fun startActivity(intent: Intent?) = throw SecurityException("not allowed")
        }
        assertEquals("https://vettid.org/download/", AndroidUpdateLink(refusing, Endpoints.PRODUCTION).open())
    }

    @Test
    fun withNoAppForTheAddressItIsHandedBack() {
        installedBy("org.fdroid.basic")
        assertEquals("https://f-droid.org/packages/com.vettid.app/", AndroidUpdateLink(activity, Endpoints.PRODUCTION).open())
        assertNull(opened())
    }
}
