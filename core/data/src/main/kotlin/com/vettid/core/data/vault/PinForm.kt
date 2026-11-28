package com.vettid.core.data.vault

import com.vettid.core.data.policy.PinPolicy

/**
 * (#17934) A PIN not of the vault's form (§11.3, [PinPolicy.wellFormed]) is refused at the data layer, before anything is sent
 * or locked: no screen can skip it. Every screen checks it first, so this is never shown in practice; the vault would refuse
 * it too. Null when [pin] is well formed.
 */
internal fun pinFormRefused(pin: String): UnlockAttempt.Failed? =
    if (PinPolicy.wellFormed(pin)) null else UnlockAttempt.Failed(FailureKind.OTHER, PinPolicy.CODE_NOT_WELL_FORMED)

/** As [pinFormRefused], thrown: for the operations that answer with a [VaultFailure]. */
internal fun requirePinForm(vararg pins: String) {
    if (!pins.all(PinPolicy::wellFormed)) throw VaultFailure(FailureKind.OTHER, PinPolicy.CODE_NOT_WELL_FORMED)
}
