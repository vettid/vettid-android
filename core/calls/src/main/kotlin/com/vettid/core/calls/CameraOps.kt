package com.vettid.core.calls

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * (GC #22278 item 5) The capturer's own calls, in order, on a thread of their own: never on the engine's worker. The stack's
 * `stopCapture()` waits while a camera session is opening (an unanswered switch until the stack's 10 s open timeout, or
 * longer on a stuck camera), and on the worker every later job (hang-up's close included) queued behind it. Here only the
 * camera waits. The ops keep their order: a stop, a dispose and a later start of another capturer never cross.
 */
internal class CameraOps(
    private val exec: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vettid-call-camera") },
) {
    /** Queues [op]; one that throws is dropped (each op on its own, as the stack's calls were). After [shutdown], nothing. */
    fun run(op: () -> Unit) {
        try {
            exec.execute { runCatching(op) }
        } catch (_: RejectedExecutionException) {
            // Shut down: the call is over, nothing of the camera runs again.
        }
    }

    /** Waits up to [ms] for every op queued so far: true once they have all run, false when the camera is still busy. */
    fun drain(ms: Long): Boolean {
        val mark = try {
            exec.submit {}
        } catch (_: RejectedExecutionException) {
            return exec.awaitTermination(ms, TimeUnit.MILLISECONDS)
        }
        return try {
            mark.get(ms, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        }
    }

    /** No more ops; those queued still run. */
    fun shutdown() = exec.shutdown()
}
