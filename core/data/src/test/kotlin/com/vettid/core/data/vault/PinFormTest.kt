package com.vettid.core.data.vault

import com.vettid.core.data.policy.PinPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** (#17934) The data layer's refusal of a PIN not of the vault's form, by what it does. */
class PinFormTest {
    private val bad = listOf("", "12345", "1".repeat(33), "12345a", "١٢٣٤٥٦", " 123456", "123 456")
    private val good = listOf("975310", "1".repeat(32), "0000000")

    @Test
    fun anUnlockIsRefusedForAMalformedPin() {
        for (p in bad) assertEquals(p, UnlockAttempt.Failed(FailureKind.OTHER, PinPolicy.CODE_NOT_WELL_FORMED), pinFormRefused(p))
        for (p in good) assertNull(p, pinFormRefused(p))
    }

    @Test
    fun anOperationThrowsForAnyMalformedPin() {
        for (p in good) requirePinForm(p)
        requirePinForm("975310", "246813")
        for (p in bad) {
            for (pins in listOf(arrayOf(p), arrayOf("975310", p), arrayOf(p, "975310"))) {
                try {
                    requirePinForm(*pins)
                    fail("not refused: ${pins.toList()}")
                } catch (e: VaultFailure) {
                    assertEquals(FailureKind.OTHER, e.kind)
                    assertEquals(PinPolicy.CODE_NOT_WELL_FORMED, e.code)
                }
            }
        }
    }

    @Test
    fun theCharacterFormIsTheSameRule() {
        for (p in bad) assertEquals(p, false, PinPolicy.wellFormed(p.toCharArray()))
        for (p in good) assertEquals(p, true, PinPolicy.wellFormed(p.toCharArray()))
    }
}
