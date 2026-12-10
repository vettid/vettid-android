package com.vettid.core.attestation.releaselog

import org.junit.Assert.assertEquals
import org.junit.Test

/** `:app:checkReleaseLogPinned` reads [ReleaseLogPinned.PRODUCTION_PINNED]: it says whether production carries its pins. */
class ReleaseLogPinnedTest {
    @Test
    fun theFlagIsThePins() {
        assertEquals(ReleaseLogPinned.PRODUCTION != null, ReleaseLogPinned.PRODUCTION_PINNED)
        ReleaseLogPinned.PRODUCTION?.let {
            assertEquals(ReleaseLogPinned.PRODUCTION_HOST, it.host)
            assertEquals(ReleaseLogPinned.PRODUCTION_FROM_SERIAL, it.fromSerial)
        }
        ReleaseLogPinned.STAGING?.let { assertEquals(ReleaseLogPinned.STAGING_HOST, it.host) }
    }
}
