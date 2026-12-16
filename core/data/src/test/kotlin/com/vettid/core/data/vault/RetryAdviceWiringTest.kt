package com.vettid.core.data.vault

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * (Owner a, #28178) The lost-ok unlock's `retry` wait reaches its outcome on both paths. [VaultManager] has no unit test
 * harness, so its lines are read from the source (as [PinFormWiringTest] does): the plain path's refusal goes through
 * [lostOkRefusal]; with a reuse record each identity's refusal keeps the wait by [retryAdviceSeconds], and the outcome takes
 * the last refusal's ([LostOk.Result.NoneOk]). Each case fails when its wiring is taken out.
 */
class RetryAdviceWiringTest {
    /** The source without comments, one trimmed line each. */
    private val code: List<String> = File("src/main/kotlin/com/vettid/core/data/vault/VaultManager.kt").readLines()
        .map { it.substringBefore("//").trim() }
        .filterNot { it.isEmpty() || it.startsWith("*") || it.startsWith("/*") }

    /**
     * The lines of the function whose declaration starts with [start], up to the next private or internal function (an
     * object's own `override fun` inside it, as [LostOk.Ports]', is part of it).
     */
    private fun body(start: String): List<String> {
        val i = code.indexOfFirst { it.startsWith(start) }
        assertTrue("found: $start", i >= 0)
        val end = code.drop(i + 1).indexOfFirst { Regex("""^(private|internal) (suspend )?fun """).containsMatchIn(it) }
        return if (end < 0) code.drop(i) else code.subList(i, i + 1 + end)
    }

    @Test
    fun thePlainLostOkUnlockKeepsTheWait() {
        val b = body("override suspend fun resumeLostOk(")
        assertTrue(b.any { it == "!u.ok -> lostOkRefusal(u.result.code, u.result.retryAfterSeconds, local.recoveryAttemptsUsed)" })
    }

    @Test
    fun eachIdentitysRefusalKeepsTheWait() {
        val b = body("private suspend fun lostOkUnlock(")
        val refused = "LostOkAnswer.Refused(u.result.code ?: CODE_RETRY, retryAdviceSeconds(u.result.code, u.result.retryAfterSeconds))"
        assertTrue(b.any { it == refused })
    }

    @Test
    fun theReuseOutcomeTakesTheLastRefusalsWait() {
        val b = body("private suspend fun reuseLostOk(")
        assertTrue(b.any { it == "retryAfterSeconds = result.retryAfterSeconds," })
    }
}
