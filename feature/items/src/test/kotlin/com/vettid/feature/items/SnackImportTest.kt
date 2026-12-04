package com.vettid.feature.items

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vettid.core.data.items.ClaimResult
import com.vettid.core.data.items.FieldKinds
import com.vettid.core.data.items.Sensitivity
import com.vettid.core.data.items.SnackBundle
import com.vettid.core.data.items.SnackBundles
import com.vettid.core.data.items.SnackClaim
import com.vettid.core.data.items.SnackClaims
import com.vettid.core.data.items.SnackLinkInbox
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeItems
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Scan to add items (GC #22684): nothing fetched before Get items, nothing added before Add, values dropped. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SnackImportTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val gpu = "GPU key · snacks.vettid.org/s/aBczWMxIaG8LkEMy2akStg"

    private fun bundle(): SnackBundle = SnackBundles.parse(
        (
            """{"v":1,"from":"snacks.vettid.org","items":[""" +
                """{"name":"$gpu","category":"login","tags":["snack","gpu"],"fields":[{"label":"Key","secret":true,"value":"sk-gpu"}]},""" +
                """{"name":"Root key","category":"login","tags":["snack","root"],""" +
                """"fields":[{"label":"Key","secret":true,"value":"sk-root"}]}]}"""
            ).toByteArray(),
    )!!

    private class Claims(var answer: () -> ClaimResult) : SnackClaims {
        val asked = mutableListOf<SnackClaim>()
        override suspend fun claim(claim: SnackClaim): ClaimResult = answer().also { asked += claim }
    }

    private val items = FakeItems()
    private val inbox = SnackLinkInbox()
    private var given: SnackBundle? = null
    private val claims = Claims { ClaimResult.Got(bundle().also { given = it }) }

    private fun vm() = SnackImportViewModel(items, claims, inbox)

    @Test
    fun aRefusedCodeAsksNothing() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("https://snacks.vettid.org.evil.example/claim#c1.k1")
        assertEquals(SnackStep.Scanning(notAllowed = true), vm.step.value)
        vm.getItems()
        advanceUntilIdle()
        assertTrue(claims.asked.isEmpty())
    }

    @Test
    fun getItemsOnlyAfterTheTapAndAddOnlyAfterTheSecond() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("https://snacks.vettid.org/claim#c1.k1")
        advanceUntilIdle()
        assertEquals(SnackStep.Confirm, vm.step.value)
        assertTrue(claims.asked.isEmpty())
        vm.add() // nothing to add yet
        vm.getItems()
        advanceUntilIdle()
        assertEquals("c1", claims.asked.single().claimId)
        val preview = vm.step.value as SnackStep.Preview
        assertEquals(listOf(gpu, "Root key"), preview.items.map { it.name })
        assertEquals(listOf("gpu", "snack"), preview.items[0].tags)
        assertEquals(listOf("Key"), preview.items[0].labels)
        assertTrue(items.calls.isEmpty())
        vm.getItems() // a second tap claims nothing more
        advanceUntilIdle()
        assertEquals(1, claims.asked.size)

        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        val made = items.stored.values.toList()
        assertEquals(listOf(gpu, "Root key"), made.map { it.name })
        assertEquals(listOf("gpu", "snack"), made[0].tags)
        assertEquals(Sensitivity.SECRET, made[0].sensitivity)
        assertEquals(FieldKinds.PASSWORD, items.lastDraft!!.fields.single().kind)
        assertEquals("sk-root", items.lastDraft!!.fields.single().text)
        assertNull("values wiped after the create", given!!.drafts())
    }

    @Test
    fun aDoubleTapOnAddCreatesEachItemOnce() = runTest(main.dispatcher) {
        // A create that suspends, as the vault's does, so a second Add could start while the first is under way.
        val slow = object : com.vettid.core.data.items.ItemsRepository by items {
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                kotlinx.coroutines.delay(10)
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(slow, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        vm.add()
        advanceUntilIdle()
        assertEquals(2, items.calls.count { it == "create" })
    }

    @Test
    fun dontAddDropsTheValues() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.dontAdd()
        assertNull(given!!.drafts())
        vm.add()
        advanceUntilIdle()
        assertTrue(items.calls.isEmpty())
    }

    @Test
    fun aFailedCreateKeepsTheRestForAnotherTry() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        // The first goes in, the second fails.
        val once = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) throw VaultFailure(FailureKind.NETWORK, "network")
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm2 = SnackImportViewModel(once, claims, inbox)
        vm2.scanned("vettid://add-items#c2.k2")
        vm2.getItems()
        advanceUntilIdle()
        vm2.add()
        advanceUntilIdle()
        val p = vm2.step.value as SnackStep.Preview
        assertEquals(FailureKind.NETWORK, p.failure)
        assertEquals(1, p.added)
        assertEquals(listOf("Root key"), p.items.map { it.name })
        assertEquals(listOf(gpu), items.stored.values.map { it.name })
        vm2.add() // tries the rest only
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm2.step.value)
        assertEquals(listOf(gpu, "Root key"), items.stored.values.map { it.name })
        assertNull(given!!.drafts())
        vm.dontAdd()
    }

    @Test
    fun theCheckCoveringWipesTheValues() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.covered() // nothing claimed: the code stays
        assertEquals(SnackStep.Confirm, vm.step.value)
        vm.getItems()
        advanceUntilIdle()
        vm.covered()
        assertNull(given!!.drafts())
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
        vm.add()
        advanceUntilIdle()
        assertTrue(items.calls.isEmpty())
    }

    @Test
    fun aLinkDuringAClaimIsDroppedNotLeftWaiting() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        advanceUntilIdle()
        inbox.offer("vettid://add-items#c2.k2")
        advanceUntilIdle()
        assertNull(inbox.link.value)
        vm.getItems()
        advanceUntilIdle()
        assertEquals("c1", claims.asked.single().claimId)
    }

    @Test
    fun aNewLinkAfterAClaimEndedStartsOver() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        inbox.offer("vettid://add-items#c2.k2") // the rehearsal's second run
        advanceUntilIdle()
        assertEquals(SnackStep.Confirm, vm.step.value)
        claims.answer = { ClaimResult.Spent }
        vm.getItems()
        advanceUntilIdle()
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
        inbox.offer("vettid://add-items#c3.k3")
        advanceUntilIdle()
        assertEquals(SnackStep.Confirm, vm.step.value)
        assertEquals(listOf("c1", "c2"), claims.asked.map { it.claimId })
    }

    @Test
    fun aRetryAfterALostAnswerSkipsTheItemAlreadyMade() = runTest(main.dispatcher) {
        // The first create is stored but its answer is lost.
        val lost = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                val id = this@SnackImportTest.items.create(draft)
                if (n++ == 0) throw VaultFailure(FailureKind.NO_RESPONSE, "no_response")
                return id
            }
        }
        val vm = SnackImportViewModel(lost, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(listOf(gpu, "Root key"), (vm.step.value as SnackStep.Preview).items.map { it.name })
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(listOf(gpu, "Root key"), items.stored.values.map { it.name }) // not three
    }

    /** An earlier run's items of the same names are never taken for this run's: a retry still creates both. */
    @Test
    fun aRetryNeverTakesAnEarlierRunsItemForThisOnes() = runTest(main.dispatcher) {
        for (draft in bundle().drafts()!!) items.create(draft) // the rehearsal before
        items.calls.clear()
        items.fail["create"] = VaultFailure(FailureKind.NETWORK, "network")
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(FailureKind.NETWORK, (vm.step.value as SnackStep.Preview).failure)
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(4, items.stored.size)
    }

    /** Even after a lost answer, only an item added since this run's first create may be skipped. */
    @Test
    fun aLostAnswerRetryIgnoresOlderItemsOfTheSameName() = runTest(main.dispatcher) {
        for (draft in bundle().drafts()!!) items.create(draft)
        val lost = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 0) throw VaultFailure(FailureKind.NO_RESPONSE, "no_response") // nothing stored
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(lost, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(4, items.stored.size)
    }

    /** Only a lost answer (`no_response`) may be taken for a made item; after any other failure the retry creates. */
    @Test
    fun onlyALostAnswerSkips() = runTest(main.dispatcher) {
        val stored = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                val id = this@SnackImportTest.items.create(draft)
                if (n++ == 0) throw VaultFailure(FailureKind.NETWORK, "network")
                return id
            }
        }
        val vm = SnackImportViewModel(stored, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(3, items.stored.size) // the stored one is not taken for made: the network said it failed
    }

    /** The list could not be read before the first create: nothing is ever skipped (an older item could match). */
    @Test
    fun anUnreadSnapshotSkipsNothing() = runTest(main.dispatcher) {
        for (draft in bundle().drafts()!!) items.create(draft) // an earlier run's
        items.items.value = emptyList() // not loaded on this phone yet
        items.fail["refresh"] = VaultFailure(FailureKind.NETWORK, "network") // the snapshot's read fails
        val lost = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 0) throw VaultFailure(FailureKind.NO_RESPONSE, "no_response")
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(lost, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(4, items.stored.size)
    }

    /** A lost answer skips only the item whose create failed, never a later one not yet tried. */
    @Test
    fun aLostAnswerSkipsOnlyTheFailedItem() = runTest(main.dispatcher) {
        val lost = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                val id = this@SnackImportTest.items.create(draft)
                if (n++ == 0) {
                    // Meanwhile another device added an item of the second one's name.
                    this@SnackImportTest.items.create(com.vettid.core.data.items.ItemDraft(name = "Root key"))
                    throw VaultFailure(FailureKind.NO_RESPONSE, "no_response")
                }
                return id
            }
        }
        val vm = SnackImportViewModel(lost, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(2, items.stored.values.count { it.name == "Root key" }) // ours was created
    }

    /** A lost answer that stored nothing: the item made earlier in this run does not stand in for it. */
    @Test
    fun aLostAnswerThatStoredNothingIsCreatedOnRetry() = runTest(main.dispatcher) {
        val lost = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) throw VaultFailure(FailureKind.NO_RESPONSE, "no_response") // the second, not stored
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(lost, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(listOf(gpu, "Root key"), items.stored.values.map { it.name })
    }

    /** A link that comes while the screen is hidden stays in the inbox, and is taken when the screen is back. */
    @Test
    fun aLinkWhileHiddenWaitsForTheScreen() = runTest(main.dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.shown(false)
        inbox.offer("vettid://add-items#c1.k1")
        advanceUntilIdle()
        assertEquals("vettid://add-items#c1.k1", inbox.link.value)
        assertEquals(SnackStep.Scanning(), vm.step.value)
        vm.shown(true)
        assertNull(inbox.link.value)
        assertEquals(SnackStep.Confirm, vm.step.value)
    }

    /** Anything other than a vault failure during Adding: the values go and the step does not stay at Adding. */
    @Test
    fun anUnexpectedErrorEndsTheAdd() = runTest(main.dispatcher) {
        val broken = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) error("unexpected")
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(broken, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertNull(given!!.drafts())
        assertEquals(SnackStep.Done(1, incomplete = true), vm.step.value)
    }

    /** A non-vault error on the first create: nothing was added, so it reads as the code spent, never "Added 0 items.". */
    @Test
    fun anUnexpectedErrorOnTheFirstCreateIsNotSuccess() = runTest(main.dispatcher) {
        val broken = object : com.vettid.core.data.items.ItemsRepository by items {
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String = error("unexpected")
        }
        val vm = SnackImportViewModel(broken, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertNull(given!!.drafts())
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
    }

    /** A create that ends with a cancellation: the values go and the step does not stay at Adding. */
    @Test
    fun aCancelledCreateDropsTheValues() = runTest(main.dispatcher) {
        val cancelled = object : com.vettid.core.data.items.ItemsRepository by items {
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String =
                throw kotlinx.coroutines.CancellationException("gone")
        }
        val vm = SnackImportViewModel(cancelled, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertNull(given!!.drafts())
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
    }

    /** The first Add never skips: it creates every item. */
    @Test
    fun theFirstAddNeverSkips() = runTest(main.dispatcher) {
        var reads = 0
        var creates = 0
        val tricky = object : com.vettid.core.data.items.ItemsRepository by items {
            override suspend fun refresh() {
                // A second read would find an item of the first one's name, added since the first read.
                if (++reads == 2) this@SnackImportTest.items.create(com.vettid.core.data.items.ItemDraft(name = gpu))
                this@SnackImportTest.items.refresh()
            }

            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                creates++
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(tricky, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(2, creates)
    }

    /** A new bundle starts with no failure and a fresh snapshot: its first Add creates every item. */
    @Test
    fun aNewBundleForgetsTheOldFailure() = runTest(main.dispatcher) {
        val lost = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                val id = this@SnackImportTest.items.create(draft)
                if (n++ == 0) throw VaultFailure(FailureKind.NO_RESPONSE, "no_response")
                return id
            }
        }
        val vm = SnackImportViewModel(lost, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.covered() // the run ends with the lost answer still the last failure
        inbox.offer("vettid://add-items#c2.k2")
        advanceUntilIdle()
        vm.getItems()
        advanceUntilIdle()
        items.calls.clear()
        vm.add()
        advanceUntilIdle()
        assertEquals(SnackStep.Done(2), vm.step.value)
        assertEquals(3, items.stored.values.count { it.name == gpu || it.name == "Root key" }) // 1 from the first run, 2 now
        // One read (the snapshot): no retry's look for a lost answer on a first Add.
        assertEquals(1, items.calls.count { it == "refresh" })
    }

    /** Another screen pushed over the preview: the values go (out of the cover's reach), said as ended. */
    @Test
    fun aScreenPushedOverThePreviewWipesIt() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.shown(false)
        assertNull(given!!.drafts())
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
        vm.shown(true)
        vm.add()
        advanceUntilIdle()
        assertTrue(items.calls.isEmpty())
    }

    /** A create that fails while the screen is hidden: the values go (out of the cover's reach), said as ended. */
    @Test
    fun aFailureWhileHiddenWipesTheValues() = runTest(main.dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) {
                    gate.await()
                    throw VaultFailure(FailureKind.NETWORK, "network")
                }
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(slow, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.shown(false) // a notification's screen pushed over it, mid-Adding
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(given!!.drafts())
        assertEquals(SnackStep.Done(1, FailureKind.NETWORK, incomplete = true), vm.step.value)
    }

    /** Leaving a preview shown after a failure keeps the failure's reason. */
    @Test
    fun leavingAfterAFailureKeepsTheReason() = runTest(main.dispatcher) {
        val once = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) throw VaultFailure(FailureKind.NETWORK, "network")
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(once, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.shown(false)
        assertEquals(SnackStep.Done(1, FailureKind.NETWORK, incomplete = true), vm.step.value)
    }

    @Test
    fun aClaimAnsweredWhileHiddenIsWiped() = runTest(main.dispatcher) {
        val answer = kotlinx.coroutines.CompletableDeferred<ClaimResult>()
        val vm = SnackImportViewModel(items, { answer.await() }, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.shown(false)
        val b = bundle()
        answer.complete(ClaimResult.Got(b))
        advanceUntilIdle()
        assertNull(b.drafts())
    }

    @Test
    fun anExpiredLinkSaysSoAndSendsNothing() = runTest(main.dispatcher) {
        var now = 0L
        val timed = SnackLinkInbox { now }
        timed.offer("vettid://add-items#c1.k1")
        now = SnackLinkInbox.MAX_WAIT_MS + 1
        val vm = SnackImportViewModel(items, claims, timed)
        advanceUntilIdle()
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
        assertTrue(claims.asked.isEmpty())
    }

    /** Leaving during Adding does not stop the creates midway. */
    @Test
    fun theCreatesFinishWhenTheScreenGoes() = runTest(main.dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : com.vettid.core.data.items.ItemsRepository by items {
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                gate.await()
                return this@SnackImportTest.items.create(draft)
            }
        }
        val store = androidx.lifecycle.ViewModelStore()
        val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                SnackImportViewModel(slow, claims, inbox) as T
        }
        val vm = androidx.lifecycle.ViewModelProvider(store, factory)[SnackImportViewModel::class.java]
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        store.clear()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, items.stored.size)
    }

    @Test
    fun aCoverOverAFailedPreviewIsSaidAsTheCheck() = runTest(main.dispatcher) {
        val once = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) throw VaultFailure(FailureKind.NETWORK, "network")
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(once, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.covered()
        assertEquals(SnackStep.Done(1, FailureKind.OWNER_CHECK_REQUIRED, incomplete = true), vm.step.value)
    }

    @Test
    fun aCoverDuringAddingSaysWhatWasAdded() = runTest(main.dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) {
                    gate.await()
                    throw VaultFailure(FailureKind.OWNER_CHECK_REQUIRED, "owner_check_required")
                }
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(slow, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.covered()
        assertNull(given!!.drafts())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(SnackStep.Done(1, FailureKind.OWNER_CHECK_REQUIRED, incomplete = true), vm.step.value)
    }

    /** A cover during Adding, then the create's answer is lost: nothing left to retry, so the add ended incomplete. */
    @Test
    fun aCoverThenALostAnswerEndsIncomplete() = runTest(main.dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : com.vettid.core.data.items.ItemsRepository by items {
            var n = 0
            override suspend fun create(draft: com.vettid.core.data.items.ItemDraft): String {
                if (n++ == 1) {
                    gate.await()
                    throw VaultFailure(FailureKind.NO_RESPONSE, "no_response")
                }
                return this@SnackImportTest.items.create(draft)
            }
        }
        val vm = SnackImportViewModel(slow, claims, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        vm.covered()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(SnackStep.Done(1, FailureKind.NO_RESPONSE, incomplete = true), vm.step.value)
    }

    /** A complete add is not incomplete. */
    @Test
    fun aCompleteAddIsNotIncomplete() = runTest(main.dispatcher) {
        val vm = vm()
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.add()
        advanceUntilIdle()
        assertEquals(false, (vm.step.value as SnackStep.Done).incomplete)
    }

    @Test
    fun aCoverWhileFetchingWipesTheBundleWhenItArrives() = runTest(main.dispatcher) {
        val answer = kotlinx.coroutines.CompletableDeferred<ClaimResult>()
        val vm = SnackImportViewModel(items, { answer.await() }, inbox)
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        vm.covered()
        val b = bundle()
        answer.complete(ClaimResult.Got(b))
        advanceUntilIdle()
        assertNull(b.drafts())
        assertEquals(SnackStep.Failed(SnackProblem.SPENT), vm.step.value)
    }

    @Test
    fun theScreenGoneWipesTheValuesAndALateAnswer() = runTest(main.dispatcher) {
        val store = androidx.lifecycle.ViewModelStore()
        val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm() as T
        }
        val vm = androidx.lifecycle.ViewModelProvider(store, factory)[SnackImportViewModel::class.java]
        vm.scanned("vettid://add-items#c1.k1")
        vm.getItems()
        advanceUntilIdle()
        store.clear() // onCleared
        assertNull(given!!.drafts())

        val answer = kotlinx.coroutines.CompletableDeferred<ClaimResult>()
        val store2 = androidx.lifecycle.ViewModelStore()
        val factory2 = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                SnackImportViewModel(items, { answer.await() }, inbox) as T
        }
        val vm2 = androidx.lifecycle.ViewModelProvider(store2, factory2)[SnackImportViewModel::class.java]
        vm2.scanned("vettid://add-items#c2.k2")
        vm2.getItems()
        advanceUntilIdle()
        store2.clear() // left while the claim was on its way
        val late = bundle()
        answer.complete(ClaimResult.Got(late))
        advanceUntilIdle()
        assertNull(late.drafts())
    }

    @Test
    fun whatHoldsInputAndBack() {
        assertTrue(!SnackStep.Scanning().holdsInput && !SnackStep.Done(1).holdsInput && !SnackStep.Failed(SnackProblem.SPENT).holdsInput)
        assertTrue(SnackStep.Confirm.holdsInput && SnackStep.Fetching.holdsInput && SnackStep.Adding.holdsInput)
        assertTrue(SnackStep.Preview(emptyList()).holdsInput)
        assertTrue(SnackStep.Fetching.busy && SnackStep.Adding.busy && !SnackStep.Confirm.busy && !SnackStep.Preview(emptyList()).busy)
    }

    @Test
    fun theErrors() = runTest(main.dispatcher) {
        for ((answer, problem) in listOf(
            ClaimResult.Spent to SnackProblem.SPENT,
            ClaimResult.Network to SnackProblem.NETWORK,
            ClaimResult.Refused to SnackProblem.REFUSED,
        )) {
            claims.answer = { answer }
            val vm = vm()
            vm.scanned("vettid://add-items#c1.k1")
            vm.getItems()
            advanceUntilIdle()
            assertEquals(SnackStep.Failed(problem), vm.step.value)
        }
    }

    @Test
    fun anOpenedLinkIsTakenAtTheScanner() = runTest(main.dispatcher) {
        inbox.offer("vettid://add-items#c1.k1")
        val vm = vm()
        advanceUntilIdle()
        assertEquals(SnackStep.Confirm, vm.step.value)
        assertNull(inbox.link.value)
        assertTrue(claims.asked.isEmpty())
    }
}
