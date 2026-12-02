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

    /** (GC #21981, #22003) Where a change of devices moves the call: the member's speaker stands unless a headset is added. */
    @Test
    fun theRerouteKeepsTheMembersSpeaker() {
        val phone = listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        val to = AndroidCallAudio::rerouteTo
        val none = emptySet<AudioRoute>()
        val wired = setOf(AudioRoute.WIRED)
        val bt = setOf(AudioRoute.BLUETOOTH)
        assertEquals("a headset leaving: the speaker stays", null, to(AudioRoute.SPEAKER, phone, none))
        assertEquals("one of two headsets leaving: the speaker stays", null, to(AudioRoute.SPEAKER, phone + AudioRoute.WIRED, none))
        assertEquals("a headset added takes it", AudioRoute.WIRED, to(AudioRoute.SPEAKER, phone + AudioRoute.WIRED, wired))
        assertEquals("a headset added that is no call route yet: the speaker stays", null, to(AudioRoute.SPEAKER, phone, wired))
        assertEquals("a headset leaving from itself: the earpiece", AudioRoute.EARPIECE, to(AudioRoute.WIRED, phone, none))
        val both = phone + AudioRoute.BLUETOOTH + AudioRoute.WIRED
        assertEquals("Bluetooth first", AudioRoute.BLUETOOTH, to(AudioRoute.EARPIECE, both, none))
        assertEquals("already there", null, to(AudioRoute.EARPIECE, phone, none))
        // (GC #22027 item 1) Earbuds already connected: a headset added keeps the speaker unless it is the route preferred.
        val earbuds = listOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        assertEquals("a wired headset added, not listed yet: the speaker stays", null, to(AudioRoute.SPEAKER, earbuds, wired))
        val listed = earbuds + AudioRoute.WIRED
        assertEquals("listed, but the earbuds are preferred: the speaker stays", null, to(AudioRoute.SPEAKER, listed, wired))
        assertEquals("a Bluetooth headset added takes it", AudioRoute.BLUETOOTH, to(AudioRoute.SPEAKER, earbuds, bt))
    }

    /** (GC #22027 item 1) A headset listed late as a call route: its mark is kept until it shows, and then reroutes. */
    @Test
    fun aHeadsetListedLateStillTakesTheCall() {
        val w = HeadsetWatch()
        w.seed(listOf(1, 2))
        val phone = listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        assertTrue(w.added(listOf(3 to AudioRoute.WIRED)))
        // The device callback's refresh: the route not listed yet.
        assertTrue(AndroidCallAudio.rerouteDue(true, w.addedRoutes, phone))
        assertEquals(null, AndroidCallAudio.rerouteTo(AudioRoute.SPEAKER, phone, w.addedRoutes))
        w.shown(phone)
        assertEquals("the mark kept", setOf(AudioRoute.WIRED), w.addedRoutes)
        // A later change (no device callback) lists it: the reroute is due, and takes the call.
        val listed = phone + AudioRoute.WIRED
        assertFalse("nothing due without the mark", AndroidCallAudio.rerouteDue(false, emptySet(), listed))
        assertTrue(AndroidCallAudio.rerouteDue(false, w.addedRoutes, listed))
        assertEquals(AudioRoute.WIRED, AndroidCallAudio.rerouteTo(AudioRoute.SPEAKER, listed, w.addedRoutes))
        w.shown(listed)
        assertTrue("used", w.addedRoutes.isEmpty())
        assertFalse(AndroidCallAudio.rerouteDue(false, w.addedRoutes, listed))
    }

    /** (GC #22027 item 1) A mark goes with its device's removal, and at the call's end (stop). */
    @Test
    fun aMarkGoesWithItsDeviceAndAtStop() {
        val w = HeadsetWatch()
        w.seed(listOf(1))
        w.added(listOf(3 to AudioRoute.WIRED, 4 to AudioRoute.BLUETOOTH))
        w.removed(listOf(3))
        assertEquals(setOf(AudioRoute.BLUETOOTH), w.addedRoutes)
        w.clear()
        assertTrue(w.addedRoutes.isEmpty())
        w.added(listOf(5 to AudioRoute.WIRED))
        w.seed(listOf(1))
        assertTrue("a new start", w.addedRoutes.isEmpty())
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

