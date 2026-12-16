// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.ramflux.designsystem.CoverAwareModalBottomSheet
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.feature.calls.impl.R

/** First-party windowless video surface view for Compose interop under the app-lock window policy. */
class CallVideoTextureView(context: Context) : TextureView(context)

@Immutable
private data class VideoTransformSpec(
    val videoWidth: Int,
    val videoHeight: Int,
    val rotationQuarterTurns: Int,
    val mirrorHorizontal: Boolean
)

/**
 * Hardware-backed video surface applying true center-crop aspect-fill, quarter-turn rotation, and
 * front-camera mirroring via [TextureView.setTransform].
 */
@Composable
internal fun CallVideoSurface(
    videoWidth: Int,
    videoHeight: Int,
    rotationQuarterTurns: Int,
    mirrorHorizontal: Boolean,
    onSurfaceChanged: (Surface?) -> Unit,
    modifier: Modifier = Modifier,
    defaultBufferWidth: Int = 0,
    defaultBufferHeight: Int = 0
) {
    val callback by rememberUpdatedState(onSurfaceChanged)
    val latestSpec by rememberUpdatedState(
        VideoTransformSpec(
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            rotationQuarterTurns = rotationQuarterTurns,
            mirrorHorizontal = mirrorHorizontal
        )
    )
    val holder = remember { arrayOfNulls<Surface>(1) }
    DisposableEffect(Unit) {
        onDispose {
            callback(null)
            holder[0]?.release()
            holder[0] = null
        }
    }
    AndroidView(
        factory = { context ->
            CallVideoTextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        if (defaultBufferWidth > 0 && defaultBufferHeight > 0) {
                            texture.setDefaultBufferSize(defaultBufferWidth, defaultBufferHeight)
                        }
                        holder[0]?.release()
                        val surface = Surface(texture)
                        holder[0] = surface
                        callback(surface)
                        applyVideoTransform(
                            textureView = this@apply,
                            viewWidth = width,
                            viewHeight = height,
                            videoWidth = latestSpec.videoWidth,
                            videoHeight = latestSpec.videoHeight,
                            rotationQuarterTurns = latestSpec.rotationQuarterTurns,
                            mirrorHorizontal = latestSpec.mirrorHorizontal
                        )
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                        applyVideoTransform(
                            textureView = this@apply,
                            viewWidth = width,
                            viewHeight = height,
                            videoWidth = latestSpec.videoWidth,
                            videoHeight = latestSpec.videoHeight,
                            rotationQuarterTurns = latestSpec.rotationQuarterTurns,
                            mirrorHorizontal = latestSpec.mirrorHorizontal
                        )
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        callback(null)
                        holder[0]?.release()
                        holder[0] = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            applyVideoTransform(
                textureView = view,
                viewWidth = view.width,
                viewHeight = view.height,
                videoWidth = latestSpec.videoWidth,
                videoHeight = latestSpec.videoHeight,
                rotationQuarterTurns = latestSpec.rotationQuarterTurns,
                mirrorHorizontal = latestSpec.mirrorHorizontal
            )
        },
        modifier = modifier
    )
}

internal enum class CallPipCorner { TOP_START, TOP_END, BOTTOM_START, BOTTOM_END }

/**
 * Draggable 4-corner-snapping local camera preview PiP respecting system status bar / cutout
 * insets and smoothly animating clear of the bottom video control capsule when the HUD appears.
 */
@Composable
internal fun BoxScope.DraggableLocalPip(
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    isTablet: Boolean,
    hudVisible: Boolean,
    localVideoSize: Pair<Int, Int>,
    mirrorHorizontal: Boolean,
    onLocalPreviewSurface: (Surface?) -> Unit,
    onFlipCamera: () -> Unit,
    onInteraction: () -> Unit
) {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val safeDrawing = WindowInsets.safeDrawing

    val pipWidthDp = if (isTablet) CallVisualTokens.PIP_TABLET_WIDTH_VALUE else CallVisualTokens.PIP_PHONE_WIDTH_VALUE
    val pipHeightDp = if (isTablet) CallVisualTokens.PIP_TABLET_HEIGHT_VALUE else CallVisualTokens.PIP_PHONE_HEIGHT_VALUE
    val pipWPx = with(density) { dpToken(pipWidthDp).toPx() }
    val pipHPx = with(density) { dpToken(pipHeightDp).toPx() }

    val safeTopPx = safeDrawing.getTop(density).toFloat()
    val safeBottomPx = safeDrawing.getBottom(density).toFloat()
    val safeLeftPx = safeDrawing.getLeft(density, layoutDirection).toFloat()
    val safeRightPx = safeDrawing.getRight(density, layoutDirection).toFloat()

    val marginPx = with(density) { dpToken(CallVisualTokens.PIP_MARGIN_VALUE).toPx() }
    val topBarClearancePx = with(density) {
        dpToken(CallVisualTokens.TOP_BAR_HEIGHT_VALUE + CallVisualTokens.PIP_TOP_HUD_GAP_VALUE).toPx()
    }
    val bottomCapsuleClearancePx = with(density) {
        dpToken(
            CallVisualTokens.VIDEO_CAPSULE_HEIGHT_VALUE +
                CallVisualTokens.VIDEO_CAPSULE_BOTTOM_MARGIN_VALUE +
                CallVisualTokens.PIP_BOTTOM_HUD_GAP_VALUE
        ).toPx()
    }

    val leftX = safeLeftPx + marginPx
    val rightX = (viewportWidthPx - safeRightPx - marginPx - pipWPx).coerceAtLeast(leftX)
    val startX = if (layoutDirection == LayoutDirection.Ltr) leftX else rightX
    val endX = if (layoutDirection == LayoutDirection.Ltr) rightX else leftX
    val topY = safeTopPx + if (hudVisible) topBarClearancePx else marginPx
    val bottomY = (viewportHeightPx - safeBottomPx - (if (hudVisible) bottomCapsuleClearancePx else marginPx) - pipHPx)
        .coerceAtLeast(topY)

    fun targetFor(corner: CallPipCorner): Offset = when (corner) {
        CallPipCorner.TOP_START -> Offset(startX, topY)
        CallPipCorner.TOP_END -> Offset(endX, topY)
        CallPipCorner.BOTTOM_START -> Offset(startX, bottomY)
        CallPipCorner.BOTTOM_END -> Offset(endX, bottomY)
    }

    var corner by remember { mutableStateOf(CallPipCorner.TOP_END) }
    var isDragging by remember { mutableStateOf(false) }
    var initialized by remember { mutableStateOf(false) }
    val offsetAnim = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val scope = rememberCoroutineScope()
    val currentHudCallback by rememberUpdatedState(onInteraction)

    val targetOffset = targetFor(corner)
    LaunchedEffect(targetOffset.x, targetOffset.y, isDragging, viewportWidthPx, viewportHeightPx) {
        if (viewportWidthPx <= 0f || viewportHeightPx <= 0f) return@LaunchedEffect
        if (!initialized) {
            offsetAnim.snapTo(targetOffset)
            initialized = true
        } else if (!isDragging) {
            offsetAnim.animateTo(
                targetValue = targetOffset,
                animationSpec = spring(
                    dampingRatio = CallVisualTokens.PIP_SPRING_DAMPING,
                    stiffness = CallVisualTokens.PIP_SPRING_STIFFNESS
                )
            )
        }
    }

    val pipShape = RoundedCornerShape(dpToken(CallVisualTokens.PIP_RADIUS_VALUE))
    val previewLabel = stringResource(R.string.call_pip_preview_label)
    val flipLabel = stringResource(R.string.call_switch_camera)
    val latestBounds by rememberUpdatedState(listOf(leftX, rightX, topY, bottomY, startX, endX))

    Box(
        Modifier
            .align(Alignment.TopStart)
            .offset { IntOffset(offsetAnim.value.x.roundToInt(), offsetAnim.value.y.roundToInt()) }
            .width(dpToken(pipWidthDp))
            .height(dpToken(pipHeightDp))
            .shadow(
                elevation = dpToken(CallVisualTokens.PIP_SHADOW_VALUE),
                shape = pipShape,
                ambientColor = CallVisualTokens.PipShadow,
                spotColor = CallVisualTokens.PipShadow
            )
            .clip(pipShape)
            .background(CallVisualTokens.VideoStageBase)
            .border(dpToken(CallVisualTokens.PIP_BORDER_VALUE), CallVisualTokens.PipBorder, pipShape)
            .semantics {
                contentDescription = previewLabel
                onClick(label = flipLabel) {
                    onInteraction()
                    onFlipCamera()
                    true
                }
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    onInteraction()
                    onFlipCamera()
                }
            )
            .pointerInput(Unit) {
                val velocityTracker = VelocityTracker()
                detectDragGestures(
                    onDragStart = {
                        isDragging = true
                        velocityTracker.resetTracking()
                        currentHudCallback()
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        val b = latestBounds
                        val nextX = (offsetAnim.value.x + dragAmount.x).coerceIn(b[0], b[1])
                        val nextY = (offsetAnim.value.y + dragAmount.y).coerceIn(b[2], b[3])
                        scope.launch { offsetAnim.snapTo(Offset(nextX, nextY)) }
                    },
                    onDragEnd = {
                        val b = latestBounds
                        val velocity = velocityTracker.calculateVelocity()
                        val projectedX = (offsetAnim.value.x + velocity.x * CallVisualTokens.PIP_VELOCITY_THROW_SEC)
                            .coerceIn(b[0], b[1])
                        val projectedY = (offsetAnim.value.y + velocity.y * CallVisualTokens.PIP_VELOCITY_THROW_SEC)
                            .coerceIn(b[2], b[3])
                        val projected = Offset(projectedX, projectedY)
                        val corners = listOf(
                            CallPipCorner.TOP_START to Offset(b[4], b[2]),
                            CallPipCorner.TOP_END to Offset(b[5], b[2]),
                            CallPipCorner.BOTTOM_START to Offset(b[4], b[3]),
                            CallPipCorner.BOTTOM_END to Offset(b[5], b[3])
                        )
                        val nearest = corners.minBy { (_, pt) ->
                            val dx = projected.x - pt.x
                            val dy = projected.y - pt.y
                            dx * dx + dy * dy
                        }
                        corner = nearest.first
                        isDragging = false
                        currentHudCallback()
                        scope.launch {
                            offsetAnim.animateTo(
                                targetValue = nearest.second,
                                animationSpec = spring(
                                    dampingRatio = CallVisualTokens.PIP_SPRING_DAMPING,
                                    stiffness = CallVisualTokens.PIP_SPRING_STIFFNESS
                                )
                            )
                        }
                    },
                    onDragCancel = {
                        isDragging = false
                        currentHudCallback()
                    }
                )
            }
            .testTag("call-local-pip")
    ) {
        CallVideoSurface(
            videoWidth = localVideoSize.first,
            videoHeight = localVideoSize.second,
            rotationQuarterTurns = 0,
            mirrorHorizontal = mirrorHorizontal,
            onSurfaceChanged = onLocalPreviewSurface,
            modifier = Modifier.fillMaxSize(),
            defaultBufferWidth = CallVideoController.VIDEO_WIDTH,
            defaultBufferHeight = CallVideoController.VIDEO_HEIGHT
        )
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(dpToken(CallVisualTokens.PIP_FLIP_BADGE_MARGIN_VALUE))
                .size(dpToken(CallVisualTokens.PIP_FLIP_BADGE_VALUE))
                .clip(CircleShape)
                .background(CallVisualTokens.VideoCapsuleFill),
            contentAlignment = Alignment.Center
        ) {
            KitIcon("refresh-cw", CallVisualTokens.PIP_FLIP_BADGE_ICON_VALUE, Color.White)
        }
    }
}

/** Dark app-lock-gated audio output picker sheet listing Earpiece, Speaker, and connected external devices. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CallAudioRouteSheet(
    routes: List<CallAudioDeviceOption>,
    activeRoute: CallAudioDeviceOption?,
    speakerFallback: Boolean,
    onSelect: (CallAudioDeviceOption) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    CoverAwareModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = CallVisualTokens.DarkSheetSurface,
        dragHandle = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = dpToken(SHEET_HANDLE_TOP_DP)),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .width(dpToken(SHEET_HANDLE_W_DP))
                        .height(dpToken(SHEET_HANDLE_H_DP))
                        .clip(CircleShape)
                        .background(CallVisualTokens.GlassPressedFill)
                )
            }
        }
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(
                    start = dpToken(CallVisualTokens.ROUTE_SHEET_PAD_H_VALUE),
                    end = dpToken(CallVisualTokens.ROUTE_SHEET_PAD_H_VALUE),
                    top = dpToken(CallVisualTokens.ROUTE_SHEET_GAP_VALUE),
                    bottom = dpToken(CallVisualTokens.ROUTE_SHEET_PAD_BOTTOM_VALUE)
                )
                .testTag("call-audio-route-sheet"),
            verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.ROUTE_SHEET_GAP_VALUE))
        ) {
            KitText(
                stringResource(R.string.call_audio_route_title),
                style = kitStyle(
                    CallVisualTokens.VIDEO_HEADER_NAME_SP_VALUE,
                    FontWeight.SemiBold,
                    Color.White,
                    ROUTE_LINE_HEIGHT
                )
            )
            routes.forEach { option ->
                val isSelected = if (activeRoute != null) {
                    option.kind == activeRoute.kind && option.id == activeRoute.id
                } else if (speakerFallback) {
                    option.kind == CallAudioDeviceKind.SPEAKER
                } else {
                    option.kind == CallAudioDeviceKind.EARPIECE
                }
                val label = audioRouteOptionLabel(option)
                val rowShape = RoundedCornerShape(dpToken(CallVisualTokens.ROUTE_SHEET_RADIUS_VALUE))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = dpToken(CallVisualTokens.ROUTE_SHEET_ROW_HEIGHT_VALUE))
                        .clip(rowShape)
                        .background(if (isSelected) CallVisualTokens.GlassIdleFill else CallVisualTokens.GlassDisabledFill)
                        .semantics { selected = isSelected }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(bounded = true, color = Color.White),
                            role = Role.Button,
                            onClick = { onSelect(option) }
                        )
                        .padding(horizontal = dpToken(CallVisualTokens.ROUTE_SHEET_PAD_H_VALUE))
                        .testTag("call-route-" + option.kind.name.lowercase()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.ROUTE_SHEET_GAP_VALUE))
                ) {
                    CallAudioRouteGlyph(option.kind, Color.White, CallVisualTokens.ROUTE_SHEET_ICON_VALUE)
                    KitText(
                        label,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = kitStyle(
                            CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                            if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            Color.White,
                            ROUTE_LINE_HEIGHT
                        )
                    )
                    if (isSelected) {
                        KitIcon("check", CallVisualTokens.MINIMIZE_ICON_VALUE, CallVisualTokens.AcceptEmerald)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CallAudioRouteGlyph(kind: CallAudioDeviceKind, tint: Color, sizeDp: Float) {
    when (kind) {
        CallAudioDeviceKind.BLUETOOTH -> Icon(
            imageVector = Icons.Rounded.BluetoothAudio,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(dpToken(sizeDp))
        )
        CallAudioDeviceKind.WIRED_HEADSET -> Icon(
            imageVector = Icons.Rounded.Headset,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(dpToken(sizeDp))
        )
        CallAudioDeviceKind.EARPIECE -> KitIcon("phone", sizeDp, tint)
        CallAudioDeviceKind.SPEAKER -> KitIcon("volume-2", sizeDp, tint)
    }
}

@Composable
internal fun audioRouteOptionLabel(option: CallAudioDeviceOption): String {
    val defaultName = when (option.kind) {
        CallAudioDeviceKind.EARPIECE -> stringResource(R.string.call_route_earpiece)
        CallAudioDeviceKind.SPEAKER -> stringResource(R.string.call_route_speaker)
        CallAudioDeviceKind.BLUETOOTH -> stringResource(R.string.call_route_bluetooth)
        CallAudioDeviceKind.WIRED_HEADSET -> stringResource(R.string.call_route_headphones)
    }
    return option.name.takeIf {
        it.isNotBlank() && (option.kind == CallAudioDeviceKind.BLUETOOTH || option.kind == CallAudioDeviceKind.WIRED_HEADSET)
    } ?: defaultName
}

private const val SHEET_HANDLE_TOP_DP = 10f
private const val SHEET_HANDLE_W_DP = 36f
private const val SHEET_HANDLE_H_DP = 4f
private const val ROUTE_LINE_HEIGHT = 1.3f
