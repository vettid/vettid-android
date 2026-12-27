// Test data: the approved sentences are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.feed

import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.vault.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * VAULT-MESSAGING 0.101.4 §7.5 "The member is told", §10.9: the storage limit's six feed items. The texts are the owner's,
 * word for word (2026-12-27, GC #35596, #35623); the name is the connection's "First Last", bidi-isolated, as the other
 * items name it ("A connection" at the start of a sentence, "a connection" inside it, when it is not known).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FeedStorageTextTest {
    private val res = RuntimeEnvironment.getApplication().resources
    private val sam = FeedNames(connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")))
    private val unnamed = FeedNames(connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE)))

    private fun item(kind: String, ref: String?, c: String? = null, priority: String = "normal") =
        FeedItem("i", 1, kind, "2026-12-27T12:00:00Z", "active", priority, connectionId = c, ref = ref)

    private fun title(i: FeedItem, names: FeedNames = FeedNames(), details: Boolean = true) = FeedKinds.title(i, names, details).resolve(res)

    private val vaultKinds = mapOf(
        "storage.warning" to "Your vault is almost full. To make room, delete old conversations or remove connections you no longer use.",
        "storage.full" to "Your vault is full. New messages can't be received until you delete old conversations or remove connections you no longer use.",
        "storage.connection_refused" to "A new connection could not be added because your vault is full. Delete old conversations or remove connections you no longer use.",
    )

    @Test
    fun theVaultsItemsWordForWordWhateverTheNames() {
        for ((kind, text) in vaultKinds) {
            assertEquals(kind, text, title(item(kind, "vault")))
            assertEquals(kind, text, title(item(kind, "vault"), sam, details = false))
            assertEquals(kind, null, FeedKinds.supporting(item(kind, "vault"), sam))
            assertTrue(kind, FeedKinds.known(kind) && FeedKinds.isStorage(kind))
            assertTrue(kind, !FeedKinds.notAvailable(kind) && !FeedKinds.historyOnly(kind) && !FeedKinds.isAsk(kind))
            assertEquals(kind, FeedTarget.Connections, FeedKinds.target(item(kind, "vault")))
        }
    }

    @Test
    fun conversationWarningWordForWord() {
        val i = item("storage.conversation_warning", "c1", "c1")
        assertEquals("⁨Sam Lee⁩'s conversation is almost at its limit. Delete it or some of its messages to make room.", title(i, sam))
        assertEquals("A connection's conversation is almost at its limit. Delete it or some of its messages to make room.", title(i, unnamed))
        assertEquals("the connection is gone: not in the list", "A connection's conversation is almost at its limit. Delete it or some of its messages to make room.", title(i, FeedNames()))
        assertEquals(FeedTarget.Conversation("c1"), FeedKinds.target(i))
        assertEquals("no connection id", FeedTarget.Sheet, FeedKinds.target(item("storage.conversation_warning", "c1")))
    }

    @Test
    fun conversationFullWordForWord() {
        val i = item("storage.conversation_full", "c1", "c1")
        assertEquals(
            "⁨Sam Lee⁩'s conversation has reached its limit. New messages from ⁨Sam Lee⁩ can't be received until you delete it or some of its messages. If that isn't enough, remove ⁨Sam Lee⁩, or wait a few days.",
            title(i, sam),
        )
        assertEquals(
            "A connection's conversation has reached its limit. New messages from a connection can't be received until you delete it or some of its messages. If that isn't enough, remove a connection, or wait a few days.",
            title(i, unnamed),
        )
        assertEquals(FeedTarget.Conversation("c1"), FeedKinds.target(i))
        assertEquals(FeedTarget.Sheet, FeedKinds.target(item("storage.conversation_full", "c1")))
    }

    @Test
    fun suspendedStorageWordForWord() {
        val i = item("connection.suspended_storage", "storage", "c1", priority = "high")
        assertEquals(
            "The connection with ⁨Sam Lee⁩ is paused: your vault had no room to store their new key. Make room, remove ⁨Sam Lee⁩, then connect again.",
            title(i, sam),
        )
        assertEquals(
            "The connection with a connection is paused: your vault had no room to store their new key. Make room, remove a connection, then connect again.",
            title(i, unnamed),
        )
        assertEquals(FeedTarget.Connection("c1"), FeedKinds.target(i))
        assertEquals(FeedTarget.Sheet, FeedKinds.target(item("connection.suspended_storage", "storage", priority = "high")))
    }

    @Test
    fun theNameCannotReorderTheSentence() {
        val bad = FeedNames(connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "‮evil", lastName = "x")))
        assertTrue(title(item("storage.conversation_warning", "c1", "c1"), bad).startsWith("⁨"))
    }

    @Test
    fun unknownKindsAreUnchangedAndNotStorage() {
        assertEquals("Activity: storage.other", title(item("storage.other", null)))
        assertFalse(FeedKinds.isStorage("storage.other"))
        assertFalse(FeedKinds.known("storage.other"))
        assertEquals(FeedTarget.Sheet, FeedKinds.target(item("storage.other", "vault")))
        assertEquals(FeedTarget.Connection("c1"), FeedKinds.target(item("connection.added", null, "c1")))
    }
}
