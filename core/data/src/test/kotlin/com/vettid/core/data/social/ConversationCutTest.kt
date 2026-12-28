package com.vettid.core.data.social

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** VAULT-MESSAGING 0.101.4 §7.5 "Deleting": which message a conversation's delete names as `through`. */
class ConversationCutTest {
    private fun list(ids: String) = ids.map { MessageInfo("c1", "$it", false, "t", Instant.EPOCH, delivered = false, read = false) }

    private fun seen(held: String, shown: String, nextBefore: String? = null) =
        ConversationCut.seen("c1", list(held), shown.map { "$it" }.toSet(), MessagePaging(nextBefore))

    /** The messages of [vault] that would go; [more]: the list read stops above the conversation's first message. */
    private fun gone(vault: String, s: SeenConversation?, more: Boolean = false) =
        vault.take(ConversationCut.through(ReadDown(list(vault), vault.take(1).takeIf { more }), s!!) + 1)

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
        assertEquals("and those below what was read", "abc", gone("abc", seen("abc", "c", nextBefore = "a"), more = true))
    }

    /** Without the oldest loaded message, an older one and one this phone missed look the same: only what was shown may go. */
    @Test
    fun withoutTheOldestLoadedMessageOnlyWhatWasShownGoes() {
        val s = seen("abcd", "d", nextBefore = "a")
        assertEquals("a was deleted elsewhere: 1 and 2 are older, or missed", "", gone("12bcd", s))
        assertEquals("u was missed, a to c are deleted", "", gone("ud", s))
        assertEquals("nothing else is there", "bcd", gone("bcd", s))
        assertEquals("b to d are shown, and what is below them is not known", "", gone("bcd", s, more = true))
        assertEquals("the same loaded from the first message", "", gone("bcd", seen("abcd", "d"), more = true))
    }

    /** Before the first load nothing tells what else the vault has. */
    @Test
    fun nothingIsSeenOfAConversationNotLoaded() = assertNull(ConversationCut.seen("c1", list("d"), setOf("d"), paging = null))

    /** The vault's order counts, not the order this phone received them in. */
    @Test
    fun theVaultsOrderDecides() {
        assertEquals("here c came before b", "abc", gone("abc", seen("acb", "acb")))
        assertEquals("abc", gone("abcd", seen("acb", "acb")))
    }

    /** The vault stored a message before the last one seen, and this phone had not shown it: all or nothing. */
    @Test
    fun aMessageNotSeenAmongThoseSeenStopsTheDelete() {
        assertEquals("a would go and b stay: nothing goes", "", gone("axb", seen("ab", "ab")))
        assertEquals("", gone("12axb", seen("ab", "ab", nextBefore = "a")))
        assertEquals("it is before all: nothing goes", "", gone("xab", seen("ab", "ab")))
    }

    @Test
    fun nothingSeenIsLeftNothingGoes() {
        assertEquals("", gone("xy", seen("ab", "ab")))
        assertEquals("", gone("", seen("ab", "ab")))
        assertEquals("the last one seen is gone, the others go", "a", gone("ax", seen("ab", "ab")))
    }

    /** What a later read put above a message already here is not seen until it was displayed; what is before it is. */
    @Test
    fun aMessagePutAboveIsNotSeenUntilDisplayed() {
        fun seen(shown: String) = ConversationCut.seen("c1", list("abuvd"), shown.map { "$it" }.toSet(), MessagePaging(), setOf("u", "v"))!!
        assertEquals("u", seen("abd").notShown)
        assertEquals(setOf("a", "b"), seen("abd").seen)
        assertEquals("v", seen("abdu").notShown)
        assertNull(seen("abduv").notShown)
        assertEquals(5, seen("abduv").seen.size)
        assertNull("nothing after it is shown", seen("ab").notShown)
    }

    @Test
    fun whatAReadPutAbove() {
        fun moved(held: String, now: String, oldest: String? = null) =
            ConversationCut.movedAbove(held.map { "$it" }, oldest, now.map { "$it" }).joinToString("")
        assertEquals("vu", moved("abd", "abuvd"))
        assertEquals("at the end", "", moved("abd", "abdu"))
        assertEquals("moved from the end to above d", "u", moved("abdu", "abud"))
        assertEquals("older than the oldest loaded one", "", moved("abd", "12abd", oldest = "a"))
        assertEquals("u", moved("abd", "12abud", oldest = "a"))
        assertEquals("a is gone: 1 and 2 may have been missed", "21", moved("abd", "12bd", oldest = "a"))
        assertEquals("", moved("", "ab"))
        assertEquals("", moved("abc", "bc"))
    }
}
