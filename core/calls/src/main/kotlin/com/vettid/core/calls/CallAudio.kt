package com.vettid.core.calls

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.vettid.core.notify.Channels
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/** Where a call's sound goes. */
enum class AudioRoute { EARPIECE, SPEAKER, WIRED, BLUETOOTH }

data class AudioState(
    /** The route in use; null when no call has the audio. */
    val route: AudioRoute? = null,
    /** The routes this phone has right now. */
    val available: List<AudioRoute> = emptyList(),
)

/** A call device the phone lists: its id (as the device callback's) and its route. */
internal data class RouteDevice(val id: Int, val route: AudioRoute)

/** A call's audio on the phone: the communication mode, the focus and the route. No Telecom in C1 (it comes with C3). */
interface CallAudio {
    val state: StateFlow<AudioState>

    /** Takes the audio for a call: a headset if one is there, otherwise the earpiece. */
    fun start()

    fun setRoute(route: AudioRoute)

    /**
     * (GC #22230 item 2, #22238) The member chose a route themselves: the headsets just added no longer take the call
     * from the speaker. The app's own moves (to the speaker for video) do not call it.
     */
    fun memberChoseRoute() {}

    /** Gives the audio back. Safe to call without [start]. */
    fun stop()
}

/**
 * The route the member last asked for, kept for [holdMs] (owner phone test 2026-11-25: an early tap on the speaker seemed
 * to do nothing). It is shown at once, whatever the platform reports, and asked for again at each of the platform's
 * route and device changes meanwhile: the platform switches devices asynchronously and may make its own choice when
 * the call's audio starts. After [holdMs] the platform's route is shown again, so a request it refused is seen to go.
 * A request for a route the phone no longer has is dropped, and so is one when a device is added (a headset plugged in
 * takes the call, as before). It is asked for again at most [MAX_AGAIN] times, so a platform (or another app) that keeps
 * turning it back is not answered with a call per change.
 */
internal class RouteRequest(private val now: () -> Long, private val holdMs: Long = HOLD_MS) {
    private var wanted: AudioRoute? = null
    private var until = 0L
    private var asks = 0

    fun ask(route: AudioRoute) {
        wanted = route
        until = now() + holdMs
        asks = 0
    }

    /** Whether a request is still being kept. */
    val pending: Boolean get() = live() != null

    /** The request while it is kept (its route, the end of its hold and the asks made so far), else null. */
    val tap: Tap? get() = live()?.let { Tap(it, until, asks) }

    /** The route to ask the platform for again now ([current] is not it), or null. */
    fun again(current: AudioRoute?, available: List<AudioRoute>): AudioRoute? {
        val w = live()
        if (w != null && w !in available) wanted = null // the route is gone (a headset unplugged): dropped
        return w?.takeIf { it in available && it != current && asks <= MAX_AGAIN }?.also { asks++ }
    }

    /** The route to show: the requested one while it is kept, else the platform's. */
    fun shown(current: AudioRoute?): AudioRoute? = live() ?: current

    fun clear() {
        wanted = null
    }

    private fun live(): AudioRoute? {
        if (wanted != null && now() >= until) wanted = null
        return wanted
    }

    companion object {
        const val HOLD_MS = 5_000L

        /** The first ask, made by the tap's own refresh, and this many more. */
        const val MAX_AGAIN = 3
    }
}

/**
 * A member's route request as it stands: the [route], the end of its hold ([until], on [RouteRequest]'s clock) and how many
 * times it was asked for ([asks], at most [RouteRequest.MAX_AGAIN] more after the first).
 */
internal data class Tap(val route: AudioRoute, val until: Long, val asks: Int)

/**
 * The [device] a reroute of ours set, kept as the start of the reroutes that follow until [until]; [resent] once it was set
 * again because the platform did not report it at a later reroute.
 */
internal data class Placed(val device: RouteDevice, val until: Long, val resent: Boolean = false)

/**
 * What [AndroidCallAudio]'s refresh knows: [reroute] (a device came or went), [asked] (the member's request as it was before
 * a device callback's add, [fresh] when that add brought a headset and cleared the request), [pending] (the member's request
 * kept now), [held] (a Speaker tap an earlier add cleared, still held), [placed] (the device a reroute of ours set),
 * [now], the platform's [current] route, the call [devices] listed and the headsets just added, [marked].
 */
internal data class RouteFacts(
    val reroute: Boolean,
    val current: AudioRoute?,
    val devices: List<RouteDevice>,
    val marked: Set<Int> = emptySet(),
    val asked: Tap? = null,
    val fresh: Boolean = false,
    val pending: Boolean = false,
    val held: Tap? = null,
    val placed: Placed? = null,
    val now: Long = 0L,
    /** The id of the platform's communication device, [current]'s device: the placed device is compared by it. */
    val currentId: Int? = null,
)

/**
 * What a refresh does: the marks [used] (headsets just added that the phone now lists), the device to [set] (ours), the
 * route to [ask] for (the member's Speaker tap held), and the Speaker tap [held] and the device [placed] after it.
 */
internal data class RouteDecision(
    val used: Set<Int> = emptySet(),
    val set: RouteDevice? = null,
    val ask: AudioRoute? = null,
    val held: Tap? = null,
    val placed: Placed? = null,
)

/**
 * The devices the platform has reported to the device callback, by id, so that a headset is told new by its own id
 * (#18637): not by the routes last shown, which a refresh in between may already have taken from the platform's list.
 * Seeded with the devices there when the callback is registered (its first call lists those).
 */
internal class HeadsetWatch {
    private val known = mutableSetOf<Int>()

    /**
     * (GC #22027 item 1, #22230) The headsets just added, by id, that the phone has not listed as call devices yet: each
     * is the mark that lets the next reroute take the call from the speaker to that device, kept until it shows.
     */
    private val marks = mutableSetOf<Int>()

    fun seed(ids: Collection<Int>) {
        known.clear()
        known += ids
        marks.clear()
    }

    /** Takes the devices just added (id, route); whether one is a headset, wired or Bluetooth, not known before. */
    fun added(devices: List<Pair<Int, AudioRoute?>>): Boolean {
        var fresh = false
        for ((id, route) in devices) {
            if ((route == AudioRoute.WIRED || route == AudioRoute.BLUETOOTH) && id !in known) {
                fresh = true
                marks += id
            }
        }
        known += devices.map { it.first }
        return fresh
    }

    fun removed(ids: Collection<Int>) {
        known -= ids.toSet()
        marks -= ids.toSet()
    }

    /** The ids of the headsets just added, not yet seen as call devices. */
    val marked: Set<Int> get() = marks.toSet()

    /** The phone lists the call devices [ids] now: the marks of those that show are used. */
    fun shown(ids: Collection<Int>) {
        marks.removeAll(ids.toSet())
    }

    /** No mark: at the call's end, and (GC #22230 item 2) at the member's own choice of route, which wins. */
    fun clear() {
        marks.clear()
    }
}

/**
 * A call's route state, apart from the platform: the member's [request], the headsets just added ([HeadsetWatch]), a
 * Speaker tap that an add cleared, held ([AndroidCallAudio.decide]), and a reroute owed at the request's hold's end.
 */
internal class CallRoutes(private val now: () -> Long) {
    val request = RouteRequest(now)
    private val headsets = HeadsetWatch()
    private var held: Tap? = null
    private var placed: Placed? = null

    /** A device came or went while a request was kept: its reroute is made when the hold ends. */
    private var owed = false

    /** A device callback's add: the member's request as it was before it ([asked]), and whether it brought a headset. */
    data class Added(val asked: Tap?, val fresh: Boolean)

    /** The headsets just added, by id. */
    val marked: Set<Int> get() = headsets.marked

    fun seed(ids: Collection<Int>) = headsets.seed(ids)

    /**
     * Devices just added (id, route). A headset just added takes the call, as before: the member's pending tap does not
     * keep it away (it is cleared). The callback's first call, at registration, lists the devices already there: those
     * clear nothing, and a request kept then owes a reroute at its hold's end.
     */
    fun added(devices: List<Pair<Int, AudioRoute?>>): Added {
        val asked = request.tap
        val fresh = headsets.added(devices)
        if (fresh) {
            request.clear()
        } else if (request.pending) {
            owed = true
        }
        return Added(asked, fresh)
    }

    fun removed(ids: Collection<Int>) {
        headsets.removed(ids)
        if (request.pending) owed = true
    }

    /** The reroute owed, if any, taken. */
    fun takeOwed(): Boolean = owed.also { owed = false }

    /** The member's choice after an add wins: no mark, held tap or device of ours moves the call later. */
    fun memberChose() {
        headsets.clear()
        held = null
        placed = null
    }

    /** The call's end: nothing kept. */
    fun reset() {
        request.clear()
        held = null
        placed = null
        owed = false
        headsets.clear()
    }

    /**
     * A refresh's decision ([AndroidCallAudio.decide]) on the platform's [current] route and the call [devices] listed,
     * after [added] when it follows a device callback's add: the marks it uses are used, and the Speaker tap it holds kept.
     */
    fun decide(reroute: Boolean, added: Added?, current: AudioRoute?, currentId: Int?, devices: List<RouteDevice>): RouteDecision {
        val facts = RouteFacts(
            reroute = reroute,
            current = current,
            devices = devices,
            marked = headsets.marked,
            asked = added?.asked,
            fresh = added?.fresh == true,
            pending = request.pending,
            held = held,
            placed = placed,
            now = now(),
            currentId = currentId,
        )
        return AndroidCallAudio.decide(facts).also {
            headsets.shown(it.used)
            held = it.held
            placed = it.placed
        }
    }
}

/** The sounds around a call. */
interface CallTones {
    /** The caller's ring-back tone while the other phone rings. */
    fun ringBack(on: Boolean)

    /** The phone's ringtone for an incoming call (it follows the phone's ringer mode). */
    fun ringtone(on: Boolean)
}

/**
 * [CallAudio] on `AudioManager`: `MODE_IN_COMMUNICATION`, transient audio focus for voice communication, and the
 * route by `setCommunicationDevice` (the minimum SDK is 31, so only that API). Routing to a Bluetooth headset needs
 * no permission this way.
 */
class AndroidCallAudio(context: Context) : CallAudio {
    private val manager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val flow = MutableStateFlow(AudioState())
    override val state: StateFlow<AudioState> = flow.asStateFlow()
    private val direct = Executor { it.run() }
    private var active = false
    private val calls = CallRoutes(SystemClock::elapsedRealtime)
    private val main = Handler(Looper.getMainLooper())

    /** When a request's hold ends, the platform's route is looked at and shown again (and a reroute owed is made). */
    private val holdEnded = Runnable {
        synchronized(this) { refresh(reroute = calls.takeOwed()) }
    }

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
        )
        .setOnAudioFocusChangeListener { }
        .build()

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            // Only an output is marked (a headset's microphone has its own id, never a call device);
            // every id is known. The add and its refresh are one step ([CallRoutes.added]).
            synchronized(this@AndroidCallAudio) {
                refresh(reroute = true, added = calls.added(added.map { d -> d.id to routeOf(d)?.takeIf { d.isSink } }))
            }
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            synchronized(this@AndroidCallAudio) {
                calls.removed(removed.map { it.id })
                refresh(reroute = true)
            }
        }
    }
    private val changed = AudioManager.OnCommunicationDeviceChangedListener { refresh(reroute = false) }

    @Synchronized
    override fun start() {
        if (active || manager == null) return
        active = true
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        manager.requestAudioFocus(focus)
        calls.seed(manager.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS).map { it.id })
        manager.registerAudioDeviceCallback(devices, null)
        manager.addOnCommunicationDeviceChangedListener(direct, changed)
        refresh(reroute = true)
    }

    @Synchronized
    override fun setRoute(route: AudioRoute) {
        if (!active || manager == null) return
        calls.request.ask(route)
        refresh(reroute = false) // asks the platform for it (once: the switch is asynchronous)
        main.removeCallbacks(holdEnded)
        main.postDelayed(holdEnded, RouteRequest.HOLD_MS + HOLD_SLACK_MS)
    }

    @Synchronized
    override fun memberChoseRoute() {
        calls.memberChose()
    }

    private fun apply(route: AudioRoute) {
        manager?.let { m -> m.availableCommunicationDevices.firstOrNull { routeOf(it) == route }?.let { m.setCommunicationDevice(it) } }
    }

    @Synchronized
    override fun stop() {
        if (!active || manager == null) return
        active = false
        calls.reset()
        main.removeCallbacks(holdEnded)
        runCatching { manager.unregisterAudioDeviceCallback(devices) }
        runCatching { manager.removeOnCommunicationDeviceChangedListener(changed) }
        runCatching { manager.clearCommunicationDevice() }
        runCatching { manager.abandonAudioFocusRequest(focus) }
        manager.mode = AudioManager.MODE_NORMAL
        flow.value = AudioState()
    }

    /** A headset that was plugged in or went away changes the route: to it, or back to the earpiece. */
    @Synchronized
    private fun refresh(reroute: Boolean, added: CallRoutes.Added? = null) {
        if (!active || manager == null) return
        val available = manager.availableCommunicationDevices
        val routes = available.mapNotNull(::routeOf).distinct().sortedBy { it.ordinal }
        // The member's own request wins while it is kept: asked for again, and no reroute of ours over it.
        calls.request.again(manager.communicationDevice?.let(::routeOf), routes)?.let(::apply)
        val devices = available.mapNotNull { d -> routeOf(d)?.let { RouteDevice(d.id, it) } }
        val inUse = manager.communicationDevice
        val decision = calls.decide(reroute, added, inUse?.let(::routeOf), inUse?.id, devices)
        decision.set?.let { to -> available.firstOrNull { it.id == to.id }?.let { manager.setCommunicationDevice(it) } }
        decision.ask?.let(::apply)
        flow.value = AudioState(calls.request.shown(manager.communicationDevice?.let(::routeOf)), routes)
    }

    companion object {
        /** The request's end is looked at a little after it. */
        private const val HOLD_SLACK_MS = 100L

        /** A headset before the earpiece; the speaker only when the member asks. */
        private val PREFERRED = listOf(AudioRoute.BLUETOOTH, AudioRoute.WIRED, AudioRoute.EARPIECE)

        /**
         * Where a change of the phone's devices moves the call from [current], or null to leave it: to a headset when one
         * is there, else to the earpiece. (The lead's rulings GC #22003, #22230) The member's Speaker stays through any
         * change but a headset newly added ([marked], by device id), and then goes to that device itself, once it is a call
         * device: never to another of the same type that was there before.
         */
        internal fun rerouteTo(current: AudioRoute?, devices: List<RouteDevice>, marked: Set<Int> = emptySet()): RouteDevice? {
            // The device just added and listed, in the preferred order of the marked ones.
            fun added(skip: AudioRoute?) =
                PREFERRED.firstNotNullOfOrNull { r -> devices.firstOrNull { it.route == r && r != skip && it.id in marked } }
            return when {
                current == AudioRoute.SPEAKER -> added(null)
                // (GC #22278 item 1, the lead's ruling) Away from Speaker too, a device just added takes the call first, the
                // first in the preferred order that is not of the type in use; a second headset of the type already in
                // use does not (accepted, GC #22238 item 2), and then nothing moves.
                added(null) != null -> added(current)
                else -> PREFERRED.firstOrNull { r -> devices.any { it.route == r } }?.takeIf { it != current }
                    ?.let { p -> devices.first { it.route == p } }
            }
        }

        /**
         * [refresh]'s decision, pure. While the member's request is kept ([RouteFacts.pending]) nothing of ours moves the
         * call. Otherwise, when a reroute is due ([rerouteDue]), the marks of the headsets just added that the phone now
         * lists are used, and [rerouteTo] picks the device to set.
         *
         * A Speaker tap the platform has not applied yet, cleared by a headset just added, is held: until the platform
         * reports Speaker, its hold ends, the call goes to a device or the member asks again, every refresh's reroute
         * starts from Speaker (only the headset just added takes the call, not the earbuds the platform still shows), and
         * Speaker is asked for again when nothing is picked, within the tap's asks. Any other tapped route is not held: the
         * route the platform shows is the start, so a tap for one headset is not lost to another of its type being added.
         *
         * The device a reroute of ours sets is placed: for [RouteRequest.HOLD_MS], while it is listed and no request of the
         * member's is kept, it is the start of the reroutes that follow. A placed headset is moved from only by a headset
         * just added; a placed earpiece by any headset ([yields], GC #23770 item 1). So a second callback of the same add
         * (the headset's microphone, a device going), before or just after the platform applies it, does not send the call
         * to the preferred headset instead. Known limit: should the platform still list a headset that is going when a
         * placed earpiece's next callback comes, the earpiece yields to it; the set fails or the headset leaves the list,
         * and the placing ends. When a reroute is due and the platform does not report the placed device ([reported], by
         * device id), it is set again, once per placing.
         */
        internal fun decide(f: RouteFacts): RouteDecision {
            val tap = heldTap(f)
            val placed = placedNow(f, tap)
            val due = !f.pending && rerouteDue(f.reroute, f.marked, f.devices)
            val used = if (due) f.marked.intersect(f.devices.map { it.id }.toSet()) else emptySet()
            val start = tap?.route ?: placed?.device?.route ?: f.current
            val pick = if (due) rerouteTo(start, f.devices, f.marked)?.takeIf { movesFrom(placed, it, f.marked) } else null
            val set = pick?.let { Placed(it, f.now + RouteRequest.HOLD_MS) }
                ?: placed?.takeIf { due && !it.resent && !reported(f, it) }?.copy(resent = true)
            if (set != null) return RouteDecision(used = used, set = set.device, placed = set)
            val again = tap?.takeIf { t -> f.devices.any { it.route == t.route } && t.asks <= RouteRequest.MAX_AGAIN }
            return RouteDecision(used = used, ask = again?.route, held = again?.copy(asks = again.asks + 1) ?: tap, placed = placed)
        }

        /**
         * (GC #23770 item 1) A placed earpiece or speaker yields to any headset the reroute picks, one already known
         * included; only a placed headset holds the call against all but a headset just added.
         */
        private fun yields(placed: Placed, pick: RouteDevice): Boolean =
            placed.device.route !in HEADSETS && pick.route in HEADSETS

        /** Whether [pick] may take the call from the device [placed], if any: one just added, or one [placed] yields to. */
        private fun movesFrom(placed: Placed?, pick: RouteDevice, marked: Set<Int>): Boolean =
            placed == null || pick.id in marked || yields(placed, pick)

        /**
         * (GC #23770 item 2) Whether the platform reports the placed device: by device id when the platform's device is
         * known, so a second headset of the same type is not taken for it; else by route.
         */
        private fun reported(f: RouteFacts, placed: Placed): Boolean =
            f.currentId?.let { it == placed.device.id } ?: (placed.device.route == f.current)

        /** The routes that are headsets. */
        private val HEADSETS = setOf(AudioRoute.BLUETOOTH, AudioRoute.WIRED)

        /**
         * The device placed at this refresh, while it stands. A held tap and a placed device never stand together (a pick
         * ends the hold; a tap is held only after a request of the member's, which ends the placing); should both come,
         * the tap wins and the placing ends.
         */
        private fun placedNow(f: RouteFacts, tap: Tap?): Placed? =
            f.placed?.takeIf { tap == null && !f.pending && f.now < it.until && it.device in f.devices }

        /** The Speaker tap held at this refresh: the one this add cleared, else the one held before, while it stands. */
        private fun heldTap(f: RouteFacts): Tap? {
            val cleared = f.asked?.takeIf { f.fresh && it.route == AudioRoute.SPEAKER }
            return (cleared ?: f.held)?.takeIf { !f.pending && f.now < it.until && it.route != f.current }
        }

        /**
         * (GC #22027 item 1) A reroute is due at a device change ([reroute]), or when a headset just added shows as a call
         * device only later (listed after its device callback).
         */
        internal fun rerouteDue(reroute: Boolean, marked: Set<Int>, devices: List<RouteDevice>): Boolean =
            reroute || devices.any { it.id in marked }

        internal fun routeOf(d: AudioDeviceInfo): AudioRoute? = routeOfType(d.type)

        internal fun routeOfType(type: Int): AudioRoute? = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> AudioRoute.WIRED
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID -> AudioRoute.BLUETOOTH
            else -> null
        }
    }
}

/**
 * One sound that is either playing or not. [CallsController] reports the tones' wanted state at every change of the
 * call's state, so most calls say "on" while it already is (or "off" while it is not): those do nothing. Restarting a
 * tone that plays would cut and restart it; releasing one that was just started raced the platform's tone thread
 * (`ToneGenerator: --- Stop timed out`, owner phone test 2026-10-27). [begin] returns what plays (null: it could not
 * start, and the next "on" tries again); [end] stops it.
 */
internal class ToneSlot<T : Any>(private val begin: () -> T?, private val end: (T) -> Unit) {
    private var playing: T? = null

    @Synchronized
    fun set(on: Boolean) {
        if (on == (playing != null)) return
        if (on) {
            playing = begin()
        } else {
            playing?.let(end)
            playing = null
        }
    }
}

/** [CallTones] with the platform's tone generator and VettID's own ringtone (the Calls channel's sound, owner decision 2026-10-26). */
class AndroidCallTones(context: Context) : CallTones {
    private val app = context.applicationContext

    // Stopped first, then released, and the release off the caller's (the main) thread: it waits for the generator's
    // own thread, which logged "don't call waitForExit() from this Thread object's thread" when it ran there.
    private val ringBackSlot = ToneSlot<ToneGenerator>(
        begin = {
            runCatching {
                val generator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, RING_BACK_VOLUME)
                // A tone that did not start is not "playing": released at once, and the next "on" tries again.
                val started = runCatching { generator.startTone(ToneGenerator.TONE_SUP_RINGTONE) }.getOrDefault(false)
                if (started) {
                    generator
                } else {
                    runCatching { generator.release() }
                    null
                }
            }.getOrNull()
        },
        end = { generator ->
            releaser.execute {
                runCatching { generator.stopTone() }
                runCatching { generator.release() }
            }
        },
    )

    private val ringtoneSlot = ToneSlot<Ringtone>(
        begin = {
            runCatching {
                RingtoneManager.getRingtone(app, Channels.soundUri(app, com.vettid.core.notify.R.raw.vettid_ringtone))?.apply {
                    audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
                    isLooping = true
                    play()
                }
            }.getOrNull()
        },
        end = { runCatching { it.stop() } },
    )

    override fun ringBack(on: Boolean) = ringBackSlot.set(on)

    override fun ringtone(on: Boolean) = ringtoneSlot.set(on)

    private companion object {
        const val RING_BACK_VOLUME = 60

        /** One thread, so that a stop and the release of the next tone keep their order. */
        val releaser: Executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "call-tone-release").apply { isDaemon = true }
        }
    }
}
