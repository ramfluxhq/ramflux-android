// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.untrustedDisplay
import org.ramflux.feature.calls.impl.R

/**
 * Persistent Telegram-style solid emerald return-to-call bar rendered at the top of the shell
 * whenever an active non-incoming call is minimized.
 */
@Composable
fun CallReturnBar(
    peer: String,
    stage: CallStage,
    answeredAtMonotonicMs: Long?,
    muted: Boolean,
    onOpenCall: () -> Unit,
    onToggleMute: () -> Unit,
    onEndCall: () -> Unit,
    modifier: Modifier = Modifier
) {
    var elapsedSeconds by remember(stage, answeredAtMonotonicMs) {
        mutableLongStateOf(computeElapsedSeconds(stage, answeredAtMonotonicMs))
    }
    LaunchedEffect(stage, answeredAtMonotonicMs) {
        if (stage == CallStage.IN_CALL && answeredAtMonotonicMs != null) {
            while (true) {
                elapsedSeconds = computeElapsedSeconds(stage, answeredAtMonotonicMs)
                delay(TICK_MS)
            }
        }
    }

    val animated = rememberCallAnimationsEnabled()
    val dotAlpha = if (animated) {
        val transition = rememberInfiniteTransition(label = "call-bar-pulse")
        transition.animateFloat(
            initialValue = DOT_MIN_ALPHA,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = DOT_PULSE_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "call-bar-dot"
        ).value
    } else {
        1f
    }

    val sanitizedPeer = remember(peer) {
        if (peer.isBlank()) "" else untrustedDisplay(peer, UntrustedKind.Name)
    }
    val summaryText = when {
        stage == CallStage.IN_CALL && answeredAtMonotonicMs != null -> {
            val formattedTime = formatCallDurationText(elapsedSeconds)
            if (sanitizedPeer.isNotEmpty()) {
                stringResource(R.string.calls_return_bar_peer_status, sanitizedPeer, formattedTime)
            } else {
                stringResource(R.string.calls_return_to_call_time, formattedTime)
            }
        }
        sanitizedPeer.isNotEmpty() -> {
            val stageLabel = stringResource(callReturnStageLabelRes(stage))
            stringResource(R.string.calls_return_bar_peer_status, sanitizedPeer, stageLabel)
        }
        else -> stringResource(R.string.calls_return_to_call)
    }

    val barBrush = remember {
        Brush.verticalGradient(listOf(CallVisualTokens.ReturnBarTop, CallVisualTokens.ReturnBarBottom))
    }
    Row(
        modifier
            .fillMaxWidth()
            .background(barBrush)
            .statusBarsPadding()
            .heightIn(min = dpToken(CallVisualTokens.RETURN_BAR_HEIGHT_VALUE))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = true, color = Color.White),
                role = Role.Button,
                onClick = onOpenCall
            )
            .padding(
                horizontal = dpToken(CallVisualTokens.RETURN_BAR_PAD_H_VALUE),
                vertical = dpToken(CallVisualTokens.RETURN_BAR_PAD_V_VALUE)
            )
            .testTag("return-to-call-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.RETURN_BAR_GAP_VALUE))
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(dpToken(DOT_ICON_GAP_VALUE))
        ) {
            Box(
                Modifier
                    .size(dpToken(CallVisualTokens.RETURN_BAR_DOT_VALUE))
                    .alpha(dotAlpha)
                    .clip(CircleShape)
                    .background(Color.White)
            )
            KitIcon("phone", CallVisualTokens.RETURN_BAR_ICON_VALUE, Color.White)
        }

        KitText(
            summaryText,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = kitStyle(
                CallVisualTokens.RETURN_BAR_TEXT_SP_VALUE,
                FontWeight.SemiBold,
                Color.White,
                LINE_RETURN_BAR
            ).copy(
                fontFeatureSettings = CallVisualTokens.TABULAR_NUMS_FEATURE,
                textDirection = TextDirection.Content
            )
        )

        if (stage == CallStage.IN_CALL) {
            val muteLabel = stringResource(if (muted) R.string.call_unmute else R.string.call_mute)
            Box(
                Modifier
                    .size(dpToken(CallVisualTokens.RETURN_BAR_ACTION_SIZE_VALUE))
                    .clip(CircleShape)
                    .background(if (muted) Color.White else CallVisualTokens.GlassIdleFill)
                    .semantics {
                        contentDescription = muteLabel
                        selected = muted
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = false, color = Color.White),
                        role = Role.Button,
                        onClick = onToggleMute
                    )
                    .testTag("return-bar-mute"),
                contentAlignment = Alignment.Center
            ) {
                KitIcon(
                    if (muted) "mic-off" else "mic",
                    CallVisualTokens.RETURN_BAR_ACTION_ICON_VALUE,
                    if (muted) CallVisualTokens.ReturnBarMutedInk else Color.White
                )
            }
        }

        val endLabel = stringResource(R.string.call_hang_up)
        Box(
            Modifier
                .size(dpToken(CallVisualTokens.RETURN_BAR_ACTION_SIZE_VALUE))
                .clip(CircleShape)
                .background(CallVisualTokens.DestructiveRed)
                .semantics { contentDescription = endLabel }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(bounded = false, color = Color.White),
                    role = Role.Button,
                    onClick = onEndCall
                )
                .testTag("return-bar-end"),
            contentAlignment = Alignment.Center
        ) {
            KitIcon("phone-off", CallVisualTokens.RETURN_BAR_ACTION_ICON_VALUE, Color.White)
        }
    }
}

private fun computeElapsedSeconds(stage: CallStage, answeredAtMonotonicMs: Long?): Long {
    if (stage != CallStage.IN_CALL || answeredAtMonotonicMs == null) return 0L
    val now = System.nanoTime() / NANOS_PER_MS
    return ((now - answeredAtMonotonicMs) / TICK_MS).coerceAtLeast(0L)
}

private fun callReturnStageLabelRes(stage: CallStage): Int = when (stage) {
    CallStage.PERMISSION -> R.string.call_stage_permission
    CallStage.STARTING -> R.string.call_stage_starting
    CallStage.OUTGOING -> R.string.call_stage_outgoing
    CallStage.INCOMING -> R.string.call_stage_incoming
    CallStage.CONNECTING -> R.string.call_stage_connecting
    CallStage.IN_CALL -> R.string.call_stage_in_call
    CallStage.CONNECTION_LOST -> R.string.call_stage_connection_lost
    CallStage.OFFLINE -> R.string.call_stage_offline
    CallStage.FAILED -> R.string.call_stage_failed
    CallStage.ENDED -> R.string.call_stage_ended
}

private const val TICK_MS = 1_000L
private const val NANOS_PER_MS = 1_000_000L
private const val DOT_PULSE_MS = 950
private const val DOT_MIN_ALPHA = 0.35f
private const val DOT_ICON_GAP_VALUE = 6f
private const val LINE_RETURN_BAR = 1.25f
