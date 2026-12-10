// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.ramflux.feature.chat.impl.R

/**
 * The local notification once PRX erased an agent's history of a conversation. It says only "Agent history erased"
 * (from resources): no agent, conversation or text, and it stays private on the lock screen. Without the notification
 * permission or with the channel off nothing is shown and nothing is asked.
 */
internal object HistoryEraseNotification {
    /** The message channel the permission flow creates (`AndroidOsPermissionsRepository`). */
    private const val CHANNEL = "messages"
    private const val ID = 0x4845

    fun post(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val channel = manager.getNotificationChannel(CHANNEL) ?: return
        if (!manager.areNotificationsEnabled() || channel.importance == NotificationManager.IMPORTANCE_NONE) return
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(context.getString(R.string.chat_erase_done))
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        try {
            manager.notify(ID, notification)
        } catch (_: SecurityException) {
            // The permission was withdrawn between the check and the post.
        }
    }
}
