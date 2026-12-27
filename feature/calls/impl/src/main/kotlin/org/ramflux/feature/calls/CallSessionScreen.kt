// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.Manifest
import android.content.pm.PackageManager
import android.view.Surface
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.RamfluxTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.render
import org.ramflux.feature.calls.impl.R

/**
 * The full-screen 1:1 voice and video call destination. [onMicrophonePermission] and
 * [onCameraPermission] open the permissions feature's microphone/camera flows.
 */
@Composable
fun CallSessionNavigation(
    accountId: String,
    conversationId: String?,
    callId: String?,
    onClose: () -> Unit,
    onMicrophonePermission: () -> Unit,
    modifier: Modifier = Modifier,
    video: Boolean = false,
    onCameraPermission: (() -> Unit)? = null,
    vm: CallSessionViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val close by rememberUpdatedState(onClose)
    val micPermission by rememberUpdatedState(onMicrophonePermission)
    val camPermission by rememberUpdatedState(onCameraPermission)
    val context = LocalContext.current
    val appLockCovered = LocalAppLockCovered.current
    fun micGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    fun camGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    LaunchedEffect(
        vm,
        accountId,
        conversationId,
        callId,
        video
    ) { vm.onAction(CallSessionAction.Load(accountId, conversationId, callId, micGranted(), camGranted(), video)) }
    // Coming back from the permission flow re-reads both grants.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        vm.onAction(CallSessionAction.Load(accountId, conversationId, callId, micGranted(), camGranted(), video))
    }
    // Immediately release local camera and hardware encoder when moving to the background (audio stays live).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        vm.onAction(CallSessionAction.AppLocked)
    }
    // Immediately release local camera and hardware encoder when the app-lock cover rises.
    LaunchedEffect(appLockCovered) {
        if (appLockCovered) vm.onAction(CallSessionAction.AppLocked)
    }
    LaunchedEffect(vm) {
        vm.events.collect {
            when (it) {
                CallSessionEvent.Permission -> micPermission()
                CallSessionEvent.CameraPermission -> camPermission?.invoke()
                CallSessionEvent.Close -> close()
            }
        }
    }
    val activeCall = state.stage in ACTIVE_CALL_STAGES
    val window = LocalActivity.current?.window
    DisposableEffect(window, activeCall) {
        if (activeCall) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    CallEndedAutoCloseEffect(
        active = state.stage == CallStage.ENDED && state.problem == null,
        onDismiss = { vm.onAction(CallSessionAction.Close) }
    )
    BackHandler {
        when (state.stage) {
            in MINIMIZABLE_CALL_STAGES -> vm.onAction(CallSessionAction.Minimize)
            CallStage.INCOMING -> close()
            else -> vm.onAction(CallSessionAction.Close)
        }
    }
    CallSessionScreen(
        state = state,
        onAction = vm::onAction,
        modifier = modifier,
        onRemoteSurface = vm::bindRemoteVideoSurface,
        onLocalPreviewSurface = vm::bindLocalPreviewSurface
    )
}

@Composable
fun CallSessionScreen(
    state: CallSessionState,
    onAction: (CallSessionAction) -> Unit,
    modifier: Modifier = Modifier,
    onRemoteSurface: (Surface?) -> Unit = {},
    onLocalPreviewSurface: (Surface?) -> Unit = {}
) {
    RamfluxTheme(dark = true) {
        val showRemoteVideo = state.stage == CallStage.IN_CALL &&
            state.videoNegotiated &&
            state.peerVideoEnabled &&
            !state.mediaUnavailable
        val showLocalPip = state.stage == CallStage.IN_CALL &&
            state.localVideoEnabled &&
            !state.mediaUnavailable
        val isVideoStage = showRemoteVideo || showLocalPip
        val durationText = state.elapsedSeconds?.takeIf { state.stage == CallStage.IN_CALL }?.let { seconds ->
            formatCallDurationText(seconds)
        }

        var hudVisible by remember { mutableStateOf(true) }
        var hudInteractionNonce by remember { mutableIntStateOf(0) }
        var showRouteSheet by remember { mutableStateOf(false) }

        LaunchedEffect(isVideoStage) {
            hudVisible = true
            if (isVideoStage) hudInteractionNonce++
        }
        LaunchedEffect(state.stage) {
            if (state.stage != CallStage.IN_CALL) {
                showRouteSheet = false
            }
        }
        CallVideoHudAutoHideEffect(
            active = isVideoStage &&
                hudVisible &&
                !state.cameraPermissionDenied &&
                state.problem == null &&
                !showRouteSheet,
            interactionNonce = hudInteractionNonce,
            onAutoHide = { hudVisible = false }
        )

        fun touchHud() {
            hudVisible = true
            hudInteractionNonce++
        }

        val hasExternalRoute = state.availableAudioRoutes.any {
            it.kind == CallAudioDeviceKind.BLUETOOTH || it.kind == CallAudioDeviceKind.WIRED_HEADSET
        }
        fun onSpeakerControlClick() {
            if (isVideoStage) touchHud()
            if (hasExternalRoute) {
                showRouteSheet = true
            } else {
                onAction(CallSessionAction.ToggleSpeaker)
            }
        }

        BoxWithConstraints(
            modifier
                .fillMaxSize()
                .background(CallVisualTokens.VideoStageBase)
                .testTag("call-session")
        ) {
            val viewportWidthPx = constraints.maxWidth.toFloat()
            val viewportHeightPx = constraints.maxHeight.toFloat()
            val compactHeight = maxHeight < dpToken(CallVisualTokens.COMPACT_HEIGHT_THRESHOLD_VALUE)
            val isTablet = maxWidth >= dpToken(CallVisualTokens.TABLET_WIDTH_THRESHOLD_VALUE)
            val avatarSizeDp = if (compactHeight) {
                CallVisualTokens.HERO_AVATAR_COMPACT_VALUE
            } else {
                CallVisualTokens.HERO_AVATAR_VALUE
            }

            // Layer 1: Dark ambient canvas or full-bleed remote video
            CallAmbientBackdrop(stage = state.stage)
            if (showRemoteVideo) {
                CallVideoSurface(
                    videoWidth = state.remoteVideoSize.first,
                    videoHeight = state.remoteVideoSize.second,
                    rotationQuarterTurns = state.remoteRotation,
                    mirrorHorizontal = false,
                    onSurfaceChanged = onRemoteSurface,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("call-remote-video")
                )
            } else if (isVideoStage) {
                RemoteCameraOffStage(peer = state.peer, avatarPath = state.avatarPath)
            }

            // Layer 2: Tap-to-toggle auto-hiding HUD when in video mode
            if (isVideoStage) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                hudVisible = !hudVisible
                                hudInteractionNonce++
                            }
                        )
                )
            }

            // Layer 3: Edge readability scrims during active video when HUD is visible
            AnimatedVisibility(
                visible = isVideoStage && hudVisible,
                enter = fadeIn(tween(CallVisualTokens.HUD_ANIM_MS)),
                exit = fadeOut(tween(CallVisualTokens.HUD_ANIM_MS))
            ) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(dpToken(CallVisualTokens.VIDEO_TOP_SCRIM_HEIGHT_VALUE))
                            .background(
                                Brush.verticalGradient(
                                    listOf(CallVisualTokens.VideoTopScrimStart, Color.Transparent)
                                )
                            )
                    )
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(dpToken(CallVisualTokens.VIDEO_BOTTOM_SCRIM_HEIGHT_VALUE))
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, CallVisualTokens.VideoBottomScrimEnd)
                                )
                            )
                    )
                }
            }

            // Layer 4: Voice / Ringing / Connecting / Ended hero + bottom dock
            if (!isVideoStage) {
                Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(Modifier.height(dpToken(CallVisualTokens.TOP_BAR_HEIGHT_VALUE)))
                    Spacer(Modifier.weight(CallVisualTokens.HERO_WEIGHT_TOP))
                    CallHeroSection(
                        state = state,
                        avatarSizeDp = avatarSizeDp,
                        durationText = durationText
                    )
                    CallNoticesSection(state = state, onAction = onAction)
                    Spacer(Modifier.weight(CallVisualTokens.HERO_WEIGHT_BOTTOM))
                    VoiceAndStageControls(
                        state = state,
                        onAction = onAction,
                        onSpeakerClick = ::onSpeakerControlClick
                    )
                }
            }

            // Layer 5: Top Chrome Bar + Video Header
            AnimatedVisibility(
                visible = !isVideoStage || hudVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn(tween(CallVisualTokens.HUD_ANIM_MS)) +
                    slideInVertically(tween(CallVisualTokens.HUD_ANIM_MS)) { -it / SLIDE_FRACTION },
                exit = fadeOut(tween(CallVisualTokens.HUD_ANIM_MS)) +
                    slideOutVertically(tween(CallVisualTokens.HUD_ANIM_MS)) { -it / SLIDE_FRACTION }
            ) {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CallTopChromeBar(
                        showMinimize = state.stage in MINIMIZABLE_CALL_STAGES,
                        quality = state.signalQuality,
                        stage = state.stage,
                        onMinimize = { onAction(CallSessionAction.Minimize) }
                    )
                    if (isVideoStage) {
                        val headerPadH = if (showLocalPip && !isTablet) {
                            CallVisualTokens.VIDEO_HEADER_PIP_GUARD_VALUE
                        } else {
                            CallVisualTokens.TOP_BAR_PAD_H_VALUE
                        }
                        Column(
                            Modifier
                                .padding(horizontal = dpToken(headerPadH))
                                .testTag("call-video-header"),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (state.peer.isNotBlank()) {
                                UntrustedText(
                                    state.peer,
                                    kind = UntrustedKind.Name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = kitStyle(
                                        CallVisualTokens.VIDEO_HEADER_NAME_SP_VALUE,
                                        FontWeight.SemiBold,
                                        Color.White,
                                        CallVisualTokens.PEER_NAME_LINE_HEIGHT
                                    ).copy(textAlign = TextAlign.Center)
                                )
                            }
                            KitText(
                                durationText ?: stringResource(stageText(state.stage)),
                                modifier = Modifier.testTag("call-timer"),
                                style = kitStyle(
                                    CallVisualTokens.VIDEO_HEADER_TIMER_SP_VALUE,
                                    FontWeight.Medium,
                                    CallVisualTokens.WhiteInkMedium,
                                    CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                                ).copy(fontFeatureSettings = CallVisualTokens.TABULAR_NUMS_FEATURE)
                            )
                        }
                    }
                }
            }

            // Layer 6: Bottom Video Frosted Capsule + any actionable permission/problem banner
            if (isVideoStage) {
                AnimatedVisibility(
                    visible = hudVisible,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn(tween(CallVisualTokens.HUD_ANIM_MS)) +
                        slideInVertically(tween(CallVisualTokens.HUD_ANIM_MS)) { it / SLIDE_HALF },
                    exit = fadeOut(tween(CallVisualTokens.HUD_ANIM_MS)) +
                        slideOutVertically(tween(CallVisualTokens.HUD_ANIM_MS)) { it / SLIDE_HALF }
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(
                                start = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE),
                                end = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE),
                                bottom = dpToken(CallVisualTokens.VIDEO_CAPSULE_BOTTOM_MARGIN_VALUE)
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.HERO_GAP_VALUE))
                    ) {
                        CallNoticesSection(state = state, onAction = onAction)
                        CallVideoCapsule(
                            state = state,
                            onAction = { action ->
                                touchHud()
                                onAction(action)
                            },
                            onSpeakerClick = ::onSpeakerControlClick
                        )
                    }
                }
            }

            // Layer 7: Draggable 4-corner-snapping Local PiP (visible ONLY when local camera is active)
            if (showLocalPip) {
                DraggableLocalPip(
                    viewportWidthPx = viewportWidthPx,
                    viewportHeightPx = viewportHeightPx,
                    isTablet = isTablet,
                    hudVisible = hudVisible,
                    localVideoSize = state.localVideoSize,
                    mirrorHorizontal = state.localPreviewMirrored,
                    onLocalPreviewSurface = onLocalPreviewSurface,
                    onFlipCamera = { onAction(CallSessionAction.SwitchCamera) },
                    onInteraction = ::touchHud
                )
            }

            // Layer 8: App-lock-gated Dark Audio Route Picker Sheet
            if (showRouteSheet && state.availableAudioRoutes.isNotEmpty()) {
                CallAudioRouteSheet(
                    routes = state.availableAudioRoutes,
                    activeRoute = state.activeAudioRoute,
                    speakerFallback = state.speaker,
                    onSelect = { option ->
                        showRouteSheet = false
                        onAction(CallSessionAction.SelectAudioRoute(option))
                    },
                    onDismiss = { showRouteSheet = false }
                )
            }
        }
    }
}

@Composable
private fun RemoteCameraOffStage(peer: String, avatarPath: String?) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val initial = peer.trim().firstOrNull()?.uppercase().orEmpty()
        KitAvatar(
            label = initial,
            size = CallVisualTokens.HERO_VIDEO_OFF_AVATAR_VALUE,
            kind = KitAvatarKind.Person,
            imagePath = avatarPath,
            modifier = Modifier.border(
                dpToken(CallVisualTokens.AVATAR_RING_WIDTH_VALUE),
                CallVisualTokens.AvatarRing,
                CircleShape
            )
        )
        Spacer(Modifier.height(dpToken(CallVisualTokens.HERO_GAP_VALUE)))
        if (peer.isNotBlank()) {
            UntrustedText(
                peer,
                kind = UntrustedKind.Name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = kitStyle(
                    CallVisualTokens.PEER_NAME_SP_VALUE,
                    FontWeight.SemiBold,
                    Color.White,
                    CallVisualTokens.PEER_NAME_LINE_HEIGHT
                ).copy(textAlign = TextAlign.Center)
            )
            Spacer(Modifier.height(dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE)))
        }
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
            KitIcon("video-off", CallVisualTokens.HERO_BADGE_ICON_VALUE, CallVisualTokens.WhiteInkSubtle)
            KitText(
                stringResource(R.string.call_peer_camera_off),
                style = kitStyle(
                    CallVisualTokens.HERO_BADGE_TEXT_SP_VALUE,
                    FontWeight.Medium,
                    CallVisualTokens.WhiteInkSubtle,
                    CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                )
            )
        }
    }
}

@Composable
private fun CallHeroSection(state: CallSessionState, avatarSizeDp: Float, durationText: String?) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.HERO_GAP_VALUE))
    ) {
        val badgeInfo = when {
            state.stage == CallStage.INCOMING && (state.videoOffered || state.videoNegotiated) ->
                "video" to R.string.call_incoming_video_badge
            state.stage == CallStage.INCOMING ->
                "phone-incoming" to R.string.call_incoming_voice_badge
            !state.incoming && state.videoOffered && (state.stage == CallStage.OUTGOING || state.stage == CallStage.CONNECTING) ->
                "video" to R.string.call_outgoing_video_badge
            else -> null
        }
        if (badgeInfo != null) {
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
                KitIcon(badgeInfo.first, CallVisualTokens.HERO_BADGE_ICON_VALUE, CallVisualTokens.WhiteInkHigh)
                KitText(
                    stringResource(badgeInfo.second),
                    style = kitStyle(
                        CallVisualTokens.HERO_BADGE_TEXT_SP_VALUE,
                        FontWeight.SemiBold,
                        CallVisualTokens.WhiteInkHigh,
                        CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                    )
                )
            }
        }

        CallPulsingAvatarHero(
            peerName = state.peer,
            avatarPath = state.avatarPath,
            avatarSizeDp = avatarSizeDp,
            stage = state.stage
        )

        if (state.peer.isNotBlank()) {
            UntrustedText(
                state.peer,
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
        }

        Box(
            Modifier.heightIn(min = dpToken(CallVisualTokens.TIMER_MIN_HEIGHT_VALUE)),
            contentAlignment = Alignment.Center
        ) {
            when (state.stage) {
                CallStage.IN_CALL -> {
                    if (durationText != null) {
                        KitText(
                            durationText,
                            modifier = Modifier.testTag("call-timer"),
                            style = kitStyle(
                                CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                                FontWeight.Medium,
                                CallVisualTokens.WhiteInkMedium,
                                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                            ).copy(fontFeatureSettings = CallVisualTokens.TABULAR_NUMS_FEATURE),
                            textAlign = TextAlign.Center
                        )
                    } else {
                        KitText(
                            stringResource(R.string.call_stage_in_call),
                            modifier = Modifier.testTag("call-stage"),
                            style = kitStyle(
                                CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                                FontWeight.Normal,
                                CallVisualTokens.WhiteInkSubtle,
                                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                            ),
                            textAlign = TextAlign.Center
                        )
                    }
                }
                CallStage.CONNECTION_LOST -> {
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(CallVisualTokens.NoticeBannerFill)
                            .border(
                                dpToken(CallVisualTokens.HAIRLINE_VALUE),
                                CallVisualTokens.NoticeBannerBorder,
                                CircleShape
                            )
                            .padding(
                                horizontal = dpToken(CallVisualTokens.HERO_BADGE_PAD_H_VALUE),
                                vertical = dpToken(CallVisualTokens.HERO_BADGE_PAD_V_VALUE)
                            )
                    ) {
                        KitText(
                            stringResource(R.string.call_stage_connection_lost),
                            modifier = Modifier.testTag("call-stage"),
                            style = kitStyle(
                                CallVisualTokens.HERO_BADGE_TEXT_SP_VALUE,
                                FontWeight.Medium,
                                CallVisualTokens.WhiteInkHigh,
                                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                            ),
                            textAlign = TextAlign.Center
                        )
                    }
                }
                CallStage.ENDED -> {
                    val endedText = when {
                        state.endedDurationSeconds != null && state.problem == null ->
                            stringResource(R.string.call_ended_with_duration, formatCallDurationText(state.endedDurationSeconds))
                        state.endNotice != null -> state.endNotice.render()
                        else -> stringResource(R.string.call_stage_ended)
                    }
                    val endedTag = if (state.endNotice != null || state.endedDurationSeconds != null) {
                        "call-end-reason"
                    } else {
                        "call-stage"
                    }
                    KitText(
                        endedText,
                        modifier = Modifier.testTag(endedTag),
                        style = kitStyle(
                            CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                            FontWeight.Normal,
                            CallVisualTokens.WhiteInkSubtle,
                            CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                        ).copy(fontFeatureSettings = CallVisualTokens.TABULAR_NUMS_FEATURE),
                        textAlign = TextAlign.Center
                    )
                }
                else -> {
                    KitText(
                        stringResource(stageText(state.stage)),
                        modifier = Modifier.testTag("call-stage"),
                        style = kitStyle(
                            CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                            FontWeight.Normal,
                            CallVisualTokens.WhiteInkSubtle,
                            CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                        ),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun CallNoticesSection(state: CallSessionState, onAction: (CallSessionAction) -> Unit) {
    Column(
        Modifier
            .widthIn(max = dpToken(CallVisualTokens.NOTICE_MAX_WIDTH_VALUE))
            .fillMaxWidth()
            .padding(
                horizontal = dpToken(CallVisualTokens.TOP_BAR_PAD_H_VALUE),
                vertical = dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE)
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE))
    ) {
        if (state.mediaUnavailable) {
            CallGlassNotice(
                text = stringResource(R.string.call_media_unavailable),
                icon = "mic-off",
                tag = "call-media-unavailable"
            )
        }
        if (state.cameraPermissionDenied) {
            CallGlassNotice(
                text = stringResource(R.string.call_camera_permission_denied),
                icon = "camera-off",
                tag = "call-camera-denied",
                actionLabel = stringResource(R.string.call_allow_camera),
                actionTag = "call-camera-settings",
                onAction = { onAction(CallSessionAction.OpenCameraPermission) }
            )
        }
        state.problem?.takeIf { state.stage != CallStage.ENDED }?.let { problem ->
            CallGlassNotice(text = problem.render(), icon = "circle-alert")
        }
    }
}

@Composable
private fun CallGlassNotice(
    text: String,
    icon: String,
    tag: String? = null,
    actionLabel: String? = null,
    actionTag: String? = null,
    onAction: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(dpToken(CallVisualTokens.NOTICE_RADIUS_VALUE))
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CallVisualTokens.NoticeBannerFill)
            .border(dpToken(CallVisualTokens.HAIRLINE_VALUE), CallVisualTokens.NoticeBannerBorder, shape)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .padding(
                horizontal = dpToken(CallVisualTokens.NOTICE_PAD_H_VALUE),
                vertical = dpToken(CallVisualTokens.NOTICE_PAD_V_VALUE)
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.NOTICE_GAP_VALUE))
    ) {
        KitIcon(icon, CallVisualTokens.NOTICE_ICON_VALUE, CallVisualTokens.WhiteInkHigh)
        KitText(
            text,
            modifier = Modifier.weight(1f),
            style = kitStyle(
                CallVisualTokens.HERO_BADGE_TEXT_SP_VALUE,
                FontWeight.Normal,
                CallVisualTokens.WhiteInkHigh,
                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
            )
        )
        if (actionLabel != null && onAction != null) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(CallVisualTokens.GlassActiveFill)
                    .clickable(role = Role.Button, onClick = onAction)
                    .then(if (actionTag != null) Modifier.testTag(actionTag) else Modifier)
                    .padding(
                        horizontal = dpToken(CallVisualTokens.HERO_BADGE_PAD_H_VALUE),
                        vertical = dpToken(CallVisualTokens.HERO_BADGE_PAD_V_VALUE)
                    ),
                contentAlignment = Alignment.Center
            ) {
                KitText(
                    actionLabel,
                    style = kitStyle(
                        CallVisualTokens.VOICE_BUTTON_CAPTION_SP_VALUE,
                        FontWeight.SemiBold,
                        CallVisualTokens.GlassActiveInk,
                        CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                    )
                )
            }
        }
    }
}

@Composable
private fun VoiceAndStageControls(state: CallSessionState, onAction: (CallSessionAction) -> Unit, onSpeakerClick: () -> Unit) {
    val baseModifier = Modifier
        .fillMaxWidth()
        .navigationBarsPadding()
    when (state.stage) {
        CallStage.PERMISSION -> {
            Column(
                baseModifier
                    .widthIn(max = dpToken(CallVisualTokens.NOTICE_MAX_WIDTH_VALUE))
                    .padding(
                        horizontal = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                        vertical = dpToken(CallVisualTokens.VOICE_DOCK_PAD_BOTTOM_VALUE)
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.HERO_GAP_VALUE))
            ) {
                CallDarkPillButton(
                    label = stringResource(R.string.call_allow_microphone),
                    primary = true,
                    tag = "call-permission",
                    onClick = { onAction(CallSessionAction.AskPermission) }
                )
                CallDarkPillButton(
                    label = stringResource(R.string.call_close),
                    primary = false,
                    tag = "call-close",
                    onClick = { onAction(CallSessionAction.Close) }
                )
            }
        }
        CallStage.INCOMING -> {
            CallIncomingDock(
                videoOffered = !state.peerAi && (state.videoOffered || state.videoNegotiated),
                busy = state.busy,
                onDecline = { onAction(CallSessionAction.Decline) },
                onAnswerAudio = { onAction(CallSessionAction.Answer) },
                onAnswerVideo = { onAction(CallSessionAction.AnswerWithVideo) },
                modifier = baseModifier
            )
        }
        CallStage.STARTING, CallStage.OUTGOING, CallStage.CONNECTING, CallStage.IN_CALL -> {
            val mediaReady = !state.mediaUnavailable && state.stage == CallStage.IN_CALL
            CallVoiceDock(
                state = state,
                mediaReady = mediaReady,
                dockAlpha = CallVisualTokens.FULL_ALPHA,
                onAction = onAction,
                onSpeakerClick = onSpeakerClick,
                modifier = baseModifier
            )
        }
        CallStage.FAILED, CallStage.OFFLINE, CallStage.CONNECTION_LOST -> {
            Column(
                baseModifier
                    .widthIn(max = dpToken(CallVisualTokens.NOTICE_MAX_WIDTH_VALUE))
                    .padding(
                        horizontal = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                        vertical = dpToken(CallVisualTokens.VOICE_DOCK_PAD_BOTTOM_VALUE)
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.HERO_GAP_VALUE))
            ) {
                CallDarkPillButton(
                    label = stringResource(R.string.call_retry),
                    primary = true,
                    tag = "call-retry",
                    onClick = { onAction(CallSessionAction.Retry) }
                )
                CallDarkPillButton(
                    label = stringResource(R.string.call_close),
                    primary = false,
                    tag = "call-close",
                    onClick = { onAction(CallSessionAction.Close) }
                )
            }
        }
        CallStage.ENDED -> {
            if (state.problem != null) {
                Box(
                    baseModifier
                        .widthIn(max = dpToken(CallVisualTokens.NOTICE_MAX_WIDTH_VALUE))
                        .padding(
                            horizontal = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                            vertical = dpToken(CallVisualTokens.VOICE_DOCK_PAD_BOTTOM_VALUE)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    CallDarkPillButton(
                        label = stringResource(R.string.call_close),
                        primary = false,
                        tag = "call-close",
                        onClick = { onAction(CallSessionAction.Close) }
                    )
                }
            } else {
                CallVoiceDock(
                    state = state,
                    mediaReady = false,
                    dockAlpha = CallVisualTokens.DISABLED_DOCK_ALPHA,
                    onAction = {},
                    onSpeakerClick = {},
                    modifier = baseModifier
                )
            }
        }
    }
}

@Composable
private fun CallVoiceDock(
    state: CallSessionState,
    mediaReady: Boolean,
    dockAlpha: Float,
    onAction: (CallSessionAction) -> Unit,
    onSpeakerClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeKind = state.activeAudioRoute?.kind
    val speakerCaption = when (activeKind) {
        CallAudioDeviceKind.BLUETOOTH -> stringResource(R.string.call_route_bluetooth)
        CallAudioDeviceKind.WIRED_HEADSET -> stringResource(R.string.call_route_headphones)
        CallAudioDeviceKind.EARPIECE -> {
            val hasExternal = state.availableAudioRoutes.any {
                it.kind == CallAudioDeviceKind.BLUETOOTH || it.kind == CallAudioDeviceKind.WIRED_HEADSET
            }
            stringResource(if (hasExternal) R.string.call_route_earpiece else R.string.call_route_speaker)
        }
        else -> stringResource(R.string.call_route_speaker)
    }
    val hasExternalRoute = state.availableAudioRoutes.any {
        it.kind == CallAudioDeviceKind.BLUETOOTH || it.kind == CallAudioDeviceKind.WIRED_HEADSET
    }
    val speakerA11y = if (hasExternalRoute) {
        stringResource(R.string.call_audio_route_title)
    } else {
        stringResource(if (state.speaker) R.string.call_speaker_off else R.string.call_speaker_on)
    }
    val speakerActive = state.speaker || activeKind == CallAudioDeviceKind.SPEAKER
    val videoA11y = stringResource(if (state.localVideoEnabled) R.string.call_camera_off else R.string.call_camera_on)
    val voiceOnlyHint = stringResource(R.string.call_video_voice_only_hint)
    val muteA11y = stringResource(if (state.muted) R.string.call_unmute else R.string.call_mute)
    val muteCaption = stringResource(if (state.muted) R.string.call_unmute else R.string.call_mute)
    val endCaption = stringResource(
        if (state.stage == CallStage.OUTGOING || state.stage == CallStage.STARTING) {
            R.string.call_caption_cancel
        } else {
            R.string.call_caption_end
        }
    )

    Row(
        modifier
            .widthIn(max = dpToken(CallVisualTokens.VIDEO_CAPSULE_MAX_WIDTH_VALUE))
            .alpha(dockAlpha)
            .padding(
                start = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                end = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                bottom = dpToken(CallVisualTokens.VOICE_DOCK_PAD_BOTTOM_VALUE)
            ),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.Top
    ) {
        CallVoiceDockButton(
            icon = null,
            customIcon = { tint ->
                CallAudioRouteGlyph(
                    kind = activeKind ?: CallAudioDeviceKind.SPEAKER,
                    tint = tint,
                    sizeDp = CallVisualTokens.VOICE_BUTTON_ICON_VALUE
                )
            },
            caption = speakerCaption,
            accessibilityLabel = speakerA11y,
            active = speakerActive,
            enabled = mediaReady,
            toggleable = true,
            tag = "call-speaker",
            onClick = onSpeakerClick,
            modifier = Modifier.weight(1f)
        )
        if (!state.peerAi) {
            val videoDeclined = state.stage == CallStage.IN_CALL && state.isVideoDeclined
            CallVoiceDockButton(
                icon = if (state.localVideoEnabled) "video" else "video-off",
                caption = stringResource(R.string.call_caption_video),
                accessibilityLabel = videoA11y,
                accessibilityHint = if (videoDeclined) voiceOnlyHint else null,
                active = state.localVideoEnabled,
                enabled = mediaReady && !state.isVideoDeclined,
                toggleable = true,
                tag = "call-camera",
                onClick = { onAction(CallSessionAction.ToggleCamera) },
                modifier = Modifier.weight(1f)
            )
        }
        CallVoiceDockButton(
            icon = if (state.muted) "mic-off" else "mic",
            caption = muteCaption,
            accessibilityLabel = muteA11y,
            active = state.muted,
            enabled = mediaReady,
            toggleable = true,
            tag = "call-mute",
            onClick = { onAction(CallSessionAction.ToggleMute) },
            modifier = Modifier.weight(1f)
        )
        CallVoiceDockButton(
            icon = "phone-off",
            caption = endCaption,
            accessibilityLabel = stringResource(R.string.call_hang_up),
            active = false,
            enabled = state.stage != CallStage.ENDED && !state.busy,
            toggleable = false,
            destructive = true,
            tag = "call-hang-up",
            onClick = { onAction(CallSessionAction.HangUp) },
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CallVoiceDockButton(
    icon: String?,
    caption: String,
    accessibilityLabel: String,
    active: Boolean,
    enabled: Boolean,
    toggleable: Boolean,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accessibilityHint: String? = null,
    destructive: Boolean = false,
    customIcon: (@Composable (Color) -> Unit)? = null
) {
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE))
    ) {
        CallGlassCircleButton(
            circleSizeDp = CallVisualTokens.VOICE_BUTTON_CIRCLE_VALUE,
            iconSizeDp = CallVisualTokens.VOICE_BUTTON_ICON_VALUE,
            showIdleBorder = true,
            icon = icon,
            accessibilityLabel = accessibilityLabel,
            active = active,
            enabled = enabled,
            toggleable = toggleable,
            tag = tag,
            onClick = onClick,
            accessibilityHint = accessibilityHint,
            destructive = destructive,
            customIcon = customIcon
        )
        KitText(
            caption,
            modifier = Modifier.padding(horizontal = dpToken(CallVisualTokens.VOICE_CAPTION_PAD_H_VALUE)),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            style = kitStyle(
                CallVisualTokens.VOICE_BUTTON_CAPTION_SP_VALUE,
                FontWeight.Medium,
                if (enabled || destructive) CallVisualTokens.WhiteInkCaption else CallVisualTokens.WhiteInkDimmed,
                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
            )
        )
    }
}

@Composable
private fun CallVideoCapsule(state: CallSessionState, onAction: (CallSessionAction) -> Unit, onSpeakerClick: () -> Unit) {
    val mediaReady = !state.mediaUnavailable && state.stage == CallStage.IN_CALL
    val capsuleShape = RoundedCornerShape(dpToken(CallVisualTokens.VIDEO_CAPSULE_RADIUS_VALUE))
    val activeKind = state.activeAudioRoute?.kind
    val speakerActive = state.speaker || activeKind == CallAudioDeviceKind.SPEAKER
    val hasExternalRoute = state.availableAudioRoutes.any {
        it.kind == CallAudioDeviceKind.BLUETOOTH || it.kind == CallAudioDeviceKind.WIRED_HEADSET
    }
    val speakerA11y = if (hasExternalRoute) {
        stringResource(R.string.call_audio_route_title)
    } else {
        stringResource(if (state.speaker) R.string.call_speaker_off else R.string.call_speaker_on)
    }
    val videoA11y = stringResource(if (state.localVideoEnabled) R.string.call_camera_off else R.string.call_camera_on)
    val muteA11y = stringResource(if (state.muted) R.string.call_unmute else R.string.call_mute)
    val voiceOnlyHint = stringResource(R.string.call_video_voice_only_hint)

    Row(
        Modifier
            .widthIn(max = dpToken(CallVisualTokens.VIDEO_CAPSULE_MAX_WIDTH_VALUE))
            .height(dpToken(CallVisualTokens.VIDEO_CAPSULE_HEIGHT_VALUE))
            .clip(capsuleShape)
            .background(CallVisualTokens.VideoCapsuleFill)
            .border(dpToken(CallVisualTokens.VIDEO_CAPSULE_BORDER_VALUE), CallVisualTokens.VideoCapsuleBorder, capsuleShape)
            .padding(horizontal = dpToken(CallVisualTokens.VIDEO_CAPSULE_PAD_H_VALUE))
            .testTag("call-video-controls-scrim"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.VIDEO_CAPSULE_GAP_VALUE))
    ) {
        if (!state.peerAi) {
            if (state.localVideoEnabled && mediaReady) {
                CallCapsuleButton(
                    icon = "switch-camera",
                    accessibilityLabel = stringResource(R.string.call_switch_camera),
                    active = false,
                    enabled = true,
                    toggleable = false,
                    tag = "call-switch-camera",
                    onClick = { onAction(CallSessionAction.SwitchCamera) }
                )
            }
            val videoDeclined = state.stage == CallStage.IN_CALL && state.isVideoDeclined
            CallCapsuleButton(
                icon = if (state.localVideoEnabled) "video" else "video-off",
                accessibilityLabel = videoA11y,
                accessibilityHint = if (videoDeclined) voiceOnlyHint else null,
                active = state.localVideoEnabled,
                enabled = mediaReady && !state.isVideoDeclined,
                toggleable = true,
                tag = "call-camera",
                onClick = { onAction(CallSessionAction.ToggleCamera) }
            )
        }
        CallCapsuleButton(
            icon = if (state.muted) "mic-off" else "mic",
            accessibilityLabel = muteA11y,
            active = state.muted,
            enabled = mediaReady,
            toggleable = true,
            tag = "call-mute",
            onClick = { onAction(CallSessionAction.ToggleMute) }
        )
        CallCapsuleButton(
            icon = null,
            customIcon = { tint ->
                CallAudioRouteGlyph(
                    kind = activeKind ?: CallAudioDeviceKind.SPEAKER,
                    tint = tint,
                    sizeDp = CallVisualTokens.VIDEO_CAPSULE_ICON_VALUE
                )
            },
            accessibilityLabel = speakerA11y,
            active = speakerActive,
            enabled = mediaReady,
            toggleable = true,
            tag = "call-speaker",
            onClick = onSpeakerClick
        )
        CallCapsuleButton(
            icon = "phone-off",
            accessibilityLabel = stringResource(R.string.call_hang_up),
            active = false,
            enabled = !state.busy,
            toggleable = false,
            destructive = true,
            tag = "call-hang-up",
            onClick = { onAction(CallSessionAction.HangUp) }
        )
    }
}

@Composable
private fun CallCapsuleButton(
    icon: String?,
    accessibilityLabel: String,
    active: Boolean,
    enabled: Boolean,
    toggleable: Boolean,
    tag: String,
    onClick: () -> Unit,
    accessibilityHint: String? = null,
    destructive: Boolean = false,
    customIcon: (@Composable (Color) -> Unit)? = null
) {
    CallGlassCircleButton(
        circleSizeDp = CallVisualTokens.VIDEO_CAPSULE_BUTTON_VALUE,
        iconSizeDp = CallVisualTokens.VIDEO_CAPSULE_ICON_VALUE,
        showIdleBorder = false,
        icon = icon,
        accessibilityLabel = accessibilityLabel,
        active = active,
        enabled = enabled,
        toggleable = toggleable,
        tag = tag,
        onClick = onClick,
        accessibilityHint = accessibilityHint,
        destructive = destructive,
        customIcon = customIcon
    )
}

@Composable
private fun CallGlassCircleButton(
    circleSizeDp: Float,
    iconSizeDp: Float,
    showIdleBorder: Boolean,
    icon: String?,
    accessibilityLabel: String,
    active: Boolean,
    enabled: Boolean,
    toggleable: Boolean,
    tag: String,
    onClick: () -> Unit,
    accessibilityHint: String? = null,
    destructive: Boolean = false,
    customIcon: (@Composable (Color) -> Unit)? = null
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val containerColor = when {
        destructive && pressed && enabled -> CallVisualTokens.DestructiveRedPressed
        destructive -> CallVisualTokens.DestructiveRed
        active && enabled -> CallVisualTokens.GlassActiveFill
        !enabled -> CallVisualTokens.GlassDisabledFill
        pressed -> CallVisualTokens.GlassPressedFill
        else -> CallVisualTokens.GlassIdleFill
    }
    val tint = when {
        destructive -> Color.White
        active && enabled -> CallVisualTokens.GlassActiveInk
        !enabled -> CallVisualTokens.GlassDisabledInk
        else -> Color.White
    }
    val borderMod = if (showIdleBorder && !destructive && !active && enabled) {
        Modifier.border(dpToken(CallVisualTokens.HAIRLINE_VALUE), CallVisualTokens.GlassIdleBorder, CircleShape)
    } else {
        Modifier
    }
    val clickMod = if (enabled) {
        Modifier.clickable(
            interactionSource = interaction,
            indication = ripple(bounded = true, color = Color.White),
            role = Role.Button,
            onClick = onClick
        )
    } else {
        Modifier
    }
    Box(
        Modifier
            .size(dpToken(circleSizeDp))
            .clip(CircleShape)
            .background(containerColor)
            .then(borderMod)
            .semantics {
                role = Role.Button
                contentDescription = accessibilityLabel
                if (toggleable) selected = active
                if (!enabled) disabled()
                if (accessibilityHint != null) stateDescription = accessibilityHint
            }
            .then(clickMod)
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        if (customIcon != null) {
            customIcon(tint)
        } else if (icon != null) {
            KitIcon(icon, iconSizeDp, tint)
        }
    }
}

@Composable
internal fun CallIncomingDock(
    videoOffered: Boolean,
    busy: Boolean,
    onDecline: () -> Unit,
    onAnswerAudio: () -> Unit,
    onAnswerVideo: () -> Unit,
    modifier: Modifier = Modifier,
    declineTag: String = "call-decline",
    answerTag: String = "call-answer",
    answerVideoTag: String = "call-answer-video"
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(
                start = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                end = dpToken(CallVisualTokens.VOICE_DOCK_PAD_H_VALUE),
                bottom = dpToken(CallVisualTokens.INCOMING_DOCK_PAD_BOTTOM_VALUE)
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.INCOMING_DOCK_GAP_VALUE))
    ) {
        if (videoOffered) {
            val pillShape = RoundedCornerShape(dpToken(CallVisualTokens.INCOMING_AUDIO_ONLY_RADIUS_VALUE))
            Row(
                Modifier
                    .heightIn(min = dpToken(CallVisualTokens.INCOMING_AUDIO_ONLY_HEIGHT_VALUE))
                    .clip(pillShape)
                    .background(CallVisualTokens.GlassIdleFill)
                    .border(dpToken(CallVisualTokens.HAIRLINE_VALUE), CallVisualTokens.GlassIdleBorder, pillShape)
                    .then(
                        if (!busy) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(bounded = true, color = Color.White),
                                role = Role.Button,
                                onClick = onAnswerAudio
                            )
                        } else {
                            Modifier.semantics {
                                role = Role.Button
                                disabled()
                            }
                        }
                    )
                    .padding(horizontal = dpToken(CallVisualTokens.INCOMING_AUDIO_ONLY_PAD_H_VALUE))
                    .testTag(answerTag),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE))
            ) {
                KitIcon("phone", CallVisualTokens.RETURN_BAR_ICON_VALUE, Color.White)
                KitText(
                    stringResource(R.string.call_answer_audio_only),
                    style = kitStyle(
                        CallVisualTokens.HERO_BADGE_TEXT_SP_VALUE,
                        FontWeight.SemiBold,
                        Color.White,
                        CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
                    )
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.INCOMING_BUTTON_SPACING_VALUE)),
            verticalAlignment = Alignment.Top
        ) {
            CallIncomingCircleButton(
                icon = "phone-off",
                caption = stringResource(R.string.call_decline),
                accept = false,
                enabled = !busy,
                tag = declineTag,
                onClick = onDecline
            )
            CallIncomingCircleButton(
                icon = if (videoOffered) "video" else "phone",
                caption = stringResource(if (videoOffered) R.string.call_answer_video else R.string.call_answer),
                accept = true,
                enabled = !busy,
                tag = if (videoOffered) answerVideoTag else answerTag,
                onClick = if (videoOffered) onAnswerVideo else onAnswerAudio
            )
        }
    }
}

@Composable
private fun CallIncomingCircleButton(icon: String, caption: String, accept: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val container = when {
        accept && pressed && enabled -> CallVisualTokens.AcceptEmeraldPressed
        accept -> CallVisualTokens.AcceptEmerald
        pressed && enabled -> CallVisualTokens.DestructiveRedPressed
        else -> CallVisualTokens.DestructiveRed
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dpToken(CallVisualTokens.VOICE_BUTTON_GAP_VALUE))
    ) {
        Box(
            Modifier
                .size(dpToken(CallVisualTokens.INCOMING_BUTTON_CIRCLE_VALUE))
                .clip(CircleShape)
                .background(container)
                .alpha(if (enabled) CallVisualTokens.FULL_ALPHA else CallVisualTokens.DISABLED_DOCK_ALPHA)
                .semantics {
                    role = Role.Button
                    contentDescription = caption
                    if (!enabled) disabled()
                }
                .then(
                    if (enabled) {
                        Modifier.clickable(
                            interactionSource = interaction,
                            indication = ripple(bounded = true, color = Color.White),
                            role = Role.Button,
                            onClick = onClick
                        )
                    } else {
                        Modifier
                    }
                )
                .testTag(tag),
            contentAlignment = Alignment.Center
        ) {
            KitIcon(icon, CallVisualTokens.INCOMING_BUTTON_ICON_VALUE, Color.White)
        }
        KitText(
            caption,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = kitStyle(
                CallVisualTokens.VOICE_BUTTON_CAPTION_SP_VALUE,
                FontWeight.Medium,
                CallVisualTokens.WhiteInkCaption,
                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
            )
        )
    }
}

@Composable
private fun CallDarkPillButton(label: String, primary: Boolean, tag: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(dpToken(CallVisualTokens.ACTION_PILL_RADIUS_VALUE))
    val bg = if (primary) CallVisualTokens.GlassActiveFill else CallVisualTokens.GlassIdleFill
    val ink = if (primary) CallVisualTokens.GlassActiveInk else Color.White
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = dpToken(CallVisualTokens.ACTION_PILL_HEIGHT_VALUE))
            .clip(shape)
            .background(bg)
            .then(
                if (primary) {
                    Modifier
                } else {
                    Modifier.border(dpToken(CallVisualTokens.HAIRLINE_VALUE), CallVisualTokens.GlassIdleBorder, shape)
                }
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = true, color = ink),
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = dpToken(CallVisualTokens.ACTION_PILL_PAD_H_VALUE))
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        KitText(
            label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = kitStyle(
                CallVisualTokens.STAGE_SUBTITLE_SP_VALUE,
                FontWeight.SemiBold,
                ink,
                CallVisualTokens.STAGE_SUBTITLE_LINE_HEIGHT
            )
        )
    }
}

private fun stageText(stage: CallStage) = when (stage) {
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

private val MINIMIZABLE_CALL_STAGES = setOf(
    CallStage.OUTGOING,
    CallStage.CONNECTING,
    CallStage.IN_CALL,
    CallStage.CONNECTION_LOST
)

private const val SLIDE_FRACTION = 3
private const val SLIDE_HALF = 2
