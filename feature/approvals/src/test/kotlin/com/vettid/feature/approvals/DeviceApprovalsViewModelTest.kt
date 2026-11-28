// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.approvals

import androidx.lifecycle.SavedStateHandle
import com.vettid.core.data.devices.DeviceInfo
import com.vettid.core.data.devices.PairingStage
import com.vettid.core.data.devices.PairingState
import com.vettid.core.data.devices.PendingPairing
import com.vettid.core.data.items.Sensitivity
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.DeviceDecision
import com.vettid.core.data.social.HeldRequest
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeDevices
import com.vettid.core.testing.FakeItems
import com.vettid.core.testing.FakePairing
import com.vettid.core.testing.FakeSocial
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * ANDROID-PLAN 0.1.116 §4 AA5: Allow and Deny on an access request, Approve and Deny on a held approval, deny-only when
 * the details are gone, and how each answer reads.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceApprovalsViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val now = Instant.now()
    private val social = FakeSocial()
    private val devices = FakeDevices()
    private val pairing = FakePairing()
    private val vault = FakeVault()
    private val items = FakeItems().apply { add(FakeItems.item("i1", "Bank PIN", Sensitivity.SECRET, fields = listOf("PIN" to "1234"))) }

    /** The tap holds are process-wide and these tests clear no view model: each test starts with none. */
    @org.junit.Before
    fun noHolds() {
        ApprovalsDeciding.held.value.forEach { (k, n) -> repeat(n) { ApprovalsDeciding.release(k) } }
        listOf("device:device.session.pending:s1", "device:approval.pending:h1").forEach { k ->
            while (ApprovalsDeciding.showsOutcome(k)) ApprovalsDeciding.outcomeShown(k, false)
        }
    }

    private fun agent(session: Instant? = null) = DeviceInfo("A", "agent", "Build bot", null, null, null, session)

    private fun session(seconds: Int? = 5_400, fromFeed: Boolean = false, role: String? = "agent") =
        Approval.DeviceRequest(
            "device.session.pending", "s1", if (fromFeed) null else "Build bot", role, null, now, now.plusSeconds(600),
            deviceId = "A", seconds = seconds.takeIf { !fromFeed }, fromFeed = fromFeed,
        )

    private fun heldAsk(h: HeldRequest?, fromFeed: Boolean = false) =
        Approval.DeviceRequest(
            "approval.pending", "h1", if (fromFeed) null else "Build bot", "agent", "agent.request", now, now.plusSeconds(300),
            deviceId = "A", held = h, fromFeed = fromFeed,
        )

    private fun vm(
        a: Approval.DeviceRequest,
        list: List<DeviceInfo> = listOf(agent()),
        ways: com.vettid.core.data.devices.ItemWaysRepository = com.vettid.core.data.devices.NoItemWays,
    ): ApprovalDetailViewModel {
        social.approvals.value = listOf(a)
        devices.devices.value = list
        return ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to a.key)), social, items, devices, vault, social, pairing, itemWays = ways,
        )
    }

    /** The item's settings as `leash.item.list` answers them after an approval (AA8 "Approving and the pin"). */
    private class Ways(
        private val answer: String?,
        private val gate: CompletableDeferred<Unit>? = null,
        private val fails: Int = 0,
    ) : com.vettid.core.data.devices.ItemWaysRepository by com.vettid.core.data.devices.NoItemWays {
        val reads = mutableListOf<Pair<String, String>>()

        override suspend fun read(agentId: String, itemId: String): com.vettid.core.data.devices.ItemWaysRead? {
            reads += agentId to itemId
            if (reads.size <= fails) throw VaultFailure(FailureKind.NETWORK)
            gate?.await()
            return answer?.let { com.vettid.core.data.devices.ItemWaysRules.one(it.toByteArray()) }
        }
    }

    /** (#17832) A failed answer is on screen: the shell opens a request tapped then over this screen, so Back shows it. */
    @Test
    fun aFailedAnswerIsAnOutcomeTheShellKeepsUnderATappedRequest() = runTest {
        val store = androidx.lifecycle.ViewModelStore()
        val a = androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm(session()) as T
            },
        )[ApprovalDetailViewModel::class.java]
        runCurrent()
        val key = a.uiState.value.key
        social.fail["approveDeviceRequest"] = VaultFailure(FailureKind.NETWORK)
        a.approve()
        advanceUntilIdle()
        assertTrue(a.uiState.value.showsOutcome)
        assertTrue(ApprovalsDeciding.showsOutcome(key))
        store.clear()
        assertFalse(ApprovalsDeciding.showsOutcome(key))
    }

    // --- an access request ---

    /**
     * (#17832) While its answer is on its way the screen holds a tap for another request; once the answer has settled it holds
     * nothing (the tap goes ahead, as the plan says), and a screen cleared mid-answer releases its hold.
     */
    @Test
    fun aScreenHoldsTapsWhileItsAnswerIsOnItsWay() = runTest {
        val store = androidx.lifecycle.ViewModelStore()
        fun made(a: Approval.DeviceRequest) = androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm(a) as T
            },
        )[ApprovalDetailViewModel::class.java]
        val a = made(session())
        runCurrent()
        val key = a.uiState.value.key
        assertFalse("nothing answered yet", ApprovalsDeciding.isHeld(key))
        var gate = CompletableDeferred<Unit>()
        social.deviceApprovalGate = gate
        a.approve()
        runCurrent()
        assertTrue("on its way", ApprovalsDeciding.isHeld(key))
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse("settled", ApprovalsDeciding.isHeld(key))
        // A screen that goes while its answer is on its way gives its hold back.
        store.clear()
        val b = made(session())
        runCurrent()
        gate = CompletableDeferred()
        social.deviceApprovalGate = gate
        b.approve()
        runCurrent()
        assertTrue(ApprovalsDeciding.isHeld(key))
        store.clear()
        assertFalse("cleared mid-answer", ApprovalsDeciding.isHeld(key))
        gate.complete(Unit)
    }

    @Test
    fun allowSendsTheRequestedLengthByDefaultAndTheChosenOneWhenChosen() = runTest {
        val a = vm(session())
        runCurrent()
        assertTrue(a.uiState.value.canApprove)
        assertEquals(5_400, a.uiState.value.allowSeconds)
        a.approve()
        runCurrent()
        assertEquals("device:device.session.pending:s1" to 5_400, social.lastDeviceApproval)

        social.calls.clear()
        val b = vm(session())
        runCurrent()
        b.chooseSeconds(900)
        runCurrent()
        assertEquals(900, b.uiState.value.allowSeconds)
        b.approve()
        runCurrent()
        assertEquals("device:device.session.pending:s1" to 900, social.lastDeviceApproval)
    }

    @Test
    fun allowShowsTheEndOfTheAccessAndDoesNotCloseUntilTheMemberDoes() = runTest {
        val until = now.plusSeconds(900)
        social.deviceDecision = DeviceDecision(expiresAt = until)
        val m = vm(session())
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Allowed(until), m.uiState.value.outcome)
        assertFalse(m.uiState.value.done)
        assertFalse("the screen is not 'gone' under its outcome", m.uiState.value.gone)
        m.finish()
        runCurrent()
        assertTrue(m.uiState.value.done)
    }

    @Test
    fun denySendsDenyOnly() = runTest {
        val m = vm(session())
        runCurrent()
        m.deny()
        runCurrent()
        assertTrue("declineDeviceRequest" in social.calls)
        assertFalse("approveDeviceRequest" in social.calls)
        assertTrue(m.uiState.value.done)
    }

    @Test
    fun aRequestKnownOnlyFromItsFeedItemIsAllowedForAListedDeviceWithOneHour() = runTest {
        val m = vm(session(fromFeed = true))
        runCurrent()
        val s = m.uiState.value
        assertEquals("Build bot", (s.approval as Approval.DeviceRequest).deviceName)
        assertTrue(s.deviceListed)
        assertTrue(s.canApprove)
        assertEquals(3_600, s.allowSeconds)
        m.approve()
        runCurrent()
        assertEquals("device:device.session.pending:s1" to 3_600, social.lastDeviceApproval)
    }

    @Test
    fun aFeedOnlyRequestOfADeviceNotInTheListOffersDenyOnly() = runTest {
        val m = vm(session(fromFeed = true), list = emptyList())
        runCurrent()
        assertFalse(m.uiState.value.deviceListed)
        assertFalse(m.uiState.value.canApprove)
        m.approve()
        runCurrent()
        assertFalse("approveDeviceRequest" in social.calls)
        m.deny()
        runCurrent()
        assertTrue("declineDeviceRequest" in social.calls)
    }

    @Test
    fun aFeedOnlyRequestWhenTheListCannotBeReadOffersDenyOnly() = runTest {
        devices.fail["refresh"] = VaultFailure(FailureKind.NETWORK)
        val m = vm(session(fromFeed = true))
        runCurrent()
        assertFalse(m.uiState.value.canApprove)
    }

    @Test
    fun aHeldApprovalLeavesDuringTheHoldAsASessionRequestDoes() = runTest {
        val m = vm(heldAsk(use))
        runCurrent()
        assertFalse(m.uiState.value.gone)
        vault.ownerCheck.value = com.vettid.core.data.vault.OwnerCheckView(
            com.vettid.core.data.vault.OwnerCheckState.HELD, null, 86_400, 0, hold = true, holdOffUntil = null,
        )
        runCurrent()
        assertTrue(m.uiState.value.held)
        assertTrue(m.uiState.value.gone)
        // The session request too, and a pairing is not affected.
        val s = vm(session())
        runCurrent()
        assertTrue(s.uiState.value.gone)
    }

    @Test
    fun aNotFoundResultOfApproveIsTheVaultsAnswerNotNoLongerWaiting() = runTest {
        // The result form (`{result: "not_found"}`): said as the vault's answer (owner a #18392). The error form is
        // notFoundIsNoLongerWaiting.
        social.deviceDecision = DeviceDecision(result = "not_found")
        val m = vm(heldAsk(use))
        runCurrent()
        m.approve()
        runCurrent()
        val o = m.uiState.value.outcome
        assertTrue("$o", o is DeviceOutcome.Approved && o.result == "not_found" && o.way == null)
    }

    @Test
    fun notFoundIsNoLongerWaiting() = runTest {
        social.fail["approveDeviceRequest"] = VaultFailure(FailureKind.NOT_FOUND, "not_found")
        val m = vm(session())
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(DeviceOutcome.NoLongerWaiting, m.uiState.value.outcome)
        assertNull(m.uiState.value.error)
        // The same for a deny.
        social.fail["declineDeviceRequest"] = VaultFailure(FailureKind.NOT_FOUND)
        val d = vm(session())
        runCurrent()
        d.deny()
        runCurrent()
        assertEquals(DeviceOutcome.NoLongerWaiting, d.uiState.value.outcome)
    }

    @Test
    fun anyOtherFailureShowsTheErrorAndKeepsTheRequest() = runTest {
        for (kind in listOf(FailureKind.OTHER, FailureKind.NETWORK, FailureKind.RATE_LIMITED)) {
            social.fail["approveDeviceRequest"] = VaultFailure(kind, "internal")
            val m = vm(session())
            runCurrent()
            m.approve()
            runCurrent()
            assertNull(kind.name, m.uiState.value.outcome)
            assertEquals(kind, m.uiState.value.error)
            assertFalse(m.uiState.value.gone)
            assertFalse(m.uiState.value.done)
        }
        social.fail["declineDeviceRequest"] = VaultFailure(FailureKind.OTHER, "internal")
        val d = vm(heldAsk(use))
        runCurrent()
        d.deny()
        runCurrent()
        assertNull(d.uiState.value.outcome)
        assertEquals(FailureKind.OTHER, d.uiState.value.error)
    }

    @Test
    fun anAnswerWithoutAnEndOrAResultIsNotMadeUp() = runTest {
        social.deviceDecision = DeviceDecision(expiresAt = null)
        val s = vm(session())
        runCurrent()
        s.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Allowed(null), s.uiState.value.outcome)
        social.deviceDecision = DeviceDecision(result = null)
        val h = vm(heldAsk(use))
        runCurrent()
        h.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Approved(null), h.uiState.value.outcome)
    }

    @Test
    fun theOwnerCheckIsNotNoLongerWaiting() = runTest {
        social.fail["approveDeviceRequest"] = VaultFailure(FailureKind.OWNER_CHECK_REQUIRED)
        val m = vm(session())
        runCurrent()
        m.approve()
        runCurrent()
        assertNull(m.uiState.value.outcome)
        assertEquals(FailureKind.OWNER_CHECK_REQUIRED, m.uiState.value.error)
    }

    @Test
    fun aRenewalCanBeAllowedToo() = runTest {
        val m = vm(session(), list = listOf(agent(session = now.plusSeconds(3_000))))
        runCurrent()
        assertNotNull(m.uiState.value.renewalUntil)
        assertTrue(m.uiState.value.canApprove)
    }

    // --- a held approval ---

    private val use = HeldRequest.ItemUse("i1", "f1", "challenge".toByteArray())

    @Test
    fun anItemUseIsApprovedWithApprovalDecideAndTheResultIsKept() = runTest {
        social.deviceDecision = DeviceDecision(result = "forbidden")
        val m = vm(heldAsk(use))
        runCurrent()
        assertTrue(m.uiState.value.canApprove)
        m.approve()
        runCurrent()
        assertEquals("device:approval.pending:h1" to null, social.lastDeviceApproval)
        assertEquals(DeviceOutcome.Approved("forbidden"), m.uiState.value.outcome)
        assertFalse(m.uiState.value.done)
    }

    @Test
    fun denyOfAHeldApprovalSaysDenied() = runTest {
        val m = vm(heldAsk(use))
        runCurrent()
        m.deny()
        runCurrent()
        assertTrue("declineDeviceRequest" in social.calls)
        assertEquals(DeviceOutcome.Denied, m.uiState.value.outcome)
    }

    @Test
    fun everythingTheAppCannotShowIsDenyOnly() = runTest {
        val unapprovable = listOf(
            // A run of an item the phone no longer has.
            heldAsk(heldRun("gone")),
            heldAsk(HeldRequest.DesktopStepUp),
            heldAsk(HeldRequest.Unshown),
            heldAsk(null),
            // No details (after a restart): deny-only.
            heldAsk(null, fromFeed = true),
            // An item or field the phone no longer has.
            heldAsk(HeldRequest.ItemUse("gone", "f1", byteArrayOf(1))),
            heldAsk(HeldRequest.ItemUse("i1", "nope", byteArrayOf(1))),
            heldAsk(HeldRequest.ItemGet("gone", null)),
        )
        for (a in unapprovable) {
            social.calls.clear()
            val m = vm(a)
            runCurrent()
            assertFalse(a.toString(), m.uiState.value.canApprove)
            m.approve()
            runCurrent()
            assertFalse("never approved unseen", "approveDeviceRequest" in social.calls)
            m.deny()
            runCurrent()
            assertTrue("declineDeviceRequest" in social.calls)
        }
    }

    @Test
    fun theItemCacheStillLoadingIsLoadingNotAnItemYouNoLongerHave() = runTest {
        val loading = FakeItems()
        loading.load.value = com.vettid.core.data.items.ListLoad.LOADING
        social.approvals.value = listOf(heldAsk(use))
        val m = ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to heldAsk(use).key)), social, loading, devices, FakeVault(), social, pairing,
        )
        runCurrent()
        assertFalse(m.uiState.value.itemsLoaded)
        assertEquals(HeldShow.NoItem(use = true, loading = true), m.uiState.value.heldShow)
        assertFalse(m.uiState.value.canApprove)
        loading.add(FakeItems.item("i1", "Bank PIN", Sensitivity.SECRET, fields = listOf("PIN" to "1234")))
        loading.load.value = com.vettid.core.data.items.ListLoad.LOADED
        runCurrent()
        assertTrue(m.uiState.value.itemsLoaded)
        assertTrue(m.uiState.value.canApprove)
    }

    @Test
    fun aBackgroundRereadDoesNotFlickerBackToLoading() = runTest {
        val cache = FakeItems()
        cache.add(FakeItems.item("i1", "Bank PIN", Sensitivity.SECRET, fields = listOf("PIN" to "1234")))
        cache.load.value = com.vettid.core.data.items.ListLoad.LOADED
        social.approvals.value = listOf(heldAsk(use))
        val m = ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to heldAsk(use).key)), social, cache, devices, FakeVault(), social, pairing,
        )
        runCurrent()
        assertTrue(m.uiState.value.canApprove)
        cache.load.value = com.vettid.core.data.items.ListLoad.LOADING
        runCurrent()
        assertTrue(m.uiState.value.itemsLoaded)
        assertTrue(m.uiState.value.canApprove)
        // Nor after a failed first load followed by a re-read.
        val failed = FakeItems()
        failed.load.value = com.vettid.core.data.items.ListLoad.FAILED
        val f = ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to heldAsk(use).key)), social, failed, devices, FakeVault(), social, pairing,
        )
        runCurrent()
        failed.load.value = com.vettid.core.data.items.ListLoad.LOADING
        runCurrent()
        assertEquals(HeldShow.NoItem(use = true, loading = false), f.uiState.value.heldShow)
    }

    @Test
    fun aCacheThatFailedToLoadReadsAsAnItemYouNoLongerHave() = runTest {
        val failed = FakeItems()
        failed.load.value = com.vettid.core.data.items.ListLoad.FAILED
        social.approvals.value = listOf(heldAsk(use))
        val m = ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to heldAsk(use).key)), social, failed, devices, FakeVault(), social, pairing,
        )
        runCurrent()
        assertEquals(HeldShow.NoItem(use = true, loading = false), m.uiState.value.heldShow)
        assertFalse(m.uiState.value.canApprove)
    }

    @Test
    fun theCatalogAndAnItemGetAreApprovable() = runTest {
        assertTrue(vm(heldAsk(HeldRequest.Catalog)).also { runCurrent() }.uiState.value.canApprove)
        assertTrue(vm(heldAsk(HeldRequest.ItemGet("i1", listOf("f1")))).also { runCurrent() }.uiState.value.canApprove)
        assertTrue(vm(heldAsk(HeldRequest.ItemGet("i1", null))).also { runCurrent() }.uiState.value.canApprove)
    }

    // --- a pairing known from its feed item ---

    @Test
    fun aPairingEntryThatIsNotTheHeldOnesGetsNoCompare() = runTest {
        val theirs = Approval.DeviceRequest("device.pair.pending", "pend-9", null, null, null, now, now.plusSeconds(600), fromFeed = true)
        social.approvals.value = listOf(theirs)
        val m = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to theirs.key)), social, items, devices, FakeVault(), social, pairing)
        // A held pairing with another pending_id, and one whose event carried none.
        for (held in listOf("pend-1", null)) {
            pairing.state.value = PairingState(PairingStage.Compare(PendingPairing("pp", "New bot", "123456", now.plusSeconds(600), held)))
            runCurrent()
            assertFalse("held=$held", m.uiState.value.pairingHeld)
            assertNull(m.uiState.value.pairingName)
        }
    }

    @Test
    fun aPairingOffersNothingButTheComparisonWhenThePhoneHoldsIt() = runTest {
        val p = Approval.DeviceRequest("device.pair.pending", "pend-1", null, null, null, now, now.plusSeconds(600), fromFeed = true)
        val other = p.copy(id = "pend-2")
        social.approvals.value = listOf(p, other)
        val m = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to p.key)), social, items, devices, FakeVault(), social, pairing)
        val o = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to other.key)), social, items, devices, FakeVault(), social, pairing)
        runCurrent()
        assertFalse(m.uiState.value.canApprove)
        assertFalse(m.uiState.value.pairingHeld)
        m.approve()
        runCurrent()
        assertFalse("approveDeviceRequest" in social.calls)

        pairing.state.value = PairingState(PairingStage.Compare(PendingPairing("pp", "New bot", "123456", now.plusSeconds(600), "pend-1")))
        runCurrent()
        // Only the entry whose ref is the held pairing's pending_id is named and compared.
        assertTrue(m.uiState.value.pairingHeld)
        assertEquals("New bot", m.uiState.value.pairingName)
        assertFalse(o.uiState.value.pairingHeld)
        assertNull(o.uiState.value.pairingName)
        // Still nothing is approved from here: the comparison is its own screen.
        assertFalse(m.uiState.value.canApprove)
    }

    @Test
    fun theHeldPairingsRoleIsKnownToTheEntryAndOnlyForTheHeldOne() = runTest {
        val p = Approval.DeviceRequest("device.pair.pending", "pend-1", null, null, null, now, now.plusSeconds(600), fromFeed = true)
        social.approvals.value = listOf(p)
        val m = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to p.key)), social, items, devices, FakeVault(), social, pairing)
        val cmp = PairingStage.Compare(PendingPairing("pp", "Work laptop", "123456", now.plusSeconds(600), "pend-1"))
        pairing.state.value = PairingState(cmp, role = com.vettid.core.data.devices.PairRole.DESKTOP)
        runCurrent()
        assertTrue(m.uiState.value.pairingDesktop)
        pairing.state.value = PairingState(cmp, role = com.vettid.core.data.devices.PairRole.AGENT)
        runCurrent()
        assertFalse(m.uiState.value.pairingDesktop)
        // Another pairing's entry is not the held one, so it says nothing of a role.
        pairing.state.value = PairingState(
            PairingStage.Compare(PendingPairing("pp", "x", "123456", now.plusSeconds(600), "pend-9")),
            role = com.vettid.core.data.devices.PairRole.DESKTOP,
        )
        runCurrent()
        assertFalse(m.uiState.value.pairingDesktop)
    }

    @Test
    fun denyOfAPairingTheyCannotCheckRejectsIt_butNotTheHeldOne() = runTest {
        val p = Approval.DeviceRequest("device.pair.pending", "pend-1", null, null, null, now, now.plusSeconds(600), fromFeed = true)
        social.approvals.value = listOf(p)
        val m = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to p.key)), social, items, devices, FakeVault(), social, pairing)
        pairing.state.value = PairingState(PairingStage.Compare(PendingPairing("pp", "New bot", "123456", now.plusSeconds(600), "pend-1")))
        runCurrent()
        m.deny()
        runCurrent()
        assertTrue(m.uiState.value.pairingHeld)
        assertFalse("rejectPairingRequest" in social.calls)
        assertFalse("declineDeviceRequest" in social.calls)

        pairing.state.value = PairingState()
        runCurrent()
        m.deny()
        runCurrent()
        assertTrue("rejectPairingRequest" in social.calls)
        assertFalse("declineDeviceRequest" in social.calls)
    }

    @Test
    fun rejectNotFoundIsNoLongerWaitingAndAnotherErrorKeepsTheEntry() = runTest {
        val p = Approval.DeviceRequest("device.pair.pending", "pend-1", null, null, null, now, now.plusSeconds(600), fromFeed = true)
        social.approvals.value = listOf(p)
        val m = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to p.key)), social, items, devices, FakeVault(), social, pairing)
        runCurrent()
        social.fail["rejectPairingRequest"] = VaultFailure(FailureKind.OTHER, "internal")
        m.deny()
        runCurrent()
        assertNull(m.uiState.value.outcome)
        assertEquals(FailureKind.OTHER, m.uiState.value.error)
        social.fail["rejectPairingRequest"] = VaultFailure(FailureKind.NOT_FOUND)
        m.deny()
        runCurrent()
        assertEquals(DeviceOutcome.NoLongerWaiting, m.uiState.value.outcome)
    }

    @Test
    fun aHeldComparisonOfAnotherPairingStillOffersRejectWithTheEntrysRef() = runTest {
        val p = Approval.DeviceRequest("device.pair.pending", "pend-9", null, null, null, now, now.plusSeconds(600), fromFeed = true)
        social.approvals.value = listOf(p)
        val m = ApprovalDetailViewModel(SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to p.key)), social, items, devices, FakeVault(), social, pairing)
        pairing.state.value = PairingState(PairingStage.Compare(PendingPairing("pp", "New bot", "123456", now.plusSeconds(600), "pend-1")))
        runCurrent()
        assertFalse(m.uiState.value.pairingHeld)
        m.deny()
        runCurrent()
        assertTrue("rejectPairingRequest" in social.calls)
        assertEquals(p.key, social.lastPairingReject)
    }

    // --- AA8: runs and proxies ---

    @Test
    fun aReferredRunIsNotApproved() = runTest {
        social.deviceDecision = DeviceDecision(result = "referred")
        val m = vm(heldAsk(heldRun("i1")))
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Referred, m.uiState.value.outcome)
    }

    @Test
    fun aRunsNotFoundResultIsItsOwnText() = runTest {
        social.deviceDecision = DeviceDecision(result = "not_found")
        val m = vm(heldAsk(heldRun("i1")))
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Approved("not_found", AgentWay.RUN, item = "Bank PIN"), m.uiState.value.outcome)
    }

    @Test
    fun aPinIsSaidOnlyOnceTheSettingsShowIt() = runTest {
        val run = heldRun("i1").copy(flags = setOf(com.vettid.core.data.social.RunFlag.PROGRAM_UNRECORDED))
        val recorded = """{"agent_id":"A","item_id":"i1","version":2,"ways":["use","run"],"run":{"programs":[{"program":"/usr/bin/git","sha256":"${run.sha256}","path":"/usr/bin/git","env":[]}],"each":true}}"""
        social.deviceDecision = DeviceDecision(result = "ok")
        val ways = Ways(recorded)
        val m = vm(heldAsk(run), ways = ways)
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(listOf("A" to "i1"), ways.reads)
        assertEquals(DeviceOutcome.Approved("ok", AgentWay.RUN, pinRecorded = true, item = "Bank PIN"), m.uiState.value.outcome)
        // Not yet recorded: nothing said.
        val other = vm(heldAsk(run), ways = Ways(recorded.replace(run.sha256, "0".repeat(64))))
        runCurrent()
        other.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Approved("ok", AgentWay.RUN, pinRecorded = false, item = "Bank PIN"), other.uiState.value.outcome)
    }

    @Test
    fun aRunWithoutAPinFlagReadsNothing() = runTest {
        social.deviceDecision = DeviceDecision(result = "ok")
        val ways = Ways(null)
        val m = vm(heldAsk(heldRun("i1")), ways = ways)
        runCurrent()
        m.approve()
        runCurrent()
        assertTrue(ways.reads.isEmpty())
    }

    /** A bare-name binding records the run's file at its path: the pin is said from the path. */
    @Test
    fun aPinOfABareNameBindingIsSaid() = runTest {
        val run = heldRun("i1").copy(flags = setOf(com.vettid.core.data.social.RunFlag.PROGRAM_UNRECORDED))
        val bare = """{"agent_id":"A","item_id":"i1","version":2,"ways":["use","run"],"run":{"programs":[{"program":"git","sha256":"${run.sha256}","path":"/usr/bin/git","env":[]}],"each":true}}"""
        social.deviceDecision = DeviceDecision(result = "ok")
        val m = vm(heldAsk(run), ways = Ways(bare))
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Approved("ok", AgentWay.RUN, pinRecorded = true, item = "Bank PIN"), m.uiState.value.outcome)
    }

    /** A run with a `cwd` and no `member_folder` is deny only until the item's settings allow it, read when it opens. */
    @Test
    fun aRunsCwdIsDenyOnlyUntilTheSettingsAllowIt() = runTest {
        val run = heldRun("i1").copy(cwd = "/home/me")
        val allowing = """{"agent_id":"A","item_id":"i1","version":2,"ways":["use","run"],"run":{"programs":[{"program":"/usr/bin/git","env":[]}],"each":true}}"""
        val m = vm(heldAsk(run), ways = Ways(allowing))
        runCurrent()
        assertTrue(m.uiState.value.heldShow is HeldShow.Run)
        val withFolders = vm(heldAsk(run), ways = Ways(allowing.replace(""""each":true""", """"each":true,"folders":[]""")))
        runCurrent()
        assertEquals(HeldShow.Other, withFolders.uiState.value.heldShow)
        val failing = vm(heldAsk(run))
        runCurrent()
        assertEquals("a failed read: deny only", HeldShow.Other, failing.uiState.value.heldShow)
    }

    /** An approval listed only after the detail opened still has its run's cwd rule read. */
    @Test
    fun theCwdRuleIsReadWhenTheApprovalIsListedLater() = runTest {
        val run = heldRun("i1").copy(cwd = "/home/me")
        val allowing = """{"agent_id":"A","item_id":"i1","version":2,"ways":["use","run"],"run":{"programs":[{"program":"/usr/bin/git","env":[]}],"each":true}}"""
        val ways = Ways(allowing)
        social.approvals.value = emptyList()
        devices.devices.value = listOf(agent())
        val a = heldAsk(run)
        val m = ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to a.key)), social, items, devices, vault, social, pairing, itemWays = ways,
        )
        runCurrent()
        assertTrue(ways.reads.isEmpty())
        social.approvals.value = listOf(a)
        runCurrent()
        assertEquals(listOf("A" to "i1"), ways.reads)
        assertTrue(m.uiState.value.heldShow is HeldShow.Run)
    }

    /** While the cwd read has not answered, and when the answer has no `run`, the run is deny only. */
    @Test
    fun aRunsCwdIsDenyOnlyWhileUnreadAndWithoutARun() = runTest {
        val run = heldRun("i1").copy(cwd = "/home/me")
        val gate = CompletableDeferred<Unit>()
        val pending = vm(heldAsk(run), ways = Ways("""{"agent_id":"A","item_id":"i1","version":2,"ways":["use"]}""", gate))
        runCurrent()
        assertEquals("not answered yet", HeldShow.Other, pending.uiState.value.heldShow)
        gate.complete(Unit)
        runCurrent()
        assertEquals("no run member", HeldShow.Other, pending.uiState.value.heldShow)
    }

    /** The pin is said only when the entry's path is the run's program, not its name alone. */
    @Test
    fun aPinAtAnotherPathIsNotSaid() = runTest {
        val run = heldRun("i1").copy(flags = setOf(com.vettid.core.data.social.RunFlag.PROGRAM_UNRECORDED))
        val elsewhere = """{"agent_id":"A","item_id":"i1","version":2,"ways":["use","run"],"run":{"programs":[{"program":"/usr/bin/git","sha256":"${run.sha256}","path":"/opt/git","env":[]}],"each":true}}"""
        social.deviceDecision = DeviceDecision(result = "ok")
        val m = vm(heldAsk(run), ways = Ways(elsewhere))
        runCurrent()
        m.approve()
        runCurrent()
        assertEquals(DeviceOutcome.Approved("ok", AgentWay.RUN, pinRecorded = false, item = "Bank PIN"), m.uiState.value.outcome)
    }

    /** Three failed reads of the settings end with the run deny only; a read that works on a retry allows it. */
    @Test
    fun exhaustedCwdReadsEndDenyOnly() = runTest {
        val run = heldRun("i1").copy(cwd = "/home/me")
        val allowing = """{"agent_id":"A","item_id":"i1","version":2,"ways":["use","run"],"run":{"programs":[],"each":true}}"""
        val ways = Ways(allowing, fails = 3)
        val m = vm(heldAsk(run), ways = ways)
        runCurrent()
        // Deny only while the reads are tried again.
        assertEquals(1, ways.reads.size)
        assertNull(m.uiState.value.cwdAllowed)
        assertEquals(HeldShow.Other, m.uiState.value.heldShow)
        advanceUntilIdle()
        assertEquals(3, ways.reads.size)
        assertEquals(false, m.uiState.value.cwdAllowed)
        assertEquals(HeldShow.Other, m.uiState.value.heldShow)

        val retried = Ways(allowing, fails = 2)
        val n = vm(heldAsk(run), ways = retried)
        advanceUntilIdle()
        assertEquals(3, retried.reads.size)
        assertEquals(true, n.uiState.value.cwdAllowed)
        assertTrue(n.uiState.value.heldShow is HeldShow.Run)
    }

    /** AA9: a run in a member folder is judged by the approval's own `folders.cwd`, not by a read of the settings. */
    @Test
    fun aMemberFolderRunIsShownWithoutASettingsRead() = runTest {
        val run = heldRun("i1").copy(
            cwd = "/home/me/work",
            flags = setOf(com.vettid.core.data.social.RunFlag.MEMBER_FOLDER),
            cwdEntry = com.vettid.core.data.devices.RunFolder("/home/me/work", false),
        )
        val ways = Ways(null)
        val m = vm(heldAsk(run), ways = ways)
        runCurrent()
        assertTrue(m.uiState.value.heldShow is HeldShow.Run)
        assertTrue(ways.reads.isEmpty())
    }
}
