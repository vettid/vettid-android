package com.vettid.feature.onboarding

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A refused relay registration's wait (`retry` with `retry_after`, at most an hour), counted down as the unlock screen does
 * (owner a, #28178): advice only, so nothing is held while it runs. Its end is kept on [elapsed] (a clock that counts deep sleep,
 * which a wall-clock change does not move), and each step reads it again, so a late step shows the time really left, rounded up.
 * [show] gets the whole seconds left, 0 once it ends or is dropped.
 */
internal class RetryAdvice(
    private val scope: CoroutineScope,
    private val elapsed: () -> Long,
    private val show: (Long) -> Unit,
) {
    private var until = 0L
    private var ticker: Job? = null

    /** Counts [seconds] down from now; nothing for 0 or less (any earlier wait is dropped either way). */
    fun start(seconds: Long) {
        if (seconds <= 0) drop() else startUntil(elapsed() + seconds * MS_PER_SECOND)
    }

    /**
     * Counts down to [untilMs] on [elapsed], a wait that began earlier (a screen opened after the refusal shows what is left of
     * it); nothing once it has passed (any earlier wait is dropped either way).
     */
    fun startUntil(untilMs: Long) {
        drop()
        until = untilMs
        val left = left()
        if (left == 0L) {
            until = 0L
            return
        }
        show(left)
        ticker = scope.launch {
            while (true) {
                delay(TICK_MS)
                val left = left()
                show(left)
                if (left == 0L) break
            }
        }
    }

    /** Ends the wait at once (a new attempt, or the step left): the screen shows none. */
    fun drop() {
        ticker?.cancel()
        ticker = null
        until = 0L
        show(0)
    }

    private fun left(): Long = ((until - elapsed()).coerceAtLeast(0) + MS_PER_SECOND - 1) / MS_PER_SECOND

    private companion object {
        const val TICK_MS = 1000L
        const val MS_PER_SECOND = 1000L
    }
}
