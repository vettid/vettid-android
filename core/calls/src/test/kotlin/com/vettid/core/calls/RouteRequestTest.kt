package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The speaker tap kept until the platform has it (#18637). */
class RouteRequestTest {
    private var now = 0L
    private val r = RouteRequest({ now }, holdMs = 5_000)
    private val all = listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)

    @Test
    fun nothingAskedShowsThePlatformsRoute() {
        assertEquals(AudioRoute.EARPIECE, r.shown(AudioRoute.EARPIECE))
        assertNull(r.again(AudioRoute.EARPIECE, all))
        assertFalse(r.pending)
    }

    /** Shown at once, before the platform has switched, and asked for again while the platform reports another. */
    @Test
    fun anEarlyTapIsShownAtOnceAndAskedForAgain() {
        r.ask(AudioRoute.SPEAKER)
        assertEquals("shown before the platform switched", AudioRoute.SPEAKER, r.shown(AudioRoute.EARPIECE))
        assertEquals("asked for again", AudioRoute.SPEAKER, r.again(AudioRoute.EARPIECE, all))
        assertNull("in place: nothing to ask", r.again(AudioRoute.SPEAKER, all))
        // The platform turns back to the earpiece when the call's audio starts: asked for again.
        now = 2_000
        assertEquals(AudioRoute.SPEAKER, r.again(AudioRoute.EARPIECE, all))
        assertTrue(r.pending)
    }

    /** After the hold the platform's own route is shown again: a refused request is seen to go. */
    @Test
    fun theHoldEnds() {
        r.ask(AudioRoute.SPEAKER)
        now = 4_999
        assertEquals(AudioRoute.SPEAKER, r.shown(AudioRoute.EARPIECE))
        now = 5_000
        assertEquals(AudioRoute.EARPIECE, r.shown(AudioRoute.EARPIECE))
        assertNull(r.again(AudioRoute.EARPIECE, all))
        assertFalse(r.pending)
    }

    /** The platform keeps turning the route back: asked for again a few times, then left to it until the hold ends. */
    @Test
    fun askedForAgainAFewTimesOnly() {
        r.ask(AudioRoute.SPEAKER)
        val asks = (1..10).count { r.again(AudioRoute.EARPIECE, all) != null }
        assertEquals(1 + RouteRequest.MAX_AGAIN, asks)
        assertEquals("still shown until the hold ends", AudioRoute.SPEAKER, r.shown(AudioRoute.EARPIECE))
        r.ask(AudioRoute.SPEAKER)
        assertEquals("a new tap asks again", AudioRoute.SPEAKER, r.again(AudioRoute.EARPIECE, all))
    }

    /** A route the phone no longer has (a headset gone) is dropped; a new tap replaces the old one, and its hold. */
    @Test
    fun aGoneRouteIsDroppedAndANewTapReplaces() {
        r.ask(AudioRoute.BLUETOOTH)
        assertNull(r.again(AudioRoute.EARPIECE, all))
        assertEquals(AudioRoute.EARPIECE, r.shown(AudioRoute.EARPIECE))
        r.ask(AudioRoute.SPEAKER)
        now = 4_000
        r.ask(AudioRoute.EARPIECE)
        now = 8_000
        assertEquals("the new tap's own hold", AudioRoute.EARPIECE, r.shown(AudioRoute.SPEAKER))
        r.clear()
        assertEquals(AudioRoute.SPEAKER, r.shown(AudioRoute.SPEAKER))
    }

    private fun dev(id: Int, route: AudioRoute) = RouteDevice(id, route)

    private val earpiece = dev(1, AudioRoute.EARPIECE)
    private val speaker = dev(2, AudioRoute.SPEAKER)
    private val wired = dev(3, AudioRoute.WIRED)
    private val budsA = dev(4, AudioRoute.BLUETOOTH)
    private val budsB = dev(5, AudioRoute.BLUETOOTH)
    private val phone = listOf(earpiece, speaker)

    /** (GC #21981, #22003) Where a change of devices moves the call: the member's speaker stands unless a headset is added. */
    @Test
    fun theRerouteKeepsTheMembersSpeaker() {
        val to = AndroidCallAudio::rerouteTo
        val none = emptySet<Int>()
        assertEquals("a headset leaving: the speaker stays", null, to(AudioRoute.SPEAKER, phone, none))
        assertEquals("one of two headsets leaving: the speaker stays", null, to(AudioRoute.SPEAKER, phone + wired, none))
        assertEquals("a headset added takes it", wired, to(AudioRoute.SPEAKER, phone + wired, setOf(3)))
        assertEquals("a headset added that is no call route yet: the speaker stays", null, to(AudioRoute.SPEAKER, phone, setOf(3)))
        assertEquals("a headset leaving from itself: the earpiece", earpiece, to(AudioRoute.WIRED, phone, none))
        assertEquals("Bluetooth first", budsA, to(AudioRoute.EARPIECE, phone + budsA + wired, none))
        assertEquals("already there", null, to(AudioRoute.EARPIECE, phone, none))
    }

    /**
     * (GC #22230 item 1, the lead's ruling) From Speaker the call goes only to the device just added itself, once it is a
     * call device: never to another of the same type that was there before, and whatever the preferred order says.
     */
    @Test
    fun fromSpeakerOnlyToTheDeviceJustAdded() {
        val to = AndroidCallAudio::rerouteTo
        val earbuds = listOf(budsA, earpiece, speaker)
        assertEquals("a wired headset added, not listed yet: the speaker stays", null, to(AudioRoute.SPEAKER, earbuds, setOf(3)))
        val listed = earbuds + wired
        assertEquals("listed: it takes the call, though the earbuds are preferred", wired, to(AudioRoute.SPEAKER, listed, setOf(3)))
        assertEquals("a second Bluetooth device, not listed yet: not to the first", null, to(AudioRoute.SPEAKER, earbuds, setOf(5)))
        assertEquals("listed: to it, not the first", budsB, to(AudioRoute.SPEAKER, earbuds + budsB, setOf(5)))
        assertEquals("the member chose after the add (no mark): the speaker stays", null, to(AudioRoute.SPEAKER, listed, emptySet()))
        // Not from Speaker: the preferred route, and the device just added among its type.
        assertEquals(budsB, to(AudioRoute.EARPIECE, listOf(budsA, budsB, earpiece, speaker), setOf(5)))
    }

    /** (GC #22278 item 1, the lead's ruling) Away from Speaker, the device just added and listed takes the call first. */
    @Test
    fun awayFromSpeakerTheDeviceJustAddedFirst() {
        val to = AndroidCallAudio::rerouteTo
        val withBuds = listOf(budsA, earpiece, speaker)
        val withWired = withBuds + wired
        assertEquals("on the earpiece, earbuds there: a wired headset added takes it", wired, to(AudioRoute.EARPIECE, withWired, setOf(3)))
        assertEquals("on the earbuds, a wired headset added takes it", wired, to(AudioRoute.BLUETOOTH, withBuds + wired, setOf(3)))
        assertEquals("not listed yet: the earbuds keep it", null, to(AudioRoute.BLUETOOTH, withBuds, setOf(3)))
        assertEquals("a second Bluetooth device on the first's: stays", null, to(AudioRoute.BLUETOOTH, withBuds + budsB, setOf(5)))
        assertEquals("on the wired headset it is already on: stays", null, to(AudioRoute.WIRED, withBuds + wired, setOf(3)))
        assertEquals("no mark: the preferred route, as before", budsA, to(AudioRoute.EARPIECE, withBuds + wired, emptySet()))
    }

    /** (Review L1) Several just added: the first in the preferred order that is not the type in use. */
    @Test
    fun severalAddedTheFirstOfAnotherType() {
        val to = AndroidCallAudio::rerouteTo
        val all = listOf(budsA, budsB, earpiece, speaker, wired)
        assertEquals("on A, B and W added: W", wired, to(AudioRoute.BLUETOOTH, all, setOf(5, 3)))
        assertEquals("on the earpiece, B and W added: B (Bluetooth first)", budsB, to(AudioRoute.EARPIECE, all, setOf(5, 3)))
        assertEquals("on W, a second wired headset added: stays (not to the earbuds)", null,
            to(AudioRoute.WIRED, listOf(budsA, earpiece, speaker, wired, dev(6, AudioRoute.WIRED)), setOf(6)))
    }

    /** (GC #22278 item 2, review M1) Where the reroute starts, and the tap kept when nothing is picked. */
    @Test
    fun theStartAndTheKeptTap() {
        val from = AndroidCallAudio::rerouteFrom
        val keep = AndroidCallAudio::keepAsked
        val (sp, bt, ep) = Triple(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH, AudioRoute.EARPIECE)
        assertEquals("a pending Speaker tap is the start", sp, from(sp, bt))
        assertEquals("another pending tap is not", ep, from(bt, ep))
        assertEquals("no tap: the platform's", ep, from(null, ep))
        val routes = listOf(ep, sp, bt)
        assertEquals("Speaker asked again", sp, keep(sp, bt, routes))
        assertEquals("already there", null, keep(ep, ep, routes))
        assertEquals("not on the phone", null, keep(AudioRoute.WIRED, ep, routes))
        assertEquals("no start", null, keep(null, ep, routes))
    }

    /** (GC #22278 items 2, 3) refresh's decision: none while the member's request is kept; from the route given. */
    @Test
    fun theRefreshDecision() {
        val pick = AndroidCallAudio::reroutePick
        val all = listOf(budsA, earpiece, speaker, wired)
        assertEquals("the member's request kept: no reroute of ours", null, pick(true, true, AudioRoute.BLUETOOTH, all, setOf(3)))
        assertEquals("nothing due: nothing", null, pick(false, false, AudioRoute.EARPIECE, phone, emptySet()))
        assertEquals("not due: earbuds there do not take it", null, pick(false, false, AudioRoute.EARPIECE, all, emptySet()))
        assertEquals("due: they do", budsA, pick(true, false, AudioRoute.EARPIECE, all, emptySet()))
        // A Speaker tap not applied yet (the platform still shows the old earbuds): rerouted from Speaker, to the new headset.
        assertEquals(wired, pick(true, false, AudioRoute.SPEAKER, all, setOf(3)))
        assertEquals("from Speaker, a change with no mark: the speaker stays", null, pick(true, false, AudioRoute.SPEAKER, all, emptySet()))
        assertEquals("from the earbuds, no mark: it stays there", null, pick(true, false, AudioRoute.BLUETOOTH, all, emptySet()))
    }

    /** (GC #22027 item 1) A headset listed late as a call device: its mark is kept until it shows, and then reroutes. */
    @Test
    fun aHeadsetListedLateStillTakesTheCall() {
        val w = HeadsetWatch()
        w.seed(listOf(1, 2))
        assertTrue(w.added(listOf(3 to AudioRoute.WIRED)))
        // The device callback's refresh: not listed yet.
        assertTrue(AndroidCallAudio.rerouteDue(true, w.marked, phone))
        assertEquals(null, AndroidCallAudio.rerouteTo(AudioRoute.SPEAKER, phone, w.marked))
        w.shown(phone.map { it.id })
        assertEquals("the mark kept", setOf(3), w.marked)
        // A later change (no device callback) lists it: the reroute is due, and takes the call.
        val listed = phone + wired
        assertFalse("nothing due without the mark", AndroidCallAudio.rerouteDue(false, emptySet(), listed))
        assertTrue(AndroidCallAudio.rerouteDue(false, w.marked, listed))
        assertEquals(wired, AndroidCallAudio.rerouteTo(AudioRoute.SPEAKER, listed, w.marked))
        w.shown(listed.map { it.id })
        assertTrue("used", w.marked.isEmpty())
        assertFalse(AndroidCallAudio.rerouteDue(false, w.marked, listed))
    }

    /** (GC #22027 item 1, #22230 item 2) A mark goes with its device's removal, at the member's choice (clear) and at stop. */
    @Test
    fun aMarkGoesWithItsDeviceAndAtTheMembersChoice() {
        val w = HeadsetWatch()
        w.seed(listOf(1))
        w.added(listOf(3 to AudioRoute.WIRED, 4 to AudioRoute.BLUETOOTH))
        w.removed(listOf(3))
        assertEquals(setOf(4), w.marked)
        w.clear()
        assertTrue(w.marked.isEmpty())
        w.added(listOf(5 to AudioRoute.WIRED))
        w.seed(listOf(1))
        assertTrue("a new start", w.marked.isEmpty())
    }
}

/** A headset is new by its own id among the devices the callback reported (#18637). */
class HeadsetWatchTest {
    @Test
    fun aHeadsetIsNewByItsId() {
        val w = HeadsetWatch()
        w.seed(listOf(1, 2)) // the earpiece and the speaker, there at registration
        assertFalse("the callback's first call: what is there", w.added(listOf(1 to AudioRoute.EARPIECE, 2 to AudioRoute.SPEAKER)))
        assertTrue("a wired headset plugged in", w.added(listOf(3 to AudioRoute.WIRED)))
        assertFalse("reported again", w.added(listOf(3 to AudioRoute.WIRED)))
        assertTrue("a second headset of the same kind is new too", w.added(listOf(4 to AudioRoute.BLUETOOTH)))
        assertFalse("a new device that is not a headset", w.added(listOf(5 to AudioRoute.SPEAKER, 6 to null)))
        w.removed(listOf(3))
        assertTrue("unplugged, then plugged in again", w.added(listOf(3 to AudioRoute.WIRED)))
        val atStart = HeadsetWatch()
        atStart.seed(listOf(7))
        assertFalse("a headset there when the callback was registered", atStart.added(listOf(7 to AudioRoute.WIRED)))
    }
}

