// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.NetworkChangeKind
import org.ramflux.data.NetworkConnectivity
import org.ramflux.data.SystemPromptGuard

@OptIn(ExperimentalCoroutinesApi::class)
class SessionLifecycleTest {
    @Test fun onStopSkipsBackgroundDuringActiveSystemPromptOnFreshInstall() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, appLock = AppLockPhase.OPEN, appLockEnabled = false, shownAccount = null)
            )
            val lifecycle = SessionLifecycle(session)
            val owner = DummyOwner()

            SystemPromptGuard.withActivePrompt {
                lifecycle.onStop(owner)
                runCurrent()
                assertEquals(0, session.backgrounds)
            }

            // Once the OS prompt ends, a normal app background suspends as expected.
            lifecycle.onStop(owner)
            runCurrent()
            assertEquals(1, session.backgrounds)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun onStopStillBackgroundsWhenAnAccountIsOpenDuringSystemPrompt() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, appLock = AppLockPhase.OPEN, appLockEnabled = false, shownAccount = "acct-1")
            )
            val lifecycle = SessionLifecycle(session)
            val owner = DummyOwner()

            SystemPromptGuard.withActivePrompt {
                lifecycle.onStop(owner)
                runCurrent()
                assertEquals(1, session.backgrounds)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun onStopSkipsBackgroundWhileCallIsActive() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, appLock = AppLockPhase.OPEN, appLockEnabled = true, shownAccount = "acct-1")
            )
            val lifecycle = SessionLifecycle(session)
            val owner = DummyOwner()

            ActiveCallGuard.setActive(true)
            try {
                lifecycle.onStop(owner)
                runCurrent()
                assertEquals(0, session.backgrounds)
            } finally {
                ActiveCallGuard.setActive(false)
            }

            lifecycle.onStop(owner)
            runCurrent()
            assertEquals(1, session.backgrounds)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun deviceLockedSkipsLockDuringActiveCallAndDefersUntilCallEnds() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, appLock = AppLockPhase.OPEN, appLockEnabled = true, shownAccount = "acct-1")
            )
            val lifecycle = SessionLifecycle(session)

            ActiveCallGuard.setActive(true)
            try {
                lifecycle.deviceLocked()
                runCurrent()
                assertEquals(0, session.deviceLocks)
            } finally {
                ActiveCallGuard.setActive(false)
            }
            runCurrent()
            assertEquals(1, session.deviceLocks)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun onStartForwardsNetworkReconnectHintAndTriggersFlushOnlyWhenOnline() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
            )
            var online = true
            var label: String? = "cellular"
            val connectivity = object : NetworkConnectivity {
                override fun isOnline(): Boolean = online
                override fun currentNetworkLabel(): String? = if (online) label else null
            }
            var flushes = 0
            var now = 10_000L
            val lifecycle = SessionLifecycle(
                session = session,
                connectivity = connectivity,
                onForegroundReady = { flushes++ },
                isProcessForeground = { false },
                clock = { now }
            )
            val owner = DummyOwner()

            // Foreground resume while online: resumes Core, forwards CHANGED(cellular), triggers outbox flush.
            lifecycle.onStart(owner)
            runCurrent()
            assertEquals(1, session.foregrounds)
            assertFalse(session.status.value.suspended)
            assertEquals(listOf(NetworkChangeKind.CHANGED to "cellular"), session.networkChanges)
            assertEquals(1, flushes)

            // Background then resume while offline: resumes Core without falsely signaling online network change.
            lifecycle.onStop(owner)
            runCurrent()
            assertTrue(session.status.value.suspended)
            online = false
            now += 5_000L
            lifecycle.onStart(owner)
            runCurrent()
            assertEquals(2, session.foregrounds)
            assertEquals(1, session.networkChanges.size)
            assertEquals(2, flushes)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun notificationWakeOpenedCoalescesImmediateOnStartAndNeverLosesForegroundToStaleStop() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = true, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
            )
            val connectivity = object : NetworkConnectivity {
                override fun isOnline(): Boolean = true
                override fun currentNetworkLabel(): String = "wifi"
            }
            var now = 50_000L
            val lifecycle = SessionLifecycle(
                session = session,
                connectivity = connectivity,
                isProcessForeground = { false },
                clock = { now }
            )
            val owner = DummyOwner()

            // Stale onStop cancelled when notification wake opens immediately before background executes.
            lifecycle.onStop(owner)
            lifecycle.onNotificationWakeOpened()
            now += 50L
            lifecycle.onStart(owner)
            runCurrent()

            assertEquals(0, session.backgrounds)
            assertFalse(session.status.value.suspended)
            // Back-to-back onNotificationWakeOpened + onStart within coalesce window sends a single reconnect nudge.
            assertEquals(listOf(NetworkChangeKind.CHANGED to "wifi"), session.networkChanges)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun onStopDuringActiveBackgroundWakeDefersSuspendUntilWakeReleases() = runTest(timeout = 5.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val session = RecordingSession(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = false, appLock = AppLockPhase.OPEN, shownAccount = "acct-1")
            )
            val lifecycle = SessionLifecycle(session = session, isProcessForeground = { false })
            val owner = DummyOwner()
            val gate = CompletableDeferred<Unit>()

            val wakeJob = launch {
                lifecycle.withBackgroundWake(shouldSuspendOnFinish = { _, was -> was }) {
                    gate.await()
                }
            }
            runCurrent()

            // UI stops while wake is mid-flight: suspend is deferred until wake finishes.
            lifecycle.onStop(owner)
            runCurrent()
            assertEquals(0, session.backgrounds)

            gate.complete(Unit)
            wakeJob.join()
            runCurrent()
            assertEquals(1, session.backgrounds)
            assertTrue(session.status.value.suspended)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class DummyOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private class RecordingSession(initial: ClientSnapshot) : ClientSessionRepository {
        override val status = MutableStateFlow(initial)
        var foregrounds = 0
        var backgrounds = 0
        var deviceLocks = 0
        val networkChanges = mutableListOf<Pair<NetworkChangeKind, String?>>()

        override suspend fun foreground() {
            foregrounds++
            status.value = status.value.copy(phase = ClientPhase.OPEN, suspended = false)
        }

        override suspend fun background() {
            backgrounds++
            status.value = status.value.copy(suspended = true)
        }

        override suspend fun deviceLocked() {
            deviceLocks++
        }

        override fun notifyNetworkChanged(kind: NetworkChangeKind, label: String?) {
            networkChanges += kind to label
        }

        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
    }
}
