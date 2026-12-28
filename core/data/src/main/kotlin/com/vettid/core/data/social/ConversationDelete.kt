package com.vettid.core.data.social

/**
 * What the member had seen of a conversation when they were asked whether to delete it ("Delete this conversation?"): only
 * this may go, whatever arrives while they decide (VAULT-MESSAGING 0.101.4 §7.5 "Deleting"). Ids only.
 */
data class SeenConversation(
    val connectionId: String,
    /** The messages held then, up to and including the last one the chat had shown. */
    val seen: Set<String>,
    /** The oldest message loaded, when the vault has older ones: those go too, they were never loaded. */
    val oldestLoaded: String?,
    /** The conversation was loaded from its first message: nothing older exists, so one that shows up there is not seen. */
    val fromStart: Boolean,
)

/**
 * Which messages a whole conversation's delete takes, in the vault's own order (as `message.list` gives it, never the order
 * this phone received them in): up to and including `through`, the last message the member saw.
 */
internal object ConversationCut {
    /** What the member saw of [held] (oldest first), having been shown [shown]; null when nothing was shown. */
    fun seen(connectionId: String, held: List<MessageInfo>, shown: Set<String>, loaded: Boolean, paging: MessagePaging): SeenConversation? {
        val last = held.indexOfLast { it.messageId in shown }
        if (last < 0) return null
        return SeenConversation(
            connectionId,
            held.subList(0, last + 1).mapTo(HashSet()) { it.messageId },
            oldestLoaded = paging.nextBefore,
            fromStart = loaded && paging.nextBefore == null,
        )
    }

    /**
     * The index in [vault] (the vault's order, oldest first, read down past everything [s] saw) of the message to delete
     * through; -1 when nothing may be deleted. Never past the last message seen, and never past one this phone had not
     * shown when the member was asked: the vault may have stored it before the last one seen.
     */
    fun through(vault: List<MessageInfo>, s: SeenConversation): Int {
        val lastSeen = vault.indexOfLast { it.messageId in s.seen }
        if (lastSeen < 0) return -1
        // Below the oldest loaded message are the older ones the member never scrolled to: they go (through is inclusive).
        val oldest = vault.indexOfFirst { it.messageId == s.oldestLoaded }
        val floor = when {
            s.fromStart -> 0
            oldest >= 0 -> oldest
            else -> vault.indexOfFirst { it.messageId in s.seen }
        }
        val unseen = (floor..lastSeen).firstOrNull { vault[it].messageId !in s.seen } 
        return if (unseen == null) lastSeen else unseen - 1
    }
}
