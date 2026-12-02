// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.approvals

import com.vettid.core.data.devices.DeviceInfo
import com.vettid.core.data.items.FieldLabel
import com.vettid.core.data.items.ItemSummary
import com.vettid.core.data.items.Sensitivity
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.DataView
import com.vettid.core.data.social.HeldRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** ANDROID-PLAN 0.1.116 §4 AA5, decisions 6, 10, 15 and 18: what a device request shows and allows. */
class DeviceAsksTest {
    private val now = Instant.parse("2026-11-02T12:00:00Z")

    private val items = listOf(
        ItemSummary(
            "i1", 1, "Bank PIN", "other", Sensitivity.SECRET,
            fieldLabels = listOf(FieldLabel("f1", "PIN", "password"), FieldLabel("f2", "Hint", "text")),
        ),
    )

    private fun held(h: HeldRequest?, fromFeed: Boolean = false) =
        Approval.DeviceRequest("approval.pending", "h1", "Bot", "agent", "agent.request", now, null, deviceId = "A", held = h, fromFeed = fromFeed)

    @Test
    fun theChoicesAreFixedAndTheRequestedLengthIsAddedAndPreselected() {
        assertEquals(listOf(900, 3_600, 14_400, 28_800, 86_400), DeviceAsks.choices(null))
        assertEquals(DeviceAsks.CHOICES, DeviceAsks.choices(3_600))
        assertEquals(listOf(900, 3_600, 5_400, 14_400, 28_800, 86_400), DeviceAsks.choices(5_400))
        assertEquals(listOf(300, 900, 3_600, 14_400, 28_800, 86_400), DeviceAsks.choices(300))
        assertEquals(5_400, DeviceAsks.preselected(5_400))
        assertEquals(900, DeviceAsks.preselected(900))
        // Unknown length (a feed item) or one above the longest: 1 hour.
        assertEquals(3_600, DeviceAsks.preselected(null))
        assertEquals(3_600, DeviceAsks.preselected(100_000))
        assertEquals(DeviceAsks.CHOICES, DeviceAsks.choices(100_000))
    }

    /**
     * (The lead's ruling, iOS #373; parity card) A requested length is offered rounded down to whole minutes, at least 1
     * minute: its own row unless it reads as a standard row, which is then preselected; what is sent never exceeds the
     * request, and no two rows read alike.
     */
    @Test
    fun aRequestedLengthIsOfferedInWholeMinutesNeverAboveTheRequest() {
        val cases = mapOf(
            61 to 60, // "1 minute"
            899 to 840, // "14 minutes", not the 15-minute row
            930 to 900, // the 15-minute row, no row of its own
            5_430 to 5_400, // "90 minutes", sent as 5,400
            86_399 to 86_340,
            10 to 60, // under a minute: "1 minute" (chosen, as the iPhone)
            3_600 to 3_600,
        )
        for ((asked, offered) in cases) {
            assertEquals("offered for $asked", offered, DeviceAsks.offered(asked))
            assertEquals("preselected for $asked", offered, DeviceAsks.preselected(asked))
            assertTrue("a row for $asked", offered in DeviceAsks.choices(asked))
        }
        assertEquals("930 s is the 15-minute row", DeviceAsks.CHOICES, DeviceAsks.choices(930))
        assertEquals(listOf(840, 900, 3_600, 14_400, 28_800, 86_400), DeviceAsks.choices(899))
        assertEquals(listOf(900, 3_600, 5_400, 14_400, 28_800, 86_400), DeviceAsks.choices(5_430))
        for (asked in (60..86_400 step 7) + listOf(61, 899, 930, 5_430, 86_399, 86_400)) {
            val c = DeviceAsks.choices(asked)
            val pre = DeviceAsks.preselected(asked)
            assertTrue("never above the request: $asked", pre <= asked)
            assertTrue("preselected is a row: $asked", pre in c)
            // Whole minutes and distinct values: "N minutes" or "N hours", so no two rows read alike.
            assertTrue("whole minutes: $c", c.all { it % 60 == 0 })
            assertEquals("unique: $c", c.size, c.toSet().size)
        }
    }

    @Test
    fun anItemUseShowsItsItemFieldAndDecodedData() {
        val s = DeviceAsks.show(held(HeldRequest.ItemUse("i1", "f1", "hi".toByteArray())), items) as HeldShow.Use
        assertEquals("Bank PIN", s.item)
        assertEquals("PIN", s.field)
        assertEquals(DataView.Text("hi"), s.data)
        assertTrue(s.approvable)
        val bin = DeviceAsks.show(held(HeldRequest.ItemUse("i1", "f1", byteArrayOf(0, -1))), items) as HeldShow.Use
        assertEquals(DataView.Hex("00 ff"), bin.data)
    }

    @Test
    fun anItemOrFieldThePhoneCannotNameIsDenyOnly() {
        for (h in listOf(
            HeldRequest.ItemUse("gone", "f1", byteArrayOf(1)),
            HeldRequest.ItemUse("i1", "nope", byteArrayOf(1)),
            HeldRequest.ItemGet("gone", null),
            HeldRequest.ItemGet("i1", listOf("f1", "nope")),
        )) {
            val s = DeviceAsks.show(held(h), items)
            assertTrue(h.toString(), s is HeldShow.NoItem)
            assertFalse(s.approvable)
        }
        assertTrue((DeviceAsks.show(held(HeldRequest.ItemUse("gone", "f1", byteArrayOf(1))), items) as HeldShow.NoItem).use)
        assertFalse((DeviceAsks.show(held(HeldRequest.ItemGet("gone", null)), items) as HeldShow.NoItem).use)
        // No cache at all (not loaded): nothing is approved unseen.
        assertFalse(DeviceAsks.show(held(HeldRequest.ItemGet("i1", null)), emptyList()).approvable)
    }

    @Test
    fun anItemGetNamesItsFieldsOrAllOfThem() {
        assertEquals(HeldShow.Get("Bank PIN", listOf("PIN", "Hint")), DeviceAsks.show(held(HeldRequest.ItemGet("i1", listOf("f1", "f2"))), items))
        assertEquals(HeldShow.Get("Bank PIN", null), DeviceAsks.show(held(HeldRequest.ItemGet("i1", null)), items))
    }

    @Test
    fun theRestIsDenyOnlyOrTheCatalog() {
        assertSame(HeldShow.Catalog, DeviceAsks.show(held(HeldRequest.Catalog), items))
        assertTrue(DeviceAsks.show(held(HeldRequest.Catalog), items).approvable)
        // AA8: a run is shown with its item's and field's names; one the cache cannot name is deny only.
        assertEquals(HeldShow.Run(heldRun("i1"), "Bank PIN", "PIN"), DeviceAsks.show(held(heldRun("i1")), items))
        assertTrue(DeviceAsks.show(held(heldRun("i1")), items).approvable)
        assertEquals(HeldShow.NoItem(use = true), DeviceAsks.show(held(heldRun("gone")), items))
        assertSame(HeldShow.Desktop, DeviceAsks.show(held(HeldRequest.DesktopStepUp), items))
        assertSame(HeldShow.Other, DeviceAsks.show(held(HeldRequest.Unshown), items))
        assertSame(HeldShow.Other, DeviceAsks.show(held(null), items))
        // Known only from the feed item: the body is gone.
        assertSame(HeldShow.Gone, DeviceAsks.show(held(null, fromFeed = true), items))
        listOf(HeldShow.Later(null), HeldShow.Desktop, HeldShow.Other, HeldShow.Gone).forEach { assertFalse(it.approvable) }
    }

    @Test
    fun aFeedOnlyRequestTakesItsNameAndKindFromTheDeviceList() {
        val ask = Approval.DeviceRequest("device.session.pending", "s1", null, null, null, now, null, deviceId = "A", fromFeed = true)
        val agent = DeviceInfo("A", "agent", "Build bot", null, null, null, null)
        val named = DeviceAsks.named(ask, listOf(agent)) as Approval.DeviceRequest
        assertEquals("Build bot", named.deviceName)
        assertEquals("agent", named.role)
        assertTrue(DeviceAsks.listed(ask, listOf(agent)))
        assertEquals("desktop", (DeviceAsks.named(ask, listOf(agent.copy(kind = "desktop"))) as Approval.DeviceRequest).role)
        // Not in the list, or this phone's own entry: no name, not listed.
        assertSame(ask, DeviceAsks.named(ask, emptyList()))
        assertFalse(DeviceAsks.listed(ask, emptyList()))
        assertFalse(DeviceAsks.listed(ask, listOf(agent.copy(thisPhone = true))))
        // An ask with its event keeps what the event said.
        val withEvent = ask.copy(fromFeed = false, deviceName = "Event name")
        assertSame(withEvent, DeviceAsks.named(withEvent, listOf(agent)))
        assertNull((DeviceAsks.named(ask, listOf(agent.copy(name = ""))) as Approval.DeviceRequest).deviceName)
    }
}
