package com.vettid.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vettid.core.data.feed.FeedTarget

/**
 * (Owner b, GC #20067) The shell's ways out of Send that would drop a typed, unsigned payment ask first: the drawer, the
 * approvals indicator's list, a notification or the feed opening a top-level screen, and the launch's route all go through
 * [navigateTopLevel], which pops Send. While [draftHeld], [leave] keeps the way out [pending] for the question; Discard takes it
 * ([discard]), Cancel drops it ([cancel]). A way out that pushes a screen over Send keeps the payment and does not ask. A lock
 * never asks: it clears the wallets, and with them the draft.
 */
internal class LeaveGate(private val draftHeld: () -> Boolean) {
    var pending: (() -> Unit)? by mutableStateOf(null)
        private set

    fun leave(go: () -> Unit) {
        if (draftHeld()) pending = go else go()
    }

    fun discard() {
        val go = pending
        pending = null
        go?.invoke()
    }

    fun cancel() {
        pending = null
    }
}

/** Whether opening [this] from a notification or the feed takes a top-level route ([navigateTopLevel]), which pops Send. */
internal fun FeedTarget.popsSend(): Boolean = when (this) {
    FeedTarget.Connections, FeedTarget.History, FeedTarget.Security, is FeedTarget.AdvancedSecurity, FeedTarget.Approvals,
    FeedTarget.VoteList,
    -> true
    else -> false
}
