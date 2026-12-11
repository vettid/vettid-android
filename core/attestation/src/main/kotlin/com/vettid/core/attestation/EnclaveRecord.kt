package com.vettid.core.attestation

import com.vettid.core.attestation.manifest.ReleaseStatus
import com.vettid.core.attestation.releaselog.LoggedEntry
import java.time.Instant

/**
 * The app's checks of an enclave (ANDROID-PLAN 0.1.124 §4 "Attestation in detail"; VAULT-MESSAGING §11.2), in the order
 * the app makes them. Each is one line of the attestation screen.
 */
enum class EnclaveCheck {
    /** The release manifest's format, its signature under a pinned key, its serial not going back (§11.10.1). */
    MANIFEST,

    /**
     * (ANDROID-PLAN 0.1.151) The manifest's entry in the release transparency log, verified offline against the pinned
     * root (VAULT-MESSAGING §11.10.1 "The release log check"). Passed only with the verified entry in the record.
     */
    LOG,

    /** The document's format (a COSE_Sign1, ES384 only) and its certificate chain to the pinned AWS Nitro root. */
    CHAIN,

    /** The document's COSE_Sign1 ES384 signature by the chain's leaf. */
    SIGNATURE,

    /** The descriptor's format, and user_data = SHA-256("vettid/vms/2/etk" ‖ descriptor). */
    KEY,

    /** Less than 26 hours old, at most 5 minutes ahead of the phone's clock. */
    RECENT,

    /** No debug PCRs. */
    NOT_DEBUG,

    /** The descriptor's `release` equals PCR0. */
    OWN_RELEASE,

    /** `not_after` in the future and at most 24 h + 5 min after the document. */
    VALIDITY,

    /** PCR0–2 equal to an entry of the manifest. */
    MATCH,
}

/** One line's state. "Passed" only with a recorded pass; anything not run is [NOT_RUN]. */
enum class CheckResult { PASSED, FAILED, NOT_RUN }

/** Why a verification whose ten checks all passed was still refused (ANDROID-PLAN 0.1.124: "Every check passed, but…"). */
enum class EnclaveRefusal {
    /** The release is not `active`, and this was an enrollment. */
    NOT_ACTIVE,

    /** The release is older than one this phone has unlocked into (§11.10.6). */
    OLDER_RELEASE,

    /** The verified descriptor names another instance than the one the request would go to. */
    OTHER_INSTANCE,

    /** (STAGING-TIME-SCALE §4 item 4) The release's time scale is one this build does not accept. */
    TIME_SCALE,
}

/**
 * The record of one verification of the enclave instance the vault runs on: each check's result, the values the attestation
 * screen shows, and when it was made. Public material only: nothing of the account, the phone or a secret.
 *
 * A value is in the record only once what carries it has been read; whether it may be shown plainly is [verified] of the
 * checks it rests on (the screen says "Not verified" otherwise).
 */
data class EnclaveRecord(
    val at: Instant,
    val results: Map<EnclaveCheck, CheckResult>,
    /** The manifest's signing key id and serial: once [EnclaveCheck.MANIFEST] passed. */
    val manifestKeyId: String? = null,
    val manifestSerial: Long? = null,
    val pcr0: String? = null,
    val pcr1: String? = null,
    val pcr2: String? = null,
    /** The attestation document's timestamp. */
    val attestedAt: Instant? = null,
    /** The descriptor's `not_after`. */
    val notAfter: Instant? = null,
    /** The matching manifest entry: once [EnclaveCheck.MATCH] passed. */
    val releaseNumber: Long? = null,
    val releaseStatus: ReleaseStatus? = null,
    val releaseEndsAt: Instant? = null,
    val refusal: EnclaveRefusal? = null,
    /** The manifest's verified release log entry: once [EnclaveCheck.LOG] passed. */
    val loggedEntry: LoggedEntry? = null,
) {
    /**
     * Line [c]'s state. Line 2 reads "Not checked" without a verified entry even where the run went past it (a build that
     * pins no log, or a record from before the check), so "Passed" is never shown for a log that was not checked.
     */
    fun result(c: EnclaveCheck): CheckResult {
        val r = results[c] ?: return CheckResult.NOT_RUN
        return if (c == EnclaveCheck.LOG && r == CheckResult.PASSED && loggedEntry == null) CheckResult.NOT_RUN else r
    }

    /** Every one of [checks] passed. */
    fun verified(vararg checks: EnclaveCheck): Boolean = checks.all { result(it) == CheckResult.PASSED }

    /** The check that failed, or null. */
    val failed: EnclaveCheck? get() = EnclaveCheck.entries.firstOrNull { result(it) == CheckResult.FAILED }

    /** Every check passed (line 2 only with its verified entry: never while it reads "Not checked"). */
    val allPassed: Boolean get() = EnclaveCheck.entries.all { result(it) == CheckResult.PASSED }

    /**
     * Every check ran and none failed: line 2 also when this build does not check the log (it reads "Not checked"). A
     * refusal comes only after such a run ([refusal]).
     */
    val completed: Boolean get() = EnclaveCheck.entries.all { results[it] == CheckResult.PASSED }

    companion object {
        /**
         * The results when [passed] passed, in order, and the next one failed (null: none failed); every later check is
         * [CheckResult.NOT_RUN]. Built only this way, so "Passed" never follows a check that did not pass.
         */
        fun results(passed: Int, failed: Boolean): Map<EnclaveCheck, CheckResult> = EnclaveCheck.entries.associateWith {
            when {
                it.ordinal < passed -> CheckResult.PASSED
                failed && it.ordinal == passed -> CheckResult.FAILED
                else -> CheckResult.NOT_RUN
            }
        }

        /** A manifest refused (its signature, key, format or serial): line 1 failed, nothing else checked. */
        fun manifestFailed(at: Instant): EnclaveRecord = EnclaveRecord(at, results(0, failed = true))

        /**
         * A manifest the release log check refused [e] (ANDROID-PLAN 0.1.151): line 1 passed, with the key id and serial
         * of the manifest whose signature verified, line 2 failed and nothing else checked; a fault of the served document
         * itself (a high-s `sig`, say) fails line 1 instead (`ReleaseLogReason.attestationLine`).
         */
        fun logFailed(at: Instant, e: AttestationException.ReleaseLog, keyId: String?, serial: Long?): EnclaveRecord =
            if (e.reason.attestationLine != 2) {
                manifestFailed(at)
            } else {
                EnclaveRecord(at, results(1, failed = true), manifestKeyId = keyId, manifestSerial = serial)
            }
    }
}

/** Where a verification's record goes: the phone keeps the last one (ANDROID-PLAN §5 "What the phone keeps"). */
fun interface EnclaveRecords {
    fun record(r: EnclaveRecord)
}

/** A verification: the verified enclave, or the failure; and its record either way. */
class EnclaveVerification(private val verified: VerifiedEnclave?, private val failure: AttestationException?, val record: EnclaveRecord) {
    /** The verified enclave, or the failure thrown. */
    fun enclave(): VerifiedEnclave = verified ?: throw (failure ?: AttestationException.Format("verification"))
}
