package com.vettid.core.data.social

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** VAULT-MESSAGING 0.101.4 §7.5 "Deleting": which message a conversation's delete names as `through`. */
class ConversationCutTest {
    private fun list(ids: String) = ids.map { MessageInfo("c1", "$it", false, "t", Instant.EPOCH, delivered = false, read = false) }

    private fun seen(held: String, shown: String, nextBefore: String? = null, loaded: Boolean = true) =
        ConversationCut.seen("c1", list(held), shown.map { "$it" }.toSet(), loaded, MessagePaging(nextBefore))

    /** The messages of [vault] that would go. */
    private fun gone(vault: String, s: SeenConversation?) = vault.take(ConversationCut.through(list(vault), s!!) + 1)

    @Test
    fun upToTheLastMessageShown() {
        assertEquals("abc", gone("abc", seen("abc", "abc")))
        assertEquals("those above the screen too", "abc", gone("abc", seen("abc", "c")))
        assertEquals("held but not shown yet", "ab", gone("abc", seen("abc", "ab")))
        assertEquals("came since", "abc", gone("abcde", seen("abc", "bc")))
        assertNull("nothing shown", seen("abc", ""))
        assertNull("rows that are no messages", seen("abc", "xy"))
    }

    @Test
    fun olderMessagesNeverLoadedGoToo() {
        assertEquals("12abc", gone("12abc", seen("abc", "c", nextBefore = "a")))
        assertEquals("12abc", gone("12abcd", seen("abc", "c", nextBefore = "a")))
        assertEquals("the oldest loaded was deleted elsewhere", "12bc", gone("12bc", seen("abc", "c", nextBefore = "a")))
        assertEquals("only events held, nothing loaded", "12c", gone("12c", seen("c", "c", loaded = false)))
    }

    /** The vault's order counts, not the order this phone received them in. */
    @Test
    fun theVaultsOrderDecides() {
        assertEquals("here c came before b", "abc", gone("abc", seen("acb", "acb")))
        assertEquals("abc", gone("abcd", seen("acb", "acb")))
    }

    /** The vault stored a message before the last one seen, and this phone had not shown it: it stays. */
    @Test
    fun aMessageNotSeenStopsTheDeleteBeforeIt() {
        assertEquals("a", gone("axb", seen("ab", "ab")))
        assertEquals("12a", gone("12axb", seen("ab", "ab", nextBefore = "a")))
        assertEquals("it is before all: nothing goes", "", gone("xab", seen("ab", "ab")))
    }

    @Test
    fun nothingSeenIsLeftNothingGoes() {
        assertEquals("", gone("xy", seen("ab", "ab")))
        assertEquals("", gone("", seen("ab", "ab")))
        assertEquals("the last one seen is gone, the others go", "a", gone("ax", seen("ab", "ab")))
    }
}
