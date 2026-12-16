package com.vettid.core.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The lost-ok unlock's refusal ([lostOkRefusal]): a `retry` keeps its relay's wait, as advice, at most an hour. */
class LostOkRefusalTest {
    @Test
    fun aRetryKeepsItsWait() {
        val o = lostOkRefusal("retry", 120, 2)
        assertEquals("retry", o.code)
        assertEquals(120L, o.retryAfterSeconds)
        assertTrue(o.opened)
        assertFalse(o.attemptUsed)
        assertEquals(2, o.used)
    }

    @Test
    fun aRetryOfMoreThanAnHourShowsAnHour() = assertEquals(3600L, lostOkRefusal("retry", 7200, 2).retryAfterSeconds)

    @Test
    fun anotherRefusalHasNoWait() = assertEquals(0L, lostOkRefusal("bad_pin", 30, 2).retryAfterSeconds)

    /** No code reads as `retry`, as before, but with no wait: the vault named none. */
    @Test
    fun noCodeIsARetryWithoutAWait() {
        val o = lostOkRefusal(null, 120, null)
        assertEquals("retry", o.code)
        assertEquals(0L, o.retryAfterSeconds)
    }
}
