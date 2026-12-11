package com.vettid.core.attestation.releaselog

/**
 * What the member is told when the release log check fails (VAULT-MESSAGING §11.10.1). Both apps map each failure to
 * the same one of these.
 */
enum class ReleaseLogMessage {
    /**
     * "Update the app to continue": this build cannot check the release list and a newer one can (a log or key the
     * pinned root lacks, or a `dsse` entry of an `apiVersion` this build does not accept).
     */
    UPDATE_APP,

    /** "VettID's release list could not be checked against the public log", with Try again: every other failure. */
    COULD_NOT_CHECK,
}

/**
 * Why the release log check refused a manifest: the check's own reason, in the check's order, which the tests assert so
 * that no vector passes by failing an earlier step. A failure means the manifest is not trusted.
 */
enum class ReleaseLogReason {
    // 1. The serial and `sig`.
    MANIFEST_SIG_HIGH_S,
    MANIFEST_KEY_UNKNOWN,

    /** The parsed manifest handed to the check is not the served document's (a caller's mistake). */
    MANIFEST_MISMATCH,
    SERIAL_BELOW_CUTOVER,

    // 2. The bundle.
    TLOG_MISSING,
    TLOG_TOO_LARGE,
    BUNDLE_MALFORMED,
    PAYLOAD_NOT_EMPTY,
    BUNDLE_HAS_CERTIFICATES,
    ENTRY_COUNT,

    // 3. The envelope.
    PAYLOAD_TYPE,
    ENVELOPE_SIGNATURE_COUNT,
    ENVELOPE_SIGNATURE_ENCODING,
    ENVELOPE_SIGNATURE_HIGH_S,
    ENVELOPE_SIGNATURE_INVALID,

    // 4. The entry.
    ENTRY_KIND,
    ENTRY_API_VERSION,
    PAYLOAD_HASH,
    BODY_SIGNATURE_COUNT,
    VERIFIER_KEY,
    BODY_SIGNATURE,

    // 5. The log.
    /** A `logId` the pinned root does not list. */
    LOG_UNKNOWN,

    /** A `logId` the root lists only for another host than the channel's. */
    LOG_NOT_ACCEPTED,

    /** The listed log's key is not an ECDSA P-256 key whose SHA-256 is its `logId`. */
    LOG_KEY_UNSUPPORTED,
    INCLUSION_PROOF,
    CHECKPOINT_MALFORMED,
    CHECKPOINT_MISMATCH,
    CHECKPOINT_ORIGIN,
    CHECKPOINT_KEY_ID,
    CHECKPOINT_TWO_SIGNATURES,
    CHECKPOINT_SIGNATURE,
    SIGNED_ENTRY_TIMESTAMP,
    LOG_KEY_NOT_VALID_AT_TIME,
    ;

    /**
     * The member-facing message (VAULT-MESSAGING §11.10.1, "A failure"). A checkpoint without a signature line under the
     * listed log's key ID, and a listed key outside its validity at the integrated time, are bad log data, not a log
     * this build cannot read: "could not be checked".
     */
    val message: ReleaseLogMessage
        get() = when (this) {
            LOG_UNKNOWN, LOG_NOT_ACCEPTED, LOG_KEY_UNSUPPORTED, ENTRY_API_VERSION -> ReleaseLogMessage.UPDATE_APP
            else -> ReleaseLogMessage.COULD_NOT_CHECK
        }

    /** The attestation screen's line that fails: the served document's own faults line 1, every other failure line 2. */
    val attestationLine: Int
        get() = when (this) {
            MANIFEST_SIG_HIGH_S, MANIFEST_KEY_UNKNOWN, MANIFEST_MISMATCH -> 1
            else -> 2
        }
}
