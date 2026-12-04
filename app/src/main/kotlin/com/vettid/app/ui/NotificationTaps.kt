package com.vettid.app.ui

import com.vettid.core.data.feed.FeedTarget
import com.vettid.core.notify.NotificationOpenInbox

/**
 * (GC #21519) Whether a notification tap waited for the app lock: the shell is not composed under the lock, so a tap already
 * waiting the first time its taps are taken (after an unlock, or the app's start) did; one that comes later did not.
 */
internal class TapWait {
    private var live = false
    private var waited = false
    private var last: Any? = null
    private var lastWaited = false

    /** A tap is waiting behind a cover the shell can see (the release gate). */
    fun covered() {
        waited = true
    }

    /** The shell took a run with no tap and no gate: it is live, and a tap that comes later waited for nothing. */
    fun seenLive() {
        live = true
        // (#21958 2) A gate seen before is over: nothing waits behind it now.
        waited = false
    }

    /**
     * True for the first take, and for a take after a cover was seen; each only once. The same [tap] taken again (its
     * effect restarted before it was consumed) gets the same answer.
     */
    fun take(tap: Any): Boolean {
        // The same tap again (its effect restarted): what it waited for still counts, and a gate seen since too.
        if (tap === last) {
            lastWaited = lastWaited || waited
            waited = false
            return lastWaited
        }
        lastWaited = !live || waited
        last = tap
        live = true
        waited = false
        return lastWaited
    }
}

/**
 * A notification's tap: its item's target is [resolve]d first (which may wait for the feed after a cold start), and the
 * tap is [consume]d only then, before [go]. Consuming it first would change the key of the effect this runs in and cancel
 * the wait: the tap would open nothing.
 */
internal suspend fun takeTap(
    tap: NotificationOpenInbox.Open,
    resolve: suspend (String) -> FeedTarget?,
    consume: () -> Unit,
    go: (FeedTarget?) -> Unit,
) {
    val target = (tap as? NotificationOpenInbox.Open.Item)?.let { resolve(it.itemId) }
    consume()
    go(target)
}

/**
 * The shell's effect for a notification's [tap] (keyed on the tap and [gated]):
 *   - while the release gate is up nothing is opened, and a tap waiting behind it is marked, so it settles (GC #21550, 1);
 *   - an ungated run with no tap: the shell is live, so a tap that comes later waited for nothing (#472 round);
 *   - otherwise the tap is taken ([TapWait.take]: whether it waited), its target resolved and only then the tap consumed
 *     ([takeTap]), and [go] opens it.
 */
internal suspend fun runTapEffect(
    tap: NotificationOpenInbox.Open?,
    gated: Boolean,
    wait: TapWait,
    resolve: suspend (String) -> FeedTarget?,
    consume: (NotificationOpenInbox.Open) -> Unit,
    /** Whether the feed holds the item now: a tap whose item arrives only later waited for it (#472 recheck 4). */
    hasItem: (String) -> Boolean = { true },
    go: (NotificationOpenInbox.Open, FeedTarget?, Boolean) -> Unit,
) {
    if (gated) {
        if (tap != null) wait.covered()
        return
    }
    val t = tap ?: run {
        wait.seenLive()
        return
    }
    val late = t is NotificationOpenInbox.Open.Item && !hasItem(t.itemId)
    val waited = wait.take(t) || late
    takeTap(t, resolve, consume = { consume(t) }) { target -> go(t, target, waited) }
}
