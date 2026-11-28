package com.vettid.core.data.vault

import com.vettid.core.data.policy.PinPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * (#17934) A PIN not of the vault's form ([PinPolicy.wellFormed]) is refused at the data layer, before anything is sent or
 * locked, at every [VaultManager] entry point that takes a PIN the member already has: whatever screen typed it (the daily
 * check, a name change and the history export refuse it in their own managers, each with its own test; the release update
 * checks it before its lock). [VaultManager] has no unit
 * test harness, so its lines are read from the source (as [VaultGoneWiringTest] does): each entry point's first line is the
 * refusal, so nothing comes before it. Each case fails when its line is taken out, moved down, or given another PIN.
 */
class PinFormWiringTest {
    /** The source without comments, one trimmed line each. */
    private val code: List<String> = File("src/main/kotlin/com/vettid/core/data/vault/VaultManager.kt").readLines()
        .map { it.substringBefore("//").trim() }
        .filterNot { it.isEmpty() || it.startsWith("*") || it.startsWith("/*") }

    /** The first code line after the one that starts with [start]. */
    private fun firstLineOf(start: String): String {
        val i = code.indexOfFirst { it.startsWith(start) }
        assertTrue("found: $start", i >= 0)
        return code[i + 1]
    }

    @Test
    fun everyEntryPointRefusesAMalformedPinFirst() {
        val cases = listOf(
            // Every unlock goes through unlockStep: the unlock screen's, the daily check's, a recovery's cancel, the
            // recovery's unlock, the release update's, the move's own.
            "private suspend fun unlockStep(" to "pinFormRefused(pin)?.let { return StepOutcome(it) }",
            "override suspend fun finishMove(pin: String, taken: Int?): UnlockAttempt {" to "pinFormRefused(pin)?.let { return it }",
            "override suspend fun changePin(pin: String, newPin: String) = guard {" to "requirePinForm(pin, newPin)",
            "override suspend fun changePin(pin: String, newPin: String, password: String) = guard {" to "requirePinForm(pin, newPin)",
            "override suspend fun newCredential(pin: String, password: String, newPassword: String) = guard {" to "requirePinForm(pin)",
            "override suspend fun recoveryOpen(pin: String, password: String): RecoveryOpenOutcome = guard {" to "requirePinForm(pin)",
            "override suspend fun resumeLostOk(pin: String): RecoveryOpenOutcome = guard {" to "requirePinForm(pin)",
            "override suspend fun deleteVault(pin: String, password: String) {" to "requirePinForm(pin)",
            "override suspend fun renewPhoneSecret(pin: String, password: String): Unit = guard {" to "requirePinForm(pin)",
            "override suspend fun transferApprove(transferId: String, pin: String, password: String, signer: String?): Boolean {" to
                "requirePinForm(pin)",
            "override suspend fun changePassword(password: String, newPassword: String, pin: String?) = guard {" to
                "pin?.let { requirePinForm(it) }",
        )
        for ((start, first) in cases) {
            if (start.startsWith("private suspend fun unlockStep(")) {
                // Its parameters first: the refusal is the first line of the body.
                val i = code.indexOfFirst { it.startsWith(start) }
                val body = code.drop(i).indexOfFirst { it == "): StepOutcome {" } + i
                assertEquals(start, first, code[body + 1])
            } else {
                assertEquals(start, first, firstLineOf(start))
            }
        }
    }

    /** The two helpers refuse exactly what [PinPolicy.wellFormed] refuses, with one code. */
    @Test
    fun theRefusalIsTheVaultPinsForm() {
        assertTrue(
            code.contains(
                "if (PinPolicy.wellFormed(pin)) null else UnlockAttempt.Failed(FailureKind.OTHER, PinPolicy.CODE_NOT_WELL_FORMED)",
            ),
        )
        assertTrue(
            code.contains(
                "if (!pins.all(PinPolicy::wellFormed)) throw VaultFailure(FailureKind.OTHER, PinPolicy.CODE_NOT_WELL_FORMED)",
            ),
        )
        // The forms the helpers refuse (PoliciesTest holds the rule itself).
        for (bad in listOf("", "12345", "1".repeat(33), "12345a", "١٢٣٤٥٦", " 123456")) assertFalse(bad, PinPolicy.wellFormed(bad))
        assertTrue(PinPolicy.wellFormed("975310"))
    }
}
