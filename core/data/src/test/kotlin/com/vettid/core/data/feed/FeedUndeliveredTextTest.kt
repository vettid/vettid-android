// Test data: the approved sentences are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.feed

import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.vault.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** VAULT-MESSAGING 0.101.4 §8.3 "The member's notice", §10.9: the owner's texts word for word (GC #7711, #7861, #8099). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FeedUndeliveredTextTest {
    private val res = RuntimeEnvironment.getApplication().resources
    private val sam = FeedNames(connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")))

    private fun item(kind: String, count: Int? = null, name: String? = null, c: String? = "c1") =
        FeedItem("i", 1, kind, "2026-12-27T12:00:00Z", "active", connectionId = c, connectionName = name, ref = "x", count = count)

    private fun title(i: FeedItem, names: FeedNames = FeedNames()) = FeedKinds.title(i, names, details = false).resolve(res)

    @Test
    fun oneAndSeveralWordForWord() {
        assertEquals("1 message to ⁨Sam Lee⁩ couldn't be delivered. Send it again if it still matters.", title(item(LOST, name = "Sam Lee")))
        assertEquals("3 messages to ⁨Sam Lee⁩ couldn't be delivered. Send it again if it still matters.", title(item(LOST, 3, name = "Sam Lee")))
        assertEquals(
            "A message to ⁨Sam Lee⁩ may not have been delivered: it was sent, but VettID couldn't confirm it arrived.",
            title(item(UNSURE, name = "Sam Lee")),
        )
        assertEquals(
            "21 messages to ⁨Sam Lee⁩ may not have been delivered: they were sent, but VettID couldn't confirm they arrived.",
            title(item(UNSURE, 21, name = "Sam Lee")),
        )
    }

    /** A phone language that counts 21 as "one" still says 21. */
    @Test
    @Config(sdk = [36], qualifiers = "ru-rRU")
    fun theCountIsSaidInAnyPhoneLanguage() {
        assertTrue(title(item(UNSURE, 21), sam).startsWith("21 messages to "))
        assertTrue(title(item(LOST, 21), sam).startsWith("21 messages to "))
    }

    @Test
    fun aConnectionThatIsGoneHasTheItemsOwnName() {
        assertEquals("1 message to ⁨Pat Fox⁩ couldn't be delivered. Send it again if it still matters.", title(item(LOST, name = "Pat Fox")))
        assertEquals("⁨Pat Fox⁩", FeedKinds.connectionName(item(UNSURE, name = "Pat Fox"), FeedNames()).resolve(res))
        // A name cannot reorder or break the sentence.
        assertEquals("1 message to ⁨evil⁩ couldn't be delivered. Send it again if it still matters.", title(item(LOST, name = "\u202Eevil\u2069\n")))
    }

    /** (§8.3) The name is the item's, as it was when the message was dropped: a later name, or one learned later, does not change it. */
    @Test
    fun aRenamedConnectionKeepsTheItemsName() {
        for (kind in listOf(LOST, UNSURE)) {
            val named = item(kind, 2, "Pat Fox")
            assertEquals(title(named), title(named, sam))
            assertTrue(title(named, sam).startsWith("2 messages to ⁨Pat Fox⁩ "))
            assertEquals(title(item(kind)), title(item(kind), sam))
            assertTrue(title(item(kind), sam).contains(" to a connection "))
            // The item's details still say who that connection is now.
            assertEquals("⁨Sam Lee⁩", FeedKinds.connectionName(named, sam).resolve(res))
        }
    }

    @Test
    fun withoutANameItIsAConnection() {
        for (name in listOf(null, "", "  ", "\u202E")) {
            assertEquals("1 message to a connection couldn't be delivered. Send it again if it still matters.", title(item(LOST, name = name)))
            assertEquals(
                "2 messages to a connection may not have been delivered: they were sent, but VettID couldn't confirm they arrived.",
                title(item(UNSURE, 2, name)),
            )
        }
    }

    /** Only these two kinds carry a name (§10.9): on any other it is not used. */
    @Test
    fun anotherKindsNameIsNotUsed() {
        assertEquals("New message from Removed connection", title(item("message.received", name = "Pat Fox")))
    }

    @Test
    fun wholeSentencesThatOpenTheChat() {
        for (kind in FeedKinds.UNDELIVERED) {
            assertTrue(kind, FeedKinds.known(kind) && FeedKinds.isSentence(kind))
            assertFalse(kind, FeedKinds.isStorage(kind) || FeedKinds.isAsk(kind) || FeedKinds.historyOnly(kind) || FeedKinds.notAvailable(kind))
            assertNull("the count is in the sentence", FeedKinds.supporting(item(kind, 3), sam))
            assertEquals(FeedTarget.Conversation("c1"), FeedKinds.target(item(kind)))
            assertEquals(FeedTarget.Sheet, FeedKinds.target(item(kind, c = null)))
        }
    }

    /** A service has no chat: its storage items open its page. */
    @Test
    fun aServicesStorageItemsOpenItsPage() {
        val shop = FeedNames(connections = mapOf("c1" to ConnectionInfo("c1", "Shop", ConnectionState.ACTIVE, service = true)))
        for (kind in listOf("storage.conversation_warning", "storage.conversation_full")) {
            assertTrue(shop.isService(item(kind)))
            assertEquals(FeedTarget.Connection("c1"), FeedKinds.target(item(kind), service = shop.isService(item(kind))))
            assertEquals(FeedTarget.Conversation("c1"), FeedKinds.target(item(kind), service = sam.isService(item(kind))))
        }
        assertFalse(shop.isService(item(LOST, c = null)) || shop.isService(item(LOST, c = "c2")))
    }

    private companion object {
        const val LOST = "message.not_delivered"
        const val UNSURE = "message.delivery_unconfirmed"
    }
}
