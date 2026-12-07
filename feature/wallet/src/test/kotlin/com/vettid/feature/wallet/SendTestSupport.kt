// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.wallet

import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.wallet.DiscardResult
import com.vettid.core.wallet.FeeEstimates
import com.vettid.core.wallet.SendRequest
import com.vettid.core.wallet.SendResult

/** A foreign testnet address (BIP173's vector) and a mainnet one. */
internal const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
internal const val MAINNET_PAYEE = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"

internal fun sampleReview(
    capRefusal: CapText? = null,
    toFeeSats: Long = 0,
    change: Long = 58_800,
    sendAll: Boolean = false,
) = Review(
    address = PAYEE, payeeSats = 40_000, changeSats = change, feeSats = 1_200, vsize = 200, totalOutSats = 41_200, toFeeSats = toFeeSats,
    sendAll = sendAll, leftBehind = 0, capRefusal = capRefusal,
)

/** The sending core as the screens see it: canned answers, and what was asked. */
internal class FakeEngine : SendEngine {
    var estimates: FeeEstimates = FeeEstimates.Done(mapOf(2 to 12.0, 6 to 5.0, 144 to 1.0))
    var prepared: SendPrepared = SendPrepared.Ready(sampleReview())
    val requests = mutableListOf<SendRequest>()
    val passwords = mutableListOf<String>()

    /** The arrays handed to [approve], by reference: the view model must have wiped them once its call is over (N1). */
    val passwordArrays = mutableListOf<CharArray>()
    var approveResult: SendResult = SendResult.Sent("ab".repeat(32))
    var approveFailure: VaultFailure? = null
    var retryResult: SendResult = SendResult.Sent("ab".repeat(32))
    var checkResult: SendResult = SendResult.NotOnServer
    var unsent = false
    var prepareFailure: Exception? = null
    var discards = 0
    var forgets = 0
    var retries = 0
    var checks = 0

    override suspend fun feeEstimates(walletId: String) = estimates

    /** When set, [prepare] waits here before it answers (a review being prepared). */
    var prepareGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun prepare(walletId: String, request: SendRequest): SendPrepared {
        requests += request
        prepareGate?.await()
        prepareFailure?.let { throw it }
        return prepared
    }

    /** When set, [approve] waits here (inside NonCancellable, like the manager's sign) before it answers. */
    var approveGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    /** Whether the array was intact at the moment the sign ran, and again when it was released. */
    var intactAtSign: Boolean? = null
    var intactAtRelease: Boolean? = null

    override suspend fun approve(password: CharArray): SendResult {
        passwords += String(password)
        passwordArrays += password
        approveGate?.let { gate ->
            intactAtSign = password.none { it == '\u0000' }
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
            intactAtRelease = password.none { it == '\u0000' }
        }
        approveFailure?.let { throw it }
        approveThrows?.let { throw it }
        return approveResult
    }

    override suspend fun retry(walletId: String): SendResult {
        retries++
        return retryResult
    }

    /** A kept transaction may be on the network and no server has said otherwise. */
    var mustCheck = false
    var approveThrows: Exception? = null
    var recent = com.vettid.core.wallet.RecentSends.CLEAR
    var recentLatest: com.vettid.core.wallet.WalletTx? = null
    var recentMore = 0
    var recentAsked = 0
    var recentThrows: Exception? = null

    /** While set, the recent-payments check waits for it. */
    var recentGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    val acknowledged = mutableListOf<String>()

    override suspend fun recentPayments(walletId: String): com.vettid.core.wallet.RecentReport {
        recentAsked++
        recentGate?.await()
        recentThrows?.let { throw it }
        return com.vettid.core.wallet.RecentReport(recent, recentLatest, recentMore)
    }

    override fun acknowledgeRecent(walletId: String) {
        acknowledged += walletId
    }

    override suspend fun checkSent(walletId: String): SendResult {
        checks++
        if (checkResult == SendResult.NotOnServer) mustCheck = false
        return checkResult
    }

    override fun discard(walletId: String): DiscardResult {
        if (mustCheck) return DiscardResult.MUST_CHECK
        discards++
        unsent = false
        return DiscardResult.DROPPED
    }

    override fun needsCheck(walletId: String) = mustCheck

    override fun hasUnsent(walletId: String) = unsent

    override fun forget() {
        forgets++
    }
}
