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

    private val sp = AudioRoute.SPEAKER
    private val ep = AudioRoute.EARPIECE

    /** The member's Speaker tap, asked once by its own refresh, held until 5 s. */
    private val speakerTap = Tap(sp, until = 5_000, asks = 1)

    private fun facts(
        current: AudioRoute?,
        devices: List<RouteDevice>,
        marked: Set<Int> = emptySet(),
        reroute: Boolean = true,
        asked: Tap? = null,
        fresh: Boolean = false,
        pending: Boolean = false,
        held: Tap? = null,
        now: Long = 1_000,
        placed: Placed? = null,
        currentId: Int? = null,
    ) = RouteFacts(reroute, current, devices, marked, asked, fresh, pending, held, placed, now, currentId)

    /** A reroute of ours to [device] at [now]: it is placed for the hold. */
    private fun setTo(device: RouteDevice, used: Set<Int> = emptySet(), now: Long = 1_000) =
        RouteDecision(used = used, set = device, placed = Placed(device, now + RouteRequest.HOLD_MS))

    /**
     * On the earpiece with earbuds A, the member taps Speaker; before the platform applies it, a wired headset W is plugged
     * in and its microphone comes as its own add (or a device goes): the call goes to W once listed, never to A.
     */
    @Test
    fun aHeldSpeakerTapIsTheStartAcrossRefreshes() {
        val withBuds = listOf(budsA, earpiece, speaker)
        // W's output added: the tap cleared and held, W not listed yet: Speaker asked for again.
        val first = AndroidCallAudio.decide(facts(ep, withBuds, setOf(3), asked = speakerTap, fresh = true))
        assertEquals(RouteDecision(ask = sp, held = speakerTap.copy(asks = 2)), first)
        // W's microphone, its own add (nothing fresh): still from Speaker, not to the earbuds.
        val second = AndroidCallAudio.decide(facts(ep, withBuds, setOf(3), held = first.held))
        assertEquals(RouteDecision(ask = sp, held = speakerTap.copy(asks = 3)), second)
        // A device goes: the same.
        val removed = AndroidCallAudio.decide(facts(ep, withBuds, setOf(3), held = second.held, now = 2_000))
        assertEquals(null, removed.set)
        assertEquals(sp, removed.ask)
        // W listed (the platform still on the earpiece): W takes the call, its mark used, the hold ends.
        val listed = AndroidCallAudio.decide(facts(ep, withBuds + wired, setOf(3), reroute = false, held = removed.held))
        assertEquals(setTo(wired, used = setOf(3)), listed)
    }

    /** The hold ends when the platform reports Speaker, at its deadline, at the member's next tap, and at a pick. */
    @Test
    fun theHeldTapEnds() {
        val withBuds = listOf(budsA, earpiece, speaker)
        val held = speakerTap.copy(asks = 2)
        assertEquals("Speaker applied", RouteDecision(), AndroidCallAudio.decide(facts(sp, withBuds, setOf(3), held = held)))
        assertEquals(
            "Speaker applied when the add comes: nothing held",
            RouteDecision(),
            AndroidCallAudio.decide(facts(sp, withBuds, setOf(3), asked = speakerTap, fresh = true)),
        )
        // At the deadline the platform's route is the start again (the rule as before: the earbuds).
        assertEquals("the hold's end", setTo(budsA, now = 5_000), AndroidCallAudio.decide(facts(ep, withBuds, held = held, now = 5_000)))
        assertEquals("just before it", sp, AndroidCallAudio.decide(facts(ep, withBuds, held = held, now = 4_999)).ask)
        assertEquals(
            "a new request kept: no move of ours, nothing held",
            RouteDecision(),
            AndroidCallAudio.decide(facts(ep, withBuds, setOf(3), held = held, pending = true)),
        )
    }

    /** A held tap is asked for again within the tap's own asks: a platform that keeps turning it back is left to it. */
    @Test
    fun aHeldTapKeepsTheTapsAsks() {
        val withBuds = listOf(budsA, earpiece, speaker)
        val spent = speakerTap.copy(asks = 1 + RouteRequest.MAX_AGAIN)
        val d = AndroidCallAudio.decide(facts(ep, withBuds, setOf(3), reroute = false, held = spent))
        assertEquals("not asked, still the start", RouteDecision(held = spent), d)
        val last = AndroidCallAudio.decide(facts(ep, withBuds, reroute = false, held = speakerTap.copy(asks = RouteRequest.MAX_AGAIN)))
        assertEquals(sp, last.ask)
        assertEquals(speakerTap.copy(asks = 1 + RouteRequest.MAX_AGAIN), last.held)
    }

    /** Only a pending Speaker tap that an add clears is held and asked for again; the member's kept request is asked by itself. */
    @Test
    fun onlyAClearedSpeakerTapIsHeld() {
        val withBuds = listOf(budsA, earpiece, speaker)
        assertEquals(
            "an add with nothing fresh while the tap is kept: no second ask, nothing held",
            RouteDecision(),
            AndroidCallAudio.decide(facts(ep, withBuds, setOf(3), asked = speakerTap, pending = true)),
        )
        assertEquals(
            "an add with nothing fresh, the request gone: nothing held, the rule as before",
            setTo(budsA),
            AndroidCallAudio.decide(facts(ep, withBuds, asked = speakerTap)),
        )
        assertEquals(
            "a cleared tap for the earpiece: the platform's route is the start (the earbuds stay)",
            RouteDecision(),
            AndroidCallAudio.decide(facts(AudioRoute.BLUETOOTH, withBuds, setOf(3), asked = Tap(ep, 5_000, 1), fresh = true)),
        )
        assertEquals(
            "a cleared Speaker tap, the headset just added listed: it takes the call",
            setTo(wired, used = setOf(3)),
            AndroidCallAudio.decide(facts(AudioRoute.BLUETOOTH, withBuds + wired, setOf(3), asked = speakerTap, fresh = true)),
        )
    }

    /** Without a tap: none while the member's request is kept; the marks of the devices listed are used when one is due. */
    @Test
    fun theRefreshDecision() {
        val all = listOf(budsA, earpiece, speaker, wired)
        val d = { f: RouteFacts -> AndroidCallAudio.decide(f) }
        assertEquals("the member's request kept: nothing", RouteDecision(), d(facts(AudioRoute.BLUETOOTH, all, setOf(3), pending = true)))
        assertEquals("nothing due: nothing", RouteDecision(), d(facts(ep, phone, reroute = false)))
        assertEquals("not due: earbuds there do not take it", RouteDecision(), d(facts(ep, all, reroute = false)))
        assertEquals("due: they do", setTo(budsA), d(facts(ep, all)))
        assertEquals("from Speaker, a change with no mark: stays", RouteDecision(), d(facts(sp, all)))
        assertEquals("from the earbuds, no mark: stays", RouteDecision(), d(facts(AudioRoute.BLUETOOTH, all)))
        assertEquals(
            "a mark listed late: due, used, and it takes the call",
            setTo(wired, used = setOf(3)),
            d(facts(sp, all, setOf(3, 9), reroute = false)),
        )
        assertEquals(
            "due, nothing to move: the marks listed are used all the same",
            RouteDecision(used = setOf(3)),
            d(facts(AudioRoute.WIRED, all, setOf(3, 9))),
        )
        assertEquals("not listed yet: the mark kept", RouteDecision(), d(facts(sp, phone, setOf(3))))
    }

    /**
     * The same through the call's route state: the request as it was before the add is what is held, the marks of the
     * devices listed are used, and the hold is kept from one refresh to the next until the device just added takes the call.
     */
    @Test
    fun theRouteStateHoldsTheTapAcrossCallbacks() {
        var t = 0L
        val c = CallRoutes { t }
        c.seed(listOf(1, 2, 4))
        val withBuds = listOf(budsA, earpiece, speaker)
        c.request.ask(sp)
        assertEquals("the tap's own refresh asks for it", sp, c.request.again(ep, listOf(ep, sp, AudioRoute.BLUETOOTH)))
        assertEquals("kept: nothing of ours", RouteDecision(), c.decide(false, null, ep, earpiece.id, withBuds))
        t = 500
        val add = c.added(listOf(3 to AudioRoute.WIRED))
        assertEquals(CallRoutes.Added(Tap(sp, 5_000, 1), fresh = true), add)
        assertFalse("cleared by the add", c.request.pending)
        assertEquals(RouteDecision(ask = sp, held = Tap(sp, 5_000, 2)), c.decide(true, add, ep, earpiece.id, withBuds))
        // W's microphone, its own add (an input: no route), then a device going: Speaker again, not the earbuds.
        val mic = c.added(listOf(13 to null))
        assertEquals(CallRoutes.Added(null, fresh = false), mic)
        assertEquals(RouteDecision(ask = sp, held = Tap(sp, 5_000, 3)), c.decide(true, mic, ep, earpiece.id, withBuds))
        c.removed(listOf(13))
        assertEquals(sp, c.decide(true, null, ep, earpiece.id, withBuds).ask)
        assertFalse("nothing owed: no request kept", c.takeOwed())
        assertEquals(setTo(wired, used = setOf(3), now = 500), c.decide(false, null, ep, earpiece.id, withBuds + wired))
        assertTrue("the mark used", c.marked.isEmpty())
        assertEquals(
            "on W, the tap's hold ended: it stays",
            RouteDecision(placed = Placed(wired, 5_500)),
            c.decide(false, null, AudioRoute.WIRED, wired.id, withBuds + wired),
        )
    }

    /** An add with nothing fresh while the tap is kept: the request's own ask only, and a reroute owed at its hold's end. */
    @Test
    fun theRouteStateAsksOnceForAKeptTap() {
        val c = CallRoutes { 0L }
        c.seed(listOf(1, 2, 4))
        c.request.ask(sp)
        val add = c.added(listOf(4 to AudioRoute.BLUETOOTH))
        assertEquals(CallRoutes.Added(Tap(sp, 5_000, 0), fresh = false), add)
        assertEquals(sp, c.request.again(ep, listOf(ep, sp, AudioRoute.BLUETOOTH)))
        assertEquals("no second ask", RouteDecision(), c.decide(true, add, ep, earpiece.id, listOf(budsA, earpiece, speaker)))
        assertTrue(c.takeOwed())
        assertFalse("taken", c.takeOwed())
        c.removed(listOf(4))
        assertTrue("a device gone while kept: owed", c.takeOwed())
    }

    /** The call's end: no request, no hold, no mark, nothing owed. */
    @Test
    fun theRouteStateResets() {
        val c = CallRoutes { 0L }
        c.seed(listOf(1, 2))
        c.request.ask(sp)
        val add = c.added(listOf(3 to AudioRoute.WIRED))
        assertEquals(sp, c.decide(true, add, ep, earpiece.id, phone).ask)
        c.request.ask(sp)
        c.removed(listOf(9))
        c.reset()
        assertFalse(c.request.pending)
        assertTrue(c.marked.isEmpty())
        assertFalse(c.takeOwed())
        assertEquals("no hold", RouteDecision(), c.decide(false, null, ep, earpiece.id, phone))
        val placing = CallRoutes { 0L }
        placing.seed(listOf(1, 2, 4))
        val withWired = listOf(budsA, earpiece, speaker, wired)
        assertEquals(wired, placing.decide(true, placing.added(listOf(3 to AudioRoute.WIRED)), ep, earpiece.id, withWired).set)
        placing.reset()
        assertEquals("not placed: the rule as before", budsA, placing.decide(true, null, ep, earpiece.id, withWired).set)
        c.added(listOf(5 to AudioRoute.WIRED))
        c.memberChose()
        assertTrue("the member's choice: no mark", c.marked.isEmpty())
    }

    /**
     * On the earpiece with earbuds A, a wired headset W is plugged in and listed: W is set. Before (or just after) the
     * platform applies it, W's microphone comes as its own add: the call is not sent to A instead.
     */
    @Test
    fun aSecondCallbackAfterOurSet() {
        val c = CallRoutes { 1_000L }
        c.seed(listOf(1, 2, 4))
        val all = listOf(budsA, earpiece, speaker, wired)
        val out = c.added(listOf(3 to AudioRoute.WIRED))
        assertEquals(wired, c.decide(true, out, ep, earpiece.id, all).set)
        val mic = c.added(listOf(13 to null))
        assertEquals("the platform still on the earpiece: W set once more, not A", wired, c.decide(true, mic, ep, earpiece.id, all).set)
        assertEquals("not again", null, c.decide(true, c.added(listOf(14 to null)), ep, earpiece.id, all).set)
        assertEquals("on W", null, c.decide(true, c.added(listOf(15 to null)), AudioRoute.WIRED, wired.id, all).set)
    }

    /** The same from a held Speaker tap: W listed and set, then W's microphone before the platform applies W. */
    @Test
    fun aSecondCallbackAfterOurSetFromAHeldTap() {
        val c = CallRoutes { 1_000L }
        c.seed(listOf(1, 2, 4))
        val withBuds = listOf(budsA, earpiece, speaker)
        c.request.ask(sp)
        c.request.again(ep, listOf(ep, sp, AudioRoute.BLUETOOTH))
        val out = c.added(listOf(3 to AudioRoute.WIRED))
        assertEquals(sp, c.decide(true, out, ep, earpiece.id, withBuds).ask)
        assertEquals(wired, c.decide(false, null, ep, earpiece.id, withBuds + wired).set)
        val mic = c.added(listOf(13 to null))
        assertEquals(
            "second refresh: W set once more, not A",
            RouteDecision(set = wired, placed = Placed(wired, 6_000, resent = true)),
            c.decide(true, mic, ep, earpiece.id, withBuds + wired),
        )
    }

    /**
     * A device of ours placed: it is the start, and only a headset just added moves the call from it, until its hold ends,
     * it leaves the list, or the member asks for a route.
     */
    @Test
    fun aPlacedDeviceIsTheStart() {
        val all = listOf(budsA, earpiece, speaker, wired)
        val placed = Placed(wired, 6_000)
        val d = { f: RouteFacts -> AndroidCallAudio.decide(f) }
        val resent = placed.copy(resent = true)
        assertEquals("the old route shown: set once more", RouteDecision(set = wired, placed = resent), d(facts(ep, all, placed = placed)))
        assertEquals("set once more already: it stays", RouteDecision(placed = resent), d(facts(ep, all, placed = resent)))
        assertEquals("not due: it stays", RouteDecision(placed = placed), d(facts(ep, all, reroute = false, placed = placed)))
        assertEquals("applied: it stays", RouteDecision(placed = placed), d(facts(AudioRoute.WIRED, all, placed = placed)))
        assertEquals("just before the end", RouteDecision(placed = resent), d(facts(ep, all, placed = resent, now = 5_999)))
        assertEquals("the hold's end: the rule as before", setTo(budsA, now = 6_000), d(facts(ep, all, placed = placed, now = 6_000)))
        assertEquals("gone from the list: the rule as before", setTo(budsA), d(facts(ep, all - wired, placed = placed)))
        assertEquals("the member's request kept: nothing, unplaced", RouteDecision(), d(facts(ep, all, placed = placed, pending = true)))
        assertEquals(
            "another headset just added and listed: from W, it takes the call",
            setTo(budsB, used = setOf(5)),
            d(facts(ep, all + budsB, setOf(5), placed = placed)),
        )
        assertEquals("a second wired headset just added: from W, it stays", RouteDecision(used = setOf(6), placed = placed),
            d(facts(AudioRoute.WIRED, all + dev(6, AudioRoute.WIRED), setOf(6), placed = placed)))
        assertEquals(
            "the same, W not applied yet: from W still (not to the second wired headset), W set once more",
            RouteDecision(used = setOf(6), set = wired, placed = resent),
            d(facts(ep, all + dev(6, AudioRoute.WIRED), setOf(6), placed = placed)),
        )
        assertEquals(
            "a held tap and a placed device: the tap wins, the placing ends",
            RouteDecision(ask = sp, held = speakerTap.copy(asks = 2)),
            d(facts(ep, all, held = speakerTap, placed = placed)),
        )
    }

    /**
     * On the earbuds A, W plugged in and set; before the platform applies W (or after it refused it), A goes and the
     * platform falls back to the earpiece: W is set again, once.
     */
    @Test
    fun aPlacedDeviceNotAppliedIsSetAgainOnce() {
        val placed = Placed(wired, 6_000)
        val gone = listOf(earpiece, speaker, wired)
        val d = AndroidCallAudio.decide(RouteFacts(true, AudioRoute.EARPIECE, gone, placed = placed, now = 1_000))
        assertEquals(wired, d.set)
        assertEquals(placed.copy(resent = true), d.placed)
        val after = AndroidCallAudio.decide(RouteFacts(true, AudioRoute.EARPIECE, gone, placed = d.placed, now = 2_000))
        assertEquals("refused again: not retried", RouteDecision(placed = d.placed), after)
    }

    /**
     * We set the earpiece; within the hold, a headset already known (seeded, not just added) is listed
     * and a reroute is due: the call goes to the headset, not left on the built-in device. A placed headset still holds
     * against a known headset.
     */
    @Test
    fun aPlacedBuiltInYieldsToAKnownHeadset() {
        val d = { f: RouteFacts -> AndroidCallAudio.decide(f) }
        val withBuds = listOf(budsA, earpiece, speaker)
        assertEquals("placed earpiece: to the known earbuds", setTo(budsA), d(facts(ep, withBuds, placed = Placed(earpiece, 6_000))))
        assertEquals(
            "placed earpiece, the platform still on the earbuds: set them",
            setTo(budsA),
            d(facts(AudioRoute.BLUETOOTH, withBuds, placed = Placed(earpiece, 6_000))),
        )
        // (A reroute of ours never sets the speaker, so a placed speaker does not arise.)
        assertEquals("placed earpiece: to the known wired headset", setTo(wired),
            d(facts(ep, listOf(earpiece, speaker, wired), placed = Placed(earpiece, 6_000))))
        assertEquals("placed earpiece, no headset: it stays", RouteDecision(placed = Placed(earpiece, 6_000)),
            d(facts(ep, listOf(earpiece, speaker), placed = Placed(earpiece, 6_000))))
        assertEquals("placed wired headset, known earbuds: it stays", RouteDecision(placed = Placed(wired, 6_000)),
            d(facts(AudioRoute.WIRED, listOf(budsA, earpiece, speaker, wired), placed = Placed(wired, 6_000))))
        // No ping-pong: the yield places the earbuds, and the next due refresh, the earbuds reported, sets nothing.
        val first = d(facts(ep, withBuds, placed = Placed(earpiece, 6_000), currentId = earpiece.id))
        assertEquals(setTo(budsA), first)
        val second = d(facts(AudioRoute.BLUETOOTH, withBuds, placed = first.placed, now = 1_500, currentId = budsA.id))
        assertEquals("the next refresh: nothing more", RouteDecision(placed = first.placed), second)
        val refused = d(facts(ep, withBuds, placed = first.placed, now = 1_500, currentId = earpiece.id))
        assertEquals("refused: set once more", RouteDecision(set = budsA, placed = first.placed!!.copy(resent = true)), refused)
        assertEquals("then it stays", RouteDecision(placed = refused.placed),
            d(facts(ep, withBuds, placed = refused.placed, now = 2_000, currentId = earpiece.id)))
    }

    /**
     * We set earbuds B while the platform still reports earbuds A: both are Bluetooth, but B is not what the platform
     * uses, so B is set once more; with B reported (by id) it stays.
     */
    @Test
    fun aPlacedHeadsetIsComparedByDevice() {
        val d = { f: RouteFacts -> AndroidCallAudio.decide(f) }
        val all = listOf(budsA, budsB, earpiece, speaker)
        val placed = Placed(budsB, 6_000)
        val resent = placed.copy(resent = true)
        assertEquals("A reported: B set once more", RouteDecision(set = budsB, placed = resent),
            d(facts(AudioRoute.BLUETOOTH, all, placed = placed, currentId = budsA.id)))
        assertEquals("B reported: it stays", RouteDecision(placed = placed),
            d(facts(AudioRoute.BLUETOOTH, all, placed = placed, currentId = budsB.id)))
        assertEquals("set once more already: it stays", RouteDecision(placed = resent),
            d(facts(AudioRoute.BLUETOOTH, all, placed = resent, currentId = budsA.id)))
        assertEquals("no device id: by route, as before", RouteDecision(placed = placed),
            d(facts(AudioRoute.BLUETOOTH, all, placed = placed)))
        assertEquals("a device of no route of ours in use: B set once more", RouteDecision(set = budsB, placed = resent),
            d(facts(null, all, placed = placed, currentId = 9)))
    }

    /** The member's choice of route: the held tap and the device of ours go with the marks, so nothing asks for Speaker. */
    @Test
    fun theMembersChoiceEndsTheHoldAndThePlacing() {
        val c = CallRoutes { 1_000L }
        c.seed(listOf(1, 2, 4))
        val withBuds = listOf(budsA, earpiece, speaker)
        c.request.ask(sp)
        val add = c.added(listOf(3 to AudioRoute.WIRED))
        assertEquals(sp, c.decide(true, add, ep, earpiece.id, withBuds).ask)
        c.memberChose()
        assertEquals("a refresh before the member's route is asked for", RouteDecision(), c.decide(false, null, ep, earpiece.id, withBuds))
        val c2 = CallRoutes { 1_000L }
        c2.seed(listOf(1, 2, 4))
        assertEquals(wired, c2.decide(true, c2.added(listOf(3 to AudioRoute.WIRED)), ep, earpiece.id, withBuds + wired).set)
        c2.memberChose()
        assertEquals("no longer placed: the rule as before", budsA, c2.decide(true, null, ep, earpiece.id, withBuds + wired).set)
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

