package com.vettid.core.data.vault

import com.vettid.core.data.policy.PinPolicy
import org.junit.Assert.assertEquals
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
            "override suspend fun enroll(pin: String, onStep: (EnrollStep) -> Unit) {" to "requirePinForm(pin)",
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

    /** The credential's creation with the PIN (Release R): its signature spans lines, so its body is found after it. */
    @Test
    fun theCredentialsCreationRefusesAMalformedPinFirst() {
        val i = code.indexOfFirst { it == "override suspend fun createCredential(" }
        assertTrue(i >= 0)
        val body = code.drop(i).indexOfFirst { it == ") = guard {" } + i
        assertEquals("pin?.let { requirePinForm(it) }", code[body + 1])
    }

    /**
     * Every [VaultManager] entry point that takes a PIN is gated, or reaches a gate as named here: a new one fails this test
     * until it is one or the other. Its scope is this file; the managers that send a PIN themselves (the daily check, a name
     * change, the history export, the release update, the wallet) are gated by hand, each with its own test, and the vote
     * release is the one known exception (#17948).
     */
    @Test
    fun noEntryPointTakesAPinWithoutAGate() {
        val text = File("src/main/kotlin/com/vettid/core/data/vault/VaultManager.kt").readText()
        val entries = Regex("""override (?:suspend )?fun (\w+)\(""").findAll(text)
            .filter { Regex("""\b(pin|newPin)\s*:""").containsMatchIn(parameters(text, it.range.last + 1)) }
            .map { it.groupValues[1] }
            .toSet()
        val gated = setOf(
            "finishMove", "changePin", "newCredential", "recoveryOpen", "resumeLostOk", "deleteVault", "renewPhoneSecret",
            "transferApprove", "changePassword", "enroll", "createCredential",
        )
        val reachesAGate = mapOf(
            // unlockOnce, then unlockStep's gate.
            "unlock" to "unlockStep",
            "unlockWithCheck" to "unlockStep",
            "unlockCancellingRecovery" to "unlockStep",
            "recoveryUnlock" to "unlockStep",
            // The release update's own: ReleaseUpdate checks the PIN before its lock; its unlock is unlockStep.
            "returnToPreviousRelease" to "ReleaseUpdate.returnToPrevious",
            // Enrolment: sent only from enroll's run (gated); a resume has no PIN.
            "post" to "enroll",
            // Compares a request already posted with this PIN: sends nothing.
            "postedHere" to "sends nothing",
        )
        assertEquals(emptySet<String>(), entries - gated - reachesAGate.keys)
        assertEquals("no stale names", emptySet<String>(), (gated + reachesAGate.keys) - entries)
    }

    /** The parameter list that starts at [from] (just after its `(`), to its own `)`: a lambda type's `(…)` is inside it. */
    private fun parameters(text: String, from: Int): String {
        var depth = 1
        var i = from
        while (i < text.length && depth > 0) {
            when (text[i]) {
                '(' -> depth++
                ')' -> depth--
            }
            i++
        }
        return text.substring(from, i - 1)
    }
}
