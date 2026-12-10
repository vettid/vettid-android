package com.vettid.core.attestation.releaselog

/**
 * The release log values each channel pins (VAULT-MESSAGING §11.10.1 "What is pinned", ANDROID-PLAN §4 "The release log
 * check"): the channel's Rekor v1 host, its TrustedRoot (a file of vettid.org `vault/release-log/<channel>/`, byte for
 * byte) and its cutover serial. Built in, never fetched, never overridable, changed only by an app release.
 *
 * Neither channel is pinned yet: vettid.org holds no production TrustedRoot, and staging's cutover serial is not set.
 * Until they are, no build runs the check, and `:app:checkReleaseLogPinned` (run before signing on every release path)
 * fails while [PRODUCTION_PINNED] is false, so no production build ships without it. Pinning production sets
 * [PRODUCTION] and [PRODUCTION_PINNED] together (`ReleaseLogPinnedTest` holds them in step).
 */
object ReleaseLogPinned {
    /** Production's Rekor v1 host (Sigstore's public instance). */
    const val PRODUCTION_HOST: String = "rekor.sigstore.dev"

    /** Staging's Rekor v1 host (Sigstore's staging instance). */
    const val STAGING_HOST: String = "rekor.sigstage.dev"

    /** Production's cutover serial (VAULT-RELEASES §7.1: 1, from the first production build). */
    const val PRODUCTION_FROM_SERIAL: Long = 1

    /** Whether production builds carry their pins: read by `:app:checkReleaseLogPinned`. */
    const val PRODUCTION_PINNED: Boolean = false

    /** Production's pins; null until its TrustedRoot is published in vettid.org `vault/release-log/production/`. */
    val PRODUCTION: ReleaseLogPins? = null

    /** The `staging` build type's pins; null until staging's cutover serial is set. */
    val STAGING: ReleaseLogPins? = null
}
