package com.vettid.core.calls

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The camera's own rules on the JVM, through fakes of the media stack ([CameraStack]): the worker never waits on the
 * camera, the black frames stay until a start has run, a start that does not run in time is the camera failing, a start
 * overtaken while it waited never runs, and the call's end lets go of the camera's things only behind its stop.
 */
class CallCameraTest {
    private val log = Collections.synchronizedList(mutableListOf<String>())

    /** What reached a source: a capturer's frame ("c1") or a black frame ("black1", of source 1). */
    private val frames = Collections.synchronizedList(mutableListOf<String>())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "test-worker") }
    private val ops = CameraOps()
    private val ticker = FakeTicker()
    private val stack = FakeStack()
    private val failures = AtomicInteger()
    private val camera = CallCamera(
        stack,
        post = { worker.execute(it) },
        onFailed = { failures.incrementAndGet() },
        ops = ops,
        ticker = ticker,
    )

    /** Holds every capturer's stop until released. */
    private val stopGate = CountDownLatch(1)

    @After
    fun tearDown() {
        stopGate.countDown()
        ops.shutdown()
        worker.shutdownNow()
    }

    // --- the worker never waits on the camera ---

    /** Every way the camera's capture is stopped, with the stop stuck: the worker goes on at once. */
    @Test
    fun aStuckStopNeverHoldsTheWorker() {
        val ways = listOf<Pair<String, CallCameraTest.() -> Unit>>(
            "Camera off" to { onWorker { camera.setWanted(false, active = true) } },
            "video stopped" to { onWorker { camera.stop() } },
            "a new track" to { onWorker { camera.track(true) } },
            "the camera failing" to {
                stack.capturers[0].stopped()
                flushWorker()
            },
            "a switch error after Camera off and on" to {
                onWorker { camera.switch {} }
                onWorker { camera.setWanted(false, active = true) }
                onWorker { camera.setWanted(true, active = true) }
                settleUntil { stack.capturers[0].switchError != null }
                stack.capturers[0].switchError!!.invoke("failed")
                flushWorker()
            },
            "the call's end" to { onWorker { camera.close(waitMs = 50) } },
        )
        for ((name, way) in ways) {
            val t = CallCameraTest()
            try {
                t.capturing()
                t.stack.capturers[0].stopGate = t.stopGate
                try {
                    way(t)
                } catch (e: TimeoutException) {
                    throw AssertionError("$name: the worker waited on the camera's stop", e)
                }
            } finally {
                t.tearDown()
            }
        }
    }

    // --- the black frames and the start ---

    @Test
    fun theBlackFramesStayUntilTheStartHasRun() {
        onWorker { camera.track(true) }
        assertTrue("Camera off: black frames", ticker.blackRunning)
        val hold = holdTheCameraThread()
        onWorker { camera.setWanted(true, active = true) }
        flushWorker()
        assertTrue("a start still queued keeps the black frames", ticker.blackRunning)
        hold.countDown()
        settle()
        assertTrue(log.contains("start c1"))
        assertFalse("the start has run: no more black frames", ticker.blackRunning)
        assertEquals(0, failures.get())
    }

    @Test
    fun aStartThatThrowsIsTheCameraFailing() {
        onWorker { camera.track(true) }
        stack.capturers[0].startThrows = true
        onWorker { camera.setWanted(true, active = true) }
        settle()
        assertEquals(1, failures.get())
        assertTrue(ticker.blackRunning)
    }

    @Test
    fun aStartThatHasNotRunIn12SecondsIsTheCameraFailingAndNeverRuns() {
        onWorker { camera.track(true) }
        val hold = holdTheCameraThread()
        onWorker { camera.setWanted(true, active = true) }
        val deadline = ticker.once.single()
        assertEquals(12_000L, deadline.first)
        deadline.second()
        flushWorker()
        assertEquals("told once", 1, failures.get())
        assertTrue("black frames", ticker.blackRunning)
        hold.countDown()
        settle()
        assertFalse("the camera never opens after it was said to have stopped", log.contains("start c1"))
        assertTrue(ticker.blackRunning)
    }

    @Test
    fun aStartThatRanIsNotFailedByItsDeadline() {
        capturing()
        ticker.once.single().second()
        flushWorker()
        assertEquals(0, failures.get())
        assertFalse(ticker.blackRunning)
    }

    /**
     * A switch never answered leaves the stop stuck; Camera on queues a start behind it. Whatever overtakes that start
     * (Camera off, the camera failing, the call's end) keeps the camera shut once the stop comes unstuck.
     */
    @Test
    fun aStartOvertakenWhileItWaitsNeverRuns() {
        val ways = listOf<Pair<String, CallCameraTest.() -> Unit>>(
            "Camera off" to { onWorker { camera.setWanted(false, active = true) } },
            "the camera failing" to {
                stack.capturers[0].stopped()
                flushWorker()
            },
            "the call's end" to { onWorker { camera.close(waitMs = 50) } },
        )
        for ((name, way) in ways) {
            val t = CallCameraTest()
            try {
                t.capturing()
                t.stack.capturers[0].stopGate = t.stopGate
                t.onWorker { t.camera.setWanted(false, active = true) }
                t.onWorker { t.camera.setWanted(true, active = true) }
                way(t)
                t.stopGate.countDown()
                t.settle()
                assertEquals("$name: ${t.log}", 1, t.log.count { it == "start c1" })
            } finally {
                t.tearDown()
            }
        }
    }

    /**
     * Camera off with the stop stuck, then the member toggles: only the last word counts once the stop comes unstuck.
     * Ending off, the camera never starts again; ending on, it starts once.
     */
    @Test
    fun severalTogglesBehindAStuckStopEndWithTheLastWord() {
        for ((toggles, starts) in listOf(listOf(true, false, true, false) to 0, listOf(true, false, true, false, true) to 1)) {
            val t = CallCameraTest()
            try {
                t.capturing()
                t.stack.capturers[0].stopGate = t.stopGate
                t.onWorker { t.camera.setWanted(false, active = true) }
                for (on in toggles) t.onWorker { t.camera.setWanted(on, active = true) }
                t.stopGate.countDown()
                t.settle()
                val ran = t.log.count { it == "start c1" } - 1
                assertEquals("$toggles: ${t.log}", starts, ran)
                assertEquals("$toggles: black frames", starts == 0, t.ticker.blackRunning)
                assertEquals(0, t.failures.get())
            } finally {
                t.tearDown()
            }
        }
    }

    // --- a new track ---

    @Test
    fun theOldTrackAndSourceGoOnlyAfterTheOldCapturersStop() {
        capturing()
        stack.capturers[0].stopGate = stopGate
        onWorker { camera.track(true) }
        Thread.sleep(100)
        assertFalse(log.toString(), log.contains("track1 disposed") || log.contains("source1 disposed"))
        stopGate.countDown()
        settle()
        assertTrue(log.toString(), log.indexOf("stop c1") < log.indexOf("track1 disposed"))
        assertTrue(log.toString(), log.indexOf("stop c1") < log.indexOf("source1 disposed"))
    }

    // --- the call's end ---

    @Test
    fun theCallsEndLetsGoOfEverythingAfterTheStop() {
        capturing()
        var done = false
        onWorker { done = camera.close(after = { log += "after" }) }
        assertTrue(done)
        assertEquals(
            listOf("stop c1", "dispose c1", "track1 disposed", "source1 disposed", "textures disposed", "after"),
            log.dropWhile { it != "stop c1" },
        )
    }

    /** A stop that takes a moment (well within the wait) is waited for: everything goes at once. */
    @Test
    fun theCallsEndWaitsForASlowStop() {
        capturing()
        stack.capturers[0].stopDelayMs = 300
        var done = false
        onWorker { done = camera.close(after = { log += "after" }) }
        assertTrue("waited for the stop", done)
        assertTrue(log.toString(), log.contains("after"))
    }

    @Test
    fun aStuckCallsEndLetsGoOnlyBehindTheCamera() {
        capturing()
        stack.capturers[0].stopGate = stopGate
        var done = true
        onWorker { done = camera.close(waitMs = 100, after = { log += "after" }) }
        assertFalse("still stuck", done)
        Thread.sleep(100)
        for (thing in listOf("track1 disposed", "source1 disposed", "textures disposed", "after")) {
            assertFalse("$thing before the stop: $log", log.contains(thing))
        }
        stopGate.countDown()
        assertTrue(ops.drain(2_000))
        assertEquals(
            listOf("stop c1", "dispose c1", "track1 disposed", "source1 disposed", "textures disposed", "after"),
            log.dropWhile { it != "stop c1" },
        )
    }

    // --- the camera's frames stop at once ---

    /**
     * Every way the camera is stopped, with its capture still running on the camera's thread (its stop stuck behind it):
     * from that moment none of its frames reach the source, and the black frames that take their place still do.
     */
    @Test
    fun theCamerasFramesStopTheMomentItsStopIsDecided() {
        // The ways that keep the call's video going (black frames in the camera's place), and those that end it.
        val blackAfter = setOf("Camera off", "the camera failing", "a switch error after Camera off and on")
        val ways = listOf<Pair<String, CallCameraTest.() -> Unit>>(
            "Camera off" to { onWorker { camera.setWanted(false, active = true) } },
            "video stopped" to { onWorker { camera.stop() } },
            "a new track" to { onWorker { camera.track(true) } },
            "the camera failing" to {
                stack.capturers[0].stopped()
                flushWorker()
            },
            "a switch error after Camera off and on" to {
                onWorker { camera.switch {} }
                settleUntil { stack.capturers[0].switchError != null }
                onWorker { camera.setWanted(false, active = true) }
                onWorker { camera.setWanted(true, active = true) }
                stack.noCamera = true // the fresh camera can't be had: off, black frames
                stack.capturers[0].switchError!!.invoke("failed")
                flushWorker()
            },
            "the call's end" to { onWorker { camera.close(waitMs = 50) } },
        )
        for ((name, way) in ways) {
            val t = CallCameraTest()
            try {
                t.capturing()
                val cam = t.stack.capturers[0]
                cam.frame()
                assertEquals("$name: capturing", listOf("c1"), t.frames)
                cam.stopGate = t.stopGate
                way(t)
                cam.frame() // the camera's thread is still in its capture: the stop is stuck behind it
                assertEquals("$name: no frame of the stopped camera", listOf("c1"), t.frames.filter { it.startsWith("c") })
                if (name in blackAfter) {
                    t.ticker.tick()
                    t.flushWorker()
                    assertTrue("$name: the black frames still go: ${t.frames}", t.frames.any { it.startsWith("black") })
                }
            } finally {
                t.tearDown()
            }
        }
    }

    /** Camera off, then on: the camera's frames go again once its start is decided. */
    @Test
    fun cameraOnLetsItsFramesThroughAgain() {
        capturing()
        val cam = stack.capturers[0]
        onWorker { camera.setWanted(false, active = true) }
        cam.frame()
        onWorker { camera.setWanted(true, active = true) }
        settle()
        cam.frame()
        assertEquals(listOf("c1"), frames)
    }

    /**
     * The gate opens on the worker the moment Camera on is decided, not when its start runs on the camera's thread: a
     * gate opened inside the queued start, after its generation check, could be opened just after a Camera off shut it.
     */
    @Test
    fun cameraOnOpensTheGateBeforeItsStartRuns() {
        capturing()
        val cam = stack.capturers[0]
        onWorker { camera.setWanted(false, active = true) }
        val hold = holdTheCameraThread()
        onWorker { camera.setWanted(true, active = true) }
        cam.frame()
        hold.countDown()
        settle()
        assertEquals(listOf("c1"), frames.filter { it.startsWith("c") })
    }

    /**
     * Camera on then off while its start waits behind the camera's thread: the gate opened by Camera on is shut again by
     * Camera off on the worker, and the start that then never runs cannot open it. Opening the gate inside the queued
     * start instead would race its generation check.
     */
    @Test
    fun aStartOvertakenWhileItWaitsLeavesTheGateShut() {
        capturing()
        val cam = stack.capturers[0]
        onWorker { camera.setWanted(false, active = true) }
        val hold = holdTheCameraThread()
        onWorker { camera.setWanted(true, active = true) }
        onWorker { camera.setWanted(false, active = true) }
        hold.countDown()
        settle()
        cam.frame()
        assertEquals("no camera frame reached the source: $frames", emptyList<String>(), frames.filter { it.startsWith("c") })
    }

    /**
     * A switch error that restarts the camera (Camera off and on while it ran) and finds no camera to open: the start
     * Camera on queued, still waiting behind the camera's thread, never runs on the camera let go.
     */
    @Test
    fun aRestartThatFindsNoCameraOvertakesTheStartStillQueued() {
        capturing()
        val cam = stack.capturers[0]
        onWorker { camera.switch {} }
        settleUntil { cam.switchError != null }
        val hold = holdTheCameraThread()
        onWorker { camera.setWanted(false, active = true) }
        onWorker { camera.setWanted(true, active = true) }
        stack.noCamera = true
        cam.switchError!!.invoke("failed")
        flushWorker()
        assertEquals("the camera failing, told", 1, failures.get())
        hold.countDown()
        settle()
        assertEquals("the queued start never ran: $log", 1, log.count { it == "start c1" })
        assertTrue(ticker.blackRunning)
    }

    // --- helpers ---

    /** A camera track with the camera on and its capture started. */
    private fun capturing() {
        onWorker { camera.track(true) }
        onWorker { camera.setWanted(true, active = true) }
        settle()
        check(log.contains("start c1") && !ticker.blackRunning) { "not capturing: $log" }
    }

    /** Runs [block] on the worker; a worker still busy after 2 s throws [TimeoutException]. */
    private fun onWorker(block: () -> Unit) {
        worker.submit(block).get(2, TimeUnit.SECONDS)
    }

    private fun flushWorker() = onWorker {}

    /** The camera's ops and the worker's answers, until both are quiet. */
    private fun settle() {
        repeat(3) {
            check(ops.drain(2_000)) { "the camera's thread is stuck" }
            flushWorker()
        }
    }

    private fun settleUntil(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition()) {
            check(System.nanoTime() < end) { "never: $log" }
            Thread.sleep(5)
        }
    }

    /** An op that holds the camera's thread until the answer is counted down. */
    private fun holdTheCameraThread(): CountDownLatch {
        val hold = CountDownLatch(1)
        ops.run { hold.await(10, TimeUnit.SECONDS) }
        return hold
    }

    /** Simpler than the stack's: `startCapture` is synchronous, `switchCamera` neither answers nor refuses, `dispose` never blocks. */
    private inner class FakeCapturer(private val name: String) : CameraCapturer {
        lateinit var stopped: () -> Unit

        @Volatile var stopGate: CountDownLatch? = null

        @Volatile var stopDelayMs = 0L

        @Volatile var startThrows = false

        @Volatile var switchError: ((String?) -> Unit)? = null

        @Volatile private var passing = false

        /** One frame from the camera, as the stack's camera thread delivers it: into the source only while let through. */
        fun frame() {
            if (passing) frames += name
        }

        override fun initialize() {
            log += "initialize $name"
        }

        override fun frames(open: Boolean) {
            passing = open
        }

        override fun startCapture(width: Int, height: Int, fps: Int) {
            if (startThrows) error("the stack threw")
            log += "start $name"
        }

        override fun stopCapture() {
            stopGate?.await(10, TimeUnit.SECONDS)
            if (stopDelayMs > 0) Thread.sleep(stopDelayMs)
            log += "stop $name"
        }

        override fun dispose() {
            log += "dispose $name"
        }

        override fun switchCamera(name: String, done: (Boolean) -> Unit, error: (String?) -> Unit) {
            log += "switch ${this.name}"
            switchError = error
        }
    }

    private inner class FakeStack : CameraStack<FakeTrack> {
        val capturers = Collections.synchronizedList(mutableListOf<FakeCapturer>())

        /** No camera can be opened (it was taken, or went). */
        @Volatile var noCamera = false
        private var sources = 0
        private var tracks = 0

        override fun createSource(): CameraSource {
            val id = ++sources
            return object : CameraSource {
                override fun feedBlack() {
                    frames += "black$id"
                }

                override fun dispose() {
                    log += "source$id disposed"
                }
            }
        }

        override fun createTrack(source: CameraSource, enabled: Boolean, selfView: Boolean) = FakeTrack(++tracks)

        override fun facings() = setOf(true, false)

        override fun otherCamera(front: Boolean) = "the other camera"

        override fun open(front: Boolean, source: CameraSource, onStopped: () -> Unit): OpenedCamera? {
            if (noCamera) return null
            val c = FakeCapturer("c${capturers.size + 1}")
            c.stopped = onStopped
            capturers += c
            return OpenedCamera(c, front)
        }

        override fun disposeTextures() {
            log += "textures disposed"
        }
    }

    private inner class FakeTrack(private val id: Int) : CameraTrack {
        override fun setEnabled(enabled: Boolean) = Unit

        override fun dispose() {
            log += "track$id disposed"
        }
    }

    /** Ticks only when told: the black frames' state, and the deadlines with their delays. */
    private class FakeTicker : CameraTicker {
        private val running = Collections.synchronizedMap(mutableMapOf<Int, () -> Unit>())
        private var next = 0
        val once = Collections.synchronizedList(mutableListOf<Pair<Long, () -> Unit>>())

        val blackRunning: Boolean get() = running.isNotEmpty()

        /** One tick of every black frames' timer still running. */
        fun tick() = synchronized(running) { running.values.toList() }.forEach { it() }

        override fun every(periodMs: Long, task: () -> Unit): () -> Unit {
            val id = ++next
            running[id] = task
            return { running -= id }
        }

        override fun after(delayMs: Long, task: () -> Unit) {
            once += delayMs to task
        }

        override fun shutdownNow() = Unit
    }
}
