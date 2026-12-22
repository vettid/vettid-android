package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import java.time.Duration
import java.time.Instant

enum class CallDirection { OUTGOING, INCOMING }

/** Where a live call stands. */
enum class CallPhase {
    /** Outgoing: the offer is being made and sent to this member's vault. */
    STARTING,

    /** Outgoing: the vault has sent the offer on. */
    CALLING,

    /** Outgoing: the other member's device is ringing. */
    RINGING,

    /** Incoming: ringing here. */
    INCOMING,

    /** Answered: the two devices are finding a path. */
    CONNECTING,

    /** Media flows, encrypted under the call's keys. */
    ACTIVE,
}

/** Why a call ended. One text per value in the screens. */
enum class CallEnd {
    /** This member hung up. */
    HUNG_UP,

    /** The other member hung up. */
    PEER_HUNG_UP,

    /** The other member declined. */
    DECLINED,

    /** Declined here (on this device or another of the member's). */
    DECLINED_HERE,

    /** The other member is on another call (or both called each other at once). */
    BUSY,

    /** Nobody answered within the ring time. */
    NO_ANSWER,

    /** An incoming call that stopped before it was answered. */
    MISSED,

    /** Answered on another of the member's devices. */
    ANSWERED_ELSEWHERE,

    /** The connection or the call is no longer there. */
    UNAVAILABLE,

    /** This member's vault is already in a call. */
    OWN_VAULT_BUSY,

    /** (C2) The member turned calls with this connection off (perhaps on another device a moment before): `calls_off`. */
    CALLS_OFF,

    /** The daily owner check is due: no calls until it is done. */
    OWNER_CHECK_REQUIRED,

    /** This device found no network address to be reached at (for example a blocked network permission). */
    NO_ADDRESS,

    /** The two devices found no path to each other within 60 s. */
    COULD_NOT_CONNECT,

    /** The path was lost during the call. */
    CONNECTION_LOST,

    /** The call could not be encrypted: keys, suites or frames did not check out. Nothing unencrypted was played. */
    NOT_ENCRYPTED,

    /** The vault was locked. */
    LOCKED,

    /** Anything else. */
    FAILED,
}

sealed interface CallState {
    data object Idle : CallState

    data class Live(
        val connectionId: String,
        val direction: CallDirection,
        val phase: CallPhase,
        /** Null while an outgoing call is [CallPhase.STARTING]. */
        val callId: String? = null,
        val muted: Boolean = false,
        /** When media first flowed. */
        val activeSince: Instant? = null,
        /** Active, but the path is interrupted; the media stack is trying to get it back. */
        val reconnecting: Boolean = false,
        /**
         * (C2) This device's side of the answer is through: the callee's `call.answer` is with its vault, or the caller
         * has taken the answer. From then the call is `active` in the vault, and keep-alives may go (VAULT-MESSAGING
         * "Liveness"); one before it is answered `call.end{unavailable}`.
         */
        val answerThrough: Boolean = false,
        /**
         * (C2) The call is in form 2: placed in form 2, or answering an offer in form 2. That proves the vault C2 for
         * this call, whatever the `call.list` read has found yet: keep-alives go on it.
         */
        val formTwo: Boolean = false,
        /**
         * (C2, VAULT-MESSAGING "Key confirmation") This answering device sends no sound yet: its microphone is held back
         * until its receiver first decrypts a frame, whatever [muted] says. The screen shows the wait.
         */
        val microphoneHeld: Boolean = false,
        /** (C4) The call carries video now (both ways: no one-way video in C4). */
        val video: Boolean = false,
        /** (C4) The other side asks to add video: the member chooses ([CallMachine.answerVideoOffer]); the camera waits. */
        val videoAsked: Boolean = false,
        /**
         * (C4) Placed or offered as a video call (the call's signed media, kept after a voice-only answer): the incoming
         * screen offers "Answer with video" and "Voice only". Whether video flows is [video].
         */
        val videoCall: Boolean = false,
        /** (C4) The member asked to add video and the other side has not answered yet ("Asking {First} to turn on video…"). */
        val askingVideo: Boolean = false,
        /** (C4) The member's own camera choice while video is on ("Camera"). */
        val cameraOn: Boolean = true,
        /** (C4) The front camera is in use (the self-view mirrors it). */
        val frontCamera: Boolean = true,
        /**
         * (C4) The camera runs now (the call's video, the member's choice, no decrypt hold, the app in front): the
         * self-view is shown, and Switch camera offered, only then.
         */
        val cameraRunning: Boolean = false,
        /** (C4, GC #21845 item 4) The phone has a camera facing each way: Switch camera is offered only then. */
        val canSwitchCamera: Boolean = false,
    ) : CallState

    /** The last call, until it is dismissed or another begins. */
    data class Ended(
        val connectionId: String,
        val direction: CallDirection,
        val reason: CallEnd,
        val callId: String? = null,
        /** How long media flowed; null if it never did. */
        val duration: Duration? = null,
    ) : CallState
}

/** Measurements of a call, for the diagnostics view and the phone tests. No identifiers, nothing secret. */
data class CallDiagnostics(
    /** Outgoing: from the tap on Call to the vault's answer to `call.start`. */
    val tapToPlacedMs: Long? = null,
    /** Outgoing: from the tap on Call to `call.ringing` (the other phone rings). CALLS-PLAN §7 measures this. */
    val tapToRingingMs: Long? = null,
    /** From the answer (tapped here, or received) to the first media. */
    val answerToMediaMs: Long? = null,
    val media: MediaDiagnostics? = null,
    /**
     * (C4, the lead's ruling GC #21848) The call ended because the other side applied a video add this device had rolled
     * back: the two sides' m-lines differ and no offer can reconcile them. Recorded, never shown as a security failure.
     */
    val endedForAnUndoneAdd: Boolean = false,
    /**
     * The ICE servers this call was given, as [iceSummary] puts them: for the call-test screen, to tell whether the vault
     * signed a TURN entry. Null before the call has its servers, and for a call that ended before it got them.
     */
    val ice: String? = null,
)

/**
 * (C2; CALLS-PLAN §7 C5: "the app records direct or relayed per call, locally") How the calls that connected since the
 * process started went: directly between the two phones, through a relay, or not known (the stack never said). Three
 * counts and nothing else (no call id, address or time), in memory for the life of the process; kept in every build
 * with calls, and read only by the call test screen.
 */
data class CallPaths(val direct: Int = 0, val relayed: Int = 0, val unknown: Int = 0)

/** The times the state machine keeps. Defaults are the plan's; tests shorten nothing (virtual time). */
@Suppress("MagicNumber")
data class CallTimings(
    /** No address gathered after this long: the call ends [CallEnd.NO_ADDRESS]. */
    val gather: Duration = Duration.ofSeconds(8),
    /**
     * No media this long after the answer: the call ends [CallEnd.COULD_NOT_CONNECT]. 60 s (owner decision 2026-11-11,
     * VAULT-MESSAGING 0.88.16): a slow path (TURN, a network allowing only TCP 443) may take a while.
     */
    val connect: Duration = Duration.ofSeconds(60),
    /**
     * (C2) The answering device, its microphone held back, ends the call as not encrypted when no frame has decrypted
     * this long after its connection is established (VAULT-MESSAGING "Key confirmation").
     */
    val decrypt: Duration = Duration.ofSeconds(20),
    /**
     * (C4, ANDROID-PLAN 0.1.148) After the phone's default network changes, an ICE-restart update follows this long
     * after the last change (chosen; not in the spec).
     */
    val networkSettle: Duration = Duration.ofSeconds(2),
    /** (C4, VAULT-MESSAGING 0.98.0 "Nonce uniqueness of video") Every call ends this long after its answer. */
    val maxCall: Duration = Duration.ofHours(12),
    /** (C4, the lead's note GC #21537) A second inbound video stream this long ends the call (a re-added sender's overlap). */
    val videoStreamWindow: Duration = Duration.ofSeconds(3),
    /** (C4) An update offer refused `busy` (the other side's offer won at its vault) is sent again this long after. */
    val updateBusyRetry: Duration = Duration.ofSeconds(30),
    /** The caller rings for the offer's lifetime, kept within these bounds whatever the two clocks say. */
    val minRing: Duration = Duration.ofSeconds(10),
    val maxRing: Duration = Duration.ofSeconds(60),
    /** A callee stops ringing this long after the offer's `exp` if the caller's `call.end` has not come. */
    val incomingGrace: Duration = Duration.ofSeconds(3),
    val maxIncomingRing: Duration = Duration.ofSeconds(93),
    /** Local candidates wait this long to be sent together. */
    val iceBatch: Duration = Duration.ofMillis(200),
    /** At most one `call.ice` per interval (the relay takes 5 deposits a second from one sender). */
    val iceInterval: Duration = Duration.ofMillis(300),
    /** `call.ice` messages this device sends for one call (a vault forwards 256, both directions together). */
    val maxIceMessages: Int = 100,
    val diagnosticsEvery: Duration = Duration.ofSeconds(1),
    /** The pause before the vault's call events are listened to again after the listening ended. */
    val relisten: Duration = Duration.ofSeconds(1),
)

/** (C4, ANDROID-PLAN 0.1.148) What the other side did with video: one line on the call screen. */
enum class CallNotice {
    /** The other side answered this member's ask for video with audio: "{First} kept the call voice only." */
    KEPT_VOICE_ONLY,

    /** The other side dropped the call's video: "{First} switched to a voice call." */
    SWITCHED_TO_VOICE,

    /** A change the member asked for did not go through: "Couldn't change the call. It's still going." */
    CHANGE_FAILED,

    /** The camera permission was refused: "The camera isn't allowed. This is a voice call." */
    CAMERA_REFUSED,

    /** (Owner decision a, GC #21846) The camera stopped on its own mid-call: "Your camera stopped. The call is still going." */
    CAMERA_STOPPED,
}

/**
 * (C4, GC #21845 item 6) A one-time line and the call it belongs to ([callId]): the screen shows it only for that call,
 * so a line never reaches the next one.
 */
data class CallLine(val notice: CallNotice, val callId: String?)

/**
 * The ICE servers [servers] in brief, per entry: each URL scheme with its count, and `+cred` when the entry carries a
 * credential (a TURN entry the device may allocate with); `none` for no server. Only the four ICE schemes are named, any
 * other form is `other`: no host, port, username or credential, whatever the list holds.
 */
fun iceSummary(servers: List<CallWire.IceServer>): String =
    if (servers.isEmpty()) {
        "none"
    } else {
        servers.joinToString(" ") { s ->
            val schemes = s.urls.groupingBy { u -> u.substringBefore(':', "").takeIf { it in ICE_SCHEMES } ?: "other" }
                .eachCount().entries.joinToString(",") { "${it.key}:${it.value}" }
            if (s.username != null && s.credential != null) "$schemes+cred" else schemes
        }
    }

private val ICE_SCHEMES = setOf("stun", "stuns", "turn", "turns")
