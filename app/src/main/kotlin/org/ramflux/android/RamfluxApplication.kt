// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import android.app.Application
import android.util.Log
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import org.ramflux.android.notify.MessageNotificationService
import org.ramflux.android.push.PushRouteCoordinator
import org.ramflux.data.ChatOutboxCoordinator
import org.ramflux.data.ChatOutboxRepository
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.NetworkConnectivity
import org.ramflux.data.clientDebugEvent
import org.ramflux.data.installProcessDebugTrace
import org.ramflux.designsystem.kit.AvatarBitmapCache
import org.ramflux.media.MediaImages

@HiltAndroidApp
class RamfluxApplication : Application() {
    @Inject lateinit var sessionLifecycle: SessionLifecycle

    @Inject lateinit var notifications: MessageNotificationService

    @Inject lateinit var pushRoutes: PushRouteCoordinator

    @Inject lateinit var outbox: ChatOutboxRepository

    @Inject lateinit var connectivity: NetworkConnectivity

    @Inject lateinit var session: ClientSessionRepository

    @Inject lateinit var history: MessageHistoryRepository

    override fun onCreate() {
        // Debug builds only. The log line is kept for an attached logcat; the file is what a phone that drops an app's
        // own log lines still keeps (see DebugTraceFile).
        if (BuildConfig.DEBUG) {
            val file = DebugTraceFile(java.io.File(noBackupFilesDir, DEBUG_TRACE_FILE))
            installProcessDebugTrace { message ->
                Log.w(DEBUG_TAG, message)
                file.write(message)
            }
            // One line per process start, so a capture shows whether the sink was installed at all.
            clientDebugEvent("app.start")
            MainThreadWatch.start()
        }
        super.onCreate()
        ProcessLifecycleOwner.get().lifecycle.addObserver(sessionLifecycle)
        DeviceLockReceiver.register(this) { sessionLifecycle.deviceLocked() }
        notifications.start()
        pushRoutes.start()
        connectivity.onTransition { change ->
            session.notifyNetworkChanged(change.kind, change.label)
        }
        (outbox as? ChatOutboxCoordinator)?.startNetworkFlush(connectivity, session, history)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MediaImages.clear()
        AvatarBitmapCache.clear()
    }

    @Deprecated("deprecated")
    override fun onLowMemory() {
        @Suppress("DEPRECATION")
        super.onLowMemory()
        MediaImages.clear()
        AvatarBitmapCache.clear()
    }
}

/** The debug trace's log tag (debug and realrun builds only; codes and names, never content). */
internal const val DEBUG_TAG = "ramflux.abi"

/** The debug trace file in no-backup storage (debug and realrun builds only). */
internal const val DEBUG_TRACE_FILE = "debug-trace.log"
