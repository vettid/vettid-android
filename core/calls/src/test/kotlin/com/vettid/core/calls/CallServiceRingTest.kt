package com.vettid.core.calls

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Looper
import com.vettid.core.notify.Channels
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * (C3) The call service rings a ringing call: a `CallStyle` incoming notification on the Calls channel that loops its
 * sound, with Answer and Decline for that call only and a full-screen intent; the ongoing call replaces it, silent.
 */
@RunWith(RobolectricTestRunner::class)
class CallServiceRingTest {
    private class Host : CallServiceHost {
        override val state = MutableStateFlow<CallState>(CallState.Idle)
        var name: String? = "Alice Example"
        var microphone = true
        var acts = true
        val did = mutableListOf<String>()
        override fun displayName(connectionId: String): String? = name
        override fun hangUp() {
            did += "hangUp"
        }
        override val cover = MutableStateFlow(false)
        override fun answerFromNotification(callId: String) {
            did += "answer $callId"
        }
        override fun declineFromNotification(callId: String) {
            did += "decline $callId"
        }
        /** Called as a ringing notification is made: the cover may come up meanwhile. */
        var whileNaming: () -> Unit = {}
        override fun ringingName(connectionId: String): String? = (if (cover.value) null else name).also { whileNaming() }
        override fun microphoneAllowed(): Boolean = microphone
        override fun actsFromNotification(): Boolean = acts
        override fun ringingNotShown(callId: String?) {
            did += "notShown $callId"
        }
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val host = Host()
    private lateinit var service: ServiceController<CallService>

    private fun ringing(callId: String = CALL) =
        CallState.Live(connectionId = "conn-1", direction = CallDirection.INCOMING, phase = CallPhase.INCOMING, callId = callId)

    @Before
    fun setUp() {
        CallService.host = host
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        // The app's launcher activity, which the notification opens.
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        shadowOf(context.packageManager).addResolveInfoForIntent(
            launch,
            android.content.pm.ResolveInfo().apply {
                activityInfo = android.content.pm.ActivityInfo().apply {
                    packageName = context.packageName
                    name = "com.vettid.app.MainActivity"
                }
            },
        )
    }

    @After
    fun tearDown() {
        CallService.host = null
        CallService.ringedCall = null
        CallService.fullScreenForTest = null
    }

    /** A context whose foreground service starts Android refuses (a start from the background). */
    private val refusing: Context
        get() = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun startForegroundService(service: Intent?) =
                error("startForegroundService() not allowed due to mAllowStartForeground false")
        }

    private fun start(intent: Intent? = null): CallService {
        service = Robolectric.buildService(CallService::class.java, intent).create()
        service.startCommand(0, 1)
        return service.get()
    }

    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    private fun posted(id: Int): Notification? = shadowOf(manager).getNotification(id)

    private fun shown(s: CallService): Notification? = shadowOf(s).lastForegroundNotification

    /** A copy of what [pi] sends now (a later post of the same request code updates its extras in place). */
    private fun intentOf(pi: PendingIntent): Intent = Intent(shadowOf(pi).savedIntent)

    @Test
    fun aRingingCallRingsThroughItsNotification() {
        host.state.value = ringing()
        val s = start()
        val n = shown(s)!!
        assertEquals(RING_ID, shadowOf(s).lastForegroundNotificationId)
        assertEquals(Channels.CALLS, n.channelId)
        assertEquals("android.app.Notification\$CallStyle", n.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals(Notification.CallStyle.CALL_TYPE_INCOMING, n.extras.getInt(Notification.EXTRA_CALL_TYPE))
        assertTrue("it loops its sound", n.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(Notification.CATEGORY_CALL, n.category)
        assertNotNull("full screen when Android allows it", n.fullScreenIntent)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        val publicTitle = n.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        assertEquals("the lock screen names nobody", "VettID call", publicTitle)
        assertNull(n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))
        val person = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
        assertEquals("Alice Example", person?.name?.toString()?.filter { it.isLetter() || it == ' ' })
    }

    @Test
    fun withNoNamesItSaysVettIdCall() {
        host.name = null
        host.state.value = ringing()
        val n = shown(start())!!
        val person = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
        assertEquals("VettID call", person?.name?.toString())
    }

    /** Answer and Decline are the service's own, for this call; Answer is voice only. */
    @Test
    fun answerAndDeclineActOnTheirCall() {
        host.state.value = ringing()
        val n = shown(start())!!
        val answer = intentOf(n.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!)
        val decline = intentOf(n.extras.getParcelable(Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java)!!)
        assertEquals(CallService::class.java.name, answer.component?.className)
        assertEquals(CALL, answer.getStringExtra("com.vettid.core.calls.CALL_ID"))
        assertEquals(CALL, decline.getStringExtra("com.vettid.core.calls.CALL_ID"))

        start(answer)
        assertEquals(listOf("answer $CALL"), host.did)
        start(decline)
        assertEquals(listOf("answer $CALL", "decline $CALL"), host.did)
    }

    /** An Answer or Decline left from another call, or once the call no longer rings, does nothing. */
    @Test
    fun anActionForAnotherCallDoesNothing() {
        host.state.value = ringing()
        val n = shown(start())!!
        val answer = intentOf(n.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!)
        val decline = intentOf(n.extras.getParcelable(Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java)!!)
        host.state.value = ringing(callId = "another-call")
        start(answer)
        start(decline)
        host.state.value = ringing().copy(phase = CallPhase.ACTIVE)
        start(answer)
        start(decline)
        assertEquals(emptyList<String>(), host.did)
    }

    /** Without the microphone, or when the actions may not pass the app lock, they open the app instead. */
    @Test
    fun actionsOpenTheAppWhenTheyCannotAct() {
        fun actions(): Pair<PendingIntent, PendingIntent> {
            val n = shown(start())!!
            return n.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!! to
                n.extras.getParcelable(Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java)!!
        }
        host.state.value = ringing()

        host.microphone = false
        var (answer, decline) = actions()
        assertTrue("answer opens the app", shadowOf(answer).isActivityIntent)
        assertFalse("decline acts", shadowOf(decline).isActivityIntent)

        host.microphone = true
        host.acts = false
        actions().let { answer = it.first; decline = it.second }
        assertTrue(shadowOf(answer).isActivityIntent)
        assertTrue(shadowOf(decline).isActivityIntent)

        host.acts = true
        actions().let { answer = it.first; decline = it.second }
        assertTrue(shadowOf(answer).isForegroundServiceIntent)
        assertTrue(shadowOf(decline).isForegroundServiceIntent)
    }

    /** Once answered, the ongoing call is its own, silent notification, and the ringing one is gone. */
    @Test
    fun theAnswerReplacesTheRingingNotification() {
        host.state.value = ringing()
        val s = start()
        assertNotNull(posted(RING_ID))
        host.state.value = ringing().copy(phase = CallPhase.CONNECTING)
        shadowOf(Looper.getMainLooper()).idle()
        val ongoing = shown(s)!!
        assertEquals(ONGOING_ID, shadowOf(s).lastForegroundNotificationId)
        assertEquals(Notification.CallStyle.CALL_TYPE_ONGOING, ongoing.extras.getInt(Notification.EXTRA_CALL_TYPE))
        assertEquals(0, ongoing.flags and Notification.FLAG_INSISTENT)
        assertNull("the ringing notification is gone", posted(RING_ID))
    }

    /** A call that stops ringing unanswered ends the service and its ringing notification. */
    @Test
    fun aCallThatEndsRingingTakesItsNotification() {
        host.state.value = ringing()
        val s = start()
        assertNotNull(posted(RING_ID))
        host.state.value = CallState.Idle
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(posted(RING_ID))
        assertTrue(shadowOf(s).isStoppedBySelf)
    }

    /**
     * Android refused the service (a start from the background): the ringing notification is posted by itself and
     * goes when the call stops ringing; nothing is ended.
     */
    @Test
    fun aRefusedServiceStillRingsAndEndsNothing() {
        host.state.value = ringing()
        CallService.start(refusing)
        val first = posted(RING_ID)
        CallService.start(refusing) // again for the same call (another of its states): posted once
        val n = posted(RING_ID)
        assertTrue("not posted again for the same call", n === first)
        assertNotNull("it rings by itself", n)
        assertTrue(n!!.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(emptyList<String>(), host.did)
        host.state.value = CallState.Idle
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("gone once it no longer rings", posted(RING_ID))
    }

    /** With no service and no full-screen intent allowed: a plain heads-up, "… is calling", Decline and Answer. */
    @Test
    fun withoutTheServiceOrFullScreenItIsAPlainHeadsUp() {
        host.state.value = ringing()
        val n = CallService.ringing(context, host, ringing(), fullScreen = false)
        assertNull(n.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNull(n.fullScreenIntent)
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        assertEquals("Alice Example is calling", title.filter { it.isLetterOrDigit() || it == ' ' })
        assertEquals(listOf("Decline", "Answer"), n.actions.map { it.title.toString() })
        assertTrue(n.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(Notification.CATEGORY_CALL, n.category)
        host.name = null
        val unnamed = CallService.ringing(context, host, ringing(), fullScreen = false)
        assertEquals("VettID call", unnamed.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    /** The plain heads-up's texts are copies of :feature:calls' owner-approved ones. */
    @Test
    fun theFallbackTextsAreTheApprovedOnes() {
        assertEquals("%1\$s is calling", context.getString(R.string.core_calls_notification_incoming))
        assertEquals("Answer", context.getString(R.string.core_calls_notification_answer))
        assertEquals("Decline", context.getString(R.string.core_calls_notification_decline))
    }

    /** Answered from the notification: the ongoing call is shown at once, with the microphone, though the state still rings. */
    @Test
    fun anAnswerFromTheNotificationShowsTheCallAtOnce() {
        host.state.value = ringing()
        val n = shown(start())!!
        val answer = intentOf(n.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!)
        val s = start(answer)
        assertEquals(listOf("answer $CALL"), host.did)
        assertEquals(ONGOING_ID, shadowOf(s).lastForegroundNotificationId)
        assertNull("the ringing notification is gone", posted(RING_ID))
    }

    /** A ringing notification that could not be posted is said, so the app rings the call itself. */
    @Test
    fun aRingNotPostedIsSaid() {
        host.state.value = ringing()
        shadowOf(manager).setNotificationsEnabled(false)
        CallService.start(refusing)
        assertEquals(listOf("notShown $CALL"), host.did)
    }

    /** Each call's actions are its own PendingIntents: a new call's post does not rewrite an earlier call's. */
    @Test
    fun eachCallHasItsOwnActions() {
        val a = CallService.ringing(context, host, ringing(), fullScreen = true)
        val b = CallService.ringing(context, host, ringing(callId = "01JCALL1111111111111111111"), fullScreen = true)
        val answerA = a.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!
        val answerB = b.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!
        assertEquals(CALL, intentOf(answerA).getStringExtra("com.vettid.core.calls.CALL_ID"))
        assertEquals("01JCALL1111111111111111111", intentOf(answerB).getStringExtra("com.vettid.core.calls.CALL_ID"))
    }

    /** A ringing notification never outlives the longest ring (a dead process left it, nothing took it away). */
    @Test
    fun theRingingNotificationTimesOut() {
        val n = CallService.ringing(context, host, ringing(), fullScreen = true)
        assertTrue(n.timeoutAfter in 93_000L..120_000L)
        assertTrue(CallService.ringing(context, host, ringing(), fullScreen = false).timeoutAfter in 93_000L..120_000L)
        CallService.start(refusing.also { host.state.value = ringing() })
        assertNotNull(posted(RING_ID))
        CallService.clearLeftover(context)
        assertNull("a new process clears what an old one left", posted(RING_ID))
    }

    /** A second call rung without the service replaces the first's notification and its watch. */
    @Test
    fun aSecondCallReplacesTheFirst() {
        host.state.value = ringing()
        CallService.start(refusing)
        host.state.value = ringing(callId = "01JCALL1111111111111111111")
        CallService.start(refusing)
        shadowOf(Looper.getMainLooper()).idle()
        val n = posted(RING_ID)
        assertNotNull(n)
        val answerIntent = n!!.actions?.lastOrNull()?.actionIntent
            ?: n.extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)!!
        val answer = intentOf(answerIntent)
        assertEquals("01JCALL1111111111111111111", answer.getStringExtra("com.vettid.core.calls.CALL_ID"))
        host.state.value = CallState.Idle
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(posted(RING_ID))
    }

    /** A Calls channel made silent (or with no sound) cannot ring: the app rings then. */
    @Test
    fun aSilentChannelCannotRing() {
        assertTrue(CallService.canRing(context))
        val channel = manager.getNotificationChannel(Channels.CALLS)
        channel.importance = NotificationManager.IMPORTANCE_LOW
        manager.createNotificationChannel(channel)
        assertFalse(CallService.canRing(context))
    }

    private fun personName(n: Notification): String? =
        n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)?.name?.toString()
            ?.filter { it.isLetter() || it == ' ' }

    /**
     * While the app lock's cover is up the ringing notification names nobody ("VettID call"), and it is posted again
     * with or without the name when the cover changes: by the service, and when posted without it.
     */
    @Test
    fun noNameUnderTheAppLocksCover() {
        host.state.value = ringing()
        host.cover.value = true
        val s = start()
        assertEquals("VettID call", personName(shown(s)!!))
        host.cover.value = false
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Alice Example", personName(shown(s)!!))
        host.cover.value = true
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("VettID call", personName(shown(s)!!))
    }

    @Test
    fun noNameUnderTheCoverWithoutTheService() {
        host.state.value = ringing()
        CallService.fullScreenForTest = true
        CallService.start(refusing)
        assertEquals("Alice Example", personName(posted(RING_ID)!!))
        host.cover.value = true
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("VettID call", personName(posted(RING_ID)!!))
        host.state.value = CallState.Idle
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(posted(RING_ID))
    }

    /**
     * Posted without the service: a cover that comes up while the first notification is made is not lost: it is posted
     * again without the name.
     */
    @Test
    fun aCoverDuringTheFirstPostIsNotLost() {
        host.state.value = ringing()
        CallService.fullScreenForTest = true
        var once = true
        host.whileNaming = {
            if (once) {
                once = false
                host.cover.value = true
            }
        }
        CallService.start(refusing)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("VettID call", personName(posted(RING_ID)!!))
    }

    /** Without the notification permission (notifications otherwise on) nothing is posted, and that is said. */
    @Test
    fun withoutThePermissionARingIsNotPosted() {
        host.state.value = ringing()
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        CallService.start(refusing)
        assertNull(posted(RING_ID))
        assertEquals(listOf("notShown $CALL"), host.did)
    }

    /** Posted without the service: the CallStyle with its full-screen intent when Android allows that, else the plain heads-up. */
    @Test
    fun withoutTheServiceTheFullScreenFollowsAndroid() {
        host.state.value = ringing()
        CallService.fullScreenForTest = true
        CallService.start(refusing)
        val full = posted(RING_ID)!!
        assertEquals("android.app.Notification\$CallStyle", full.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNotNull(full.fullScreenIntent)
        host.state.value = CallState.Idle
        shadowOf(Looper.getMainLooper()).idle()
        CallService.ringedCall = null
        host.state.value = ringing(callId = "01JCALL1111111111111111111")
        CallService.fullScreenForTest = false
        CallService.start(refusing)
        val plain = posted(RING_ID)!!
        assertNull(plain.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNull(plain.fullScreenIntent)
        assertEquals(listOf("Decline", "Answer"), plain.actions.map { it.title.toString() })
    }

    /** Answer and Decline are immutable PendingIntents, and the ring runs the service as phoneCall alone. */
    @Test
    fun theActionsAreImmutableAndTheRingIsAPhoneCallAlone() {
        host.state.value = ringing()
        val s = start()
        val n = shown(s)!!
        for (key in listOf(Notification.EXTRA_ANSWER_INTENT, Notification.EXTRA_DECLINE_INTENT)) {
            val pi = n.extras.getParcelable(key, PendingIntent::class.java)!!
            assertTrue("$key immutable", shadowOf(pi).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        }
        val type = org.robolectric.shadows.ShadowService::class.java.getDeclaredField("foregroundServiceType")
            .apply { isAccessible = true }.getInt(shadowOf(s))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL, type)
    }

    /** A Calls channel with no sound cannot ring. */
    @Test
    fun aChannelWithoutSoundCannotRing() {
        // As the member left it: the channel there before the app looks, high, with no sound.
        manager.createNotificationChannel(
            android.app.NotificationChannel(Channels.CALLS, "Calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) },
        )
        assertFalse(CallService.canRing(context))
    }

    @Test
    fun canRingFollowsNotificationsAndTheChannel() {
        assertTrue(CallService.canRing(context))
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(CallService.canRing(context))
        shadowOf(manager).setNotificationsEnabled(true)
        val channel = manager.getNotificationChannel(Channels.CALLS)
        channel.importance = NotificationManager.IMPORTANCE_NONE
        manager.createNotificationChannel(channel)
        assertFalse(CallService.canRing(context))
    }

    private companion object {
        const val CALL = "01JCALL0000000000000000000"
        const val RING_ID = 0x7CA12
        const val ONGOING_ID = 0x7CA11
    }
}
