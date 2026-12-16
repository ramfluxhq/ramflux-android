// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.ClientResult

@OptIn(ExperimentalCoroutinesApi::class)
class CallManagerAndNotificationTest {
    @After fun clearGuard() {
        ActiveCallGuard.setActive(false)
    }

    @Test fun callManagerKeepsActiveCallAliveAcrossUiDetachAndTearsDownWhenRemoteEnds() = runTest(timeout = 5.seconds) {
        val updates = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 4)
        var currentRecord = CallRecord(
            id = "call-9",
            conversation = "conv-9",
            peer = "Dana",
            direction = CallDirection.OUTGOING,
            phase = CallPhase.ACTIVE,
            sequence = 2uL,
            mediaGeneration = 1uL,
            created = 100L,
            answered = 101L,
            ended = null,
            endReason = null,
            failure = null,
            peerReason = null
        )
        val calls = object : CallDirectoryRepository {
            override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(listOf(currentRecord))
            override fun pending(account: String): CallSignal? = null
            override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
                ClientResult.Ready(currentRecord.copy(phase = CallPhase.ENDED))
            override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String): Flow<ClientResult<Unit>> = updates
        }
        var engineStops = 0
        val engine = object : CallMediaEngine by RefusingCallMediaEngine() {
            override fun stop() {
                engineStops++
            }
        }
        var systemStops = 0
        val system = object : CallSystemController {
            override fun onCallState(
                accountId: String,
                callId: String,
                stage: CallStage,
                localVideoActive: Boolean,
                videoOffered: Boolean
            ) = Unit
            override fun stop() {
                systemStops++
            }
        }
        val manager = CallManager(calls, engine, system, backgroundScope)
        val snapshot = ActiveCallSnapshot(
            accountId = "acct-1",
            callId = "call-9",
            conversationId = "conv-9",
            peer = "Dana",
            stage = CallStage.IN_CALL,
            mediaStarted = true
        )
        manager.syncFromSession(snapshot)
        manager.detachUiKeepAlive(snapshot)
        runCurrent()

        // Active call survives UI detach without stopping engine or foreground controller.
        assertEquals(0, engineStops)
        assertEquals(0, systemStops)
        assertEquals("call-9", manager.activeCall.value?.callId)

        // When remote peer ends the call, detached watcher tears down cleanly.
        currentRecord = currentRecord.copy(phase = CallPhase.ENDED)
        advanceTimeBy(2_500L)
        runCurrent()
        assertNull(manager.activeCall.value)
        assertEquals(1, engineStops)
        assertEquals(1, systemStops)
        assertFalse(ActiveCallGuard.isActive)
    }

    @Test fun returnBarExcludesIncomingAndToggleMuteUpdatesSnapshot() = runTest(timeout = 5.seconds) {
        val calls = object : CallDirectoryRepository {
            override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(emptyList())
            override fun pending(account: String): CallSignal? = null
            override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
                ClientResult.Unavailable(org.ramflux.data.ClientFeature.CALLS, org.ramflux.data.UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String): Flow<ClientResult<Unit>> = MutableSharedFlow()
        }
        var lastMuted: Boolean? = null
        val engine = object : CallMediaEngine by RefusingCallMediaEngine() {
            override fun setMuted(muted: Boolean) {
                lastMuted = muted
            }
        }
        val system = object : CallSystemController {
            override fun onCallState(
                accountId: String,
                callId: String,
                stage: CallStage,
                localVideoActive: Boolean,
                videoOffered: Boolean
            ) = Unit
            override fun stop() = Unit
        }
        val manager = CallManager(calls, engine, system, backgroundScope)
        assertFalse(ActiveCallSnapshot("a", "c1", stage = CallStage.INCOMING).showReturnBar)
        assertFalse(ActiveCallSnapshot("a", "c1", stage = CallStage.ENDED).showReturnBar)
        val live = ActiveCallSnapshot("a", "c1", peer = "Alice", stage = CallStage.IN_CALL)
        org.junit.Assert.assertTrue(live.showReturnBar)
        manager.syncFromSession(live)
        manager.toggleMute()
        assertEquals(true, lastMuted)
        assertEquals(true, manager.activeCall.value?.muted)
    }
}
