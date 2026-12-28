// Test data: the wire bodies are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.social

import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeSocial
import com.vettid.core.vault.Message
import com.vettid.core.vault.MessagePage
import com.vettid.core.vault.VaultMessage
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant

/**
 * A whole conversation's delete (VAULT-MESSAGING 0.101.4 §7.5) and `conversation.changed` (§8.3, §10.1), against a vault that
 * keeps its messages in its own order, pages them, and deletes up to `through` as vettid-vault does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationDeleteTest {
    private val credential = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CredentialRepository::class.java)) { _, m, _ ->
        error("unexpected credential call ${m.name}")
    } as CredentialRepository

    /** The vault's conversation c1, in its order. */
    private val vault = mutableListOf<Message>()
    private val reads = mutableListOf<String?>()
    private val deletes = mutableListOf<Pair<String, String>>()
    private val feedRead = mutableListOf<Pair<String?, String?>>()
    private var kept: Pair<String, Set<String>>? = null

    /** Run before the vault answers a list or a delete. */
    private var onRead: () -> Unit = {}
    private var onDelete: () -> Unit = {}

    /** Run after the vault deleted, before its answer arrives. */
    private var onDeleted: () -> Unit = {}

    private fun msg(id: String, outcome: String? = null, delivered: Boolean = false) =
        Message("c1", id, "out", "text $id", "2026-12-27T12:00:00Z", delivered = delivered, outcome = outcome)

    private fun notFound(): Nothing = throw VaultOpException("message", "not_found", "")

    private fun page(before: String?): MessagePage {
        synchronized(reads) { reads += before }
        onRead()
        val end = if (before == null) vault.size else vault.indexOfFirst { it.messageId == before }.also { if (it < 0) notFound() }
        val start = maxOf(0, end - PAGE)
        return MessagePage(vault.subList(start, end).toList(), vault[start].messageId.takeIf { start > 0 })
    }

    private fun page0(before: String?) = if (vault.isEmpty()) MessagePage(emptyList(), null).also { onRead() } else page(before)

    private fun TestScope.manager(): SocialManager {
        val m = SocialManager(
            backgroundScope,
            api = { throw VaultFailure(FailureKind.OTHER) },
            credential = credential,
            feedRead = { _, ref, c -> feedRead += ref to c },
            readPage = { _, _, before -> page0(before) },
            deleteThrough = { c, through ->
                deletes += c to through
                onDelete()
                val at = vault.indexOfFirst { it.messageId == through }
                if (at < 0) notFound()
                vault.subList(0, at + 1).clear()
                onDeleted()
            },
            conversationDeleted = { c, k -> kept = c to k },
            readContext = StandardTestDispatcher(testScheduler),
        )
        m.seedConnections(listOf(FakeSocial.connection("c1", "Sam")))
        return m
    }

    private fun store(ids: String) = ids.forEach { vault += msg("$it") }

    private suspend fun SocialManager.shown() = messages("c1").first()
    private suspend fun SocialManager.ids() = shown().joinToString("") { it.messageId }
    private fun SocialManager.seenAll(ids: String) = seen("c1", ids.map { "$it" }.toSet())!!

    private suspend fun SocialManager.event(type: String, body: String) =
        onEvent(VaultMessage(Inner(id = Ulid.new(), type = type, ts = Instant.now(), body = body.toByteArray())))

    private suspend fun SocialManager.arrives(id: String) = event(
        "message.new",
        """{"connection_id":"c1","message_id":"$id","direction":"in","text":"t","sent_at":"2026-12-27T12:00:00Z","delivered":false,"read":false}""",
    )

    private suspend fun SocialManager.changed(c: String = "c1") = event("sync.event", """{"kind":"conversation.changed","connection_id":"$c"}""")

    private suspend fun failsWith(kind: FailureKind, block: suspend () -> Unit) = try {
        block()
        fail("expected $kind")
    } catch (e: VaultFailure) {
        assertEquals(kind, e.kind)
    }

    // --- the delete ---

    @Test
    fun everythingSeenGoesInOneRequestOlderPagesNeverLoadedToo() = runTest {
        store("12abc")
        val m = manager()
        m.load("c1")
        assertEquals("abc", m.ids())
        m.deleteConversation(m.seenAll("c"))
        assertEquals(listOf("c1" to "c"), deletes)
        assertTrue(vault.isEmpty())
        assertEquals("", m.ids())
        assertFalse("no older page is offered any more", m.olderAvailable("c1").first())
        assertEquals("c1" to emptySet<String>(), kept)
        assertEquals("the notifications of what went", setOf("a", "b", "c"), feedRead.map { it.first }.toSet())
        runCurrent()
        val row = m.conversations.value.single()
        assertNull(row.last)
        assertTrue(row.loaded)
        assertEquals(0, row.unread)
    }

    @Test
    fun aMessageThatArrivesWhileTheDialogIsOpenStays() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        val seen = m.seenAll("abc")
        vault += msg("d").copy(direction = "in")
        m.arrives("d")
        m.deleteConversation(seen)
        assertEquals(listOf("c1" to "c"), deletes)
        assertEquals("d", vault.single().messageId)
        assertEquals("d", m.ids())
        assertEquals("c1" to setOf("d"), kept)
        assertTrue("its notification stays", feedRead.none { it.first == "d" || it.first == null })
        runCurrent()
        assertEquals(1, m.conversations.value.single().unread)
    }

    @Test
    fun aMessageTheVaultHasAndThisPhoneDoesNotStaysAndShows() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        store("d") // its event has not come
        m.deleteConversation(m.seenAll("abc"))
        assertEquals("c", deletes.single().second)
        assertEquals("d", m.ids())
    }

    @Test
    fun aMessageThatArrivesWhileTheVaultDeletesStays() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        onDeleted = {
            store("d")
            kotlinx.coroutines.runBlocking { m.arrives("d") }
        }
        m.deleteConversation(m.seenAll("abc"))
        assertEquals("d", m.ids())
    }

    /** This phone took them in as a, c, b; the vault's last one is c. */
    @Test
    fun throughIsTheLastOneInTheVaultsOrder() = runTest {
        store("a")
        val m = manager()
        m.load("c1")
        store("bc")
        m.arrives("c")
        m.arrives("b")
        assertEquals("acb", m.ids())
        m.deleteConversation(m.seenAll("acb"))
        assertEquals("c", deletes.single().second)
        assertTrue(vault.isEmpty())
        assertEquals("", m.ids())
    }

    @Test
    fun nothingGoesWhenAMessageNotSeenIsBeforeAllTheOthers() = runTest {
        val m = manager()
        m.load("c1")
        store("xa")
        m.arrives("a")
        val seen = m.seenAll("a")
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(seen) }
        assertTrue(deletes.isEmpty())
        assertEquals(2, vault.size)
        runCurrent()
        assertEquals("it is shown now", "xa", m.ids())
    }

    @Test
    fun aFailureKeepsEverything() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        for (kind in listOf(FailureKind.OWNER_CHECK_REQUIRED, FailureKind.NETWORK, FailureKind.NO_RESPONSE)) {
            onDelete = { throw VaultFailure(kind) }
            failsWith(kind) { m.deleteConversation(m.seenAll("abc")) }
            assertEquals("abc", m.ids())
        }
        // Held already at the read: nothing is asked to be deleted.
        deletes.clear()
        onRead = { throw VaultFailure(FailureKind.OWNER_CHECK_REQUIRED) }
        failsWith(FailureKind.OWNER_CHECK_REQUIRED) { m.deleteConversation(m.seenAll("abc")) }
        assertTrue(deletes.isEmpty())
        assertEquals("abc", m.ids())
        assertEquals(3, vault.size)
        assertNull(kept)
    }

    /** The vault deleted, the answer was lost; the member asks again with nothing left, or with a message that came since. */
    @Test
    fun afterALostAnswerTheNextTryFindsItDone() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        onDeleted = { throw VaultFailure(FailureKind.NO_RESPONSE) }
        failsWith(FailureKind.NO_RESPONSE) { m.deleteConversation(m.seenAll("abc")) }
        assertEquals("not known to be gone: still shown", "abc", m.ids())
        store("d")
        m.deleteConversation(m.seenAll("abc"))
        assertEquals("no second delete", 1, deletes.size)
        assertEquals("d", vault.single().messageId)
        assertEquals("d", m.ids())
    }

    /** A copy of the request ran again and answered `not_found` (§7.5: nothing deleted by it). */
    @Test
    fun notFoundForADeleteThatRanIsDone() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        onDeleted = { notFound() }
        m.deleteConversation(m.seenAll("abc"))
        assertEquals(1, deletes.size)
        assertEquals("", m.ids())
    }

    /** `through` was deleted on another device in between: the rest of what was seen goes, nothing else. */
    @Test
    fun throughGoneMeanwhileTakesTheOneBeforeIt() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        val seen = m.seenAll("abc")
        store("d")
        onDelete = {
            onDelete = {}
            vault.removeAll { it.messageId == "c" }
        }
        m.deleteConversation(seen)
        assertEquals(listOf("c", "b"), deletes.map { it.second })
        assertEquals("d", vault.single().messageId)
        assertEquals("d", m.ids())
    }

    @Test
    fun aLockWhileTheVaultDeletesWritesNothingBack() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        store("d")
        onDeleted = { m.forgetOpenVault() }
        m.deleteConversation(m.seenAll("abc"))
        assertEquals("", m.ids())
        assertNull(kept)
    }

    /** A page read before the delete lands after it: the deleted messages do not come back. */
    @Test
    fun aPageOnItsWayDoesNotBringTheMessagesBack() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        val seen = m.seenAll("abc")
        m.pageHook = {
            m.pageHook = null
            // The page (a, b, c) was read; the delete goes through before it is written.
            kotlinx.coroutines.runBlocking { m.deleteConversation(seen) }
        }
        m.load("c1")
        assertEquals("", m.ids())
    }

    @Test
    fun aConversationDeletedOnAnotherDeviceIsEmptyAtTheNextLoad() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        vault.clear()
        m.load("c1")
        assertEquals("", m.ids())
    }

    // --- messages this phone missed (the vault sends none while the owner check holds) ---

    /** Asks again after a conflict, with what the chat shows now, and sees it through. */
    private suspend fun SocialManager.lookAgainAndDelete(shows: String) {
        assertEquals("the chat shows what the vault has", shows, ids())
        deleteConversation(seenAll(shows))
        assertTrue(vault.isEmpty())
        assertEquals("", ids())
    }

    /** Vault 12abc, a to c loaded; [missed] never reached this phone, then d did. */
    private suspend fun TestScope.missing(missed: String): SocialManager {
        store("12abc")
        val m = manager()
        m.load("c1")
        store(missed + "d")
        m.arrives("d")
        assertEquals("abcd", m.ids())
        return m
    }

    /** A: the first request ran twice and says `not_found`; the list read after it has no a any more. */
    @Test
    fun aMissedMessageStaysWhenTheDeleteRanTwice() = runTest {
        val m = missing("u")
        onDeleted = {
            onDeleted = {}
            notFound()
        }
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(m.seenAll("abcd")) }
        assertEquals(listOf("c"), deletes.map { it.second })
        assertEquals(listOf("u", "d"), vault.map { it.messageId })
        m.lookAgainAndDelete("ud")
    }

    /** B: the answer was lost, and the member asks again. */
    @Test
    fun aMissedMessageStaysAfterALostAnswer() = runTest {
        val m = missing("u")
        onDeleted = {
            onDeleted = {}
            throw VaultFailure(FailureKind.NO_RESPONSE)
        }
        failsWith(FailureKind.NO_RESPONSE) { m.deleteConversation(m.seenAll("abcd")) }
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(m.seenAll("abcd")) }
        assertEquals(listOf("c"), deletes.map { it.second })
        assertEquals(listOf("u", "d"), vault.map { it.messageId })
        m.lookAgainAndDelete("ud")
    }

    /** C: more than a page was missed: the list read ends before a. */
    @Test
    fun moreThanAPageMissedStays() = runTest {
        val m = missing("uvwxyz")
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(m.seenAll("abcd")) }
        assertTrue(deletes.isEmpty())
        assertEquals("12abcuvwxyzd", vault.joinToString("") { it.messageId })
        assertTrue("a to c are not deleted: their notices stay", feedRead.isEmpty())
        assertTrue("and are the older page now", m.olderAvailable("c1").first())
        m.lookAgainAndDelete("vwxyzd")
    }

    /** Another device deleted the oldest loaded message, or all of them: asked again once, with what is left. */
    @Test
    fun deletedOnAnotherDeviceIsAskedAgainOnce() = runTest {
        val m = missing("u")
        vault.removeAll { it.messageId in "abc" }
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(m.seenAll("abcd")) }
        assertTrue(deletes.isEmpty())
        m.lookAgainAndDelete("12ud")
    }

    /** Everything seen is gone, and older messages the member never loaded are left: said, not taken for done. */
    @Test
    fun olderOnesLeftAreShownNotTakenForDone() = runTest {
        store("12abc")
        val m = manager()
        m.load("c1")
        vault.removeAll { it.messageId in "abc" }
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(m.seenAll("abc")) }
        m.lookAgainAndDelete("12")
    }

    /** With older ones too, a lost answer is found done: what is left is only what this phone took in since. */
    @Test
    fun afterALostAnswerWithOlderPagesTheNextTryFindsItDone() = runTest {
        store("12abc")
        val m = manager()
        m.load("c1")
        val seen = m.seenAll("abc")
        onDeleted = { throw VaultFailure(FailureKind.NO_RESPONSE) }
        failsWith(FailureKind.NO_RESPONSE) { m.deleteConversation(seen) }
        store("d")
        m.arrives("d")
        m.deleteConversation(seen)
        assertEquals("d", m.ids())
        assertEquals(1, deletes.size)
    }

    /** `through` gone twice: nothing deleted, all is read again, and the next try works. */
    @Test
    fun aListThatKeepsChangingIsReadAgain() = runTest {
        store("abcd")
        val m = manager()
        m.load("c1")
        m.loadOlder("c1")
        onDelete = { vault.removeAt(vault.size - 1) }
        failsWith(FailureKind.CONFLICT) { m.deleteConversation(m.seenAll("abcd")) }
        assertEquals(listOf("d", "c"), deletes.map { it.second })
        onDelete = {}
        runCurrent()
        m.lookAgainAndDelete("ab")
    }

    /** The first load failed or still runs: one message that arrived is no conversation to delete. */
    @Test
    fun nothingIsSeenBeforeTheConversationIsLoaded() = runTest {
        store("uvw")
        val m = manager()
        onRead = { throw VaultFailure(FailureKind.NETWORK) }
        failsWith(FailureKind.NETWORK) { m.load("c1") }
        store("d")
        m.arrives("d")
        assertNull(m.seen("c1", setOf("d")))
        assertFalse(m.loaded("c1").first())
        onRead = {}
        m.load("c1")
        assertTrue(m.loaded("c1").first())
        assertEquals(setOf("v", "w", "d"), m.seen("c1", setOf("d"))?.seen)
    }

    /** An older page that comes while the dialog is open, or while the list is read, is deleted: it leaves the screen too. */
    @Test
    fun anOlderPageThatCameMeanwhileGoesFromTheScreenToo() = runTest {
        for (duringTheRead in listOf(false, true)) {
            vault.clear()
            store("123456abc")
            val m = manager()
            m.load("c1")
            val seen = m.seenAll("abc")
            if (duringTheRead) {
                onDelete = { kotlinx.coroutines.runBlocking { m.loadOlder("c1") } }
            } else {
                m.loadOlder("c1")
                assertEquals("456abc", m.ids())
            }
            m.deleteConversation(seen)
            assertTrue(vault.isEmpty())
            assertEquals("", m.ids())
            assertFalse(m.olderAvailable("c1").first())
        }
    }

    // --- outcomes and conversation.changed ---

    @Test
    fun aChangeReadsAllThatIsLoadedAgainOlderPagesToo() = runTest {
        store("1234abc")
        val m = manager()
        m.load("c1")
        m.loadOlder("c1")
        assertEquals("234abc", m.ids())
        reads.clear()
        vault.replaceAll { if (it.messageId in "3b") it.copy(outcome = "refused") else it }
        m.changed()
        runCurrent()
        assertEquals("the two pages held, not the one never loaded", listOf(null, "a"), reads)
        assertEquals("234abc", m.ids())
        assertEquals(listOf("3", "b"), m.shown().filter { it.outcome == MessageOutcome.NOT_DELIVERED }.map { it.messageId })
        assertTrue(m.olderAvailable("c1").first())
        // A receipt ends it at once; the vault's next list agrees.
        m.event("sync.event", """{"kind":"message.receipt","connection_id":"c1","message_id":"b","receipt":"delivered"}""")
        assertNull(m.shown().single { it.messageId == "b" }.outcome)
        assertTrue(m.shown().single { it.messageId == "b" }.delivered)
    }

    @Test
    fun aChangeOfAConversationNotLoadedReadsNothing() = runTest {
        store("abc")
        val m = manager()
        m.changed()
        m.changed("c9")
        runCurrent()
        assertTrue(reads.isEmpty())
        m.load("c1")
        runCurrent()
        assertEquals("its first load is all it needs", 1, reads.size)
    }

    @Test
    fun aBurstOfChangesCostsAtMostTwoReads() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        reads.clear()
        repeat(20) { m.changed() }
        runCurrent()
        assertEquals(2, reads.size)
        // One that comes while a read runs is read after it.
        reads.clear()
        m.rereadHook = {
            m.rereadHook = null
            vault[0] = msg("a", outcome = "not_confirmed")
            kotlinx.coroutines.runBlocking { repeat(5) { m.changed() } }
        }
        m.changed()
        runCurrent()
        assertEquals(2, reads.size)
        assertEquals(MessageOutcome.NOT_CONFIRMED, m.shown().first().outcome)
    }

    @Test
    fun whatComesWhileAllIsReadAgainIsKept() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        m.rereadHook = {
            m.rereadHook = null
            kotlinx.coroutines.runBlocking {
                m.arrives("d")
                m.event("sync.event", """{"kind":"message.receipt","connection_id":"c1","message_id":"a","receipt":"read"}""")
            }
        }
        m.changed()
        runCurrent()
        assertEquals("abcd", m.ids())
        assertTrue(m.shown().first().read)
    }

    @Test
    fun aLockWhileAllIsReadAgainWritesNothing() = runTest {
        store("abc")
        val m = manager()
        m.load("c1")
        m.rereadHook = { m.forgetOpenVault() }
        m.changed()
        runCurrent()
        assertEquals("", m.ids())
        // The next session's changes are read again.
        m.rereadHook = null
        m.load("c1")
        vault[2] = msg("c", outcome = "not_delivered")
        m.changed()
        runCurrent()
        assertEquals(MessageOutcome.NOT_DELIVERED, m.shown().last().outcome)
    }

    /** The read after a change failed (held, offline): the next load of the chat reads the older pages too. */
    @Test
    fun aChangeThatCouldNotBeReadIsReadAtTheNextLoad() = runTest {
        store("123abc")
        val m = manager()
        m.load("c1")
        m.loadOlder("c1")
        vault[0] = msg("1", outcome = "not_delivered")
        onRead = { throw VaultFailure(FailureKind.OWNER_CHECK_REQUIRED) }
        m.changed()
        runCurrent()
        assertNull(m.shown().first().outcome)
        onRead = {}
        m.load("c1")
        runCurrent()
        assertEquals("123abc", m.ids())
        assertEquals(MessageOutcome.NOT_DELIVERED, m.shown().first().outcome)
    }

    /** The answer to a send has no outcome: one already read for the message is not lost. */
    @Test
    fun aCopyWithoutAnOutcomeKeepsTheOneHeld() = runTest {
        vault += msg("a", outcome = "not_delivered")
        val m = manager()
        m.load("c1")
        m.addSent(ApprovalParser.message(msg("a")))
        assertEquals(MessageOutcome.NOT_DELIVERED, m.shown().single().outcome)
        m.addSent(ApprovalParser.message(msg("a", delivered = true)))
        assertNull(m.shown().single().outcome)
    }

    private companion object {
        const val PAGE = 3
    }
}
