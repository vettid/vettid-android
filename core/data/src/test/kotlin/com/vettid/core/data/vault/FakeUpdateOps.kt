package com.vettid.core.data.vault

/** One unlock as the ops saw it. */
internal data class UpdateCall(val pin: String, val approve: Long?, val abandon: Boolean)

/** A release update's ops for the manager tests: unlock results queued in [results], each lock and unlock logged. */
internal class FakeUpdateOps : ReleaseUpdateOps {
    val log = mutableListOf<String>()
    var guid = true

    val unlocks = mutableListOf<UpdateCall>()
    val results = ArrayDeque<UpdateStepResult>()
    var offer: ReleaseUpdateOffer? = null
    var due = false
    var lockFails: VaultFailure? = null
    var abandonable = true

    /** Unlocks that report `release_starting` through the API client's callback before answering. */
    var startingCallbacks = 0

    /** Runs right after such a report, while the unlock still waits. */
    var whileStarting: () -> Unit = {}

    override suspend fun offer() = offer

    /** The release the vault is on now (Rule 3: an offer counts only for it). */
    var release: Long? = 4

    override fun releaseNumber() = release

    override fun ownerCheckDue() = due

    var changeUnresolved = false

    override fun changeUnresolved() = changeUnresolved

    override suspend fun lock() {
        log += "lock"
        lockFails?.let { throw it }
    }

    /** What [pinGeneration] reads; [taken] records the reading each unlock's PIN came with. */
    var generation = 0
    val taken = mutableListOf<Int>()

    override fun pinGeneration() = generation

    override suspend fun unlock(pin: TakenPin, approve: ReleaseView?, abandon: Boolean, onStarting: (Long) -> Unit): UpdateStepResult {
        // As the vault manager: nothing is sent with a PIN taken before which PIN the vault expects moved.
        taken += pin.generation
        if (pin.generation != generation) {
            log += "refused"
            return UpdateStepResult.Failed(FailureKind.CREDENTIAL_UNSETTLED, ReleaseUpdateManager.CODE_PIN_TAKEN_BEFORE)
        }
        log += "unlock"
        unlocks += UpdateCall(pin.pin, approve?.number, abandon)
        if (startingCallbacks > 0) {
            startingCallbacks--
            onStarting(5)
            whileStarting()
        }
        return results.removeFirstOrNull() ?: UpdateStepResult.Opened
    }

    override fun canAbandon() = abandonable

    /** The stored marker of an unconfirmed move (ANDROID-PLAN 0.1.54). */
    var marker: MoveUnconfirmed? = null

    override fun moveMarker() = marker
}
