// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AppLockPhase
import org.ramflux.data.AttendedAccountCode
import org.ramflux.data.ChatOutboxCoordinator
import org.ramflux.data.ChatOutboxRepository
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.NetworkChange
import org.ramflux.data.NetworkChangeKind
import org.ramflux.data.NetworkConnectivity
import org.ramflux.data.SystemPromptGuard
import org.ramflux.data.clientDebugEvent

/**
 * Application-owned lifecycle work survives Activity/configuration and ViewModel destruction. The app lock's countdown
 * starts only from these states: process ON_STOP sends `background`, ON_START `foreground`, and the screen going off
 * ([DeviceLockReceiver]) `device_locked`.
 *
 * Also serializes UI foreground/background transitions with background push wakes ([org.ramflux.android.push.AppWakeSink])
 * so a finishing push wake can never suspend Core after the user opens the app (for example by tapping an offline
 * notification), and forwards a network reconnect hint + outbox flush when returning to foreground online.
 */
@Singleton
class SessionLifecycle internal constructor(
    private val session: ClientSessionRepository,
    private val connectivity: NetworkConnectivity = NetworkConnectivity { false },
    private val onForegroundReady: (() -> Unit)? = null,
    private val isProcessForeground: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis
) : DefaultLifecycleObserver {
    @Inject constructor(
        session: ClientSessionRepository,
        connectivity: NetworkConnectivity,
        outbox: ChatOutboxRepository,
        history: MessageHistoryRepository
    ) : this(
        session = session,
        connectivity = connectivity,
        onForegroundReady = {
            (outbox as? ChatOutboxCoordinator)?.triggerFlush(session, connectivity, history)
        },
        isProcessForeground = ::isProcessLifecycleStarted
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lifecycleMutex = Mutex()
    private var foreground: Job? = null
    private var background: Job? = null

    @Volatile private var uiForeground = false

    @Volatile private var deferredDeviceLock = false

    private var activeBackgroundWakes = 0
    private var deferredBackgroundAfterWake = false

    @Volatile private var lastReconnectHintMs = Long.MIN_VALUE

    /** True while the UI owns or is entering the foreground session (from notification tap / `onStart` until `onStop`). */
    val isUiForeground: Boolean
        get() = uiForeground || isProcessForeground()

    init {
        ActiveCallGuard.onCallEnded {
            if (deferredDeviceLock) {
                deferredDeviceLock = false
                scope.launch { session.deviceLocked() }
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        scheduleForeground(forceReconnect = false)
    }

    /**
     * Called synchronously from [MainActivity] when launched or brought forward by tapping a message or wake
     * notification, claiming UI foreground ownership before [ProcessLifecycleOwner] finishes transitioning so an
     * in-flight background push wake cannot suspend Core underneath the opening activity.
     */
    fun onNotificationWakeOpened() {
        clientDebugEvent("session.notification_wake_opened")
        scheduleForeground(forceReconnect = true)
    }

    override fun onStop(owner: LifecycleOwner) {
        // Keep active voice/video calls alive in the background without suspending core or raising the app-lock cover.
        if (ActiveCallGuard.isActive) {
            return
        }
        // When an OS BiometricPrompt / CredentialManager sheet temporarily covers the activity during
        // fresh-install onboarding (no open account, no app lock), keep the Core ceremony alive.
        val current = session.status.value
        if (SystemPromptGuard.isActive &&
            current.shownAccount == null &&
            !current.appLockEnabled &&
            current.appLock == AppLockPhase.OPEN
        ) {
            return
        }
        uiForeground = false
        lastReconnectHintMs = Long.MIN_VALUE
        // A pending account-code request is refused first: its sheet closes, bounded, before the client suspends.
        background?.cancel()
        background = scope.launch {
            AttendedAccountCode.refuseAndAwait(REFUSAL_WAIT_MS)
            lifecycleMutex.withLock {
                if (uiForeground || isProcessForeground() || ActiveCallGuard.isActive) {
                    return@withLock
                }
                if (activeBackgroundWakes > 0) {
                    deferredBackgroundAfterWake = true
                    return@withLock
                }
                deferredBackgroundAfterWake = false
                session.background { !uiForeground && !isProcessForeground() && !ActiveCallGuard.isActive }
            }
        }
    }

    /**
     * Runs a bounded background push wake serialized against UI lifecycle transitions. If UI enters foreground before
     * or during [block], the wake's `finally` never suspends Core; if UI stopped during [block], suspend runs once
     * the last active wake releases.
     */
    internal suspend fun <T> withBackgroundWake(
        shouldSuspendOnFinish: (result: T?, wasSuspendedOrClosed: Boolean) -> Boolean,
        block: suspend () -> T
    ): T {
        val wasSuspendedOrClosed = withContext(NonCancellable) {
            lifecycleMutex.withLock {
                activeBackgroundWakes++
                session.status.value.suspended || session.status.value.phase != ClientPhase.OPEN
            }
        }
        var outcome: T? = null
        try {
            outcome = block()
            return outcome
        } finally {
            withContext(NonCancellable) {
                lifecycleMutex.withLock {
                    activeBackgroundWakes = (activeBackgroundWakes - 1).coerceAtLeast(0)
                    val wantSuspend = shouldSuspendOnFinish(outcome, wasSuspendedOrClosed)
                    val shouldBackground = (wantSuspend || deferredBackgroundAfterWake) &&
                        activeBackgroundWakes == 0 &&
                        !uiForeground &&
                        !isProcessForeground() &&
                        !ActiveCallGuard.isActive
                    if (activeBackgroundWakes == 0) {
                        deferredBackgroundAfterWake = false
                    }
                    if (shouldBackground) {
                        runCatching { session.background { !uiForeground && !isProcessForeground() && !ActiveCallGuard.isActive } }
                    }
                }
            }
        }
    }

    /**
     * Brings Core to foreground for an active background wake. Resyncs `AVAILABLE` before `resume()` when returning
     * from suspend while online so Core dials once with fresh reachability without a post-resume `CHANGED` abort.
     */
    internal suspend fun ensureForegroundForWake() {
        lifecycleMutex.withLock {
            val preResumeNetwork = preResumeNetworkHint()
            session.foreground(preResumeNetwork)
        }
    }

    /**
     * The screen went off (the device locks): the open accounts' app-lock deadlines are armed. Never blocks the caller.
     * Skipped while a voice/video call is active (proximity sensor or power button) and deferred until the call ends.
     */
    fun deviceLocked() {
        if (ActiveCallGuard.isActive) {
            deferredDeviceLock = true
            return
        }
        deferredDeviceLock = false
        scope.launch { session.deviceLocked() }
    }

    private fun scheduleForeground(forceReconnect: Boolean) {
        uiForeground = true
        deferredDeviceLock = false
        background?.cancel()
        background = null
        foreground = scope.launch {
            lifecycleMutex.withLock {
                if (!uiForeground) return@withLock
                deferredBackgroundAfterWake = false
                val wasSuspendedOrClosed = session.status.value.suspended || session.status.value.phase != ClientPhase.OPEN
                val preResumeNetwork = preResumeNetworkHint()
                session.foreground(preResumeNetwork)
                if (!uiForeground) return@withLock
                val live = session.status.value.phase == ClientPhase.OPEN && !session.status.value.suspended
                if (live) {
                    val now = clock()
                    if (wasSuspendedOrClosed) {
                        // Core just opened or resumed with pre-resume reachability: do not fire CHANGED right after
                        // foreground() (which would abort connect_attempt #1 mid-handshake) and coalesce any
                        // immediate back-to-back onStart within RECONNECT_COALESCE_MS.
                        lastReconnectHintMs = now
                    } else if (!ActiveCallGuard.isActive) {
                        val shouldNudge = forceReconnect ||
                            lastReconnectHintMs == Long.MIN_VALUE ||
                            (now - lastReconnectHintMs) >= RECONNECT_COALESCE_MS
                        if (shouldNudge && notifyOnlineReconnectHint()) {
                            lastReconnectHintMs = now
                        }
                    }
                    onForegroundReady?.invoke()
                }
            }
        }
    }

    private fun preResumeNetworkHint(): NetworkChange? = if (session.status.value.suspended && connectivity.isOnline()) {
        NetworkChange(NetworkChangeKind.AVAILABLE, connectivity.currentNetworkLabel())
    } else {
        null
    }

    private fun notifyOnlineReconnectHint(): Boolean {
        val snapshot = session.status.value
        if (snapshot.phase != ClientPhase.OPEN || snapshot.suspended) return false
        if (!connectivity.isOnline()) return false
        session.notifyNetworkChanged(NetworkChangeKind.CHANGED, connectivity.currentNetworkLabel())
        return true
    }

    private companion object {
        const val REFUSAL_WAIT_MS = 1_000L
        const val RECONNECT_COALESCE_MS = 1_000L

        fun isProcessLifecycleStarted(): Boolean = runCatching {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }.getOrDefault(false)
    }
}
