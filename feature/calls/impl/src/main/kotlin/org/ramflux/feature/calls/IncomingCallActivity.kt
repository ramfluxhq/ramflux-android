// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.appLockCovers
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.feature.calls.impl.R

/**
 * Dedicated lockscreen full-screen incoming-call activity. Shows strictly privacy-safe call controls
 * over the lockscreen without exposing chat contents or account details behind AppLock. Transitions
 * into the main app on Answer / Answer Video and finishes automatically on Decline or remote hangup.
 */
@AndroidEntryPoint
class IncomingCallActivity : ComponentActivity() {
    @Inject lateinit var callManager: CallManager

    @Inject lateinit var session: ClientSessionRepository

    private data class IncomingIntentInfo(
        val accountId: String = "",
        val callId: String = "",
        val videoOffered: Boolean = false
    )

    private val intentInfo = MutableStateFlow(IncomingIntentInfo())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateFromIntent(intent)
        setContent {
            RamfluxTheme(dark = true) {
                val info by intentInfo.collectAsStateWithLifecycle()
                val active by callManager.activeCall.collectAsStateWithLifecycle()
                val snapshot by session.status.collectAsStateWithLifecycle()

                // Auto-dismiss if the incoming call ended or transitioned to an active call elsewhere.
                LaunchedEffect(active, info.callId) {
                    val live = active
                    if (live != null && live.stage != CallStage.INCOMING) {
                        finish()
                    }
                }

                val accountId = active?.accountId?.takeIf { it.isNotBlank() } ?: info.accountId
                val callId = active?.callId?.takeIf { it.isNotBlank() } ?: info.callId
                val videoOffered = active?.videoOffered ?: info.videoOffered
                val keyguardLocked = remember(this) {
                    getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
                }
                val privacyLocked = keyguardLocked || snapshot.appLockCovers()
                val rawPeer = active?.peer.orEmpty()
                val showPeerIdentity = !privacyLocked && rawPeer.isNotBlank()

                Box(
                    Modifier
                        .fillMaxSize()
                        .background(CallVisualTokens.VideoStageBase)
                        .testTag("incoming-call-lockscreen")
                ) {
                    CallAmbientBackdrop(stage = CallStage.INCOMING)

                    Column(
                        Modifier
                            .fillMaxSize()
                            .navigationBarsPadding(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CallTopChromeBar(
                            showMinimize = false,
                            quality = CallSignalQuality.GOOD,
                            stage = CallStage.INCOMING,
                            onMinimize = {}
                        )

                        Spacer(Modifier.weight(CallVisualTokens.HERO_WEIGHT_TOP))

                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE)),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.HERO_GAP_VALUE))
                        ) {
                            Row(
                                Modifier
                                    .clip(CircleShape)
                                    .background(CallVisualTokens.GlassSubtleFill)
                                    .padding(
                                        horizontal = dpToken(CallVisualTokens.HERO_BADGE_PAD_H_VALUE),
                                        vertical = dpToken(CallVisualTokens.HERO_BADGE_PAD_V_VALUE)
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.HERO_BADGE_GAP_VALUE))
                            ) {
                                KitIcon(
                                    if (videoOffered) "video" else "phone-incoming",
                                    CallVisualTokens.HERO_BADGE_ICON_VALUE,
                                    CallVisualTokens.WhiteInkHigh
                                )
                                KitText(
                                    stringResource(
                                        if (videoOffered) R.string.call_incoming_video_badge else R.string.call_incoming_voice_badge
                                    ),
                                    style = kitStyle(
                                        CallVisualTokens.HERO_BADGE_TEXT_SP_VALUE,
                                        FontWeight.SemiBold,
                                        CallVisualTokens.WhiteInkHigh,
                                        CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                                    )
                                )
                            }

                            CallPulsingAvatarHero(
                                peerName = if (showPeerIdentity) rawPeer else "",
                                avatarPath = null,
                                avatarSizeDp = CallVisualTokens.HERO_AVATAR_VALUE,
                                stage = CallStage.INCOMING,
                                privacyIcon = if (showPeerIdentity) null else if (videoOffered) "video" else "phone-incoming"
                            )

                            if (showPeerIdentity) {
                                UntrustedText(
                                    rawPeer,
                                    kind = UntrustedKind.Name,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    style = kitStyle(
                                        CallVisualTokens.PEER_NAME_SP_VALUE,
                                        FontWeight.SemiBold,
                                        Color.White,
                                        CallVisualTokens.PEER_NAME_LINE_HEIGHT
                                    ).copy(textAlign = TextAlign.Center)
                                )
                            } else {
                                KitText(
                                    stringResource(R.string.call_system_label),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = kitStyle(
                                        CallVisualTokens.PEER_NAME_SP_VALUE,
                                        FontWeight.SemiBold,
                                        Color.White,
                                        CallVisualTokens.PEER_NAME_LINE_HEIGHT
                                    ),
                                    textAlign = TextAlign.Center
                                )
                            }

                            KitText(
                                stringResource(R.string.call_stage_incoming),
                                modifier = Modifier.testTag("incoming-call-stage"),
                                style = kitStyle(
                                    CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                                    FontWeight.Normal,
                                    CallVisualTokens.WhiteInkSubtle,
                                    CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                                ),
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE)))
                        }

                        Spacer(Modifier.weight(CallVisualTokens.HERO_WEIGHT_BOTTOM))

                        CallIncomingDock(
                            videoOffered = videoOffered,
                            busy = false,
                            onDecline = { declineAndClose(accountId, callId) },
                            onAnswerAudio = { answerAndOpen(accountId, callId, video = false) },
                            onAnswerVideo = { answerAndOpen(accountId, callId, video = true) },
                            declineTag = "incoming-call-decline",
                            answerTag = "incoming-call-answer",
                            answerVideoTag = "incoming-call-answer-video"
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateFromIntent(intent)
    }

    private fun updateFromIntent(intent: Intent?) {
        if (intent == null) return
        val account = intent.getStringExtra(CallForegroundService.EXTRA_ACCOUNT).orEmpty()
        val callId = intent.getStringExtra(CallForegroundService.EXTRA_CALL_ID).orEmpty()
        val video = intent.getBooleanExtra(CallForegroundService.EXTRA_VIDEO_OFFERED, false)
        intentInfo.value = IncomingIntentInfo(account, callId, video)
    }

    private fun answerAndOpen(accountId: String, callId: String, video: Boolean) {
        val action = if (video) CallForegroundService.ACTION_ANSWER_VIDEO else CallForegroundService.ACTION_ANSWER
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (accountId.isNotBlank()) launch.putExtra(CallForegroundService.EXTRA_ACCOUNT, accountId)
            if (callId.isNotBlank()) launch.putExtra(CallForegroundService.EXTRA_CALL_ID, callId)
            launch.putExtra(CallForegroundService.EXTRA_CALL_ACTION, action)
            runCatching { startActivity(launch) }
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            runCatching { keyguard.requestDismissKeyguard(this, null) }
        }
        finish()
    }

    private fun declineAndClose(accountId: String, callId: String) {
        callManager.declineIncoming(accountId, callId)
        finish()
    }
}
