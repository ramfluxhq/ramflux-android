// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.graphics.Matrix
import android.view.TextureView
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
internal data class CallAmbientPalette(
    val topStart: Color,
    val midAccent: Color,
    val bottomEnd: Color,
    val orbPrimary: Color,
    val orbSecondary: Color
) {
    override fun toString() = "CallAmbientPalette(<redacted>)"
}

/**
 * Local dark-canvas color, gradient, glass, and geometry tokens for the Telegram-grade 1:1 call UI.
 * Kept local to `:feature:calls:impl` so SHA-pinned design-system `RFTokens.kt` stays untouched.
 */
internal object CallVisualTokens {
    // Ringing (Indigo midnight)
    private val RingingTop = Color(red = 0.0549f, green = 0.0863f, blue = 0.1608f, alpha = 1f)
    private val RingingMid = Color(red = 0.1098f, green = 0.1451f, blue = 0.2784f, alpha = 1f)
    private val RingingBottom = Color(red = 0.0431f, green = 0.0745f, blue = 0.1255f, alpha = 1f)
    private val RingingOrbPrimary = Color(red = 0.1647f, green = 0.2314f, blue = 0.4784f, alpha = 0.28f)
    private val RingingOrbSecondary = Color(red = 0.1176f, green = 0.1804f, blue = 0.3922f, alpha = 0.20f)

    // Connecting / Key Exchange (Teal cyan)
    private val ConnectingTop = Color(red = 0.0431f, green = 0.1020f, blue = 0.1333f, alpha = 1f)
    private val ConnectingMid = Color(red = 0.0745f, green = 0.2275f, blue = 0.2745f, alpha = 1f)
    private val ConnectingBottom = Color(red = 0.0314f, green = 0.0706f, blue = 0.0941f, alpha = 1f)
    private val ConnectingOrbPrimary = Color(red = 0.1176f, green = 0.4196f, blue = 0.4824f, alpha = 0.28f)
    private val ConnectingOrbSecondary = Color(red = 0.0863f, green = 0.3137f, blue = 0.3765f, alpha = 0.20f)

    // Active Voice (Emerald clarity)
    private val ActiveTop = Color(red = 0.0392f, green = 0.0941f, blue = 0.0863f, alpha = 1f)
    private val ActiveMid = Color(red = 0.0706f, green = 0.2078f, blue = 0.1686f, alpha = 1f)
    private val ActiveBottom = Color(red = 0.0275f, green = 0.0667f, blue = 0.0588f, alpha = 1f)
    private val ActiveOrbPrimary = Color(red = 0.1059f, green = 0.4196f, blue = 0.3098f, alpha = 0.30f)
    private val ActiveOrbSecondary = Color(red = 0.0784f, green = 0.3255f, blue = 0.2392f, alpha = 0.22f)

    // Reconnecting / Offline / Failed (Warm amber caution)
    private val ReconnectingTop = Color(red = 0.1098f, green = 0.0824f, blue = 0.0627f, alpha = 1f)
    private val ReconnectingMid = Color(red = 0.2275f, green = 0.1412f, blue = 0.0863f, alpha = 1f)
    private val ReconnectingBottom = Color(red = 0.0667f, green = 0.0510f, blue = 0.0431f, alpha = 1f)
    private val ReconnectingOrbPrimary = Color(red = 0.6980f, green = 0.3686f, blue = 0.0353f, alpha = 0.24f)
    private val ReconnectingOrbSecondary = Color(red = 0.5020f, green = 0.2549f, blue = 0.0353f, alpha = 0.18f)

    // Ended (Charcoal resolution)
    private val EndedTop = Color(red = 0.0706f, green = 0.0784f, blue = 0.1020f, alpha = 1f)
    private val EndedMid = Color(red = 0.1098f, green = 0.1255f, blue = 0.1608f, alpha = 1f)
    private val EndedBottom = Color(red = 0.0353f, green = 0.0431f, blue = 0.0549f, alpha = 1f)
    private val EndedOrbPrimary = Color(red = 0.1490f, green = 0.1686f, blue = 0.2118f, alpha = 0.22f)
    private val EndedOrbSecondary = Color(red = 0.1098f, green = 0.1255f, blue = 0.1608f, alpha = 0.16f)

    val RingingPalette = CallAmbientPalette(RingingTop, RingingMid, RingingBottom, RingingOrbPrimary, RingingOrbSecondary)
    val ConnectingPalette = CallAmbientPalette(ConnectingTop, ConnectingMid, ConnectingBottom, ConnectingOrbPrimary, ConnectingOrbSecondary)
    val ActivePalette = CallAmbientPalette(ActiveTop, ActiveMid, ActiveBottom, ActiveOrbPrimary, ActiveOrbSecondary)
    val ReconnectingPalette = CallAmbientPalette(
        ReconnectingTop,
        ReconnectingMid,
        ReconnectingBottom,
        ReconnectingOrbPrimary,
        ReconnectingOrbSecondary
    )
    val EndedPalette = CallAmbientPalette(EndedTop, EndedMid, EndedBottom, EndedOrbPrimary, EndedOrbSecondary)

    // Semantic Call Surface & Glass Tokens
    val VideoStageBase = Color(red = 0.0392f, green = 0.0431f, blue = 0.0549f, alpha = 1f)
    val GlassIdleFill = Color.White.copy(alpha = 0.16f)
    val GlassIdleBorder = Color.White.copy(alpha = 0.14f)
    val GlassPressedFill = Color.White.copy(alpha = 0.26f)
    val GlassSubtleFill = Color.White.copy(alpha = 0.12f)
    val GlassPillFill = Color.White.copy(alpha = 0.10f)
    val GlassActiveFill = Color.White
    val GlassActiveInk = Color(red = 0.0588f, green = 0.0667f, blue = 0.0824f, alpha = 1f)
    val GlassDisabledFill = Color.White.copy(alpha = 0.08f)
    val GlassDisabledInk = Color.White.copy(alpha = 0.36f)
    val VideoCapsuleFill = Color(red = 0.0588f, green = 0.0667f, blue = 0.0863f, alpha = 0.78f)
    val VideoCapsuleBorder = Color.White.copy(alpha = 0.15f)
    val VideoTopScrimStart = Color.Black.copy(alpha = 0.58f)
    val VideoBottomScrimEnd = Color.Black.copy(alpha = 0.68f)
    val DestructiveRed = Color(red = 0.8980f, green = 0.2235f, blue = 0.2078f, alpha = 1f)
    val DestructiveRedPressed = Color(red = 0.7765f, green = 0.1569f, blue = 0.1569f, alpha = 1f)
    val AcceptEmerald = Color(red = 0.1333f, green = 0.7098f, blue = 0.3765f, alpha = 1f)
    val AcceptEmeraldPressed = Color(red = 0.1059f, green = 0.5961f, blue = 0.3098f, alpha = 1f)
    val ReturnBarTop = Color(red = 0.0941f, green = 0.5216f, blue = 0.3412f, alpha = 1f)
    val ReturnBarBottom = Color(red = 0.0784f, green = 0.4314f, blue = 0.2784f, alpha = 1f)
    val ReturnBarMutedInk = Color(red = 0.0863f, green = 0.4745f, blue = 0.3098f, alpha = 1f)
    val SignalGoodInk = Color.White.copy(alpha = 0.88f)
    val SignalFairInk = Color(red = 0.9608f, green = 0.6902f, blue = 0.2549f, alpha = 1f)
    val SignalMutedBar = Color.White.copy(alpha = 0.24f)
    val DarkSheetSurface = Color(red = 0.0863f, green = 0.1020f, blue = 0.1333f, alpha = 1f)
    val NoticeBannerFill = Color(red = 0.6980f, green = 0.3686f, blue = 0.0353f, alpha = 0.24f)
    val NoticeBannerBorder = Color(red = 1f, green = 0.7451f, blue = 0.3608f, alpha = 0.40f)
    val AvatarRing = Color.White.copy(alpha = 0.20f)
    val HaloStatic = Color.White.copy(alpha = 0.18f)
    val PipBorder = Color.White.copy(alpha = 0.22f)
    val PipShadow = Color.Black.copy(alpha = 0.45f)
    val WhiteInkHigh = Color.White.copy(alpha = 0.92f)
    val WhiteInkMedium = Color.White.copy(alpha = 0.88f)
    val WhiteInkCaption = Color.White.copy(alpha = 0.84f)
    val WhiteInkSubtle = Color.White.copy(alpha = 0.78f)
    val WhiteInkDimmed = Color.White.copy(alpha = 0.56f)

    // Numeric Constants (strictly avoiding literal *.dp / *.sp in Kotlin)
    const val TOP_BAR_HEIGHT_VALUE = 52f
    const val TOP_BAR_PAD_H_VALUE = 16f
    const val HIT_MIN_VALUE = 48f
    const val MINIMIZE_CIRCLE_VALUE = 40f
    const val MINIMIZE_ICON_VALUE = 20f
    const val E2EE_PAD_H_VALUE = 10f
    const val E2EE_PAD_V_VALUE = 5f
    const val E2EE_ICON_VALUE = 12f
    const val E2EE_GAP_VALUE = 5f
    const val E2EE_TEXT_SP_VALUE = 12f
    const val SIGNAL_WIDTH_VALUE = 18f
    const val SIGNAL_HEIGHT_VALUE = 14f
    const val SIGNAL_BAR_GAP_VALUE = 2f
    const val SIGNAL_WIFI_OFF_VALUE = 14f

    const val COMPACT_HEIGHT_THRESHOLD_VALUE = 680f
    const val TABLET_WIDTH_THRESHOLD_VALUE = 600f
    const val HERO_AVATAR_VALUE = 132f
    const val HERO_AVATAR_COMPACT_VALUE = 104f
    const val HERO_VIDEO_OFF_AVATAR_VALUE = 120f
    const val AVATAR_RING_WIDTH_VALUE = 2f
    const val PULSE_RING_MAX_SCALE = 1.48f
    const val BREATH_RING_MAX_SCALE = 1.16f
    const val HALO_STATIC_SCALE = 1.18f

    const val PEER_NAME_SP_VALUE = 28f
    const val PEER_NAME_LINE_HEIGHT = 1.2f
    const val VIDEO_HEADER_NAME_SP_VALUE = 20f
    const val VIDEO_HEADER_TIMER_SP_VALUE = 14f
    const val STAGE_SUBTITLE_SP_VALUE = 15f
    const val STAGE_SUBTITLE_LINE_HEIGHT = 1.33f
    const val TIMER_MIN_HEIGHT_VALUE = 22f
    const val HERO_BADGE_TEXT_SP_VALUE = 13f
    const val HERO_BADGE_PAD_H_VALUE = 12f
    const val HERO_BADGE_PAD_V_VALUE = 5f
    const val HERO_BADGE_ICON_VALUE = 14f
    const val HERO_BADGE_GAP_VALUE = 6f

    const val VOICE_BUTTON_CIRCLE_VALUE = 60f
    const val VOICE_BUTTON_ICON_VALUE = 24f
    const val VOICE_BUTTON_CAPTION_SP_VALUE = 12f
    const val VOICE_BUTTON_GAP_VALUE = 8f
    const val VOICE_CAPTION_PAD_H_VALUE = 2f
    const val VOICE_DOCK_PAD_BOTTOM_VALUE = 24f
    const val VOICE_DOCK_PAD_H_VALUE = 16f

    const val INCOMING_BUTTON_CIRCLE_VALUE = 68f
    const val INCOMING_BUTTON_ICON_VALUE = 28f
    const val INCOMING_BUTTON_SPACING_VALUE = 64f
    const val INCOMING_AUDIO_ONLY_HEIGHT_VALUE = 40f
    const val INCOMING_AUDIO_ONLY_RADIUS_VALUE = 20f
    const val INCOMING_AUDIO_ONLY_PAD_H_VALUE = 16f
    const val INCOMING_DOCK_GAP_VALUE = 20f
    const val INCOMING_DOCK_PAD_BOTTOM_VALUE = 28f

    const val VIDEO_CAPSULE_HEIGHT_VALUE = 68f
    const val VIDEO_CAPSULE_RADIUS_VALUE = 34f
    const val VIDEO_CAPSULE_PAD_H_VALUE = 14f
    const val VIDEO_CAPSULE_GAP_VALUE = 10f
    const val VIDEO_CAPSULE_BUTTON_VALUE = 48f
    const val VIDEO_CAPSULE_ICON_VALUE = 22f
    const val VIDEO_CAPSULE_BORDER_VALUE = 1f
    const val VIDEO_CAPSULE_BOTTOM_MARGIN_VALUE = 16f
    const val VIDEO_CAPSULE_MAX_WIDTH_VALUE = 420f
    const val VIDEO_TOP_SCRIM_HEIGHT_VALUE = 140f
    const val VIDEO_BOTTOM_SCRIM_HEIGHT_VALUE = 180f
    const val VIDEO_HEADER_PIP_GUARD_VALUE = 124f

    const val PIP_PHONE_WIDTH_VALUE = 104f
    const val PIP_PHONE_HEIGHT_VALUE = 148f
    const val PIP_TABLET_WIDTH_VALUE = 132f
    const val PIP_TABLET_HEIGHT_VALUE = 184f
    const val PIP_RADIUS_VALUE = 18f
    const val PIP_BORDER_VALUE = 1f
    const val PIP_MARGIN_VALUE = 16f
    const val PIP_TOP_HUD_GAP_VALUE = 12f
    const val PIP_BOTTOM_HUD_GAP_VALUE = 12f
    const val PIP_SHADOW_VALUE = 12f
    const val PIP_FLIP_BADGE_VALUE = 24f
    const val PIP_FLIP_BADGE_ICON_VALUE = 13f
    const val PIP_FLIP_BADGE_MARGIN_VALUE = 6f

    const val NOTICE_RADIUS_VALUE = 16f
    const val NOTICE_PAD_H_VALUE = 14f
    const val NOTICE_PAD_V_VALUE = 10f
    const val NOTICE_GAP_VALUE = 10f
    const val NOTICE_ICON_VALUE = 18f
    const val NOTICE_MAX_WIDTH_VALUE = 400f
    const val ACTION_PILL_HEIGHT_VALUE = 48f
    const val ACTION_PILL_RADIUS_VALUE = 24f
    const val ACTION_PILL_PAD_H_VALUE = 20f

    const val RETURN_BAR_HEIGHT_VALUE = 40f
    const val RETURN_BAR_PAD_H_VALUE = 14f
    const val RETURN_BAR_PAD_V_VALUE = 4f
    const val RETURN_BAR_GAP_VALUE = 10f
    const val RETURN_BAR_DOT_VALUE = 8f
    const val RETURN_BAR_ICON_VALUE = 16f
    const val RETURN_BAR_ACTION_SIZE_VALUE = 30f
    const val RETURN_BAR_ACTION_ICON_VALUE = 15f
    const val RETURN_BAR_TEXT_SP_VALUE = 14f

    const val ROUTE_SHEET_ICON_VALUE = 22f
    const val ROUTE_SHEET_ROW_HEIGHT_VALUE = 52f
    const val ROUTE_SHEET_PAD_H_VALUE = 16f
    const val ROUTE_SHEET_PAD_BOTTOM_VALUE = 28f
    const val ROUTE_SHEET_GAP_VALUE = 12f
    const val ROUTE_SHEET_RADIUS_VALUE = 14f

    const val HAIRLINE_VALUE = 1f
    const val HERO_GAP_VALUE = 12f
    const val HERO_WEIGHT_TOP = 0.78f
    const val HERO_WEIGHT_BOTTOM = 1f
    const val BLUR_RADIUS_VALUE = 24f
    const val FULL_ALPHA = 1f
    const val DISABLED_DOCK_ALPHA = 0.36f
    const val TABULAR_NUMS_FEATURE = "tnum"

    const val BACKDROP_FADE_MS = 450
    const val HUD_ANIM_MS = 260
    const val HUD_AUTO_HIDE_MS = 3_500L
    const val ENDED_HOLD_MS = 1_200L
    const val ORB_DRIFT_MS = 9_000
    const val PULSE_CYCLE_MS = 2_200
    const val PULSE_STAGGER_MS = 900
    const val BREATH_CYCLE_MS = 2_600
    const val PIP_SPRING_DAMPING = 0.82f
    const val PIP_SPRING_STIFFNESS = 420f
    const val PIP_VELOCITY_THROW_SEC = 0.12f

    const val SECONDS_PER_MINUTE = 60L
    const val SECONDS_PER_HOUR = 3_600L

    fun paletteFor(stage: CallStage): CallAmbientPalette = when (stage) {
        CallStage.PERMISSION, CallStage.STARTING, CallStage.OUTGOING, CallStage.INCOMING -> RingingPalette
        CallStage.CONNECTING -> ConnectingPalette
        CallStage.IN_CALL -> ActivePalette
        CallStage.CONNECTION_LOST, CallStage.OFFLINE, CallStage.FAILED -> ReconnectingPalette
        CallStage.ENDED -> EndedPalette
    }
}

/** Pure aspect-fill + rotation + optional horizontal-mirror transform for a [TextureView]. */
fun computeVideoTransformMatrix(
    viewWidth: Float,
    viewHeight: Float,
    videoWidth: Int,
    videoHeight: Int,
    rotationQuarterTurns: Int,
    mirrorHorizontal: Boolean
): Matrix {
    val matrix = Matrix()
    if (viewWidth <= 0f || viewHeight <= 0f || videoWidth <= 0 || videoHeight <= 0) {
        return matrix
    }
    val turns = rotationQuarterTurns and 3
    val effWidth = if (turns % 2 == 1) videoHeight.toFloat() else videoWidth.toFloat()
    val effHeight = if (turns % 2 == 1) videoWidth.toFloat() else videoHeight.toFloat()
    val fillScale = maxOf(viewWidth / effWidth, viewHeight / effHeight)
    val centerX = viewWidth / 2f
    val centerY = viewHeight / 2f

    // 1. Undo TextureView's default buffer-to-view stretch around the center.
    matrix.setScale(videoWidth / viewWidth, videoHeight / viewHeight, centerX, centerY)
    // 2. Apply quarter-turn frame rotation in display coordinates.
    if (turns != 0) {
        matrix.postRotate(turns * QUARTER_TURN_DEGREES, centerX, centerY)
    }
    // 3. Apply uniform center-crop aspect-fill scale and optional front-camera horizontal mirror.
    val scaleX = if (mirrorHorizontal) -fillScale else fillScale
    matrix.postScale(scaleX, fillScale, centerX, centerY)
    return matrix
}

internal fun applyVideoTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    rotationQuarterTurns: Int,
    mirrorHorizontal: Boolean
) {
    if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return
    val matrix = computeVideoTransformMatrix(
        viewWidth = viewWidth.toFloat(),
        viewHeight = viewHeight.toFloat(),
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        rotationQuarterTurns = rotationQuarterTurns,
        mirrorHorizontal = mirrorHorizontal
    )
    textureView.setTransform(matrix)
}

internal fun dpToken(value: Float) = value.dp
internal fun spToken(value: Float) = value.sp

private const val QUARTER_TURN_DEGREES = 90f
