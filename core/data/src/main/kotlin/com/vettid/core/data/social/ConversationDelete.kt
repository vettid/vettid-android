package com.vettid.core.data.social

/**
 * What the member had seen of a conversation when they were asked whether to delete it ("Delete this conversation?"): only
 * this may go, whatever arrives while they decide (VAULT-MESSAGING 0.101.4 §7.5 "Deleting"). Ids only.
 */
data class SeenConversation(
    val connectionId: String,
    /** The messages held then, up to and including the last one the chat had shown (or up to [notShown]). */
    val seen: Set<String>,
    /** The oldest message loaded, when the vault has older ones; null when the conversation was loaded from its first message. */
    val oldestLoaded: String?,
    /**
     * A message that a later read put above one already shown, and that was not displayed since; the first of them. While
     * there is one nothing is deleted: the member has to look at it first.
     */
    val notShown: String? = null,
)

/** Consecutive messages of one conversation as `message.list` gave them, oldest first, to its newest; [nextBefore]: older ones remain. */
internal class ReadDown(val messages: List<MessageInfo>, val nextBefore: String?)

/**
 * Which messages a whole conversation's delete takes.
 *
 * **The rule.** `through` takes everything before it in the vault's order, so a delete is sent only when each message it
 * takes is known to be one of these two:
 *  1. one the member was shown: held on this phone when they were asked, at or before the last one the chat displayed. A
 *     chat opens at its end, and what its first load or "load older" puts above the screen counts. What a later read puts
 *     above a message already here (one this phone had missed: a re-read, a reload, the list taken over after a refused
 *     delete) does not, until it was itself displayed ([movedAbove]);
 *  2. one below the oldest loaded message, where that message is itself in the list just read from the vault. Those are
 *     the older ones the "older" row stands for; new messages only ever join at the vault's end, so none is among them.
 * All of what was shown goes, or nothing: when a message that is neither lies before the last one shown, nothing is deleted.
 * When the oldest loaded message is not in the list (deleted meanwhile), nothing tells an older message from one this phone
 * missed: then only (1) counts, and only in a list that reaches the conversation's first message. Where nothing may be
 * deleted, the chat takes over the list just read and the member is asked to look and decide again.
 *
 * **Limits.** "Shown" follows the vault's order and the chat is sorted by the senders' clocks: a message that arrived late
 * with an old time is placed further up, perhaps off the screen, and counts as shown once a later one is displayed, like any
 * message above the screen (§7.5: `through` is inclusive in the vault's order). When so many were missed that the list taken
 * over stops above some of them, those are under the "older" row like all older ones, and go by (2).
 */
internal object ConversationCut {
    /**
     * What the member saw of [held] (oldest first), having been shown [shown]; null when nothing was shown, or while the
     * conversation is not loaded ([paging] null): nothing tells then what else the vault has.
     */
    fun seen(
        connectionId: String,
        held: List<MessageInfo>,
        shown: Set<String>,
        paging: MessagePaging?,
        above: Set<String> = emptySet(),
    ): SeenConversation? {
        val last = held.indexOfLast { it.messageId in shown }
        if (paging == null || last < 0) return null
        val upTo = held.subList(0, last + 1).map { it.messageId }
        val seen = upTo.takeWhile { it !in above || it in shown }
        return SeenConversation(connectionId, seen.toSet(), paging.nextBefore, notShown = upTo.getOrNull(seen.size))
    }

    /**
     * The messages that a read put above one that was already here: [held] before it, [now] after it (ids, in order). Those
     * below [oldest], the oldest loaded one before the read, are older ones, not missed.
     */
    fun movedAbove(held: List<String>, oldest: String?, now: List<String>): Set<String> {
        val place = held.withIndex().associate { (i, id) -> id to i }
        val above = mutableSetOf<String>()
        var first = held.size // the first place in [held] of the messages after this one
        for (i in now.indices.reversed()) {
            val was = place[now[i]]
            if (now[i] == oldest) break
            if (first < held.size && (was == null || was > first)) above += now[i]
            if (was != null) first = minOf(first, was)
        }
        return above
    }

    /** The index in [vault]'s messages of the one to delete through, by the rule above; -1 when nothing may be deleted. */
    fun through(vault: ReadDown, s: SeenConversation): Int {
        val list = vault.messages
        val oldest = if (s.oldestLoaded == null) -1 else list.indexOfFirst { it.messageId == s.oldestLoaded }
        val lastSeen = list.indexOfLast { it.messageId in s.seen }
        if (oldest < 0 && vault.nextBefore != null || lastSeen < 0) return -1
        val allSeen = (maxOf(oldest, 0)..lastSeen).all { list[it].messageId in s.seen }
        return if (allSeen) lastSeen else -1
    }
}
