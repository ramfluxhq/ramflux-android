// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.push.international.fcm

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import org.ramflux.push.api.PushToken
import org.ramflux.push.api.WakeSink

@EntryPoint
@InstallIn(SingletonComponent::class)
interface FcmWakeEntryPoint {
    fun wakeSink(): WakeSink
}

/**
 * Receives Firebase callbacks (`onNewToken` and zero-content `data["rf"]` wakes) and delegates to the
 * application's singleton [WakeSink] via Hilt [EntryPointAccessors] so cold-start wakes work even when
 * the process was stopped. Never logs token values or wake identifiers.
 */
class RamfluxMessagingService : FirebaseMessagingService() {
    internal var wakeSinkResolver: () -> WakeSink? = {
        runCatching {
            EntryPointAccessors.fromApplication(applicationContext, FcmWakeEntryPoint::class.java).wakeSink()
        }.getOrNull()
    }

    internal var clock: () -> Long = System::currentTimeMillis

    override fun onNewToken(token: String) {
        if (token.isEmpty()) return
        wakeSinkResolver()?.onNewToken(PushToken(token))
    }

    override fun onMessageReceived(message: RemoteMessage) {
        handleMessageData(
            data = message.data,
            originalPriority = message.originalPriority,
            priority = message.priority
        )
    }

    internal fun handleMessageData(data: Map<String, String>, originalPriority: Int, priority: Int) {
        val highPriority = priority == RemoteMessage.PRIORITY_HIGH
        val downgraded = originalPriority == RemoteMessage.PRIORITY_HIGH && priority != RemoteMessage.PRIORITY_HIGH
        val signal = FcmWakeParser.parse(data, highPriority = highPriority, downgraded = downgraded) ?: return
        val deadlineMs = clock() + WAKE_BUDGET_MS
        wakeSinkResolver()?.onWake(signal, deadlineMs)
    }

    private companion object {
        const val WAKE_BUDGET_MS = 14_000L
    }
}
