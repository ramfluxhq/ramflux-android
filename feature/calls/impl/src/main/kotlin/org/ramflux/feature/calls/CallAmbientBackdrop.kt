// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.os.Build
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.feature.calls.impl.R

/**
 * Returns true when non-static motion (orb drift, concentric pulses) should animate on screen.
 * Disabled automatically under Robolectric and when system Reduce Motion / animator scale is 0.
 */
@Composable
internal fun rememberCallAnimationsEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        if (Build.FINGERPRINT == ROBOLECTRIC_FINGERPRINT) {
            false
        } else {
            runCatching {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            }.getOrDefault(true)
        }
    }
}

/** Schedules the auto-hide timer for the video call HUD without placing coroutine imports in Screen files. */
@Composable
internal fun CallVideoHudAutoHideEffect(active: Boolean, interactionNonce: Int, onAutoHide: () -> Unit) {
    LaunchedEffect(active, interactionNonce) {
        if (active) {
            delay(CallVisualTokens.HUD_AUTO_HIDE_MS)
            onAutoHide()
        }
    }
}

/** Holds the terminal charcoal summary for 1.2 s before smoothly dismissing the call screen. */
@Composable
internal fun CallEndedAutoCloseEffect(active: Boolean, onDismiss: () -> Unit) {
    LaunchedEffect(active) {
        if (active) {
            delay(CallVisualTokens.ENDED_HOLD_MS)
            onDismiss()
        }
    }
}

/** Full-bleed state-aware dark ambient gradient canvas with breathing radial glow orbs. */
@Composable
internal fun CallAmbientBackdrop(stage: CallStage, modifier: Modifier = Modifier) {
    val target = CallVisualTokens.paletteFor(stage)
    val animSpec = tween<Color>(durationMillis = CallVisualTokens.BACKDROP_FADE_MS, easing = FastOutSlowInEasing)
    val topStart by animateColorAsState(target.topStart, animSpec, label = "call-bg-top")
    val midAccent by animateColorAsState(target.midAccent, animSpec, label = "call-bg-mid")
    val bottomEnd by animateColorAsState(target.bottomEnd, animSpec, label = "call-bg-bottom")
    val orbPrimary by animateColorAsState(target.orbPrimary, animSpec, label = "call-bg-orb-a")
    val orbSecondary by animateColorAsState(target.orbSecondary, animSpec, label = "call-bg-orb-b")

    val animated = rememberCallAnimationsEnabled()
    val phase = if (animated) {
        val transition = rememberInfiniteTransition(label = "call-orb-drift")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = FULL_RADIANS,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = CallVisualTokens.ORB_DRIFT_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "call-orb-phase"
        ).value
    } else {
        0f
    }

    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawRect(
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.0f to topStart,
                    MID_STOP_RATIO to midAccent,
                    1.0f to bottomEnd
                ),
                start = Offset(0f, 0f),
                end = Offset(w * DIAGONAL_X_FACTOR, h)
            )
        )
        val driftX1 = w * ORB_PRIMARY_X + w * ORB_DRIFT_SPAN * cos(phase)
        val driftY1 = h * ORB_PRIMARY_Y + h * ORB_DRIFT_SPAN * sin(phase)
        val radius1 = maxOf(w, h) * ORB_PRIMARY_RADIUS
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(orbPrimary, Color.Transparent),
                center = Offset(driftX1, driftY1),
                radius = radius1
            ),
            center = Offset(driftX1, driftY1),
            radius = radius1
        )
        val driftX2 = w * ORB_SECONDARY_X + w * ORB_DRIFT_SPAN * sin(phase)
        val driftY2 = h * ORB_SECONDARY_Y - h * ORB_DRIFT_SPAN * cos(phase)
        val radius2 = maxOf(w, h) * ORB_SECONDARY_RADIUS
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(orbSecondary, Color.Transparent),
                center = Offset(driftX2, driftY2),
                radius = radius2
            ),
            center = Offset(driftX2, driftY2),
            radius = radius2
        )
    }
}

/**
 * Hero circular avatar with concentric pulsing rings while ringing, gentle breath when in call,
 * and a static soft halo when Reduce Motion is enabled or call has ended.
 */
@Composable
internal fun CallPulsingAvatarHero(
    peerName: String,
    avatarPath: String?,
    avatarSizeDp: Float,
    stage: CallStage,
    modifier: Modifier = Modifier,
    privacyIcon: String? = null
) {
    val animated = rememberCallAnimationsEnabled()
    val ringing = stage == CallStage.OUTGOING || stage == CallStage.INCOMING
    val breathing = stage == CallStage.IN_CALL

    val transition = if (animated && (ringing || breathing)) {
        rememberInfiniteTransition(label = "call-pulse")
    } else {
        null
    }

    val ringOneProgress = if (transition != null && ringing) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = CallVisualTokens.PULSE_CYCLE_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "call-ring-one"
        ).value
    } else {
        0f
    }
    val ringTwoProgress = if (transition != null && ringing) {
        val offsetRatio = CallVisualTokens.PULSE_STAGGER_MS.toFloat() / CallVisualTokens.PULSE_CYCLE_MS.toFloat()
        (ringOneProgress + offsetRatio) % 1f
    } else {
        0f
    }
    val breathProgress = if (transition != null && breathing) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = CallVisualTokens.BREATH_CYCLE_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "call-breath"
        ).value
    } else {
        0f
    }

    val boxSize = dpToken(avatarSizeDp * CallVisualTokens.PULSE_RING_MAX_SCALE)
    Box(modifier.size(boxSize), contentAlignment = Alignment.Center) {
        if (animated && ringing) {
            PulseRing(avatarSizeDp, ringOneProgress)
            PulseRing(avatarSizeDp, ringTwoProgress)
        } else if (animated && breathing) {
            val scale = 1f + (CallVisualTokens.BREATH_RING_MAX_SCALE - 1f) * breathProgress
            val alpha = BREATH_MIN_ALPHA + (BREATH_MAX_ALPHA - BREATH_MIN_ALPHA) * breathProgress
            Box(
                Modifier
                    .size(dpToken(avatarSizeDp))
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    }
                    .border(dpToken(CallVisualTokens.AVATAR_RING_WIDTH_VALUE), Color.White, CircleShape)
            )
        } else if (stage != CallStage.ENDED) {
            Box(
                Modifier
                    .size(dpToken(avatarSizeDp * CallVisualTokens.HALO_STATIC_SCALE))
                    .border(dpToken(CallVisualTokens.AVATAR_RING_WIDTH_VALUE), CallVisualTokens.HaloStatic, CircleShape)
            )
        }

        if (privacyIcon != null) {
            Box(
                Modifier
                    .size(dpToken(avatarSizeDp))
                    .clip(CircleShape)
                    .background(CallVisualTokens.GlassSubtleFill)
                    .border(dpToken(CallVisualTokens.AVATAR_RING_WIDTH_VALUE), CallVisualTokens.AvatarRing, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                KitIcon(privacyIcon, avatarSizeDp * PRIVACY_ICON_SHARE, Color.White)
            }
        } else {
            val initial = peerName.trim().firstOrNull()?.uppercase().orEmpty()
            KitAvatar(
                label = initial,
                size = avatarSizeDp,
                kind = KitAvatarKind.Person,
                imagePath = avatarPath,
                modifier = Modifier.border(
                    dpToken(CallVisualTokens.AVATAR_RING_WIDTH_VALUE),
                    CallVisualTokens.AvatarRing,
                    CircleShape
                )
            )
        }
    }
}

@Composable
private fun PulseRing(avatarSizeDp: Float, progress: Float) {
    val scale = 1f + (CallVisualTokens.PULSE_RING_MAX_SCALE - 1f) * progress
    val alpha = PULSE_MAX_ALPHA * (1f - progress)
    Box(
        Modifier
            .size(dpToken(avatarSizeDp))
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            }
            .border(dpToken(CallVisualTokens.AVATAR_RING_WIDTH_VALUE), Color.White, CircleShape)
    )
}

/** Top chrome bar: Minimize chevron, centered E2EE pill, and 4-bar signal indicator. */
@Composable
internal fun CallTopChromeBar(
    showMinimize: Boolean,
    quality: CallSignalQuality,
    stage: CallStage,
    onMinimize: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .height(dpToken(CallVisualTokens.TOP_BAR_HEIGHT_VALUE))
            .padding(horizontal = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        if (showMinimize) {
            val minimizeLabel = stringResource(R.string.call_minimize)
            val interaction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .size(dpToken(CallVisualTokens.HIT_MIN_VALUE))
                    .semantics { contentDescription = minimizeLabel }
                    .clickable(
                        interactionSource = interaction,
                        indication = ripple(bounded = false, radius = dpToken(CallVisualTokens.HIT_MIN_VALUE / 2f), color = Color.White),
                        role = Role.Button,
                        onClick = onMinimize
                    )
                    .testTag("call-minimize"),
                contentAlignment = Alignment.CenterStart
            ) {
                Box(
                    Modifier
                        .size(dpToken(CallVisualTokens.MINIMIZE_CIRCLE_VALUE))
                        .clip(CircleShape)
                        .background(CallVisualTokens.GlassIdleFill)
                        .border(dpToken(CallVisualTokens.HAIRLINE_VALUE), CallVisualTokens.GlassIdleBorder, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    KitIcon("chevron-down", CallVisualTokens.MINIMIZE_ICON_VALUE, Color.White)
                }
            }
        } else {
            Spacer(Modifier.size(dpToken(CallVisualTokens.HIT_MIN_VALUE)))
        }

        Row(
            Modifier
                .weight(1f, fill = false)
                .padding(horizontal = dpToken(CallVisualTokens.E2EE_GAP_VALUE))
                .clip(CircleShape)
                .background(CallVisualTokens.GlassPillFill)
                .padding(
                    horizontal = dpToken(CallVisualTokens.E2EE_PAD_H_VALUE),
                    vertical = dpToken(CallVisualTokens.E2EE_PAD_V_VALUE)
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.E2EE_GAP_VALUE))
        ) {
            KitIcon("lock", CallVisualTokens.E2EE_ICON_VALUE, CallVisualTokens.WhiteInkMedium)
            KitText(
                stringResource(R.string.call_e2ee_pill),
                style = kitStyle(CallVisualTokens.E2EE_TEXT_SP_VALUE, FontWeight.Medium, CallVisualTokens.WhiteInkMedium, LINE_COMPACT),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Box(
            Modifier.size(dpToken(CallVisualTokens.HIT_MIN_VALUE)),
            contentAlignment = Alignment.CenterEnd
        ) {
            CallSignalIndicator(quality = quality, stage = stage)
        }
    }
}

/** Compact 4-bar TG signal indicator (4 white good, 3 amber fair, 1 red poor, or wifi-off when lost). */
@Composable
internal fun CallSignalIndicator(quality: CallSignalQuality, stage: CallStage, modifier: Modifier = Modifier) {
    val isLost = stage == CallStage.CONNECTION_LOST || stage == CallStage.OFFLINE
    val effectiveQuality = when {
        isLost || stage == CallStage.FAILED -> CallSignalQuality.POOR
        else -> quality
    }
    val activeBars = when {
        isLost -> 1
        effectiveQuality == CallSignalQuality.GOOD -> SIGNAL_BAR_COUNT
        effectiveQuality == CallSignalQuality.FAIR -> FAIR_SIGNAL_BARS
        else -> 1
    }
    val activeColor = when {
        isLost || effectiveQuality == CallSignalQuality.POOR -> CallVisualTokens.DestructiveRed
        effectiveQuality == CallSignalQuality.FAIR -> CallVisualTokens.SignalFairInk
        else -> CallVisualTokens.SignalGoodInk
    }
    val description = stringResource(
        when {
            isLost -> R.string.call_signal_lost
            effectiveQuality == CallSignalQuality.GOOD -> R.string.call_signal_good
            effectiveQuality == CallSignalQuality.FAIR -> R.string.call_signal_fair
            else -> R.string.call_signal_poor
        }
    )
    Row(
        modifier.semantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.SIGNAL_BAR_GAP_VALUE))
    ) {
        if (stage == CallStage.CONNECTION_LOST) {
            KitIcon("wifi-off", CallVisualTokens.SIGNAL_WIFI_OFF_VALUE, CallVisualTokens.DestructiveRed)
        }
        Canvas(
            Modifier.size(
                dpToken(CallVisualTokens.SIGNAL_WIDTH_VALUE),
                dpToken(CallVisualTokens.SIGNAL_HEIGHT_VALUE)
            )
        ) {
            val totalGap = dpToken(CallVisualTokens.SIGNAL_BAR_GAP_VALUE).toPx() * (SIGNAL_BAR_COUNT - 1)
            val barWidth = ((size.width - totalGap) / SIGNAL_BAR_COUNT).coerceAtLeast(MIN_BAR_WIDTH_PX)
            val gap = dpToken(CallVisualTokens.SIGNAL_BAR_GAP_VALUE).toPx()
            val radius = barWidth / 2f
            for (index in 0 until SIGNAL_BAR_COUNT) {
                val heightFraction = SIGNAL_HEIGHT_FRACTIONS[index]
                val barHeight = size.height * heightFraction
                val left = index * (barWidth + gap)
                val top = size.height - barHeight
                val barColor = if (index < activeBars) activeColor else CallVisualTokens.SignalMutedBar
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(left, top),
                    size = Size(barWidth, barHeight),
                    cornerRadius = CornerRadius(radius, radius)
                )
            }
        }
    }
}

@Composable
internal fun formatCallDurationText(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val hours = safe / CallVisualTokens.SECONDS_PER_HOUR
    val mins = (safe % CallVisualTokens.SECONDS_PER_HOUR) / CallVisualTokens.SECONDS_PER_MINUTE
    val secs = safe % CallVisualTokens.SECONDS_PER_MINUTE
    return if (hours > 0L) {
        stringResource(
            R.string.call_duration_hours,
            hours.toString(),
            mins.toString().padStart(PAD_TWO, '0'),
            secs.toString().padStart(PAD_TWO, '0')
        )
    } else {
        stringResource(
            R.string.call_duration,
            mins.toString().padStart(PAD_TWO, '0'),
            secs.toString().padStart(PAD_TWO, '0')
        )
    }
}

private const val ROBOLECTRIC_FINGERPRINT = "robolectric"
private const val FULL_RADIANS = 6.2831855f
private const val DIAGONAL_X_FACTOR = 0.45f
private const val MID_STOP_RATIO = 0.45f
private const val ORB_PRIMARY_X = 0.30f
private const val ORB_PRIMARY_Y = 0.34f
private const val ORB_PRIMARY_RADIUS = 0.62f
private const val ORB_SECONDARY_X = 0.72f
private const val ORB_SECONDARY_Y = 0.68f
private const val ORB_SECONDARY_RADIUS = 0.56f
private const val ORB_DRIFT_SPAN = 0.06f
private const val PULSE_MAX_ALPHA = 0.34f
private const val BREATH_MIN_ALPHA = 0.10f
private const val BREATH_MAX_ALPHA = 0.24f
private const val PRIVACY_ICON_SHARE = 0.42f
private const val LINE_COMPACT = 1.2f
private const val SIGNAL_BAR_COUNT = 4
private const val FAIR_SIGNAL_BARS = 3
private const val MIN_BAR_WIDTH_PX = 1f
private const val PAD_TWO = 2
private val SIGNAL_HEIGHT_FRACTIONS = floatArrayOf(0.28f, 0.52f, 0.76f, 1.0f)
