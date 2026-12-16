// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.CallDirection
import org.ramflux.data.CallPhase
import org.ramflux.data.CallVideoState
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSnapshot

@OptIn(ExperimentalCoroutinesApi::class)
class CallSessionViewModelTest {
    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun reset() = Dispatchers.resetMain()

    private fun TestScope.observe(vm: CallSessionViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    @Test fun anOutgoingCallAsksForTheMicrophoneThenRingsAndSaysMediaIsUnavailable() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val vm = CallSessionViewModel(calls, FakeCallSession(), RefusingCallMediaEngine())
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", "conversation", null, microphoneGranted = false))
        runCurrent()
        assertEquals(CallStage.PERMISSION, vm.state.value.stage)
        assertTrue(calls.invites.isEmpty())
        vm.onAction(CallSessionAction.Load("a", "conversation", null, microphoneGranted = true))
        runCurrent()
        assertEquals(listOf("conversation"), calls.invites)
        assertEquals(CallStage.OUTGOING, vm.state.value.stage)
        // The peer answers: the record goes active, the engine refuses, and the screen says so.
        val active = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(direction = CallDirection.OUTGOING)
        calls.reading = { ClientResult.Ready(listOf(active)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(CallStage.IN_CALL, vm.state.value.stage)
        assertTrue(vm.state.value.mediaUnavailable)
        vm.onAction(CallSessionAction.HangUp)
        runCurrent()
        assertFalse(calls.signals.single().decline)
        assertEquals(CallStage.ENDED, vm.state.value.stage)
    }

    @Test fun anIncomingCallCanBeAnsweredOrDeclined() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val vm = CallSessionViewModel(calls, FakeCallSession(), RefusingCallMediaEngine())
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        assertEquals(CallStage.INCOMING, vm.state.value.stage)
        vm.onAction(CallSessionAction.Answer)
        runCurrent()
        assertEquals(1, calls.answers.size)
        assertEquals(CallStage.CONNECTING, vm.state.value.stage)
        assertTrue(vm.state.value.mediaUnavailable)
        val other = CallSessionViewModel(FakeCalls(), FakeCallSession(), RefusingCallMediaEngine())
        observe(other)
        other.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        other.onAction(CallSessionAction.Decline)
        runCurrent()
        assertEquals(CallStage.ENDED, other.state.value.stage)
    }

    @Test fun answeringIncomingCallWithoutMicrophoneRequestsPermissionThenAnswers() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val events = mutableListOf<CallSessionEvent>()
        val vm = CallSessionViewModel(calls, FakeCallSession(), RefusingCallMediaEngine())
        observe(vm)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = false))
        runCurrent()
        assertEquals(CallStage.INCOMING, vm.state.value.stage)
        vm.onAction(CallSessionAction.Answer)
        runCurrent()
        assertTrue("must not answer before microphone permission is granted", calls.answers.isEmpty())
        assertTrue(CallSessionEvent.Permission in events)
        // Returning from permission flow with grant completes the pending answer automatically.
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        assertEquals(1, calls.answers.size)
        assertEquals(CallStage.CONNECTING, vm.state.value.stage)
    }

    @Test fun offlineFailureAndALostSessionAreTheirOwnStates() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls().apply {
            inviting = { ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 27, ClientOutcome.NONE)) }
        }
        val session = FakeCallSession()
        val vm = CallSessionViewModel(calls, session, RefusingCallMediaEngine())
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", "conversation", null, microphoneGranted = true))
        runCurrent()
        assertEquals(CallStage.OFFLINE, vm.state.value.stage)
        calls.inviting = {
            ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "account busy")
            )
        }
        vm.onAction(CallSessionAction.Retry)
        runCurrent()
        assertEquals(CallStage.FAILED, vm.state.value.stage)
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 2)
        runCurrent()
        assertEquals(CallStage.CONNECTION_LOST, vm.state.value.stage)
    }

    @Test fun answeredElsewhereDismissesIncomingCallWithoutError() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val events = mutableListOf<CallSessionEvent>()
        val vm = CallSessionViewModel(calls, FakeCallSession(), RefusingCallMediaEngine())
        observe(vm)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        assertEquals(CallStage.INCOMING, vm.state.value.stage)
        val answeredElsewhere = callRecord(sequence = 9u, phase = CallPhase.ENDED).copy(endReason = "answered_elsewhere")
        calls.reading = { ClientResult.Ready(listOf(answeredElsewhere)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(CallStage.ENDED, vm.state.value.stage)
        assertEquals(null, vm.state.value.problem)
        assertTrue(CallSessionEvent.Close in events)
    }

    @Test fun muteAndSpeakerToggleForwardToMediaEngineWhenInCall() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        var lastMuted: Boolean? = null
        var lastSpeaker: Boolean? = null
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) {
                lastMuted = muted
            }
            override fun setSpeaker(on: Boolean) {
                lastSpeaker = on
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        val active = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(direction = CallDirection.OUTGOING)
        calls.reading = { ClientResult.Ready(listOf(active)) }
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        assertEquals(CallStage.IN_CALL, vm.state.value.stage)
        assertFalse(vm.state.value.mediaUnavailable)
        vm.onAction(CallSessionAction.ToggleMute)
        runCurrent()
        assertTrue(vm.state.value.muted)
        assertEquals(true, lastMuted)
        vm.onAction(CallSessionAction.ToggleSpeaker)
        runCurrent()
        assertTrue(vm.state.value.speaker)
        assertEquals(true, lastSpeaker)
    }

    @Test fun peerVideoEnabledNeverActivatesLocalCamera() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val localVideoCalls = mutableListOf<Boolean>()
        val peerVideoUpdates = mutableListOf<Boolean>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                localVideoCalls.add(enabled)
                return enabled
            }
            override fun setPeerVideoEnabled(enabled: Boolean) {
                peerVideoUpdates.add(enabled)
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        val activeAudio = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(
            direction = CallDirection.OUTGOING,
            video = CallVideoState(
                offered = true,
                negotiated = true,
                localEnabled = false,
                peerEnabled = false,
                peerReceiveEnabled = true
            )
        )
        calls.reading = { ClientResult.Ready(listOf(activeAudio)) }
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true, cameraGranted = true))
        runCurrent()
        assertFalse(vm.state.value.localVideoEnabled)
        assertFalse(vm.state.value.peerVideoEnabled)
        assertTrue(localVideoCalls.isEmpty())

        // Peer turns on video: remote video updates, but local camera MUST remain OFF!
        val peerOn = activeAudio.copy(sequence = 9u, video = activeAudio.video.copy(peerEnabled = true))
        calls.reading = { ClientResult.Ready(listOf(peerOn)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertTrue(vm.state.value.peerVideoEnabled)
        assertFalse(vm.state.value.localVideoEnabled)
        assertTrue(localVideoCalls.isEmpty())
        assertTrue(calls.videoToggles.isEmpty())
        assertEquals(true, peerVideoUpdates.last())

        // Peer turns off video: engine is notified to clear stale remote video.
        val peerOff = activeAudio.copy(sequence = 10u, video = activeAudio.video.copy(peerEnabled = false))
        calls.reading = { ClientResult.Ready(listOf(peerOff)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertFalse(vm.state.value.peerVideoEnabled)
        assertEquals(false, peerVideoUpdates.last())
    }

    @Test fun outgoingVideoCallOpensCameraOnlyAfterActiveAndAppLockReleasesIt() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val trace = mutableListOf<String>()
        val localVideoCalls = mutableListOf<Pair<Boolean, Int>>()
        var switchCount = 0
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                trace.add("camera:$enabled:$trackRevision")
                localVideoCalls.add(enabled to trackRevision)
                return enabled
            }
            override fun switchCamera() {
                switchCount++
            }
            override fun stop() = Unit
        }
        val active = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(
            direction = CallDirection.OUTGOING,
            video = CallVideoState(
                offered = true,
                negotiated = true,
                localEnabled = false,
                peerReceiveEnabled = true,
                localRevision = 4
            )
        )
        calls.setVideoHandler = { callId, enabled ->
            trace.add("setVideo:$enabled")
            ClientResult.Ready(
                active.copy(
                    sequence = active.sequence + 1u,
                    video = active.video.copy(localEnabled = enabled, localRevision = if (enabled) 5 else 5)
                )
            )
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "conversation",
                callId = null,
                microphoneGranted = true,
                cameraGranted = true,
                videoRequested = true
            )
        )
        runCurrent()
        assertEquals(listOf(true), calls.inviteVideos)
        assertEquals(CallStage.OUTGOING, vm.state.value.stage)
        // Camera must NOT open while ringing!
        assertFalse(vm.state.value.localVideoEnabled)
        assertTrue(localVideoCalls.isEmpty())

        // Call becomes active -> calls.setVideo(true) FIRST, then camera opens with Core's localRevision (5).
        calls.reading = { ClientResult.Ready(listOf(active)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertTrue(vm.state.value.localVideoEnabled)
        assertEquals(listOf("setVideo:true", "camera:true:5"), trace)
        assertEquals(listOf(true to 5), localVideoCalls)
        assertEquals(listOf("call" to true), calls.videoToggles)

        // Front/back camera switch works while local camera is on.
        vm.onAction(CallSessionAction.SwitchCamera)
        runCurrent()
        assertEquals(1, switchCount)

        // App lock immediately turns off local camera BEFORE calling setVideo(false).
        vm.onAction(CallSessionAction.AppLocked)
        runCurrent()
        assertFalse(vm.state.value.localVideoEnabled)
        assertEquals(listOf("setVideo:true", "camera:true:5", "camera:false:0", "setVideo:false"), trace)
    }

    @Test fun incomingVideoCallAudioOnlyAnswerKeepsCameraOffAndDeniedPermissionStaysAudioOnly() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val incomingVideo = callRecord(sequence = 7u, phase = CallPhase.INCOMING_RINGING).copy(
            video = CallVideoState(offered = true, negotiated = false)
        )
        calls.reading = { ClientResult.Ready(listOf(incomingVideo)) }
        val localVideoCalls = mutableListOf<Boolean>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                localVideoCalls.add(enabled)
                return enabled
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true, cameraGranted = false))
        runCurrent()
        assertTrue(vm.state.value.videoOffered)
        assertFalse(vm.state.value.videoNegotiated)

        // Answer with video without camera permission -> does not open camera, sets denied notice.
        vm.onAction(CallSessionAction.AnswerWithVideo)
        runCurrent()
        assertTrue(vm.state.value.cameraPermissionDenied)
        assertTrue(calls.answers.isEmpty())
        assertTrue(localVideoCalls.isEmpty())

        // Answer audio only -> answers with video = false and keeps camera OFF.
        vm.onAction(CallSessionAction.Answer)
        runCurrent()
        assertEquals(listOf(false), calls.answerVideos)
        assertFalse(vm.state.value.localVideoEnabled)
        assertTrue(localVideoCalls.isEmpty())
    }

    @Test fun voiceInitiatedActiveCallAllowsMidCallVideoUpgradeAndWaitsForCoreConsent() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val trace = mutableListOf<String>()
        val localVideoCalls = mutableListOf<Pair<Boolean, Int>>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                trace.add("camera:$enabled:$trackRevision")
                localVideoCalls.add(enabled to trackRevision)
                return enabled
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val voiceOnly = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(
            direction = CallDirection.OUTGOING,
            video = CallVideoState(offered = false, negotiated = false)
        )
        calls.reading = { ClientResult.Ready(listOf(voiceOnly)) }
        calls.setVideoHandler = { _, enabled ->
            trace.add("setVideo:$enabled")
            ClientResult.Ready(
                voiceOnly.copy(
                    sequence = if (enabled) 9u else 11u,
                    video = CallVideoState(
                        offered = false,
                        negotiated = true,
                        localEnabled = enabled,
                        peerReceiveEnabled = false,
                        localRevision = 2
                    )
                )
            )
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true, cameraGranted = true))
        runCurrent()
        assertFalse(vm.state.value.videoOffered)
        assertFalse(vm.state.value.videoNegotiated)
        assertFalse(vm.state.value.isVideoDeclined)
        assertTrue(vm.state.value.canToggleVideo)

        // Active voice-initiated call allows tapping Video -> calls setVideo(true) to trigger Wave C upgrade.
        vm.onAction(CallSessionAction.ToggleCamera)
        runCurrent()
        assertEquals(listOf("call" to true), calls.videoToggles)
        assertFalse(vm.state.value.videoOffered)
        assertTrue(vm.state.value.videoNegotiated)
        assertTrue("camera must stay off while peerReceiveEnabled is false", localVideoCalls.isEmpty())
        assertFalse(vm.state.value.localVideoEnabled)

        // Peer grants receive consent -> camera starts with Core's localRevision (2) even though videoOffered is false.
        val peerReady = voiceOnly.copy(
            sequence = 10u,
            video = CallVideoState(
                offered = false,
                negotiated = true,
                localEnabled = true,
                peerReceiveEnabled = true,
                localRevision = 2
            )
        )
        calls.reading = { ClientResult.Ready(listOf(peerReady)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(listOf(true to 2), localVideoCalls)
        assertTrue(vm.state.value.localVideoEnabled)
        assertFalse(vm.state.value.videoOffered)
        assertTrue(vm.state.value.videoNegotiated)

        // Toggling camera off stops hardware capture before notifying Core.
        vm.onAction(CallSessionAction.ToggleCamera)
        runCurrent()
        assertFalse(vm.state.value.localVideoEnabled)
        assertEquals(listOf("setVideo:true", "camera:true:2", "camera:false:0", "setVideo:false"), trace)
    }

    @Test fun videoOfferedCallAnsweredAudioOnlyBlocksMidCallVideoToggle() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val localVideoCalls = mutableListOf<Pair<Boolean, Int>>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                localVideoCalls.add(enabled to trackRevision)
                return enabled
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val incomingVideo = callRecord(sequence = 7u, phase = CallPhase.INCOMING_RINGING).copy(
            video = CallVideoState(offered = true, negotiated = false)
        )
        calls.reading = { ClientResult.Ready(listOf(incomingVideo)) }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true, cameraGranted = true))
        runCurrent()
        assertTrue(vm.state.value.videoOffered)

        // Callee explicitly answers audio-only -> call becomes ACTIVE with offered = true, negotiated = false.
        vm.onAction(CallSessionAction.Answer)
        runCurrent()
        assertEquals(listOf(false), calls.answerVideos)

        val activeDeclined = incomingVideo.copy(
            sequence = 9u,
            phase = CallPhase.ACTIVE,
            video = CallVideoState(offered = true, negotiated = false, localEnabled = false, peerEnabled = false)
        )
        calls.reading = { ClientResult.Ready(listOf(activeDeclined)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(CallStage.IN_CALL, vm.state.value.stage)
        assertTrue(vm.state.value.videoOffered)
        assertFalse(vm.state.value.videoNegotiated)
        assertTrue(vm.state.value.isVideoDeclined)
        assertFalse(vm.state.value.canToggleVideo)

        // Video toggle MUST stay blocked when video was offered and explicitly declined.
        vm.onAction(CallSessionAction.ToggleCamera)
        runCurrent()
        assertTrue("video-declined call must never call setVideo", calls.videoToggles.isEmpty())
        assertTrue("video-declined call must never open camera", localVideoCalls.isEmpty())
        assertFalse(vm.state.value.localVideoEnabled)
    }

    @Test fun voiceInitiatedCallRemoteUpgradeRendersPeerVideoWithoutEnablingLocalCamera() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val localVideoCalls = mutableListOf<Boolean>()
        val peerVideoUpdates = mutableListOf<Boolean>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                localVideoCalls.add(enabled)
                return enabled
            }
            override fun setPeerVideoEnabled(enabled: Boolean) {
                peerVideoUpdates.add(enabled)
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val activeVoice = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(
            direction = CallDirection.OUTGOING,
            video = CallVideoState(offered = false, negotiated = false, localEnabled = false, peerEnabled = false)
        )
        calls.reading = { ClientResult.Ready(listOf(activeVoice)) }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true, cameraGranted = true))
        runCurrent()
        assertFalse(vm.state.value.videoOffered)
        assertFalse(vm.state.value.videoNegotiated)
        assertFalse(vm.state.value.peerVideoEnabled)
        assertFalse(vm.state.value.localVideoEnabled)
        assertEquals(false, peerVideoUpdates.last())

        // Remote peer upgrades the voice-initiated call to video: remote video activates while local camera stays OFF.
        val peerUpgraded = activeVoice.copy(
            sequence = 9u,
            video = CallVideoState(
                offered = false,
                negotiated = true,
                localEnabled = false,
                peerEnabled = true,
                localReceiveEnabled = true,
                peerReceiveEnabled = true
            )
        )
        calls.reading = { ClientResult.Ready(listOf(peerUpgraded)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertFalse(vm.state.value.videoOffered)
        assertTrue(vm.state.value.videoNegotiated)
        assertTrue(vm.state.value.peerVideoEnabled)
        assertFalse(vm.state.value.localVideoEnabled)
        assertTrue(vm.state.value.canToggleVideo)
        assertEquals(true, peerVideoUpdates.last())
        assertTrue("remote mid-call video upgrade must never open local camera", localVideoCalls.isEmpty())
        assertTrue("remote mid-call video upgrade must never call setVideo", calls.videoToggles.isEmpty())

        // Remote peer disables video -> engine clears remote decode state.
        val peerOff = peerUpgraded.copy(sequence = 10u, video = peerUpgraded.video.copy(peerEnabled = false))
        calls.reading = { ClientResult.Ready(listOf(peerOff)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertFalse(vm.state.value.peerVideoEnabled)
        assertEquals(false, peerVideoUpdates.last())
    }

    @Test fun outgoingVideoCallAnsweredAudioOnlyDoesNotCallSetVideoOrOpenCamera() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val localVideoCalls = mutableListOf<Boolean>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                localVideoCalls.add(enabled)
                return enabled
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "conversation",
                callId = null,
                microphoneGranted = true,
                cameraGranted = true,
                videoRequested = true
            )
        )
        runCurrent()
        assertEquals(CallStage.OUTGOING, vm.state.value.stage)

        // Callee answers audio-only: active with offered = true, negotiated = false.
        val activeAudioOnly = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(
            direction = CallDirection.OUTGOING,
            video = CallVideoState(offered = true, negotiated = false, localEnabled = false, peerEnabled = false)
        )
        calls.reading = { ClientResult.Ready(listOf(activeAudioOnly)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(CallStage.IN_CALL, vm.state.value.stage)
        assertTrue(vm.state.value.isVideoDeclined)
        assertFalse(vm.state.value.canToggleVideo)
        assertFalse(vm.state.value.localVideoEnabled)
        assertTrue(calls.videoToggles.isEmpty())
        assertTrue(localVideoCalls.isEmpty())
    }

    @Test fun midCallMediaFailureSurfacesMediaUnavailableAndEndingDuringStartTearsDownEngine() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val failedFlow = MutableStateFlow(false)
        val startGate = CompletableDeferred<CallMediaResult>()
        var stops = 0
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean): CallMediaResult =
                startGate.await()
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun switchCamera() = Unit
            override val mediaFailed = failedFlow
            override fun stop() {
                stops++
            }
        }
        val active = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(direction = CallDirection.OUTGOING)
        calls.reading = { ClientResult.Ready(listOf(active)) }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine)
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()

        // Complete start and verify mid-call media failure surfaces mediaUnavailable.
        startGate.complete(CallMediaResult.Started)
        runCurrent()
        assertFalse(vm.state.value.mediaUnavailable)
        failedFlow.value = true
        runCurrent()
        assertTrue(vm.state.value.mediaUnavailable)

        // Test terminal hangup arriving while start is in flight tears down engine cleanly.
        val calls2 = FakeCalls()
        val startGate2 = CompletableDeferred<CallMediaResult>()
        var stops2 = 0
        val engine2 = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean): CallMediaResult =
                startGate2.await()
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun switchCamera() = Unit
            override fun stop() {
                stops2++
            }
        }
        calls2.reading = { ClientResult.Ready(listOf(active)) }
        val vm2 = CallSessionViewModel(calls2, FakeCallSession(), engine2)
        observe(vm2)
        vm2.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        // While engine2.start() is suspended, peer ends the call and updates arrive.
        val ended = active.copy(sequence = 9u, phase = CallPhase.ENDED, endReason = "hangup")
        calls2.reading = { ClientResult.Ready(listOf(ended)) }
        calls2.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        startGate2.complete(CallMediaResult.Started)
        runCurrent()
        assertEquals(CallStage.ENDED, vm2.state.value.stage)
        assertTrue("engine must stop cleanly after ENDED arrives during start", stops2 >= 1)
    }

    @Test fun relayUnavailableRendersLocalizedNoticeOnEndedCall() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val ended = callRecord(sequence = 9u, phase = CallPhase.ENDED).copy(
            failure = "relay_unavailable",
            endReason = "relay_unavailable"
        )
        calls.reading = { ClientResult.Ready(listOf(ended)) }
        val vm = CallSessionViewModel(calls, FakeCallSession(), RefusingCallMediaEngine())
        observe(vm)
        vm.onAction(CallSessionAction.Load("a", null, "call", microphoneGranted = true))
        runCurrent()
        assertEquals(CallStage.ENDED, vm.state.value.stage)
        assertEquals(
            org.ramflux.designsystem.uiText(org.ramflux.feature.calls.impl.R.string.calls_relay_unavailable),
            vm.state.value.endNotice
        )
    }

    @Test fun outgoingVideoCallRequestsCameraPermissionBeforeInviteAndInCallLoadsAvatarAndTicksTimer() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val events = mutableListOf<CallSessionEvent>()
        val avatars = object : org.ramflux.data.AvatarRepository by org.ramflux.data.NoOpAvatarRepository {
            override suspend fun getContact(
                account: String,
                contact: String,
                includeBytes: Boolean
            ): ClientResult<org.ramflux.data.ContactAvatarState> = ClientResult.Ready(
                org.ramflux.data.ContactAvatarState(
                    contact,
                    org.ramflux.data.AvatarRevision("1", 1uL),
                    true,
                    org.ramflux.data.AvatarAvailability.READY,
                    "/tmp/peer-avatar.png"
                )
            )
        }
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean = enabled
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val vm = CallSessionViewModel(calls, FakeCallSession(), engine, avatars)
        observe(vm)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }

        // Outgoing video call without camera grant must request camera permission before inviting.
        vm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "conversation",
                callId = null,
                microphoneGranted = true,
                cameraGranted = false,
                videoRequested = true
            )
        )
        runCurrent()
        assertTrue(calls.invites.isEmpty())
        assertTrue(vm.state.value.cameraPermissionDenied)
        assertTrue(CallSessionEvent.CameraPermission in events)

        // Returning with camera granted invites automatically.
        vm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "conversation",
                callId = null,
                microphoneGranted = true,
                cameraGranted = true,
                videoRequested = true
            )
        )
        runCurrent()
        assertEquals(listOf("conversation"), calls.invites)
        assertEquals("/tmp/peer-avatar.png", vm.state.value.avatarPath)

        // Entering IN_CALL starts the 1s timer.
        val active = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(direction = CallDirection.OUTGOING)
        calls.reading = { ClientResult.Ready(listOf(active)) }
        calls.invalidations.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(0L, vm.state.value.elapsedSeconds)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(3L, vm.state.value.elapsedSeconds)
        vm.onAction(CallSessionAction.HangUp)
        runCurrent()
        assertEquals(null, vm.state.value.elapsedSeconds)
        assertEquals(3L, vm.state.value.endedDurationSeconds)
    }

    @Test fun minimizeStopsLocalCameraAndKeepsCallAliveWhileSelectAudioRouteForwardsToEngine() = runTest(timeout = 5.seconds) {
        val calls = FakeCalls()
        val trace = mutableListOf<String>()
        val selectedRoutes = mutableListOf<CallAudioDeviceOption>()
        val events = mutableListOf<CallSessionEvent>()
        val engine = object : CallMediaEngine {
            override suspend fun start(account: String, call: org.ramflux.data.CallRecord, video: Boolean) = CallMediaResult.Started
            override fun setMuted(muted: Boolean) = Unit
            override fun setSpeaker(on: Boolean) = Unit
            override fun selectAudioRoute(option: CallAudioDeviceOption) {
                selectedRoutes.add(option)
            }
            override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
                trace.add("camera:$enabled")
                return enabled
            }
            override fun switchCamera() = Unit
            override fun stop() = Unit
        }
        val active = callRecord(sequence = 8u, phase = CallPhase.ACTIVE).copy(
            direction = CallDirection.OUTGOING,
            video = CallVideoState(
                offered = true,
                negotiated = true,
                localEnabled = true,
                peerReceiveEnabled = true,
                localRevision = 2
            )
        )
        calls.reading = { ClientResult.Ready(listOf(active)) }
        calls.setVideoHandler = { _, enabled ->
            trace.add("setVideo:$enabled")
            ClientResult.Ready(active.copy(sequence = active.sequence + 1u, video = active.video.copy(localEnabled = enabled)))
        }
        val manager = CallManager(calls, engine, NoOpCallSystemController)
        val vm = CallSessionViewModel(
            calls = calls,
            session = FakeCallSession(),
            engine = engine,
            avatars = org.ramflux.data.NoOpAvatarRepository,
            system = NoOpCallSystemController,
            callManager = manager
        )
        observe(vm)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }

        vm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "conversation",
                callId = "call",
                microphoneGranted = true,
                cameraGranted = true,
                videoRequested = true
            )
        )
        runCurrent()
        vm.onAction(CallSessionAction.ToggleCamera)
        runCurrent()
        assertTrue(vm.state.value.localVideoEnabled)

        val bt = CallAudioDeviceOption(3, CallAudioDeviceKind.BLUETOOTH, "Headset")
        vm.onAction(CallSessionAction.SelectAudioRoute(bt))
        runCurrent()
        assertEquals(listOf(bt), selectedRoutes)
        assertFalse(vm.state.value.speaker)

        vm.onAction(CallSessionAction.Minimize)
        runCurrent()
        assertFalse(vm.state.value.localVideoEnabled)
        assertTrue(CallSessionEvent.Close in events)
        assertTrue(manager.activeCall.value != null)
        assertTrue(manager.activeCall.value?.showReturnBar == true)
        assertTrue("camera:false" in trace)
        assertTrue("setVideo:false" in trace)
    }
}
