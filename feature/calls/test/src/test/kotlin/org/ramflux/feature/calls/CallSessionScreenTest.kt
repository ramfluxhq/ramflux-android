// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.graphics.RectF
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallSessionScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aSignalledCallWithoutAnEngineSaysSoAndKeepsMediaControlsOff() {
        val actions = mutableListOf<CallSessionAction>()
        compose.setContent {
            RamfluxTheme { CallSessionScreen(CallSessionState(CallStage.IN_CALL, "Dana", mediaUnavailable = true), { actions.add(it) }) }
        }
        compose.onNodeWithTag("call-media-unavailable").assertExists()
        compose.onNodeWithText("In call").assertExists()
        // A disabled Kit icon button has no click action.
        compose.onNodeWithTag("call-mute").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        compose.onNodeWithTag("call-camera").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        compose.onNodeWithTag("call-hang-up").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(CallSessionAction.HangUp), actions) }
    }

    @Test fun incomingVideoCallOffersAcceptWithVideoAudioOnlyAndDecline() {
        val actions = mutableListOf<CallSessionAction>()
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(CallStage.INCOMING, "Dana", incoming = true, videoOffered = true),
                    { actions.add(it) }
                )
            }
        }
        compose.onNodeWithTag("call-answer-video").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-answer").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-decline").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(CallSessionAction.AnswerWithVideo, CallSessionAction.Answer, CallSessionAction.Decline),
                actions
            )
        }
    }

    @Test fun activeVoiceInitiatedCallEnablesVideoToggleWithoutSwitchCamera() {
        val actions = mutableListOf<CallSessionAction>()
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.IN_CALL,
                        peer = "Dana",
                        videoOffered = false,
                        videoNegotiated = false,
                        localVideoEnabled = false
                    ),
                    { actions.add(it) }
                )
            }
        }
        compose.onNodeWithTag("call-camera").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-switch-camera").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(CallSessionAction.ToggleCamera), actions) }
    }

    @Test fun videoOfferedCallAnsweredAudioOnlyDisablesVideoToggle() {
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.IN_CALL,
                        peer = "Dana",
                        videoOffered = true,
                        videoNegotiated = false,
                        localVideoEnabled = false
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithTag("call-camera").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        compose.onNodeWithTag("call-switch-camera").assertDoesNotExist()
    }

    @Test fun incomingVoiceCallShowsVoiceBadgeAndAudioOnlyAnswer() {
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.INCOMING,
                        peer = "Dana",
                        incoming = true,
                        videoOffered = false,
                        videoNegotiated = false
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithText("Incoming voice call").assertExists()
        compose.onNodeWithTag("call-answer").assertIsEnabled()
        compose.onNodeWithTag("call-answer-video").assertDoesNotExist()
    }

    @Test fun outgoingVoiceCallKeepsVideoDisabledUntilInCall() {
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.OUTGOING,
                        peer = "Dana",
                        videoOffered = false,
                        videoNegotiated = false
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithTag("call-camera").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
    }

    @Test fun voiceInitiatedCallWithRemoteVideoDisplaysRemoteViewportWithoutLocalPip() {
        val actions = mutableListOf<CallSessionAction>()
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.IN_CALL,
                        peer = "Alice",
                        videoOffered = false,
                        videoNegotiated = true,
                        peerVideoEnabled = true,
                        localVideoEnabled = false,
                        elapsedSeconds = 9L
                    ),
                    { actions.add(it) }
                )
            }
        }
        compose.onNodeWithTag("call-remote-video").assertExists()
        compose.onNodeWithTag("call-video-header").assertExists()
        compose.onNodeWithTag("call-video-controls-scrim").assertExists()
        compose.onNodeWithTag("call-local-pip").assertDoesNotExist()
        compose.onNodeWithTag("call-switch-camera").assertDoesNotExist()
        compose.onNodeWithTag("call-camera").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(CallSessionAction.ToggleCamera), actions) }
    }

    @Test fun activeVoiceCallShowsMinimizeE2eeSignalTimerAndCircularControls() {
        val actions = mutableListOf<CallSessionAction>()
        compose.setContent {
            RamfluxTheme(dark = false) {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.IN_CALL,
                        peer = "Alice",
                        videoOffered = false,
                        elapsedSeconds = 42L
                    ),
                    { actions.add(it) }
                )
            }
        }
        compose.onNodeWithText("End-to-end encrypted").assertExists()
        compose.onNodeWithTag("call-timer").assertExists()
        compose.onNodeWithText("00:42").assertExists()
        compose.onNodeWithTag("call-minimize").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-mute").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-speaker").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-camera").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-hang-up").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    CallSessionAction.Minimize,
                    CallSessionAction.ToggleMute,
                    CallSessionAction.ToggleSpeaker,
                    CallSessionAction.ToggleCamera,
                    CallSessionAction.HangUp
                ),
                actions
            )
        }
    }

    @Test fun remoteCameraOffWithLocalVideoShowsCameraOffPillAndLocalPip() {
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.IN_CALL,
                        peer = "Alice",
                        videoOffered = true,
                        videoNegotiated = true,
                        localVideoEnabled = true,
                        peerVideoEnabled = false,
                        elapsedSeconds = 12L
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithTag("call-remote-video").assertDoesNotExist()
        compose.onNodeWithTag("call-local-pip").assertExists()
        compose.onNodeWithTag("call-switch-camera").assertExists()
        compose.onNodeWithText("Camera is off").assertExists()
    }

    @Test fun externalAudioRoutesOpenCoverAwarePickerSheetAndDispatchSelection() {
        val actions = mutableListOf<CallSessionAction>()
        val bt = CallAudioDeviceOption(7, CallAudioDeviceKind.BLUETOOTH, "Pixel Buds")
        val earpiece = CallAudioDeviceOption(1, CallAudioDeviceKind.EARPIECE)
        val speaker = CallAudioDeviceOption(2, CallAudioDeviceKind.SPEAKER)
        compose.setContent {
            CompositionLocalProvider(LocalAppLockCovered provides false) {
                RamfluxTheme {
                    CallSessionScreen(
                        CallSessionState(
                            stage = CallStage.IN_CALL,
                            peer = "Alice",
                            peerVideoEnabled = true,
                            videoOffered = true,
                            videoNegotiated = true,
                            availableAudioRoutes = listOf(bt, earpiece, speaker),
                            activeAudioRoute = earpiece,
                            elapsedSeconds = 5L
                        ),
                        { actions.add(it) }
                    )
                }
            }
        }
        compose.onNodeWithTag("call-remote-video").assertExists()
        compose.onNodeWithTag("call-video-header").assertExists()
        compose.onNodeWithTag("call-video-controls-scrim").assertExists()
        compose.onNodeWithTag("call-speaker").assertIsEnabled().performClick()
        compose.onNodeWithTag("call-audio-route-sheet").assertExists()
        compose.onNodeWithTag("call-route-bluetooth").performClick()
        compose.runOnIdle { assertEquals(listOf(CallSessionAction.SelectAudioRoute(bt)), actions) }
    }

    @Test fun endedCallDisplaysFormattedDurationSummary() {
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.ENDED,
                        peer = "Alice",
                        endedDurationSeconds = 138L
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithTag("call-end-reason").assertExists()
        compose.onNodeWithText("Call ended · 02:18").assertExists()
    }

    @Test fun returnToCallBarShowsPeerTimerQuickMuteAndEnd() {
        var opened = 0
        var muted = 0
        var ended = 0
        compose.setContent {
            RamfluxTheme {
                CallReturnBar(
                    peer = "Alice",
                    stage = CallStage.IN_CALL,
                    answeredAtMonotonicMs = System.nanoTime() / 1_000_000L,
                    muted = false,
                    onOpenCall = { opened++ },
                    onToggleMute = { muted++ },
                    onEndCall = { ended++ }
                )
            }
        }
        compose.onNodeWithTag("return-to-call-bar").assertExists().performClick()
        compose.onNodeWithTag("return-bar-mute").assertExists().performClick()
        compose.onNodeWithTag("return-bar-end").assertExists().performClick()
        compose.runOnIdle {
            assertEquals(1, opened)
            assertEquals(1, muted)
            assertEquals(1, ended)
        }
    }

    @Test fun videoTransformMatrixComputesAspectFillRotationAndMirroring() {
        val portraitRotated = computeVideoTransformMatrix(
            viewWidth = 1080f,
            viewHeight = 2400f,
            videoWidth = 640,
            videoHeight = 480,
            rotationQuarterTurns = 1,
            mirrorHorizontal = false
        )
        val rotatedBounds = RectF(0f, 0f, 1080f, 2400f)
        portraitRotated.mapRect(rotatedBounds)
        assertEquals(1800f, rotatedBounds.width(), 0.5f)
        assertEquals(2400f, rotatedBounds.height(), 0.5f)
        assertEquals(-360f, rotatedBounds.left, 0.5f)
        assertEquals(0f, rotatedBounds.top, 0.5f)

        val unmirroredLeft = floatArrayOf(0f, 0f)
        val mirroredLeft = floatArrayOf(0f, 0f)
        computeVideoTransformMatrix(400f, 600f, 480, 640, 0, mirrorHorizontal = false).mapPoints(unmirroredLeft)
        computeVideoTransformMatrix(400f, 600f, 480, 640, 0, mirrorHorizontal = true).mapPoints(mirroredLeft)
        assertTrue("unmirrored left should stay on left half", unmirroredLeft[0] < 200f)
        assertTrue("mirrored left should flip to right half", mirroredLeft[0] > 200f)
        assertFalse(unmirroredLeft[0] == mirroredLeft[0])
    }

    @Test fun aiAgentCallDisplaysResolvedPersonaTitleAndHidesCameraControl() {
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.OUTGOING,
                        peer = "QA-Bot-R4",
                        peerAi = true
                    ),
                    {}
                )
            }
        }
        compose.onNodeWithText("QA-Bot-R4").assertExists()
        compose.onNodeWithTag("call-camera").assertDoesNotExist()
        compose.onNodeWithTag("call-speaker").assertExists()
        compose.onNodeWithTag("call-mute").assertExists()
        compose.onNodeWithTag("call-hang-up").assertExists()
    }

    @Test fun activeAiAgentCallHidesCameraControlWhileKeepingAudioControlsEnabled() {
        val actions = mutableListOf<CallSessionAction>()
        compose.setContent {
            RamfluxTheme {
                CallSessionScreen(
                    CallSessionState(
                        stage = CallStage.IN_CALL,
                        peer = "QA-Bot-R4",
                        peerAi = true
                    ),
                    { actions.add(it) }
                )
            }
        }
        compose.onNodeWithText("QA-Bot-R4").assertExists()
        compose.onNodeWithTag("call-camera").assertDoesNotExist()
        compose.onNodeWithTag("call-mute").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(CallSessionAction.ToggleMute), actions) }
    }
}
