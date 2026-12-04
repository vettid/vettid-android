package com.vettid.app.ui

import com.vettid.core.data.feed.FeedTarget
import com.vettid.core.notify.NotificationOpenInbox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * (#472 round) The shell's notification-tap effect, run as the shell runs it: keyed on the tap and the release gate, over one
 * [TapWait] for the shell's life.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TapEffectTest {
    private val item = NotificationOpenInbox.Open.Item("i-1")
    private val log = mutableListOf<String>()

    private suspend fun run(tap: NotificationOpenInbox.Open?, gated: Boolean, wait: TapWait) = runTapEffect(
        tap, gated, wait,
        resolve = { id -> log += "resolve $id"; null },
        consume = { log += "consume" },
    ) { _, _, waited -> log += "go waited=$waited" }

    /** The first run with a tap waiting (behind the app lock, or at the app's start): it waited, so it settles. */
    @Test
    fun aTapAtTheFirstRunWaited() = runTest {
        run(item, gated = false, TapWait())
        assertEquals(listOf("resolve i-1", "consume", "go waited=true"), log)
    }

    /** A run with no tap first: the shell is live, and a tap that comes after waited for nothing. */
    @Test
    fun aTapAfterALiveRunIsLive() = runTest {
        val wait = TapWait()
        run(null, gated = false, wait)
        run(item, gated = false, wait)
        assertEquals(listOf("resolve i-1", "consume", "go waited=false"), log)
    }

    /** A tap behind the release gate opens nothing, then settles once the gate lifts, even after a live run. */
    @Test
    fun aTapBehindTheGateSettles() = runTest {
        val wait = TapWait()
        run(null, gated = false, wait)
        run(item, gated = true, wait)
        assertEquals("nothing while gated", emptyList<String>(), log)
        run(item, gated = false, wait)
        assertEquals(listOf("resolve i-1", "consume", "go waited=true"), log)
    }

    private suspend fun runWith(tap: NotificationOpenInbox.Open?, wait: TapWait, present: Boolean) = runTapEffect(
        tap, false, wait,
        resolve = { id -> log += "resolve $id"; null },
        consume = { log += "consume" },
        hasItem = { present },
    ) { _, _, waited -> log += "go waited=$waited" }

    /** (#472 recheck 4) A tap whose item is not in the feed yet waits for it: it opens settling, even after a live run. */
    @Test
    fun aTapWhoseItemArrivesLateWaited() = runTest {
        val wait = TapWait()
        runWith(null, wait, present = true)
        runWith(item, wait, present = false)
        assertEquals(listOf("resolve i-1", "consume", "go waited=true"), log)
    }

    /** Its live counterpart: the item is already there, so the tap waited for nothing. */
    @Test
    fun aTapWhoseItemIsThereIsLive() = runTest {
        val wait = TapWait()
        runWith(null, wait, present = true)
        runWith(item, wait, present = true)
        assertEquals(listOf("resolve i-1", "consume", "go waited=false"), log)
    }

    /** (#21958 2) A gate seen behind a tap that went elsewhere: a live run after it clears the mark, so a later tap is live. */
    @Test
    fun aLiveRunClearsAStaleGateMark() = runTest {
        val wait = TapWait()
        run(null, gated = false, wait)
        run(item, gated = true, wait) // marked, then the tap is taken elsewhere
        run(null, gated = false, wait)
        run(NotificationOpenInbox.Open.Item("i-2"), gated = false, wait)
        assertEquals(listOf("resolve i-2", "consume", "go waited=false"), log)
    }

    /** The tap is consumed only once its target is resolved: a slow feed keeps it waiting, never lost. */
    @Test
    fun theTapIsConsumedOnlyAfterItsTarget() = runTest {
        val feed = CompletableDeferred<FeedTarget?>()
        launch {
            runTapEffect(
                item, gated = false, TapWait(),
                resolve = { log += "resolve"; feed.await() },
                consume = { log += "consume" },
            ) { _, _, _ -> log += "go" }
        }
        runCurrent()
        assertEquals("not consumed while its item is read", listOf("resolve"), log)
        feed.complete(null)
        runCurrent()
        assertEquals(listOf("resolve", "consume", "go"), log)
    }
}
