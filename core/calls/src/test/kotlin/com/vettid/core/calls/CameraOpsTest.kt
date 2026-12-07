package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** (GC #22278 item 5) The camera's calls off the engine's worker: in order, a stuck one blocks no caller, and a bounded drain. */
class CameraOpsTest {
    @Test
    fun theOpsRunInOrderOffTheCallersThread() {
        val ops = CameraOps()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val caller = Thread.currentThread()
        var ranOn: Thread? = null
        ops.run {
            seen += "stop"
            ranOn = Thread.currentThread()
        }
        ops.run { seen += "dispose" }
        ops.run { seen += "start" }
        assertTrue(ops.drain(2_000))
        assertEquals(listOf("stop", "dispose", "start"), seen)
        assertTrue("ran on the caller's thread", ranOn != null && ranOn !== caller)
    }

    /** A stuck stop (the stack waiting on a session opening) holds the camera's thread only: the caller goes on at once. */
    @Test
    fun aStuckOpBlocksNoCaller() {
        val ops = CameraOps()
        val release = CountDownLatch(1)
        val t0 = System.nanoTime()
        ops.run { release.await(10, TimeUnit.SECONDS) }
        ops.run { }
        val queued = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("the caller waited ${queued} ms", queued < 1_000)
        assertFalse("a drain is bounded", ops.drain(200))
        release.countDown()
        assertTrue(ops.drain(2_000))
    }

    @Test
    fun aThrowingOpStopsNoneAfterIt() {
        val ops = CameraOps()
        var after = false
        ops.run { error("the stack threw") }
        ops.run { after = true }
        assertTrue(ops.drain(2_000))
        assertTrue(after)
    }

    /** The stack's exception never reaches the thread's uncaught handler (on Android that ends the app). */
    @Test
    fun aThrowingOpIsNoUncaughtException() {
        val uncaught = CountDownLatch(1)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t.name == "vettid-call-camera") {
                uncaught.countDown()
            } else {
                previous?.uncaughtException(t, e) ?: t.threadGroup?.uncaughtException(t, e)
            }
        }
        try {
            val ops = CameraOps()
            ops.run { error("the stack threw") }
            assertTrue(ops.drain(2_000))
            assertFalse("an uncaught exception on the camera's thread", uncaught.await(500, TimeUnit.MILLISECONDS))
            ops.shutdown()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /** At the call's end a stuck op is not interrupted and the ops queued behind it still run (a deferred dispose). */
    @Test
    fun shutdownInterruptsNothingAndDropsNothing() {
        val ops = CameraOps()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val queuedRan = CountDownLatch(1)
        ops.run {
            entered.countDown()
            try {
                release.await(10, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted.set(true)
            }
        }
        ops.run { queuedRan.countDown() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        ops.shutdown()
        release.countDown()
        assertTrue("the queued op ran", queuedRan.await(2, TimeUnit.SECONDS))
        assertFalse("the stuck op was interrupted", interrupted.get())
    }

    @Test
    fun afterShutdownNothingIsQueuedAndTheDrainEnds() {
        val ops = CameraOps()
        var ran = false
        ops.shutdown()
        ops.run { ran = true }
        assertTrue(ops.drain(2_000))
        assertFalse(ran)
    }

    /** A drain cut short (an interrupt) counts as "still busy", never as done. */
    @Test
    fun anInterruptedDrainIsBusy() {
        val ops = CameraOps()
        val release = CountDownLatch(1)
        ops.run { release.await(10, TimeUnit.SECONDS) }
        Thread.currentThread().interrupt()
        try {
            assertFalse(ops.drain(2_000))
        } finally {
            Thread.interrupted()
            release.countDown()
        }
        assertTrue(ops.drain(2_000))
    }
}
