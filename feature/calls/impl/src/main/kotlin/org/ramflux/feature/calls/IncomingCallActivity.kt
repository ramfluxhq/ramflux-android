// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitText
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

    private data class IncomingIntentInfo(
        val accountId: String = "",
        val callId: String = "",
        val videoOffered: Boolean = false
    )

    private val intentInfo = MutableStateFlow(IncomingIntentInfo())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateFromIntent(intent)
        setContent {
            RamfluxTheme {
                val theme = LocalRFTheme.current
                val info by intentInfo.collectAsStateWithLifecycle()
                val active by callManager.activeCall.collectAsStateWithLifecycle()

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

                Column(
                    Modifier
                        .fillMaxSize()
                        .background(theme.bg)
                        .statusBarsPadding()
                        .padding(theme.gap.dp)
                        .testTag("incoming-call-lockscreen"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
                ) {
                    Spacer(Modifier.weight(1f))
                    KitIcon("phone", ICON_SIZE, theme.primary)
                    KitText(
                        stringResource(R.string.call_system_label),
                        style = kitStyle(theme.size_title, FontWeight.SemiBold, theme.text, LINE_HEIGHT)
                    )
                    KitMeta(stringResource(R.string.call_stage_incoming), centered = true, tag = "incoming-call-stage")
                    Spacer(Modifier.weight(1f))
                    if (videoOffered) {
                        KitButton(
                            stringResource(R.string.call_answer_video),
                            { answerAndOpen(accountId, callId, video = true) },
                            Modifier.fillMaxWidth(),
                            tag = "incoming-call-answer-video"
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                            KitButton(
                                stringResource(R.string.call_decline),
                                { declineAndClose(accountId, callId) },
                                Modifier.weight(1f),
                                kind = KitButtonKind.Destructive,
                                tag = "incoming-call-decline"
                            )
                            KitButton(
                                stringResource(R.string.call_answer_audio_only),
                                { answerAndOpen(accountId, callId, video = false) },
                                Modifier.weight(1f),
                                kind = KitButtonKind.Secondary,
                                tag = "incoming-call-answer"
                            )
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                            KitButton(
                                stringResource(R.string.call_decline),
                                { declineAndClose(accountId, callId) },
                                Modifier.weight(1f),
                                kind = KitButtonKind.Destructive,
                                tag = "incoming-call-decline"
                            )
                            KitButton(
                                stringResource(R.string.call_answer),
                                { answerAndOpen(accountId, callId, video = false) },
                                Modifier.weight(1f),
                                tag = "incoming-call-answer"
                            )
                        }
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

    private companion object {
        const val ICON_SIZE = 48f
        const val LINE_HEIGHT = 1.3f
    }
}
