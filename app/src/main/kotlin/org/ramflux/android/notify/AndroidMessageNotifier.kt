// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.ramflux.android.MainActivity
import org.ramflux.android.R
import org.ramflux.feature.permissions.impl.R as PermissionsR

/**
 * The platform side of [MessageNotifier]. The notification says only "New message" (from resources): no sender,
 * title, text or conversation id; the tap carries a random token that [NotificationRoutes] maps back in memory.
 * With [secret] (release windows reject capture, `FLAG_SECURE`) it is hidden on the lock screen
 * (`VISIBILITY_SECRET`); otherwise it is private with a public version that says the same generic words.
 */
class AndroidMessageNotifier(private val context: Context, private val secret: Boolean) : MessageNotifier {
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    override fun allowed(): Boolean {
        val notifications = manager ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val channel = notifications.getNotificationChannel(CHANNEL) ?: return false
        return notifications.areNotificationsEnabled() && channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun post(token: String) {
        if (!allowed()) return
        val title = context.getString(R.string.notification_new_message)
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_TOKEN, token)
        val tap = PendingIntent.getActivity(
            context,
            token.hashCode(),
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val public = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .build()
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(if (secret) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE)
            .apply { if (!secret) setPublicVersion(public) }
            .build()
        try {
            manager?.notify(token.hashCode(), notification)
        } catch (_: SecurityException) {
            // The permission was withdrawn between the check and the post: nothing is shown, nothing is asked.
        }
    }

    /** Posts a generic privacy-safe "New message" notification keyed by opaque [routeTag] for background push wakes. */
    fun postWake(routeTag: String) {
        if (routeTag.isBlank()) return
        ensureMessagesChannel()
        if (!allowed()) return
        val title = context.getString(R.string.notification_new_message)
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_WAKE, true)
        val id = wakeNotificationId(routeTag)
        val tap = PendingIntent.getActivity(
            context,
            id,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val public = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .build()
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(if (secret) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE)
            .apply { if (!secret) setPublicVersion(public) }
            .build()
        try {
            manager?.notify(id, notification)
        } catch (_: SecurityException) {
            // Permission revoked between check and post.
        }
    }

    /** Cancels the generic wake message notification associated with [routeTag] (`c == "x"` clear wake). */
    fun cancelWake(routeTag: String) {
        if (routeTag.isBlank()) return
        runCatching { manager?.cancel(wakeNotificationId(routeTag)) }
    }

    private fun ensureMessagesChannel() {
        val notifications = manager ?: return
        if (notifications.getNotificationChannel(CHANNEL) != null) return
        val label = runCatching { context.getString(PermissionsR.string.permissions_messages_channel) }
            .getOrDefault(CHANNEL)
        val channel = NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_HIGH).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        runCatching { notifications.createNotificationChannel(channel) }
    }

    companion object {
        /** The message channel created with the permission flow's labels (`AndroidOsPermissionsRepository`). */
        const val CHANNEL = "messages"
        const val EXTRA_TOKEN = "org.ramflux.notification.token"
        const val EXTRA_WAKE = "org.ramflux.notification.wake"
        private const val WAKE_ID_MASK = 0x3FFFFFFF
        private const val WAKE_ID_BASE = 0x20000000

        internal fun wakeNotificationId(routeTag: String): Int = WAKE_ID_BASE or (routeTag.hashCode() and WAKE_ID_MASK)
    }
}
