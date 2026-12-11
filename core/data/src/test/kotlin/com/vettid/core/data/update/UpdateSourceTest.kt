package com.vettid.core.data.update

import com.vettid.core.data.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Test

/** ANDROID-PLAN 0.1.153 §4 "Messages", tested as its clause: each address, both F-Droid clients, a throwing lookup. */
class UpdateSourceTest {
    private val production = Endpoints.PRODUCTION
    private val staging = Endpoints.STAGING

    @Test
    fun theAddressesAreThePlans() {
        assertEquals("https://vettid.org/download/", production.updateDirect)
        assertEquals("https://f-droid.org/packages/com.vettid.app/", production.updateFdroid)
        assertEquals("https://vettid.org/download/staging/", staging.updateDirect)
        assertEquals(null, staging.updateFdroid)
    }

    @Test
    fun aStagingBuildOpensTheStagingPageWhateverInstalledIt() {
        for (by in listOf("org.fdroid.fdroid", "org.fdroid.basic", "com.android.vending", "com.android.shell", null)) {
            assertEquals("https://vettid.org/download/staging/", UpdateSource.address(staging) { by })
        }
        assertEquals("https://vettid.org/download/staging/", UpdateSource.address(staging) { throw IllegalStateException() })
    }

    @Test
    fun aProductionBuildInstalledByAnFdroidClientOpensTheFdroidPage() {
        for (by in listOf("org.fdroid.fdroid", "org.fdroid.basic")) {
            assertEquals("https://f-droid.org/packages/com.vettid.app/", UpdateSource.address(production) { by })
        }
    }

    @Test
    fun anyOtherProductionBuildOpensTheDownloadPage() {
        // Another installer (Play included: there is no Play branch), a near name, none recorded.
        for (by in listOf("com.android.vending", "com.android.packageinstaller", "org.fdroid", "", null)) {
            assertEquals(by.toString(), "https://vettid.org/download/", UpdateSource.address(production) { by })
        }
    }

    @Test
    fun aLookupThatThrowsOpensTheDownloadPage() {
        assertEquals("https://vettid.org/download/", UpdateSource.address(production) { throw IllegalArgumentException("no such package") })
        assertEquals("https://vettid.org/download/", UpdateSource.address(production) { throw SecurityException() })
    }
}
