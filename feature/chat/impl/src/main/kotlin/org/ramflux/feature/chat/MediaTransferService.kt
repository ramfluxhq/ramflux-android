// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.ramflux.data.MediaTransfers
import org.ramflux.feature.chat.impl.R

/**
 * Background transfer up to the service boundary (media design 5.10, M3). Imports and uploads run over
 * the SDK's live gateway session in this process; WorkManager cannot run them after the session
 * closes, because nothing can open the account without the person unlocking it. What this service
 * honestly offers is to keep the process in the foreground, with a visible notification, while
 * transfers the person started are still running inside the unlocked session. It never opens the SDK,
 * holds no secrets and stops as soon as the queue is idle or the session closes.
 *
 * Declared in this module's manifest with its `dataSync` permissions (the only entry of
 * `scripts/os-service-allowlist.json`). [MediaTransferServiceController] still checks the declaration,
 * so a build without it stays inert.
 */
class MediaTransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First thing, for every start: a `startForegroundService` must be answered by `startForeground`.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(this), type)
        } catch (_: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+): the transfer keeps running in-process.
            MediaTransferForeground.refused()
            stopSelf()
            return START_NOT_STICKY
        } catch (_: SecurityException) {
            MediaTransferForeground.refused()
            stopSelf()
            return START_NOT_STICKY
        }
        if (MediaTransferForeground.inForeground()) {
            // The queue went idle before this start reached the service; the controller held its stop.
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Restarting after process death would find no unlocked session and nothing to transfer.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        MediaTransferForeground.destroyed()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 0x4d54

        /** The existing "system" channel; the notification names no file, sender or conversation. */
        private const val CHANNEL = "system"

        internal fun notification(context: Context): Notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.transfer_notification_title))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }
}

/**
 * The process-local handshake between [MediaTransferServiceController] and [MediaTransferService].
 * Android kills the app ("startForegroundService() did not then call startForeground()") when a
 * service started with `startForegroundService` is stopped before its `onStartCommand` called
 * `startForeground`. So a stop for a start still on its way is not sent: it is remembered, and the
 * service stops itself right after `startForeground` ([inForeground] answers true). A stop is sent
 * with `stopService` only once the service reported it is in the foreground.
 */
class ForegroundGate {
    private enum class State { IDLE, STARTING, STARTING_THEN_STOP, FOREGROUND }

    private val lock = Any()
    private var state = State.IDLE

    /** Controller: true when a start must be issued; a pending stop of a start on its way is dropped. */
    fun requestStart(): Boolean = synchronized(lock) {
        when (state) {
            State.IDLE -> {
                state = State.STARTING
                true
            }
            State.STARTING_THEN_STOP -> {
                state = State.STARTING
                false
            }
            State.STARTING, State.FOREGROUND -> false
        }
    }

    /** Controller: true when `stopService` may be sent now. */
    fun requestStop(): Boolean = synchronized(lock) {
        when (state) {
            State.FOREGROUND -> {
                state = State.IDLE
                true
            }
            State.STARTING -> {
                state = State.STARTING_THEN_STOP
                false
            }
            State.IDLE, State.STARTING_THEN_STOP -> false
        }
    }

    /** Controller or service: the start was refused, so no service is running for it. */
    fun refused() = synchronized(lock) { state = State.IDLE }

    /** Service, right after `startForeground`: true when it must stop itself now. */
    fun inForeground(): Boolean = synchronized(lock) {
        when (state) {
            State.STARTING_THEN_STOP -> {
                state = State.IDLE
                true
            }
            State.IDLE -> true
            State.STARTING, State.FOREGROUND -> {
                state = State.FOREGROUND
                false
            }
        }
    }

    /** Service: destroyed (for example stopped by the person); a start on its way is left alone. */
    fun destroyed() = synchronized(lock) {
        if (state == State.FOREGROUND) state = State.IDLE
    }
}

/** The one gate of this process, shared by the controller and the service. */
object MediaTransferForeground {
    internal val gate = ForegroundGate()

    fun refused() = gate.refused()

    fun inForeground(): Boolean = gate.inForeground()

    fun destroyed() = gate.destroyed()
}

/**
 * Starts [MediaTransferService] when [active] turns true (imports and uploads) and stops it when the
 * queue is idle again. The idle state at app start sends nothing: a stop is only ever a `stopService`
 * for a service this controller started and that reported it is in the foreground ([ForegroundGate]),
 * never a `startService`, which Android 8+ refuses (and throws) while the app is in the background.
 * A start the platform refuses (`ForegroundServiceStartNotAllowedException`,
 * `BackgroundServiceStartNotAllowedException`, both [IllegalStateException]s, or a [SecurityException])
 * is dropped: the transfer keeps running in this process without the notification. Without the
 * manifest declaration this is a no-op.
 */
class MediaTransferServiceController(
    private val active: Flow<Boolean>,
    private val host: Host,
    private val gate: ForegroundGate = MediaTransferForeground.gate
) {
    constructor(context: Context, transfers: MediaTransfers) : this(transfers.active, AndroidHost(context))

    /** The platform side, a seam for tests. */
    interface Host {
        fun declared(): Boolean
        fun startForeground()
        fun stop()
    }

    fun start(scope: CoroutineScope) {
        if (!host.declared()) return
        scope.launch {
            active.collect { running ->
                if (running) {
                    if (gate.requestStart()) startRefusable()
                } else if (gate.requestStop()) {
                    host.stop()
                }
            }
        }
    }

    private fun startRefusable() {
        try {
            host.startForeground()
        } catch (_: IllegalStateException) {
            gate.refused()
        } catch (_: SecurityException) {
            gate.refused()
        }
    }

    private class AndroidHost(private val context: Context) : Host {
        private fun intent() = Intent(context, MediaTransferService::class.java)

        override fun declared(): Boolean = try {
            context.packageManager.getServiceInfo(ComponentName(context, MediaTransferService::class.java), PackageManager.GET_META_DATA)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        override fun startForeground() {
            ContextCompat.startForegroundService(context, intent())
        }

        override fun stop() {
            context.stopService(intent())
        }
    }
}
