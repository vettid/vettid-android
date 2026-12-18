package com.vettid.core.relay

import com.vettid.core.crypto.Ed25519PrivateKey
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration

/**
 * A relay's `retry_after` is waited for at most an hour ([RelayException.waitMs]), as the vault and the Go client take it: a
 * relay, or a proxy in front of it, that asks for days must not stop the app collecting for days. None or a negative one is
 * no wait (the caller's backoff applies).
 */
class RelayWaitTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun refusal(retryAfter: Int) = RelayException(429, "rate_limited", "", retryAfter)

    @Test
    fun aRetryAfterIsTakenAsAtMostAnHour() {
        for ((asked, ms) in listOf(
            Int.MAX_VALUE to 3_600_000L,
            1_000_000 to 3_600_000L,
            3_601 to 3_600_000L,
            3_600 to 3_600_000L,
            30 to 30_000L,
            1 to 1_000L,
            0 to 0L,
            -5 to 0L,
        )) {
            assertEquals("retry_after $asked", ms, refusal(asked).waitMs)
        }
    }

    /** Thrown by the test's sleep to end the collector's loop at its first pause. */
    private class Paused : RuntimeException()

    /** The collector's pause after one round refused with [answer]. */
    private fun pauseAfter(answer: MockResponse): Long = runBlocking {
        server.enqueue(answer)
        val sleeps = mutableListOf<Long>()
        // One attempt: the client retries a wait of 30 s or less itself, and the collector's own pause is what is measured.
        val client = RelayClient(server.url("/").toString(), Ed25519PrivateKey.generate(), OkHttpClient(), maxAttempts = 1, sleep = {})
        val collector = MailboxCollector(client, wait = Duration.ZERO, sleep = {
            sleeps += it
            throw Paused()
        })
        try {
            collector.run {}
        } catch (_: Paused) {
            // the first pause
        }
        sleeps.single()
    }

    private fun refused(body: String, header: String? = null) =
        MockResponse.Builder().code(429).body(body).apply { if (header != null) addHeader("Retry-After", header) }.build()

    /** A collect refused with a `retry_after` of 1,000,000 s (about 11.5 days) pauses the collector for an hour, not days. */
    @Test
    fun aCollectorWaitsAtMostAnHourForAHugeRetryAfter() {
        val ms = pauseAfter(refused("""{"code":"rate_limited","message":"","retry_after":1000000}"""))
        assertTrue("paused $ms ms", ms in 3_600_000L until 3_600_250L)
    }

    /** The same from a `Retry-After` header, the body carrying no `code`. */
    @Test
    fun aCollectorWaitsAtMostAnHourForAHugeRetryAfterHeader() {
        val ms = pauseAfter(refused("slow down", header = "1000000"))
        assertTrue("paused $ms ms", ms in 3_600_000L until 3_600_250L)
    }

    /** A `retry_after` past an Int (and past a Long) is the hour too, not no wait. */
    @Test
    fun aRetryAfterPastAnIntIsTheHour() {
        for (asked in listOf("99999999999", "99999999999999999999999")) {
            val ms = pauseAfter(refused("""{"code":"rate_limited","message":"","retry_after":$asked}"""))
            assertTrue("retry_after $asked: paused $ms ms", ms in 3_600_000L until 3_600_250L)
            val header = pauseAfter(refused("slow down", header = asked))
            assertTrue("Retry-After $asked: paused $header ms", header in 3_600_000L until 3_600_250L)
        }
    }

    /** A wait within the hour is kept as asked. */
    @Test
    fun aCollectorWaitsAShorterRetryAfterAsAsked() {
        val ms = pauseAfter(refused("""{"code":"rate_limited","message":"","retry_after":120}"""))
        assertTrue("paused $ms ms", ms in 120_000L until 120_250L)
    }

    /** A negative or zero `retry_after` is no wait: the collector's own backoff (first round: 0.25 to 0.5 s). */
    @Test
    fun aNegativeOrZeroRetryAfterIsTheBackoff() {
        for (asked in listOf(-5, 0)) {
            val ms = pauseAfter(refused("""{"code":"rate_limited","message":"","retry_after":$asked}"""))
            assertTrue("retry_after $asked: paused $ms ms", ms in 250L..500L)
        }
    }
}
