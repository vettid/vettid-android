package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** (GC #22278 item 5) The camera's calls off the engine's worker: in order, a stuck one blocks no caller, and a bounded drain. */
class CameraOpsTest {
    @Test
    fun theOpsRunInOrderOffTheCallersThread() {
        val ops = CameraOps()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val caller = Thread.currentThread()
        ops.run { seen += "stop"; assertTrue(Thread.currentThread() !== caller) }
        ops.run { seen += "dispose" }
        ops.run { seen += "start" }
        assertTrue(ops.drain(2_000))
        assertEquals(listOf("stop", "dispose", "start"), seen)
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

    @Test
    fun afterShutdownNothingIsQueuedAndTheDrainEnds() {
        val ops = CameraOps()
        var ran = false
        ops.shutdown()
        ops.run { ran = true }
        assertTrue(ops.drain(2_000))
        assertFalse(ran)
    }

    /** (Review L3) A drain cut short (an interrupt) counts as "still busy", never as done. */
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
