package com.vettid.core.calls

/**
 * (C4, GC #22003) One camera switch at a time, and its outcome judged against the capture it was started on. The stack
 * answers a second switch while one runs with an error ("Camera switch already in progress"), which is no camera
 * failure; nor is an error that comes after the capture it was for has stopped or been replaced. Used on the engine's
 * worker only; kept apart from the stack so that it is tested on the JVM.
 *
 * (GC #22021 item 1) A switch the stack never answers (its open timeout, then a stop that waits) holds the next one back
 * for [timeoutMs] only: after that a tap starts a new switch, and the old one's late answer does not end it.
 */
internal class CameraSwitch(private val now: () -> Long, private val timeoutMs: Long = TIMEOUT_MS) {
    /** A switch is running: another tap does nothing. */
    val switching: Boolean get() = running != NONE && now() - startedAt < timeoutMs

    private var running = NONE
    private var nextId = 0
    private var startedAt = 0L

    /** A switch may start now (none running). Its id, or [NONE] when one is running. */
    fun begin(): Int {
        if (switching) return NONE
        running = ++nextId
        startedAt = now()
        return running
    }

    /** The stack switched (switch [id]). */
    fun done(id: Int) {
        if (id == running) running = NONE
    }

    /**
     * The stack refused or failed switch [id], begun on capture [startedGen]. [same] is whether its capturer is still the
     * one in use, [capturing] whether a capture runs now, [captureGen] the capture now.
     */
    fun error(id: Int, startedGen: Int, captureGen: Int, capturing: Boolean, same: Boolean): SwitchError {
        val current = id == running
        if (current) running = NONE
        return when {
            !same -> SwitchError.NONE
            // (GC #22019) Its capture stopped, the camera off: the capturer may be left on the other camera; let go.
            !capturing -> SwitchError.LET_GO
            // (GC #22027 item 2) The camera turned off and on meanwhile: the capture restarted on a camera that may be
            // either one, so it is started again from a fresh capturer. Not a failure.
            startedGen != captureGen -> SwitchError.RESTART
            // Ours, for its own running capture: the camera failing.
            current -> SwitchError.FAILED
            // An older switch's late answer on the same capture: a newer switch decides.
            else -> SwitchError.NONE
        }
    }

    companion object {
        const val NONE = 0

        /** Above the stack's own camera open timeout (10 s). */
        const val TIMEOUT_MS = 15_000L
    }
}

/** What a switch error means for the camera ([CameraSwitch.error]). */
internal enum class SwitchError { NONE, FAILED, LET_GO, RESTART }
