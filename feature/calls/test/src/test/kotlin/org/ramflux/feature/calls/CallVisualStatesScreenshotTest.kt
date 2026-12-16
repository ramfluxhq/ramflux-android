// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ramflux.designsystem.RamfluxTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Visual verification captures of the Telegram-grade 1:1 Voice, Video, Incoming, and Return-Bar states. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class CallVisualStatesScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test fun voiceActiveInCall() {
        captureState(
            name = "tg-voice-active",
            state = CallSessionState(
                stage = CallStage.IN_CALL,
                peer = "林悦",
                videoOffered = false,
                elapsedSeconds = 42L,
                signalQuality = CallSignalQuality.GOOD
            )
        )
    }

    @Test fun outgoingVideoRinging() {
        captureState(
            name = "tg-outgoing-video",
            state = CallSessionState(
                stage = CallStage.OUTGOING,
                peer = "林悦",
                videoOffered = true
            )
        )
    }

    @Test fun incomingVideoCall() {
        captureState(
            name = "tg-incoming-video",
            state = CallSessionState(
                stage = CallStage.INCOMING,
                peer = "林悦",
                incoming = true,
                videoOffered = true
            )
        )
    }

    @Test fun videoPeerCameraOffWithLocalPip() {
        captureState(
            name = "tg-video-peer-off",
            state = CallSessionState(
                stage = CallStage.IN_CALL,
                peer = "林悦",
                videoOffered = true,
                videoNegotiated = true,
                localVideoEnabled = true,
                peerVideoEnabled = false,
                elapsedSeconds = 85L
            )
        )
    }

    @Test fun endedWithDuration() {
        captureState(
            name = "tg-ended-duration",
            state = CallSessionState(
                stage = CallStage.ENDED,
                peer = "林悦",
                endedDurationSeconds = 138L
            )
        )
    }

    @Test fun returnToCallEmeraldStripOverLightShell() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(393.dp, 200.dp))) {
                    RamfluxTheme(dark = false) {
                        Column(Modifier.fillMaxSize().background(Color.White)) {
                            CallReturnBar(
                                peer = "林悦",
                                stage = CallStage.IN_CALL,
                                answeredAtMonotonicMs = System.nanoTime() / 1_000_000L - 42_000L,
                                muted = false,
                                onOpenCall = {},
                                onToggleMute = {},
                                onEndCall = {}
                            )
                            Box(Modifier.weight(1f).fillMaxWidth().background(Color.White))
                        }
                    }
                }
            }
        }
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/tg-return-bar.png")
    }

    private fun captureState(name: String, state: CallSessionState) {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("en"))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(393.dp, 852.dp))) {
                    RamfluxTheme(dark = false) {
                        CallSessionScreen(state, {})
                    }
                }
            }
        }
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
}
