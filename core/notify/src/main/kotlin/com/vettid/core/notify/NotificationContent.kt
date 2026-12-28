package com.vettid.core.notify

import android.content.res.Resources
import com.vettid.core.data.feed.FeedKinds
import com.vettid.core.data.feed.FeedNames
import com.vettid.core.data.prefs.NotificationPreviews
import com.vettid.core.vault.FeedItem

/**
 * A notification as the app builds it: [tag] (an item's `item_id`, or a fixed tag for the vault's state), the
 * [channel], the texts, and the lock screen's [publicTitle]. [names]: it names a connection, a device or an item, so
 * it is cancelled when the vault locks or is held (ANDROID-PLAN 0.1.23, Notification modes 8). [itemId]: a tap opens
 * that item; [settings]: a tap opens Settings → Notifications.
 */
data class LocalNotification(
    val tag: String,
    val channel: String,
    val title: String,
    val text: String? = null,
    val publicTitle: String,
    val itemId: String? = null,
    val names: Boolean = false,
    val alertOnce: Boolean = false,
    val settings: Boolean = false,
    /**
     * (VAULT-MESSAGING 0.80.0 §10.4) A batch's notification posted again after one of its asks was withdrawn: the earliest
     * `exp` among the asks still open, shown as the deadline. Null for every other notification.
     */
    val openUntil: java.time.Instant? = null,
    /** When it may go by itself: the latest `exp` among the asks still open; null (cleared) if any has none. */
    val closeAt: java.time.Instant? = null,
    /** A re-post after a withdrawal: no sound or vibration. */
    val silent: Boolean = false,
)

/**
 * The form a notification has while the app lock's cover is up, the one the lock screen shows: [LocalNotification.publicTitle]
 * ("New activity in VettID", or "VettID needs your attention") as its only text, no names. [quiet]: putting it in
 * place of one showing (the cover coming up) makes no sound; a new arrival keeps its own sound, vibration and heads-up.
 * [LocalNotification.alertOnce] is set on purpose: the re-post of one already alerting must not alert again.
 */
fun LocalNotification.publicForm(quiet: Boolean): LocalNotification =
    copy(title = publicTitle, text = null, names = false, alertOnce = true, silent = quiet || silent)

/** Posts and cancels [LocalNotification]s ([AndroidPoster] on a phone; a list in tests). */
interface Poster {
    fun post(n: LocalNotification)

    fun cancel(tag: String)

    /** Whether the notification [tag] is still showing (the member has not dismissed it). */
    fun isPosted(tag: String): Boolean = true

    /**
     * Cancels the item notifications this app posted that are still showing, whoever posted them (a process that died
     * with the vault open leaves them behind), except those tagged [keep] (the vault's own state notices).
     */
    fun cancelLeftovers(keep: Set<String>) = Unit
}

/**
 * What a feed item's notification says, by the member's choice of **Show in notifications** (ANDROID-PLAN 0.1.23,
 * Notification modes 8): [NotificationPreviews.NAMES] the connection's "First Last" (or the device) and the kind,
 * never message text, item names or values, tags or amounts; [NotificationPreviews.NAMES_AND_TEXT] adds the message
 * text (decrypted on the phone) and item names, never values; [NotificationPreviews.NOTHING] "New activity in VettID".
 * The member's email never appears. Built in memory; nothing of it is stored by the app.
 */
object NotificationContent {
    fun of(
        item: FeedItem,
        channel: String,
        previews: NotificationPreviews,
        names: FeedNames,
        res: Resources,
        messageText: String? = null,
    ): LocalNotification {
        val urgent = NotificationMapping.urgentChannel(channel)
        val public = res.getString(if (urgent) R.string.notify_public_attention else R.string.notify_public_activity)
        val newer = res.getString(R.string.notify_newer_app).takeIf { NotificationMapping.needsNewerApp(item) }
        // The storage and undelivered items are whole sentences: a title shows one line, so the sentence is the text
        // (expandable) and the title the plain "New activity in VettID".
        if (previews != NotificationPreviews.NOTHING && FeedKinds.isSentence(item.kind)) {
            return LocalNotification(
                item.itemId, channel, res.getString(R.string.notify_public_activity), FeedKinds.title(item, names).resolve(res),
                public, item.itemId, names = true, alertOnce = true,
            ).copy(openUntil = item.openUntil, closeAt = item.closeAt, silent = item.quietRepost)
        }
        val n = when (previews) {
            NotificationPreviews.NOTHING -> LocalNotification(
                item.itemId, channel, res.getString(R.string.notify_public_activity), publicTitle = public, itemId = item.itemId,
                alertOnce = true,
            )
            NotificationPreviews.NAMES -> LocalNotification(
                item.itemId, channel, FeedKinds.title(item, names, details = false).resolve(res), newer,
                public, item.itemId, names = true, alertOnce = true,
            )
            NotificationPreviews.NAMES_AND_TEXT -> LocalNotification(
                item.itemId, channel, FeedKinds.title(item, names).resolve(res),
                messageText?.takeIf { item.kind == "message.received" } ?: newer
                    ?: FeedKinds.supporting(item, names)?.resolve(res),
                public, item.itemId, names = true, alertOnce = true,
            )
        }
        return n.copy(openUntil = item.openUntil, closeAt = item.closeAt, silent = item.quietRepost)
    }
}
