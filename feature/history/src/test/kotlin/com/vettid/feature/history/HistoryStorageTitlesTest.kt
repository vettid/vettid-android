package com.vettid.feature.history

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The storage limit's two audit kinds (VAULT-MESSAGING 0.101.4 §7.5) have words of their own in History, not their kind. */
@RunWith(RobolectricTestRunner::class)
class HistoryStorageTitlesTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private fun title(kind: String) = HistoryText.title(context, kind, "c1", EntryNames(connection = "Sam Lee"))

    @Test
    fun theStorageLimitsEntriesAreWords() {
        assertEquals("Connection paused: no room in your vault", title("connection.suspended_storage"))
        assertEquals("Not received: storage limit reached", title("drop.full"))
    }
}
