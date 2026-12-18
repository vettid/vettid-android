package com.vettid.core.calls

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vettid.core.data.account.AccountNames
import com.vettid.core.notify.Channels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/** What the call service shows and can do; the calls controller is it. */
interface CallServiceHost {
    val state: StateFlow<CallState>

    /**
     * The name to show for [connectionId] in the call's notification, or null (it then says "VettID call"): null
     * too when the member's notifications show no names (the same choice the message notifications follow).
     */
    fun displayName(connectionId: String): String?

    fun hangUp()

    /**
     * (C3) Answers the ringing call [callId] from its notification: voice only (the notification has no room for video);
     * another call that rings by then is not answered.
     */
    fun answerFromNotification(callId: String)

    /** (C3) Declines the ringing call [callId] from its notification; another call is not declined. */
    fun declineFromNotification(callId: String)

    /**
     * (C3) The name for the ringing notification: [displayName], but none while the app lock's [cover] is up (no names
     * whenever opening VettID would show the app lock).
     */
    fun ringingName(connectionId: String): String?

    /** (C3) The app lock's cover is up: the ringing notification is posted again, without the name, when it changes. */
    val cover: StateFlow<Boolean>

    /**
     * (C3) Whether the microphone permission is granted. Without it, the notification's Answer opens the app, whose call
     * screen asks for it: no answer goes without it (CALLS-PLAN 0.1.11).
     */
    fun microphoneAllowed(): Boolean

    /**
     * (C3) Whether the notification's Answer and Decline act at once. False while the app lock covers the app and the
     * build does not let them past it: they then open the app, which asks for the lock first. The app lets them past it
     * (owner decision a, Ground Control #30042).
     */
    fun actsFromNotification(): Boolean

    /**
     * (C3) The ringing notification of [callId] could not be posted (refused by Android, notifications off): the app
     * rings the call itself.
     */
    fun ringingNotShown(callId: String?)
}

/**
 * Keeps a call alive, and its microphone, when the app is no longer in front: a foreground service of types
 * `phoneCall` and `microphone` for the life of a call, with one silent, ongoing notification (the connection's name,
 * "Call in progress", Hang up). It holds nothing of the call: it follows [CallServiceHost.state] and stops when no
 * call is live.
 *
 * (C3) A ringing call starts it too, from the background: of type `phoneCall` alone (Android lets no `microphone`
 * service start from the background; the microphone is added once the member answers), with the ringing
 * notification: a `CallStyle` incoming call on the Calls channel, which plays the ringtone and loops it
 * (`FLAG_INSISTENT`) until it is answered, declined or ends, with Answer and Decline and a full-screen intent that opens
 * the app (ANDROID-PLAN 0.1.71 "Sounds"; CALLS-PLAN §4). The app's activity does not show over the lock screen, so a
 * locked phone shows the notification there, whose public version names nobody (CALLS-PLAN 0.1.11). On answer the
 * ringing notification is cancelled and the ongoing call is a new, silent one. Answer and Decline act on the call
 * they were posted for only; whether they act past the app lock is [CallServiceHost.actsFromNotification].
 *
 * Android may refuse to start the service from the background (an app's other foreground service, the on-phone
 * connection, is no exemption). The ringing notification is then posted by itself: the same one with its full-screen
 * intent when Android allows the app that, else a plain heads-up with the same sound, Answer and Decline. A tap on
 * either starts the service, which a tap on a notification allows.
 */
class CallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    /** The call this service answered from its notification (its state may still say it rings for a moment). */
    private var answeredCall: String? = null

    @Suppress("ReturnCount")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = host
        val live = current?.state?.value as? CallState.Live
        if (act(current, intent)) answeredCall = live?.callId
        if (current == null || live == null) {
            // Started with nothing to show (the process was restarted, or the call ended meanwhile): go away at once.
            foreground(null, null)
            stop()
            return START_NOT_STICKY
        }
        if (!foreground(current, live)) {
            stop()
            if (live.phase == CallPhase.INCOMING) {
                // A ringing call is not ended for it: its notification rings by itself.
                ringWithoutService(applicationContext, current, live)
            } else {
                // Android refused the service for this call: without it the call would lose the microphone (or the
                // app be ended for not showing the service it promised). The call ends instead.
                current.hangUp()
            }
            return START_NOT_STICKY
        }
        scope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        scope.launch {
            // The cover too: the ringing notification is posted again with or without the name.
            combine(current.state, current.cover) { s, _ -> s }.collect { s ->
                val shown = s is CallState.Live && foreground(current, s)
                if (!shown) stop()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * What the notification's actions ask: Hang up any live call; Answer and Decline only the call they were for. True
     * when it answered: the service then shows the call as answered at once, with the microphone, while the tap that
     * started it still lets Android give the microphone to a service started from the background.
     */
    private fun act(host: CallServiceHost?, intent: Intent?): Boolean {
        val live = host?.state?.value as? CallState.Live
        val forThisCall = live != null && live.phase == CallPhase.INCOMING && live.callId != null &&
            live.callId == intent?.getStringExtra(EXTRA_CALL_ID)
        when (intent?.action) {
            ACTION_HANG_UP -> host?.hangUp()
            ACTION_ANSWER -> if (forThisCall) {
                host?.answerFromNotification(checkNotNull(live?.callId))
                return true
            }
            ACTION_DECLINE -> if (forThisCall) host?.declineFromNotification(checkNotNull(live?.callId))
        }
        return false
    }

    /**
     * Shows the service. (C3) While the call rings, with `phoneCall` alone and the ringing notification. Otherwise with
     * both types; if Android refuses the microphone type (the permission was taken away, or the app is not in front),
     * with `phoneCall` alone, which keeps the call's process alive. False if neither was taken. (C4) While the call has
     * video, the camera type too, first; refused (the camera permission taken away, the app not in front), the call
     * goes on without it.
     */
    private fun foreground(host: CallServiceHost?, live: CallState.Live?): Boolean {
        // A call answered from the notification is shown answered while its state still says it rings.
        val answered = live?.callId != null && live.callId == answeredCall
        val rings = live?.phase == CallPhase.INCOMING && !answered
        if (host != null && live != null && rings) {
            val n = ringing(this, host, live, fullScreen = true)
            return runCatching {
                ServiceCompat.startForeground(this, RING_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            }.isSuccess
        }
        val n = notification(host, live)
        val both = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val withCamera = if (live?.video == true) listOf(both or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) else emptyList()
        val shown = (withCamera + listOf(both, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)).any { types ->
            runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, n, types) }.isSuccess
        }
        // The ringing notification goes once the call no longer rings (its ringtone with it), whoever posted it.
        cancelRinging(this)
        return shown
    }

    private fun stop() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun notification(host: CallServiceHost?, live: CallState.Live?): Notification {
        Channels.ensure(this)
        val name = AccountNames.isolateOrNull(live?.let { host?.displayName(it.connectionId) })
            ?: getString(R.string.core_calls_notification_unnamed)
        val open = openApp(this)
        val hangUp = action(this, ACTION_HANG_UP, REQUEST_HANG_UP, null)
        // On the lock screen: that a call is going on, never with whom (the public version has no name). Both are
        // silent: on the Calls channel only the ringing notification makes a sound (the ringtone).
        val public = NotificationCompat.Builder(this, Channels.CALLS)
            .setSmallIcon(com.vettid.core.notify.R.drawable.ic_stat_vettid)
            .setContentTitle(getString(R.string.core_calls_notification_public))
            .setContentText(getString(R.string.core_calls_notification_ongoing))
            .setSilent(true)
            .build()
        return NotificationCompat.Builder(this, Channels.CALLS)
            .setSmallIcon(com.vettid.core.notify.R.drawable.ic_stat_vettid)
            .setContentText(getString(R.string.core_calls_notification_ongoing))
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(Person.Builder().setName(name).build(), hangUp))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 0x7CA11
        private const val RING_ID = 0x7CA12
        private const val ACTION_HANG_UP = "com.vettid.core.calls.HANG_UP"
        private const val ACTION_ANSWER = "com.vettid.core.calls.ANSWER"
        private const val ACTION_DECLINE = "com.vettid.core.calls.DECLINE"
        private const val EXTRA_CALL_ID = "com.vettid.core.calls.CALL_ID"
        private const val REQUEST_HANG_UP = 1
        private const val REQUEST_ANSWER = 2
        private const val REQUEST_DECLINE = 3

        /** The longest a call rings here ([CallTimings.maxIncomingRing], 93 s) and a little more. */
        private const val RING_TIMEOUT_MS = 100_000L

        /**
         * (C3) Whether a ringing call's notification can be heard: notifications allowed, and the Calls channel not
         * turned off.
         */
        fun canRing(context: Context): Boolean {
            val nm = NotificationManagerCompat.from(context)
            if (!nm.areNotificationsEnabled()) return false
            Channels.ensure(context)
            val channel = nm.getNotificationChannel(Channels.CALLS)
            // A channel the member made silent (or without a sound) would ring nothing: the app rings then, as it did
            // before calls rang through the notification (chosen; not in the spec).
            return channel != null && channel.importance >= NotificationManagerCompat.IMPORTANCE_DEFAULT && channel.sound != null
        }

        /** The calls controller of this process; the service has nothing to show without it. */
        @Volatile
        var host: CallServiceHost? = null

        /**
         * Starts the service for the live call: from the visible app (a tap on Call or Answer), or (C3) for a call that
         * rings, from the background too.
         */
        fun start(context: Context) {
            val app = context.applicationContext
            val started = runCatching { ContextCompat.startForegroundService(app, Intent(app, CallService::class.java)) }.isSuccess
            if (!started) {
                val h = host ?: return
                val live = h.state.value as? CallState.Live ?: return
                if (live.phase == CallPhase.INCOMING && ringedCall != live.callId) {
                    ringedCall = live.callId
                    ringWithoutService(app, h, live)
                }
            }
        }

        /** The ringing notification posted without the service: taken away once that call no longer rings. */
        private val ringWatch = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        @Volatile
        private var ringWatchJob: kotlinx.coroutines.Job? = null

        @Volatile
        private var ringStopJob: kotlinx.coroutines.Job? = null

        /** Whether [live], rung without the service, still rings. */
        private fun stillRings(host: CallServiceHost, live: CallState.Live): Boolean =
            (host.state.value as? CallState.Live)?.let { it.phase == CallPhase.INCOMING && it.callId == live.callId } ?: false

        /** The call last rung without the service: posted once, not again for each of its states. */
        @Volatile
        internal var ringedCall: String? = null

        /**
         * (C3) Rings [live] with no service: its notification posted by itself (with the full-screen intent only when
         * Android allows it), and cancelled once that call stops ringing.
         */
        internal fun ringWithoutService(app: Context, host: CallServiceHost, live: CallState.Live) {
            // A CallStyle needs the service or a full-screen intent: without both, the plain heads-up.
            val fullScreen = fullScreenAllowed(app) && openApp(app) != null
            val allowed = ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED && NotificationManagerCompat.from(app).areNotificationsEnabled()
            ringWatchJob?.cancel()
            // One collector posts it first and again whenever the cover changes while it rings (with or without the
            // name): subscribed before the first post, so no change of the cover falls between the two. Started at once,
            // in this call.
            var first = true
            ringWatchJob = ringWatch.launch(start = CoroutineStart.UNDISPATCHED) {
                host.cover.takeWhile { stillRings(host, live) }.collect {
                    val posted = allowed &&
                        runCatching { NotificationManagerCompat.from(app).notify(RING_ID, ringing(app, host, live, fullScreen)) }.isSuccess
                    // Not posted (notifications not allowed, refused): the app rings the call itself.
                    if (first && !posted) host.ringingNotShown(live.callId)
                    first = false
                }
            }
            ringStopJob?.cancel()
            ringStopJob = ringWatch.launch {
                host.state.first { !stillRings(host, live) }
                ringWatchJob?.cancel()
                // The service, if it starts (the member answered), cancels it as well.
                cancelRinging(app)
            }
        }

        private fun cancelRinging(context: Context) = NotificationManagerCompat.from(context).cancel(RING_ID)

        /**
         * (C3) At the start of a process: a ringing notification a dead process posted by itself (no service took it
         * away) would loop its sound until tapped. Nothing of an earlier process rings.
         */
        fun clearLeftover(context: Context) = cancelRinging(context.applicationContext)

        /** Whether Android lets this app open a full-screen intent (since Android 14 the member may have to allow it). */
        private fun fullScreenAllowed(context: Context): Boolean = fullScreenForTest ?: (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
            )

        /** Tests: what Android answers for the full-screen intent (Robolectric cannot say no). Null: ask Android. */
        @Volatile
        internal var fullScreenForTest: Boolean? = null

        /**
         * (C3) The ringing call's notification: the connection's name (none when the member's notifications show no names),
         * Answer and Decline, the ringtone looping. [fullScreen]: a `CallStyle` incoming call that opens the app full screen
         * when Android allows it (else a heads-up), which needs either the service or the full-screen intent; without them a
         * plain heads-up with the same actions, "… is calling".
         */
        @Suppress("LongMethod")
        internal fun ringing(context: Context, host: CallServiceHost, live: CallState.Live, fullScreen: Boolean): Notification {
            Channels.ensure(context)
            val named = AccountNames.isolateOrNull(host.ringingName(live.connectionId))
            val name = named ?: context.getString(R.string.core_calls_notification_unnamed)
            val open = openApp(context)
            val acts = host.actsFromNotification()
            val decline = if (open == null || acts) action(context, ACTION_DECLINE, REQUEST_DECLINE, live.callId) else open
            // Without the microphone, Answer opens the app, whose call screen asks for it and answers.
            val answer = if (open == null || acts && host.microphoneAllowed()) {
                action(context, ACTION_ANSWER, REQUEST_ANSWER, live.callId)
            } else {
                open
            }
            // The lock screen's version: a call, never with whom; the ringing notification itself plays the sound.
            val public = NotificationCompat.Builder(context, Channels.CALLS)
                .setSmallIcon(com.vettid.core.notify.R.drawable.ic_stat_vettid)
                .setContentTitle(context.getString(R.string.core_calls_notification_public))
                .setSilent(true)
                .build()
            val builder = NotificationCompat.Builder(context, Channels.CALLS)
                .setSmallIcon(com.vettid.core.notify.R.drawable.ic_stat_vettid)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                // Never longer than a call can ring here, even if nothing is left to take it away.
                .setTimeoutAfter(RING_TIMEOUT_MS)
            if (open != null) builder.setContentIntent(open)
            if (fullScreen) {
                builder.setStyle(NotificationCompat.CallStyle.forIncomingCall(Person.Builder().setName(name).build(), decline, answer))
                if (open != null) builder.setFullScreenIntent(open, true)
            } else {
                builder
                    .setContentTitle(named?.let { context.getString(R.string.core_calls_notification_incoming, it) } ?: name)
                    .addAction(0, context.getString(R.string.core_calls_notification_decline), decline)
                    .addAction(0, context.getString(R.string.core_calls_notification_answer), answer)
            }
            return builder.build().apply { flags = flags or Notification.FLAG_INSISTENT }
        }

        private fun openApp(context: Context): PendingIntent? =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }

        /**
         * A notification action for the service. Answer and Decline start it as a foreground service, which a tap on a
         * notification allows from the background, and the service shows itself at once in [onStartCommand].
         */
        private fun action(context: Context, action: String, request: Int, callId: String?): PendingIntent {
            // The call's own PendingIntent (the identifier): an earlier call's notification keeps its own call id.
            val intent = Intent(context, CallService::class.java).setAction(action).putExtra(EXTRA_CALL_ID, callId)
                .setIdentifier(callId)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            return if (action == ACTION_HANG_UP) {
                PendingIntent.getService(context, request, intent, flags)
            } else {
                PendingIntent.getForegroundService(context, request, intent, flags)
            }
        }
    }
}
