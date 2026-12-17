package com.vettid.core.data.vault

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * (Owner a, #28178, as the unlock screen) The release update's `retry` advice: a refused relay registration's wait, kept as
 * its end on `elapsedRealtime`, never a hold, and never carried by another failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReleaseUpdateRetryAdviceTest {
    private fun rel(n: Long, status: String = "active") =
        ReleaseView(n, "%02d".format(n).repeat(48), status, null, "https://vettid.org/r/$n")

    private val offer = ReleaseUpdateOffer(rel(4, "deprecated"), rel(5))

    private fun TestScope.manager(ops: FakeUpdateOps, realtimeMs: () -> Long = { REALTIME_MS }) =
        ReleaseUpdateManager(backgroundScope, ops, userGuidUsable = { ops.guid }, realtimeMs = realtimeMs)

    /**
     * (Owner a, #28178, as the unlock screen) A `retry` keeps its relay's wait, as advice: never the backoff's hold
     * ([UpdateProgress.waitSeconds]); a new attempt drops it, and no other failure carries one.
     */
    @Test
    fun aRetryBeforeTheMoveKeepsItsWaitAsAdvice() = runTest {
        val ops = FakeUpdateOps()
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 90)
        ops.results += UpdateStepResult.Failed(FailureKind.NETWORK, null, 90)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        var p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertEquals(FailureKind.RETRY, p.failure)
        assertEquals("the wait's end, from the refusal", REALTIME_MS + 90_000, p.retryUntilMs)
        assertEquals("the advice became a hold", 0L, p.waitSeconds)
        m.retry("246813")
        runCurrent()
        p = m.progress.value!!
        assertEquals(FailureKind.NETWORK, p.failure)
        assertEquals("another failure carried a wait", 0L, p.retryUntilMs)
    }

    /**
     * Each `retry` refusal gets its own end, read on the clock when it comes: never one kept from the refusal before, and
     * never the later of the two (the second wait is shorter, so its end comes first).
     */
    @Test
    fun eachRetryRefusalGetsAFreshEnd() = runTest {
        val ops = FakeUpdateOps()
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 90)
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 30)
        var now = REALTIME_MS
        val m = manager(ops) { now }
        m.start("246813", offer)
        runCurrent()
        val first = m.progress.value!!.retryUntilMs
        assertEquals(REALTIME_MS + 90_000, first)
        now += 40_000
        m.retry("246813")
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertEquals(FailureKind.RETRY, p.failure)
        assertEquals("the second refusal kept the first one's end", REALTIME_MS + 40_000 + 30_000, p.retryUntilMs)
    }

    /**
     * On the new release, a wrong PIN's and a backoff's seconds are the PIN step's hold (waitSeconds), never advice: each
     * ends with retryUntilMs at 0 (a `retry` refusal's advice comes first, as context).
     */
    @Test
    fun aWrongPinOrABackoffOnTheNewReleaseCarriesNoAdvice() = runTest {
        val ops = FakeUpdateOps()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 90)
        ops.results += UpdateStepResult.BadPin(30)
        ops.results += UpdateStepResult.Backoff(60)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals("setup: the refusal's advice", REALTIME_MS + 90_000, m.progress.value!!.retryUntilMs)
        for ((kind, hold) in listOf(FailureKind.BAD_PIN to 30L, FailureKind.BACKOFF to 60L)) {
            m.retry("246813")
            runCurrent()
            val p = m.progress.value!!
            assertEquals(kind.name, UpdateStep.NEW_RELEASE_FAILED, p.step)
            assertEquals(kind.name, kind, p.failure)
            assertEquals(kind.name, hold, p.waitSeconds)
            assertEquals("${kind.name} carried a wait as advice", 0L, p.retryUntilMs)
        }
    }

    @Test
    fun aRetryOnTheNewReleaseKeepsItsWaitAtMostAnHour() = runTest {
        val ops = FakeUpdateOps()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 7200)
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
        assertEquals(REALTIME_MS + 3_600_000, p.retryUntilMs)
        assertEquals(0L, p.waitSeconds)
        m.retry("246813")
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertEquals(0L, m.progress.value!!.retryUntilMs)
    }

    private companion object {
        /** The `elapsedRealtime` reading the manager's wait ends are taken from. */
        const val REALTIME_MS = 5_000_000L
    }
}
