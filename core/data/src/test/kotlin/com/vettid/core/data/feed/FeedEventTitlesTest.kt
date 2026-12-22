// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.feed

import com.vettid.core.data.R
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.AuthPurpose
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.vault.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The feed titles of ANDROID-PLAN 0.1.52 §4 "Event titles" (approved by the owner 2026-10-19). */
class FeedEventTitlesTest {
    private fun item(kind: String, ref: String? = null, priority: String = "normal", connectionId: String? = null) =
        FeedItem("i", 1, kind, "2026-10-19T12:00:00Z", "active", priority, connectionId = connectionId, ref = ref)

    private val names = FeedNames(
        connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")),
        items = mapOf("01ITEM" to "GitHub token"),
    )

    private fun title(i: FeedItem, details: Boolean = true) = FeedKinds.title(i, names, details)

    @Test
    fun theReleaseRKindsHaveTheirTitles() {
        assertEquals(FeedText(R.string.data_feed_secret_renewed), title(item("device.secret_renewed")))
        assertEquals(FeedText(R.string.data_feed_recovery_completed), title(item("recovery.completed", "01REC")))
        assertEquals(FeedText(R.string.data_feed_counter_unavailable), title(item("recovery.counter_unavailable", priority = "urgent")))
        assertEquals(FeedText(R.string.data_feed_recovery_rollback), title(item("recovery.generation_closed", "4/rollback", "urgent")))

        assertEquals(FeedText(R.string.data_feed_rotation_failed), title(item("identity.rotation_failed", "recovery", "high")))
        assertEquals(
            FeedText(R.string.data_feed_rotate_conflict, listOf(FeedText(literal = "\u2068Sam Lee\u2069"))),
            title(item("identity.rotate_conflict", priority = "high", connectionId = "c1")),
        )
        // Not listed, but titled for the detail sheet of an older list.
        assertEquals(FeedText(R.string.data_feed_pin_changed), title(item("vault.pin_changed")))
        assertEquals(FeedText(R.string.data_feed_credential_recovered), title(item("credential.recovered")))
        assertEquals(FeedText(R.string.data_feed_recovery_device_paired), title(item("recovery.device_paired")))
    }

    /** Decision 2: a failed attempt raises the alarming title; after the member's own recovery, the plain count. */
    @Test
    fun aRecoveryAttemptsTitleFollowsItsPriorityAndOutcome() {
        assertEquals(
            FeedText(R.string.data_feed_recovery_attempt_someone, listOf(3, 10)),
            title(item("recovery.attempt", "2/3/not_success/counter", "urgent")),
        )
        assertEquals(
            FeedText(R.string.data_feed_recovery_attempt_recovered, listOf(4, 10)),
            title(item("recovery.attempt", "2/4/success/counter", "urgent")),
        )
        assertEquals(FeedText(R.string.data_feed_recovery_attempt, listOf(4, 10)), title(item("recovery.attempt", "2/4/success/counter")))
        assertEquals(FeedText(R.string.data_feed_recovery_attempt, listOf(1, 10)), title(item("recovery.attempt", "1/1/not_success/counter")))
        // A ref that does not read: the words without the number.
        assertEquals(FeedText(R.string.data_feed_recovery_attempt_someone_any), title(item("recovery.attempt", "2/3", "urgent")))
        assertEquals(FeedText(R.string.data_feed_recovery_attempt_any), title(item("recovery.attempt", null)))
    }

    @Test
    fun changeRequiredReadsItsRef() {
        val password = item("recovery.change_required", "password", "high")
        val used = item("recovery.change_required", "3", "high")
        assertEquals(FeedText(R.string.data_feed_change_required_password), title(password))
        assertEquals(FeedText(R.string.data_feed_change_required_password_body), FeedKinds.supporting(password, names))
        assertEquals(FeedText(R.string.data_feed_change_required), title(used))
        assertEquals(FeedText(R.string.data_feed_change_required_body), FeedKinds.supporting(used, names))
        assertEquals(FeedText(R.string.data_feed_rotation_failed_body), FeedKinds.supporting(item("identity.rotation_failed"), names))
        assertEquals(
            FeedText(R.string.data_feed_rotate_conflict_body),
            FeedKinds.supporting(item("identity.rotate_conflict", connectionId = "c1"), names),
        )
        assertNull(FeedKinds.supporting(item("recovery.counter_unavailable"), names))
        // The rollback notification's approved second line.
        assertEquals(
            FeedText(R.string.data_feed_recovery_rollback_body),
            FeedKinds.supporting(item("recovery.generation_closed", "4/rollback", "urgent"), names),
        )
    }

    /** AA6 part 2: "An agent read <item>", the no-name form, no name without details (the app-lock cover), and the sheet's action. */
    @Test
    fun anAgentsReadNamesTheItemAndOpensIt() {
        val read = item("leash.item.read", "01ITEM")
        assertEquals(FeedText(R.string.data_feed_leash_item_read, listOf("\u2068GitHub token\u2069")), title(read))
        assertEquals(FeedText(R.string.data_feed_leash_item_read_any), title(read, details = false))
        assertEquals(FeedText(R.string.data_feed_leash_item_read_any), title(item("leash.item.read", "01GONE")))
        assertEquals(FeedText(R.string.data_feed_leash_item_read_any), title(item("leash.item.read", null)))
        assertFalse(FeedKinds.notAvailable("leash.item.read"))
        assertEquals(FeedTarget.Sheet, FeedKinds.target(read))
        assertEquals("01ITEM", FeedKinds.sheetItemId(read, names))
        assertNull(FeedKinds.sheetItemId(item("leash.item.read", "01GONE"), names))
    }

    /** Decision 8: "An agent used <item>" for a run and a proxy; without details (Names only), no item name. */
    @Test
    fun anAgentsRunAndProxyNameTheItem() {
        for (k in listOf("leash.item.run", "leash.item.proxy")) {
            assertEquals(FeedText(R.string.data_feed_leash_item_used, listOf("\u2068GitHub token\u2069")), title(item(k, "01ITEM")))
            assertEquals(FeedText(R.string.data_feed_leash_item_used_any), title(item(k, "01ITEM"), details = false))
            assertEquals(FeedText(R.string.data_feed_leash_item_used_any), title(item(k, "01GONE")))
            assertFalse("$k has its detail sheet", FeedKinds.notAvailable(k))
            assertEquals(FeedTarget.Sheet, FeedKinds.target(item(k, "01ITEM")))
            assertEquals("01ITEM", FeedKinds.sheetItemId(item(k, "01ITEM"), names))
            assertNull(FeedKinds.sheetItemId(item(k, "01GONE"), names))
        }
        assertEquals(FeedText(R.string.data_feed_leash_item_run_detail), FeedKinds.sheetDetail(item("leash.item.run")))
        assertEquals(FeedText(R.string.data_feed_leash_item_proxy_detail), FeedKinds.sheetDetail(item("leash.item.proxy")))
        assertEquals(FeedText(R.string.data_feed_leash_item_read_detail), FeedKinds.sheetDetail(item("leash.item.read")))
        assertNull(FeedKinds.sheetDetail(item("leash.item.changed")))
    }

    @Test
    fun theNewKindsAreKnownAndTheHistoryOnlyOnesAreFlagged() {
        val added = listOf(
            "vault.pin_changed", "device.secret_renewed", "credential.recovered", "recovery.device_paired", "recovery.completed",
            "recovery.attempt", "recovery.change_required", "recovery.counter_unavailable", "identity.rotation_failed",
            "identity.rotate_conflict", "leash.item.run", "leash.item.proxy", "recovery.generation_closed",
        )
        for (k in added) {
            assertTrue(k, FeedKinds.known(k))
            assertFalse(k, title(item(k)).res == R.string.data_feed_unknown)
        }
        assertEquals(setOf("vault.pin_changed", "credential.recovered", "recovery.device_paired"), FeedKinds.HISTORY_ONLY)
        assertFalse(FeedKinds.historyOnly("recovery.completed"))
    }

    @Test
    fun mergedMissedCallsCountCalls() {
        fun missed(count: Int?) = FeedItem("i", 1, "call.missed", "2026-12-22T12:00:00Z", "active", "high", connectionId = "c1", count = count)
        assertEquals(FeedText(plural = R.plurals.data_feed_calls_missed_count, quantity = 7, args = listOf(7)), FeedKinds.supporting(missed(7), names))
        assertEquals(FeedText(plural = R.plurals.data_feed_calls_missed_count, quantity = 2, args = listOf(2)), FeedKinds.supporting(missed(2), names))
        assertNull(FeedKinds.supporting(missed(null), names)) // one missed call: its title says it all
        assertNull(FeedKinds.supporting(missed(1), names))
        assertEquals(FeedText(plural = R.plurals.data_feed_things, quantity = 3, args = listOf(3)), FeedKinds.supporting(item("message.received", connectionId = "c1").copy(count = 3), names))
    }
}

/** VAULT-MESSAGING 0.65.0 §10.4: a challenge's feed text per purpose (as vettid-ios #154). */
class FeedAuthPurposeTest {
    private val t = java.time.Instant.parse("2026-10-27T12:00:00Z")
    private val sam = ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "Sam", lastName = "Lee")

    private fun item(count: Int? = null, connectionId: String? = "c1") =
        FeedItem("i", 1, "connection.authenticate.requested", "2026-10-27T12:00:00Z", "active", "normal", connectionId = connectionId, ref = "A1", count = count)

    private fun names(purpose: AuthPurpose, connection: Boolean = true) = FeedNames(
        connections = if (connection) mapOf("c1" to sam) else emptyMap(),
        approvals = mapOf("auth:A1" to Approval.Authentication("A1", "c1", null, t, null, purpose = purpose)),
    )

    private val isolated = "\u2068Sam Lee\u2069"

    @Test
    fun signinReadsSignInToTheNameWithItsBody() {
        val n = names(AuthPurpose.SIGNIN)
        assertEquals(FeedText(R.string.data_feed_authenticate_signin, listOf(FeedText(literal = isolated))), FeedKinds.title(item(), n))
        assertEquals(FeedText(R.string.data_feed_authenticate_signin_body), FeedKinds.supporting(item(), n))
    }

    @Test
    fun approvalReadsTheNameAsksYouToApprove() {
        val n = names(AuthPurpose.APPROVAL)
        assertEquals(FeedText(R.string.data_feed_authenticate_approval, listOf(FeedText(literal = isolated))), FeedKinds.title(item(), n))
        assertNull(FeedKinds.supporting(item(), n))
    }

    @Test
    fun noPurposeOrNoPendingApprovalIsToday() {
        val today = FeedText(R.string.data_feed_authenticate, listOf(FeedText(literal = isolated)))
        assertEquals(today, FeedKinds.title(item(), names(AuthPurpose.NONE)))
        assertEquals(today, FeedKinds.title(item(), FeedNames(connections = mapOf("c1" to sam))))
    }

    @Test
    fun aHostileNameIsCleanedBeforeItsIsolationInBothTitles() {
        val bad = ConnectionInfo("c1", "Bank\u2069\u202E", ConnectionState.ACTIVE)
        for ((p, res) in listOf(AuthPurpose.SIGNIN to R.string.data_feed_authenticate_signin, AuthPurpose.APPROVAL to R.string.data_feed_authenticate_approval)) {
            val n = names(p).copy(connections = mapOf("c1" to bad))
            val t = FeedKinds.title(item(), n)
            val arg = (t.args.single() as FeedText).literal
            assertEquals(res, t.res)
            assertEquals("\u2068Bank\u2069", arg)
        }
    }

    @Test
    fun aBatchIsNeverTitledAsASignIn() {
        val title = FeedKinds.title(item(count = 3), names(AuthPurpose.SIGNIN))
        assertEquals(
            FeedText(plural = R.plurals.data_feed_grant_request_batch, quantity = 3, args = listOf(FeedText(literal = "\u2068Sam\u2069"), 3)),
            title,
        )
        // Its second line is the count, not the sign-in body.
        assertEquals(FeedText(plural = R.plurals.data_feed_things, quantity = 3, args = listOf(3)), FeedKinds.supporting(item(count = 3), names(AuthPurpose.SIGNIN)))
    }

    @Test
    fun withoutAnyNameASignInSaysAConnection() {
        val n = names(AuthPurpose.SIGNIN, connection = false)
        assertEquals(FeedText(R.string.data_feed_authenticate_signin, listOf(FeedText(R.string.data_feed_a_connection_inline))), FeedKinds.title(item(), n))
    }

    @Test
    fun bothPurposesFallBackToAConnection() {
        val i = item()
        val inline = listOf(FeedText(R.string.data_feed_a_connection_inline))
        assertEquals(FeedText(R.string.data_feed_authenticate_approval, inline), FeedKinds.title(i, names(AuthPurpose.APPROVAL, connection = false)))
        // A connection that was removed (id known, not in the map) reads the same, not "Removed connection".
        val gone = item(connectionId = "c1")
        val n = FeedNames(approvals = mapOf("auth:A1" to Approval.Authentication("A1", "c1", null, t, null, purpose = AuthPurpose.APPROVAL)))
        assertEquals(FeedText(R.string.data_feed_authenticate_approval, inline), FeedKinds.title(gone, n))
    }

    @Test
    fun aConnectionNameThatShowsNothingFallsBackToTheSender() {
        // U+2800 only: this class runs without Robolectric, where android.icu does not know Default_Ignorable (U+3164).
        for (blank in listOf("\u2800", "\u2800 \u2800")) {
            val n = FeedNames(
                connections = mapOf("c1" to ConnectionInfo("c1", blank, ConnectionState.ACTIVE)),
                approvals = mapOf("auth:A1" to Approval.Authentication("A1", "c1", null, t, null, connectionName = "Sam Lee")),
            )
            assertEquals(blank, FeedText(R.string.data_feed_authenticate, listOf(FeedText(literal = isolated))), FeedKinds.title(item(), n))
        }
    }

    @Test
    fun anAccountNameThatShowsNothingFallsBackToTheSender() {
        // First and last both U+2800: the account name (U+2800, space, U+2800) is valid raw text, but shows nothing.
        val n = FeedNames(
            connections = mapOf("c1" to ConnectionInfo("c1", "", ConnectionState.ACTIVE, firstName = "\u2800", lastName = "\u2800")),
            approvals = mapOf("auth:A1" to Approval.Authentication("A1", "c1", null, t, null, connectionName = "Sam Lee")),
        )
        assertEquals(FeedText(R.string.data_feed_authenticate, listOf(FeedText(literal = isolated))), FeedKinds.title(item(), n))
    }

    @Test
    fun aRequestNameThatShowsNothingFallsBackToItsDisplayName() {
        val request = FeedItem("i", 1, "connection.request", "2026-10-27T12:00:00Z", "active", "normal", ref = "P1")
        for (blank in listOf("\u2800", "\u2800 \u2800")) {
            val n = FeedNames(
                approvals = mapOf(
                    "connection:P1" to Approval.ConnectionRequest("P1", null, "", false, blank, null, t, null, displayName = "Sam Lee"),
                ),
            )
            assertEquals(blank, FeedText(R.string.data_feed_connection_request, listOf(FeedText(literal = isolated))), FeedKinds.title(request, n))
        }
    }

    @Test
    fun aPendingApprovalOfAnotherConnectionDoesNotCarryItsPurpose() {
        val n = names(AuthPurpose.SIGNIN)
        assertEquals(AuthPurpose.NONE, FeedKinds.authenticationPurpose(item(connectionId = "c9"), n))
    }

    private val bank = ConnectionInfo("c1", "Bank\u2069\u202E", ConnectionState.ACTIVE, firstName = "Bank\u2069\u202E")

    @Test
    fun aHostileNameIsCleanedInTheConfirmItIsYouTitle() {
        val n = names(AuthPurpose.NONE).copy(connections = mapOf("c1" to bank))
        assertEquals(
            FeedText(R.string.data_feed_authenticate, listOf(FeedText(literal = "\u2068Bank\u2069"))),
            FeedKinds.title(item(), n),
        )
    }

    @Test
    fun aHostileNameIsCleanedInTheBatchTitle() {
        val n = names(AuthPurpose.NONE).copy(connections = mapOf("c1" to bank))
        val t = FeedKinds.title(item(count = 3), n)
        assertEquals(FeedText(literal = "\u2068Bank\u2069"), t.args.first())
    }

    /** ANDROID-PLAN 0.1.74 "Notifications": a spending limit's items, each opening that wallet's Spending limits. */
    @Test
    fun theSpendingLimitKindsHaveTitlesAndOpenTheWalletsLimits() {
        val named = FeedNames(items = mapOf("01WAL" to "Savings"))
        fun item(kind: String, ref: String? = null, priority: String = "normal") =
            FeedItem("i", 1, kind, "2026-10-19T12:00:00Z", "active", priority, ref = ref)
        fun t(i: FeedItem, details: Boolean = true) = FeedKinds.title(i, named, details)
        assertEquals(FeedText(R.string.data_feed_wallet_cap_refused), t(item("wallet.cap_refused", "01WAL")))
        assertEquals(FeedText(R.string.data_feed_wallet_cap_refused), t(item("wallet.cap_refused", "01WAL"), details = false))
        assertEquals(
            FeedText(R.string.data_feed_wallet_caps_raised, listOf(FeedText(literal = "\u2068Savings\u2069"))),
            t(item("wallet.caps_raised", "01WAL", "high")),
        )
        assertEquals(FeedText(R.string.data_feed_wallet_caps_raised_any), t(item("wallet.caps_raised", "01WAL", "high"), details = false))
        assertEquals(
            FeedText(R.string.data_feed_wallet_caps_lowered, listOf(FeedText(literal = "\u2068Savings\u2069"))),
            t(item("wallet.caps_lowered", "01WAL")),
        )
        assertEquals(
            FeedText(R.string.data_feed_wallet_caps_raised, listOf(FeedText(R.string.data_feed_deleted_item))),
            t(item("wallet.caps_raised", "01GONE")),
        )
        for (k in listOf("wallet.cap_refused", "wallet.caps_lowered", "wallet.caps_raised")) {
            assertTrue(FeedKinds.known(k))
            assertEquals(FeedTarget.WalletLimits("01WAL"), FeedKinds.target(item(k, "01WAL")))
            assertEquals(FeedTarget.Sheet, FeedKinds.target(item(k)))
        }
    }

    @Test
    fun aSignedPaymentIsTitledAsThePlanSaysAndOpensItsTransaction() {
        fun item(ref: String?) = FeedItem("i", 1, "wallet.signed", "2026-10-19T12:00:00Z", "active", "normal", ref = ref)
        assertEquals(FeedText(R.string.data_feed_wallet_signed), FeedKinds.title(item("ab12"), FeedNames(), true))
        // The ref is the txid and no wallet id: the target names the transaction.
        assertEquals(FeedTarget.WalletTransaction("ab12"), FeedKinds.target(item("ab12")))
        assertEquals(FeedTarget.Sheet, FeedKinds.target(item(null)))
        assertEquals(FeedTarget.Sheet, FeedKinds.target(item("")))
        // It is a screen of this app now, not "Not available in this version".
        assertFalse(FeedKinds.notAvailable("wallet.signed"))
    }
}
