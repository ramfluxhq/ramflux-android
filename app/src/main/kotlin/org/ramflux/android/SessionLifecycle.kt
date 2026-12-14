// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AppLockPhase
import org.ramflux.data.AttendedAccountCode
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.SystemPromptGuard

/**
 * Application-owned lifecycle work survives Activity/configuration and ViewModel destruction. The app lock's countdown
 * starts only from these states: process ON_STOP sends `background`, ON_START `foreground`, and the screen going off
 * ([DeviceLockReceiver]) `device_locked`.
 */
@Singleton
class SessionLifecycle @Inject constructor(private val session: ClientSessionRepository) : DefaultLifecycleObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foreground: Job? = null
    private var background: Job? = null

    @Volatile private var deferredDeviceLock = false

    init {
        ActiveCallGuard.onCallEnded {
            if (deferredDeviceLock) {
                deferredDeviceLock = false
                scope.launch { session.deviceLocked() }
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        deferredDeviceLock = false
        foreground = scope.launch { session.foreground() }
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
        // A pending account-code request is refused first: its sheet closes, bounded, before the client suspends.
        background = scope.launch {
            AttendedAccountCode.refuseAndAwait(REFUSAL_WAIT_MS)
            session.background()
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

    private companion object {
        const val REFUSAL_WAIT_MS = 1_000L
    }
}
