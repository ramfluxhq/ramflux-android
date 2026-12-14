// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitConfirmDialog
import org.ramflux.designsystem.kit.KitIconButton
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.render
import org.ramflux.feature.calls.impl.R

/** First-party windowless video surface view for Compose interop under the app-lock window policy. */
class CallVideoTextureView(context: Context) : TextureView(context)

/**
 * The call destination. [onMicrophonePermission] and [onCameraPermission] open the permissions
 * feature's microphone/camera flows.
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
    var confirmEnd by remember { mutableStateOf(false) }
    LaunchedEffect(activeCall) {
        if (!activeCall) confirmEnd = false
    }
    BackHandler {
        if (activeCall) {
            // Active call survives navigation pop via singleton CallManager and surfaces the in-app Return to call bar.
            close()
        } else {
            vm.onAction(CallSessionAction.Close)
        }
    }
    CallSessionScreen(
        state = state,
        onAction = vm::onAction,
        modifier = modifier,
        onRemoteSurface = vm::bindRemoteVideoSurface,
        onLocalPreviewSurface = vm::bindLocalPreviewSurface
    )
    if (confirmEnd && activeCall) {
        val incoming = state.stage == CallStage.INCOMING
        KitConfirmDialog(
            title = stringResource(R.string.call_end_confirm_title),
            body = stringResource(if (incoming) R.string.call_decline_confirm_body else R.string.call_end_confirm_body),
            confirm = stringResource(if (incoming) R.string.call_decline else R.string.call_hang_up),
            dismiss = stringResource(R.string.call_stay_in_call),
            onConfirm = {
                confirmEnd = false
                vm.onAction(if (incoming) CallSessionAction.Decline else CallSessionAction.HangUp)
            },
            onDismiss = { confirmEnd = false },
            tag = "call-end-confirm",
            destructive = true
        )
    }
}

@Composable
fun CallSessionScreen(
    state: CallSessionState,
    onAction: (CallSessionAction) -> Unit,
    modifier: Modifier = Modifier,
    onRemoteSurface: (Surface?) -> Unit = {},
    onLocalPreviewSurface: (Surface?) -> Unit = {}
) {
    val theme = LocalRFTheme.current
    val showRemoteVideo = state.stage == CallStage.IN_CALL && state.peerVideoEnabled && !state.mediaUnavailable
    val showLocalPip = state.stage == CallStage.IN_CALL && state.localVideoEnabled && !state.mediaUnavailable
    val durationText = state.elapsedSeconds?.takeIf { state.stage == CallStage.IN_CALL }?.let { seconds ->
        stringResource(
            R.string.call_duration,
            (seconds / SECONDS_PER_MINUTE).toString().padStart(2, '0'),
            (seconds % SECONDS_PER_MINUTE).toString().padStart(2, '0')
        )
    }
    Box(
        modifier
            .fillMaxSize()
            .background(theme.bg)
            .testTag("call-session")
    ) {
        if (showRemoteVideo) {
            CallVideoSurface(
                rotationQuarterTurns = state.remoteRotation,
                onSurfaceChanged = onRemoteSurface,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("call-remote-video")
            )
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(theme.gap.dp)
                    .clip(RoundedCornerShape(theme.radius_lg.dp))
                    .background(Color.Black.copy(alpha = VIDEO_CONTROLS_SCRIM_ALPHA))
                    .padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp)
                    .testTag("call-video-header"),
                verticalArrangement = Arrangement.spacedBy(VIDEO_HEADER_GAP_DP.dp)
            ) {
                if (state.peer.isNotBlank()) {
                    UntrustedText(
                        state.peer,
                        kind = UntrustedKind.Name,
                        style = kitStyle(theme.size_title, FontWeight.SemiBold, Color.White, VIDEO_LINE_TITLE)
                    )
                }
                KitText(
                    durationText ?: stringResource(stageText(state.stage)),
                    modifier = Modifier.testTag("call-timer"),
                    style = kitStyle(theme.size_secondary, FontWeight.Medium, Color.White.copy(alpha = VIDEO_META_ALPHA), VIDEO_LINE_META)
                )
            }
        }
        Column(
            Modifier
                .fillMaxSize()
                .padding(theme.gap.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
        ) {
            Spacer(Modifier.weight(1f))
            if (!showRemoteVideo) {
                val peer = state.peer
                KitAvatar(peer.firstOrNull()?.uppercase() ?: "", AVATAR, KitAvatarKind.Person, imagePath = state.avatarPath)
                if (peer.isNotBlank()) UntrustedText(peer, kind = UntrustedKind.Name)
                KitMeta(stringResource(stageText(state.stage)), centered = true, tag = "call-stage")
                durationText?.let { KitMeta(it, centered = true, tag = "call-timer") }
            }
            state.endNotice?.let { KitMeta(it.render(), centered = true, tag = "call-end-reason") }
            if (state.mediaUnavailable) {
                KitTipBar(stringResource(R.string.call_media_unavailable), "mic-off", Modifier.testTag("call-media-unavailable"))
            }
            if (state.cameraPermissionDenied) {
                KitTipBar(
                    stringResource(R.string.call_camera_permission_denied),
                    "camera-off",
                    Modifier.testTag("call-camera-denied")
                )
                KitButton(
                    stringResource(R.string.call_allow_camera),
                    { onAction(CallSessionAction.OpenCameraPermission) },
                    kind = KitButtonKind.Secondary,
                    tag = "call-camera-settings"
                )
            }
            state.problem?.let { KitTipBar(it.render(), "circle-alert") }
            Spacer(Modifier.weight(1f))
            Controls(state, onAction, overVideo = showRemoteVideo)
        }
        if (showLocalPip) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(theme.gap.dp)
                    .width(PIP_WIDTH_DP.dp)
                    .height(PIP_HEIGHT_DP.dp)
                    .clip(RoundedCornerShape(PIP_RADIUS_DP.dp))
                    .border(PIP_BORDER_DP.dp, theme.line, RoundedCornerShape(PIP_RADIUS_DP.dp))
                    .testTag("call-local-pip")
            ) {
                CallVideoSurface(
                    rotationQuarterTurns = 0,
                    onSurfaceChanged = onLocalPreviewSurface,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun CallVideoSurface(rotationQuarterTurns: Int, onSurfaceChanged: (Surface?) -> Unit, modifier: Modifier = Modifier) {
    val callback by rememberUpdatedState(onSurfaceChanged)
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
                        holder[0]?.release()
                        val surface = Surface(texture)
                        holder[0] = surface
                        callback(surface)
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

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
        modifier = modifier.graphicsLayer {
            rotationZ = ((rotationQuarterTurns and 3) * 90).toFloat()
        }
    )
}

@Composable
private fun Controls(state: CallSessionState, onAction: (CallSessionAction) -> Unit, overVideo: Boolean = false) {
    val theme = LocalRFTheme.current
    val wide = Modifier.fillMaxWidth()
    when (state.stage) {
        CallStage.PERMISSION -> KitButton(
            stringResource(R.string.call_allow_microphone),
            { onAction(CallSessionAction.AskPermission) },
            wide,
            tag = "call-permission"
        )
        CallStage.INCOMING -> if (state.videoOffered || state.videoNegotiated) {
            Column(wide, verticalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                KitButton(
                    stringResource(R.string.call_answer_video),
                    { onAction(CallSessionAction.AnswerWithVideo) },
                    wide,
                    enabled = !state.busy,
                    tag = "call-answer-video"
                )
                Row(wide, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                    KitButton(
                        stringResource(R.string.call_decline),
                        { onAction(CallSessionAction.Decline) },
                        Modifier.weight(1f),
                        kind = KitButtonKind.Destructive,
                        enabled = !state.busy,
                        tag = "call-decline"
                    )
                    KitButton(
                        stringResource(R.string.call_answer_audio_only),
                        { onAction(CallSessionAction.Answer) },
                        Modifier.weight(1f),
                        kind = KitButtonKind.Secondary,
                        enabled = !state.busy,
                        tag = "call-answer"
                    )
                }
            }
        } else {
            Row(wide, horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)) {
                KitButton(
                    stringResource(R.string.call_decline),
                    { onAction(CallSessionAction.Decline) },
                    Modifier.weight(1f),
                    kind = KitButtonKind.Destructive,
                    enabled = !state.busy,
                    tag = "call-decline"
                )
                KitButton(
                    stringResource(R.string.call_answer),
                    { onAction(CallSessionAction.Answer) },
                    Modifier.weight(1f),
                    enabled = !state.busy,
                    tag = "call-answer"
                )
            }
        }
        CallStage.OUTGOING, CallStage.CONNECTING, CallStage.IN_CALL -> {
            val media = !state.mediaUnavailable && state.stage == CallStage.IN_CALL
            val iconTint = if (overVideo) Color.White else null
            Row(
                modifier = if (overVideo) {
                    Modifier
                        .clip(RoundedCornerShape(theme.radius_xl.dp))
                        .background(Color.Black.copy(alpha = VIDEO_CONTROLS_SCRIM_ALPHA))
                        .padding(horizontal = theme.gap.dp, vertical = (theme.gap / 2).dp)
                        .testTag("call-video-controls-scrim")
                } else {
                    Modifier
                },
                horizontalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                CallToggleButton(
                    icon = if (state.muted) "mic-off" else "mic",
                    label = stringResource(if (state.muted) R.string.call_unmute else R.string.call_mute),
                    active = state.muted,
                    enabled = media,
                    tag = "call-mute",
                    overVideo = overVideo,
                    onClick = { onAction(CallSessionAction.ToggleMute) }
                )
                CallToggleButton(
                    icon = "volume-2",
                    label = stringResource(if (state.speaker) R.string.call_speaker_off else R.string.call_speaker_on),
                    active = state.speaker,
                    enabled = media,
                    tag = "call-speaker",
                    overVideo = overVideo,
                    onClick = { onAction(CallSessionAction.ToggleSpeaker) }
                )
                CallToggleButton(
                    icon = if (state.localVideoEnabled) "video" else "video-off",
                    label = stringResource(if (state.localVideoEnabled) R.string.call_camera_off else R.string.call_camera_on),
                    active = state.localVideoEnabled,
                    enabled = media && state.videoOffered,
                    tag = "call-camera",
                    overVideo = overVideo,
                    onClick = { onAction(CallSessionAction.ToggleCamera) }
                )
                if (state.localVideoEnabled && media) {
                    KitIconButton(
                        "switch-camera",
                        stringResource(R.string.call_switch_camera),
                        { onAction(CallSessionAction.SwitchCamera) },
                        enabled = true,
                        tag = "call-switch-camera",
                        tint = iconTint
                    )
                }
            }
            KitButton(
                stringResource(R.string.call_hang_up),
                { onAction(CallSessionAction.HangUp) },
                wide,
                kind = KitButtonKind.Destructive,
                enabled = !state.busy,
                tag = "call-hang-up"
            )
        }
        CallStage.FAILED, CallStage.OFFLINE, CallStage.CONNECTION_LOST -> {
            KitButton(stringResource(R.string.call_retry), { onAction(CallSessionAction.Retry) }, wide, tag = "call-retry")
            KitButton(
                stringResource(R.string.call_close),
                { onAction(CallSessionAction.Close) },
                wide,
                kind = KitButtonKind.Secondary,
                tag = "call-close"
            )
        }
        CallStage.STARTING, CallStage.ENDED -> KitButton(
            stringResource(R.string.call_close),
            { onAction(CallSessionAction.Close) },
            wide,
            kind = KitButtonKind.Secondary,
            tag = "call-close"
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

@Composable
private fun CallToggleButton(
    icon: String,
    label: String,
    active: Boolean,
    enabled: Boolean,
    tag: String,
    overVideo: Boolean = false,
    onClick: () -> Unit
) {
    val theme = LocalRFTheme.current
    val highlight = active && enabled
    val accent = if (overVideo) Color.White else theme.primary
    Box(
        Modifier
            .clip(CircleShape)
            .background(if (highlight) accent.copy(alpha = TOGGLE_BG_ALPHA) else Color.Transparent)
            .then(if (highlight) Modifier.border(TOGGLE_BORDER_DP.dp, accent, CircleShape) else Modifier)
            .semantics { selected = active }
    ) {
        KitIconButton(icon, label, onClick, enabled = enabled, tag = tag, tint = if (overVideo) Color.White else null)
    }
}

private const val AVATAR = 96f
private const val PIP_WIDTH_DP = 112
private const val PIP_HEIGHT_DP = 156
private const val PIP_RADIUS_DP = 12
private const val PIP_BORDER_DP = 1
private const val TOGGLE_BG_ALPHA = 0.16f
private const val TOGGLE_BORDER_DP = 1.5f
private const val VIDEO_CONTROLS_SCRIM_ALPHA = 0.55f
private const val VIDEO_META_ALPHA = 0.85f
private const val VIDEO_HEADER_GAP_DP = 2f
private const val VIDEO_LINE_TITLE = 1.3f
private const val VIDEO_LINE_META = 1.4f
private const val SECONDS_PER_MINUTE = 60L
