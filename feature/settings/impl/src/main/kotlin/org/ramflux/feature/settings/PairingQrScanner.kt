// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.ramflux.data.PairingRendezvousQr
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitQrCameraPreview
import org.ramflux.designsystem.kit.KitQrCircleButton
import org.ramflux.designsystem.kit.KitQrTorchGlyph
import org.ramflux.designsystem.kit.KitQrViewfinderOverlay
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.hasQrCameraPermission
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.feature.settings.impl.R

/**
 * Embedded live Camera2 QR viewfinder for the primary "Scan Desktop QR" device-linking flow.
 * Reuses [KitQrCameraPreview] and [KitQrViewfinderOverlay] from `:core:designsystem`, handles
 * runtime camera permission and unavailable hardware cleanly, and never logs scanned payloads.
 */
@Composable
internal fun PairingQrScannerCard(
    enabled: Boolean,
    scanAttempt: Int,
    onValidQr: (String) -> Unit,
    onInvalidQr: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val theme = LocalRFTheme.current

    val latestOnValidQr by rememberUpdatedState(onValidQr)
    val latestOnInvalidQr by rememberUpdatedState(onInvalidQr)

    var hasCameraPermission by remember { mutableStateOf(hasQrCameraPermission(context)) }
    var torchAvailable by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var cameraUnavailable by remember { mutableStateOf(false) }
    var lastInvalidHash by remember { mutableStateOf<Int?>(null) }
    var lastInvalidAt by remember { mutableLongStateOf(0L) }
    var lastSubmittedHash by remember { mutableStateOf<Int?>(null) }
    var lastSubmittedAt by remember { mutableLongStateOf(0L) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted || hasQrCameraPermission(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> hasCameraPermission = hasQrCameraPermission(context)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> torchOn = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val shape = RoundedCornerShape(theme.radius_lg.dp)
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        if (hasCameraPermission && !cameraUnavailable) {
            Box(
                Modifier
                    .widthIn(max = SCANNER_MAX_WIDTH.dp)
                    .fillMaxWidth()
                    .aspectRatio(SCANNER_ASPECT)
                    .clip(shape)
                    .background(Color.Black)
                    .testTag("pairing-qr-scanner")
            ) {
                KitQrCameraPreview(
                    enabled = enabled,
                    torchOn = torchOn,
                    onTorchAvailable = { available -> torchAvailable = available },
                    onCameraUnavailable = { unavailable -> cameraUnavailable = unavailable },
                    onDecoded = { raw ->
                        if (!enabled) {
                            false
                        } else {
                            val parsed = PairingRendezvousQr.parse(raw)
                            val now = SystemClock.elapsedRealtime()
                            if (parsed != null) {
                                val digest = parsed.canonicalPayload.hashCode()
                                if (digest == lastSubmittedHash && now - lastSubmittedAt < SAME_QR_RETRY_COOLDOWN_MS) {
                                    false
                                } else {
                                    lastSubmittedHash = digest
                                    lastSubmittedAt = now
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    latestOnValidQr(parsed.canonicalPayload)
                                    true
                                }
                            } else {
                                val digest = raw.hashCode()
                                if (digest != lastInvalidHash || now - lastInvalidAt >= INVALID_DEBOUNCE_MS) {
                                    lastInvalidHash = digest
                                    lastInvalidAt = now
                                    latestOnInvalidQr()
                                }
                                false
                            }
                        }
                    },
                    resetKey = scanAttempt,
                    modifier = Modifier.fillMaxSize()
                )
                KitQrViewfinderOverlay(Modifier.fillMaxSize(), compact = true)
                if (torchAvailable) {
                    val torchDesc = stringResource(
                        if (torchOn) R.string.settings_pairing_torch_off else R.string.settings_pairing_torch_on
                    )
                    KitQrCircleButton(
                        description = torchDesc,
                        highlighted = torchOn,
                        tag = "pairing-scanner-torch",
                        onClick = { torchOn = !torchOn },
                        modifier = Modifier.align(Alignment.TopEnd).padding(theme.gap.dp)
                    ) {
                        KitQrTorchGlyph(active = torchOn)
                    }
                }
            }
        } else {
            PairingCameraPermissionCard(
                cameraUnavailable = cameraUnavailable,
                onAllowCamera = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
                onOpenSettings = {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                }
            )
        }
    }
}

@Composable
private fun PairingCameraPermissionCard(cameraUnavailable: Boolean, onAllowCamera: () -> Unit, onOpenSettings: () -> Unit) {
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(theme.radius_lg.dp)
    Column(
        Modifier
            .widthIn(max = SCANNER_MAX_WIDTH.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(theme.surface_white)
            .border(STROKE_WIDTH.dp, theme.overlay_border, shape)
            .padding(PROMPT_PAD.dp)
            .testTag("pairing-camera-permission"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
    ) {
        Box(
            Modifier
                .size(PROMPT_ICON_BADGE.dp)
                .clip(CircleShape)
                .background(theme.surface),
            contentAlignment = Alignment.Center
        ) {
            KitIcon(if (cameraUnavailable) "camera-off" else "camera", PROMPT_ICON_SIZE, theme.text)
        }
        KitText(
            stringResource(R.string.settings_pairing_camera_permission_title),
            textAlign = TextAlign.Center,
            style = kitStyle(theme.size_title, FontWeight.SemiBold, theme.text, LINE_TITLE)
        )
        KitText(
            stringResource(
                if (cameraUnavailable) {
                    R.string.settings_pairing_camera_unavailable
                } else {
                    R.string.settings_pairing_camera_permission_body
                }
            ),
            textAlign = TextAlign.Center,
            style = kitStyle(theme.size_body, FontWeight.Normal, theme.secondary, LINE_BODY)
        )
        if (!cameraUnavailable) {
            Spacer(Modifier.height((theme.gap / 4).dp))
            KitButton(
                stringResource(R.string.settings_pairing_camera_allow),
                onAllowCamera,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Primary,
                tag = "pairing-allow-camera"
            )
            KitButton(
                stringResource(R.string.settings_pairing_camera_settings),
                onOpenSettings,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Secondary,
                tag = "pairing-open-settings"
            )
        }
    }
}

private const val INVALID_DEBOUNCE_MS = 2_000L
private const val SAME_QR_RETRY_COOLDOWN_MS = 4_000L
private const val SCANNER_MAX_WIDTH = 360f
private const val SCANNER_ASPECT = 1f
private const val STROKE_WIDTH = 1f
private const val PROMPT_PAD = 20f
private const val PROMPT_ICON_BADGE = 52f
private const val PROMPT_ICON_SIZE = 24f
private const val LINE_TITLE = 1.3f
private const val LINE_BODY = 1.45f
