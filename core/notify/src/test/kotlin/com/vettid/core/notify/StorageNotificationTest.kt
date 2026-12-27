// Test data: the approved sentences are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.notify

import com.vettid.core.data.feed.FeedNames
import com.vettid.core.data.prefs.NotificationPreviews
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.vault.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * VAULT-MESSAGING 0.101.4 §7.5: the storage limit's items notify on Vault activity; the owner's whole sentence is the
 * notification's text (a title shows one line), under "New activity in VettID". With "Nothing" only the plain title shows.
 */
@RunWith(RobolectricTestRunner::class)
class StorageNotificationTest {
    private val res = RuntimeEnvironment.getApplication().resources
    private val names = FeedNames(connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")))
    private val item = FeedItem("i", 1, "storage.conversation_full", "2026-12-27T12:00:00Z", "active", "normal", connectionId = "c1", ref = "c1")
    private val full = "⁨Sam Lee⁩'s conversation has reached its limit. New messages from ⁨Sam Lee⁩ can't be received until you delete it or some of its messages. If that isn't enough, remove ⁨Sam Lee⁩, or wait a few days."

    @Test
    fun theWholeSentenceIsTheTextNeverCut() {
        for (p in listOf(NotificationPreviews.NAMES, NotificationPreviews.NAMES_AND_TEXT)) {
            val n = NotificationContent.of(item, Channels.ACTIVITY, p, names, res)
            assertEquals("New activity in VettID", n.title)
            assertEquals(full, n.text)
            assertEquals(true, n.names)
        }
        val vault = item.copy(kind = "storage.full", connectionId = null, ref = "vault")
        assertEquals(
            "Your vault is full. New messages can't be received until you delete old conversations or remove connections you no longer use.",
            NotificationContent.of(vault, Channels.ACTIVITY, NotificationPreviews.NAMES, names, res).text,
        )
    }

    @Test
    fun nothingShowsOnlyThePlainTitle() {
        val n = NotificationContent.of(item, Channels.ACTIVITY, NotificationPreviews.NOTHING, names, res)
        assertEquals("New activity in VettID", n.title)
        assertNull(n.text)
    }
}
