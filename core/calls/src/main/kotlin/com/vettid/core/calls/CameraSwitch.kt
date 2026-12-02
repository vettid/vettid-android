package com.vettid.core.calls

/**
 * (C4, GC #22003) One camera switch at a time, and its outcome judged against the capture it was started on. The stack
 * answers a second switch while one runs with an error ("Camera switch already in progress"), which is no camera
 * failure; nor is an error that comes after the capture it was for has stopped or been replaced. Used on the engine's
 * worker only; kept apart from the stack so that it is tested on the JVM.
 */
internal class CameraSwitch {
    /** A switch is running: another tap does nothing. */
    var switching = false
        private set

    private var forCapture = -1

    /** A switch may start now (none running): it is for capture [captureGen]. */
    fun begin(captureGen: Int): Boolean {
        if (switching) return false
        switching = true
        forCapture = captureGen
        return true
    }

    /** The stack switched. */
    fun done() {
        switching = false
    }

    /**
     * The stack refused or failed the switch: whether that is the camera failing, i.e. the switch is ours and its
     * capture ([captureGen]) is still the one running.
     */
    fun error(captureGen: Int, capturing: Boolean): Boolean {
        val ours = switching && forCapture == captureGen && capturing
        switching = false
        return ours
    }
}
