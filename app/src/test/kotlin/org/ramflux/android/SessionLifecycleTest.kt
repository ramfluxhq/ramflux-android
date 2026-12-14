// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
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

    private class DummyOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private class RecordingSession(initial: ClientSnapshot) : ClientSessionRepository {
        override val status = MutableStateFlow(initial)
        var foregrounds = 0
        var backgrounds = 0
        var deviceLocks = 0

        override suspend fun foreground() {
            foregrounds++
        }

        override suspend fun background() {
            backgrounds++
        }

        override suspend fun deviceLocked() {
            deviceLocks++
        }

        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
    }
}
