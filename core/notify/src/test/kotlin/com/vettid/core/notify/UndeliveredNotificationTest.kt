// Test data: the approved sentences are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.notify

import com.vettid.core.data.feed.FeedNames
import com.vettid.core.data.prefs.NotificationPreviews
import com.vettid.core.vault.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** VAULT-MESSAGING 0.101.4 §8.3: messages not delivered notify on Messages, the whole sentence as the text. */
@RunWith(RobolectricTestRunner::class)
class UndeliveredNotificationTest {
    private val res = RuntimeEnvironment.getApplication().resources
    private val texts = mapOf(
        "message.not_delivered" to "2 messages to ⁨Pat Fox⁩ couldn't be delivered. Send it again if it still matters.",
        "message.delivery_unconfirmed" to "2 messages to ⁨Pat Fox⁩ may not have been delivered: they were sent, but VettID couldn't confirm they arrived.",
    )

    private fun item(kind: String) =
        FeedItem("i", 1, kind, "2026-12-27T12:00:00Z", "active", connectionId = "c1", connectionName = "Pat Fox", ref = "x", count = 2)

    @Test
    fun theSentenceIsTheTextOnTheMessagesChannel() {
        for ((kind, text) in texts) {
            val channel = NotificationMapping.channel(item(kind))
            assertEquals(Channels.MESSAGES, channel)
            for (p in listOf(NotificationPreviews.NAMES, NotificationPreviews.NAMES_AND_TEXT)) {
                val n = NotificationContent.of(item(kind), channel!!, p, FeedNames(), res)
                assertEquals("New activity in VettID", n.title)
                assertEquals(text, n.text)
                assertEquals("cancelled at a lock", true, n.names)
                assertEquals("New activity in VettID", n.publicTitle)
            }
            val n = NotificationContent.of(item(kind), channel!!, NotificationPreviews.NOTHING, FeedNames(), res)
            assertEquals("New activity in VettID", n.title)
            assertNull(n.text)
        }
    }
}
