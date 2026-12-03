package com.vettid.feature.items

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.items.ClaimResult
import com.vettid.core.data.items.FieldKinds
import com.vettid.core.data.items.SnackBundle
import com.vettid.core.data.items.SnackBundles
import com.vettid.core.data.items.SnackClaim
import com.vettid.core.data.items.SnackClaims
import com.vettid.core.data.items.SnackLinkInbox
import com.vettid.core.data.items.Sensitivity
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

    @get:Rule
    val compose = createComposeRule()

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

    // ---- The screens.

    private fun secureOn(step: SnackStep): Boolean {
        var activity: android.app.Activity? = null
        compose.setContent {
            activity = LocalActivity.current
            SnackImportScreen(step, SnackActions(), camera = {})
        }
        compose.waitForIdle()
        return activity!!.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    @Test
    fun theConfirmScreenIsSecure() {
        assertTrue(secureOn(SnackStep.Confirm))
        compose.onNodeWithText("Add items from snacks.vettid.org?").assertExists()
        compose.onNodeWithText("This code works once.").assertExists()
        compose.onNodeWithText("Get items").assertExists()
    }

    @Test
    fun thePreviewIsSecureAndShowsNoValue() {
        val p = SnackStep.Preview(listOf(SnackPreviewItem(gpu, listOf("gpu", "snack"), listOf("Key"))))
        assertTrue(secureOn(p))
        compose.onNodeWithText("Add these items?").assertExists()
        compose.onNodeWithText(gpu).assertExists() // whole, not cut
        compose.onNodeWithText("gpu · snack").assertExists()
        compose.onNodeWithText("Key ••••").assertExists()
        compose.onNodeWithText("Add to vault").assertExists()
        compose.onNodeWithText("Don't add").assertExists()
    }

    @Test
    fun aFailedCreateIsSaidAboveTheRest() {
        compose.setContent {
            SnackImportScreen(
                SnackStep.Preview(listOf(SnackPreviewItem("Root key", listOf("root"), listOf("Key"))), FailureKind.NETWORK),
                SnackActions(),
                camera = {},
            )
        }
        compose.onNodeWithTag("items_snack_add_failed").assertExists()
        compose.onNodeWithText("Root key").assertExists()
    }

    @Test
    fun theNotAllowedLine() {
        compose.setContent { SnackImportScreen(SnackStep.Scanning(notAllowed = true), SnackActions(), camera = {}) }
        compose.onNodeWithText("Only codes from snacks.vettid.org can be added.").assertExists()
    }

    @Test
    fun doneSaysHowMany() {
        compose.setContent { SnackImportScreen(SnackStep.Done(2), SnackActions(), camera = {}) }
        compose.onNodeWithText("Added 2 items.").assertExists()
    }

    @Test
    fun spentSaysSo() {
        compose.setContent { SnackImportScreen(SnackStep.Failed(SnackProblem.SPENT), SnackActions(), camera = {}) }
        compose.onAllNodesWithText("This code was already used or has expired.")[0].assertExists()
        compose.onNodeWithTag("items_snack_failed").assertExists()
    }
}
