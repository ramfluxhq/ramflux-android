// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.CallAecState
import org.ramflux.data.CallAudioRoute
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallMediaState
import org.ramflux.data.CallMediaUpdate
import org.ramflux.data.CallMicPermission
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult

@OptIn(ExperimentalCoroutinesApi::class)
class InProcessCallMediaEngineTest {
    private class FakePlatformHooks : CallMediaPlatformHooks {
        var onRouteChanged: (() -> Unit)? = null
        var route: CallAudioRoute = CallAudioRoute.RECEIVER
        var audioReleased = 0
        override fun hasMicPermission(): Boolean = true
        override fun acquireAudio(onRouteChanged: () -> Unit): Boolean {
            this.onRouteChanged = onRouteChanged
            return true
        }
        override fun setSpeaker(on: Boolean) {
            route = if (on) CallAudioRoute.SPEAKER else CallAudioRoute.RECEIVER
        }
        override fun currentRoute(speakerRequested: Boolean): CallAudioRoute = route
        override fun releaseAudio() {
            audioReleased++
        }
        override fun startAudioIo(token: ULong, ioGeneration: AtomicLong, running: AtomicBoolean): AudioIoHandle = object : AudioIoHandle {
            override val aecActive: Boolean = true
            override fun stopAndRelease() = Unit
        }
        override fun startVideoSession(account: String, callId: String) = Unit
        override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean = enabled
        override fun setPeerVideoEnabled(enabled: Boolean) = Unit
        override fun switchCamera() = Unit
        override fun setLocalPreviewSurface(surface: Surface?) = Unit
        override fun setRemoteVideoSurface(surface: Surface?) = Unit
        override val remoteRotation: StateFlow<Int> = MutableStateFlow(0)
        override val remoteVideoActive: StateFlow<Boolean> = MutableStateFlow(false)
        override fun stopVideo() = Unit
    }

    private class FakeMediaRepo : CallDirectoryRepository {
        val updatesFlow = MutableSharedFlow<CallMediaUpdate>(extraBufferCapacity = 16)
        val openSeqs = mutableListOf<ULong>()
        val activeCalls = mutableListOf<Pair<ULong, Boolean>>()
        val routeCalls = mutableListOf<Pair<ULong, CallAudioRoute>>()
        val events = mutableListOf<String>()
        var failFirstOpenWithEditConflict = false
        var freshSeqOnList: ULong = 10uL
        var authorized = true
        var phase = "ready"
        var ioGen = 1uL
        var routeGen = 0uL
        var audioActive = false
        var failNextRouteAsStaleIo = false
        var closeGate: CompletableDeferred<Unit>? = null

        private fun currentState() = CallMediaState(
            callId = "call-1",
            callSeq = freshSeqOnList,
            mediaToken = 77uL,
            ioGeneration = ioGen,
            statusRevision = 1uL,
            phase = phase,
            authorized = authorized,
            gateReason = if (authorized) null else "gateway_hold",
            audioActive = audioActive,
            muted = false,
            routeGeneration = routeGen,
            route = CallAudioRoute.RECEIVER,
            aec = CallAecState.ENABLED,
            microphonePermission = CallMicPermission.GRANTED,
            sampleRateHz = 48_000,
            channels = 1,
            frameSamples = 960
        )

        override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(
            listOf(
                CallRecord(
                    id = "call-1",
                    conversation = "dm:1",
                    peer = "peer",
                    direction = CallDirection.OUTGOING,
                    phase = CallPhase.ACTIVE,
                    sequence = freshSeqOnList,
                    mediaGeneration = 1uL,
                    created = 1700000000L,
                    answered = 1700000001L,
                    ended = null,
                    endReason = null,
                    failure = null,
                    peerReason = null
                )
            )
        )

        override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
            ClientResult.Ready(attempt.expected.copy(phase = CallPhase.ENDED))
        override fun pending(account: String): CallSignal? = null
        override fun updates(account: String): Flow<ClientResult<Unit>> = MutableSharedFlow()
        override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)

        override suspend fun mediaOpen(account: String, callId: String, expectedSeq: ULong): ClientResult<CallMediaState> {
            events.add("open:$expectedSeq")
            openSeqs.add(expectedSeq)
            if (failFirstOpenWithEditConflict && openSeqs.size == 1) {
                return ClientResult.Failed(
                    ClientProblem(ClientFailureKind.FAILED, 7, ClientOutcome.REFUSED, statusName = "edit_conflict")
                )
            }
            return ClientResult.Ready(currentState())
        }

        override suspend fun mediaStatus(account: String, mediaToken: ULong): ClientResult<CallMediaState> {
            events.add("status")
            return ClientResult.Ready(currentState())
        }

        override suspend fun mediaAudioRoute(
            account: String,
            mediaToken: ULong,
            ioGeneration: ULong,
            routeGeneration: ULong,
            route: CallAudioRoute,
            aec: CallAecState,
            microphonePermission: CallMicPermission
        ): ClientResult<CallMediaState> {
            routeCalls.add(ioGeneration to route)
            if (failNextRouteAsStaleIo) {
                failNextRouteAsStaleIo = false
                ioGen++
                return ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED))
            }
            ioGen++
            routeGen = routeGeneration
            audioActive = false
            return ClientResult.Ready(currentState().copy(route = route))
        }

        override suspend fun mediaAudioActive(
            account: String,
            mediaToken: ULong,
            ioGeneration: ULong,
            active: Boolean
        ): ClientResult<CallMediaState> {
            activeCalls.add(ioGeneration to active)
            audioActive = active
            return ClientResult.Ready(currentState())
        }

        override suspend fun mediaClose(account: String, mediaToken: ULong): ClientResult<Unit> {
            events.add("close:start")
            closeGate?.await()
            events.add("close:done")
            return ClientResult.Ready(Unit)
        }

        override fun mediaUpdates(account: String): Flow<CallMediaUpdate> = updatesFlow
    }

    private fun activeCall(seq: ULong = 5uL) = CallRecord(
        id = "call-1",
        conversation = "dm:1",
        peer = "peer",
        direction = CallDirection.OUTGOING,
        phase = CallPhase.ACTIVE,
        sequence = seq,
        mediaGeneration = 1uL,
        created = 1700000000L,
        answered = 1700000001L,
        ended = null,
        endReason = null,
        failure = null,
        peerReason = null
    )

    @Test fun retriesMediaOpenOnEditConflictAndRecoversGatewayHoldViaResyncAndFallbackPoll() = runTest(timeout = 5.seconds) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = FakeMediaRepo().apply {
            failFirstOpenWithEditConflict = true
            freshSeqOnList = 11uL
            authorized = false
        }
        val engine = InProcessCallMediaEngine(repo, FakePlatformHooks(), ioDispatcher = dispatcher, holdPollMs = 2_000L)

        val started = engine.start("acct", activeCall(seq = 5uL), video = false)
        assertEquals(CallMediaResult.Started, started)
        assertEquals(listOf(5uL, 11uL), repo.openSeqs)
        // Still held (gateway_hold): audioActive has not been requested yet.
        assertTrue(repo.activeCalls.isEmpty())

        // Changing speaker while held must NOT call mediaAudioActive(true), and retries on stale io_generation.
        repo.failNextRouteAsStaleIo = true
        engine.setSpeaker(true)
        runCurrent()
        assertTrue("must not activate while unauthorized", repo.activeCalls.isEmpty())
        assertTrue("stale io_generation should retry route", repo.routeCalls.size >= 3)

        // Core lifts gateway_hold and stream emits Resync -> engine reads mediaStatus and activates audio!
        repo.authorized = true
        repo.updatesFlow.tryEmit(CallMediaUpdate.Resync)
        runCurrent()
        assertEquals(1, repo.activeCalls.size)
        assertTrue(repo.activeCalls.single().second)

        // Mid-call terminal media failure sets mediaFailed = true and stops cleanly.
        repo.phase = "failed"
        repo.updatesFlow.tryEmit(
            CallMediaUpdate.Row(
                (repo.mediaStatus("acct", 77uL) as ClientResult.Ready).value
            )
        )
        runCurrent()
        assertTrue(engine.mediaFailed.value)
        engine.stop()
        runCurrent()
    }

    @Test fun fallbackPollActivatesHeldMediaWithoutEventsAndSerializesCloseBeforeNextOpen() = runTest(timeout = 5.seconds) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = FakeMediaRepo().apply {
            authorized = false
        }
        val engine = InProcessCallMediaEngine(repo, FakePlatformHooks(), ioDispatcher = dispatcher, holdPollMs = 2_000L)

        assertEquals(CallMediaResult.Started, engine.start("acct", activeCall(seq = 10uL), video = false))
        runCurrent()
        assertTrue(repo.activeCalls.isEmpty())

        // Authorization lifts without any CallMediaUpdate event -> 2s fallback poll recovers it.
        repo.authorized = true
        advanceTimeBy(2_100L)
        runCurrent()
        assertEquals(1, repo.activeCalls.size)

        // Block mediaClose to verify stop() returns non-blocking and next start() waits for mediaClose before mediaOpen.
        val gate = CompletableDeferred<Unit>()
        repo.closeGate = gate
        repo.events.clear()
        engine.stop()
        val restartJob = launch { engine.start("acct", activeCall(seq = 10uL), video = false) }
        runCurrent()
        assertEquals(listOf("close:start"), repo.events)
        assertFalse(restartJob.isCompleted)

        gate.complete(Unit)
        runCurrent()
        restartJob.join()
        assertTrue(repo.events.indexOf("close:done") < repo.events.indexOf("open:10"))
        engine.stop()
        runCurrent()
    }
}
