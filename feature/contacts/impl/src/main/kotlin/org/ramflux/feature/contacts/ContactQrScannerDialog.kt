// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.designsystem.CoverAwareDialog
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitQrCameraPreview
import org.ramflux.designsystem.kit.KitQrCircleButton
import org.ramflux.designsystem.kit.KitQrTorchGlyph
import org.ramflux.designsystem.kit.KitQrViewfinderOverlay
import org.ramflux.designsystem.kit.KitSpinner
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.QrCodeDecoder
import org.ramflux.designsystem.kit.hasQrCameraPermission
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.shapeOf
import org.ramflux.designsystem.rememberAppLockCheckedResult
import org.ramflux.feature.contacts.impl.R

@Composable
internal fun ContactQrScannerDialog(onScanned: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val theme = LocalRFTheme.current

    val latestOnScanned by rememberUpdatedState(onScanned)
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    var hasCameraPermission by remember { mutableStateOf(hasQrCameraPermission(context)) }
    var decodingPhoto by remember { mutableStateOf(false) }
    var torchAvailable by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var cameraUnavailable by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var errorNonce by remember { mutableLongStateOf(0L) }
    var lastInvalidText by remember { mutableStateOf<String?>(null) }
    var lastInvalidAt by remember { mutableLongStateOf(0L) }

    val invalidQrText = stringResource(R.string.contacts_scan_invalid_qr)
    val noQrInPhotoText = stringResource(R.string.contacts_scan_no_qr_in_photo)

    fun showTransientError(message: String) {
        errorMessage = message
        errorNonce += 1L
    }

    LaunchedEffect(errorNonce) {
        if (errorNonce > 0L) {
            delay(ERROR_DISPLAY_MS)
            errorMessage = null
        }
    }

    fun deliverValid(payload: String) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        latestOnScanned(payload)
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted || hasQrCameraPermission(context)
    }

    val albumPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
        rememberAppLockCheckedResult { uri: Uri? ->
            if (uri == null || decodingPhoto) return@rememberAppLockCheckedResult
            decodingPhoto = true
            scope.launch {
                try {
                    val decoded = withContext(Dispatchers.IO) { decodeUriBitmap(context, uri) }
                    if (decoded == null) {
                        showTransientError(noQrInPhotoText)
                    } else {
                        val payload = QrCodeDecoder.parseContactQr(decoded)
                        if (payload != null) {
                            deliverValid(payload)
                        } else {
                            showTransientError(invalidQrText)
                        }
                    }
                } finally {
                    decodingPhoto = false
                }
            }
        }
    )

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

    CoverAwareDialog(
        onDismissRequest = { latestOnDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .testTag("qr-scanner-dialog")
        ) {
            if (hasCameraPermission && !cameraUnavailable) {
                KitQrCameraPreview(
                    enabled = true,
                    torchOn = torchOn,
                    onTorchAvailable = { available -> torchAvailable = available },
                    onCameraUnavailable = { unavailable -> cameraUnavailable = unavailable },
                    onDecoded = { raw ->
                        val payload = QrCodeDecoder.parseContactQr(raw)
                        if (payload != null) {
                            deliverValid(payload)
                            true
                        } else {
                            val now = SystemClock.elapsedRealtime()
                            if (raw != lastInvalidText || now - lastInvalidAt >= INVALID_DEBOUNCE_MS) {
                                lastInvalidText = raw
                                lastInvalidAt = now
                                showTransientError(invalidQrText)
                            }
                            false
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                KitQrViewfinderOverlay(Modifier.fillMaxSize())
            } else {
                ScannerPermissionPrompt(
                    cameraUnavailable = cameraUnavailable,
                    onAllowCamera = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
                    onOpenSettings = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(intent) }
                    },
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = theme.gap.dp)
                )
            }

            // Top bar: close, centered title, and torch toggle.
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = theme.gap.dp, vertical = TOP_BAR_PAD_V.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitQrCircleButton(
                    description = stringResource(R.string.contacts_scan_close),
                    tag = "qr-scanner-close",
                    onClick = { latestOnDismiss() }
                ) {
                    KitIcon("x", TOP_ICON_SIZE, Color.White)
                }
                KitText(
                    stringResource(R.string.contacts_scan_title),
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = kitStyle(theme.size_title, FontWeight.SemiBold, Color.White, LINE_TITLE)
                )
                if (hasCameraPermission && !cameraUnavailable && torchAvailable) {
                    val torchDesc = stringResource(
                        if (torchOn) R.string.contacts_scan_torch_off else R.string.contacts_scan_torch_on
                    )
                    KitQrCircleButton(
                        description = torchDesc,
                        highlighted = torchOn,
                        tag = "qr-scanner-torch",
                        onClick = { torchOn = !torchOn }
                    ) {
                        KitQrTorchGlyph(active = torchOn)
                    }
                } else {
                    Spacer(Modifier.size(CIRCLE_BUTTON_SIZE.dp))
                }
            }

            // Bottom area: hint caption, transient error pill, and album picker pill.
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = theme.gap.dp, vertical = BOTTOM_AREA_PAD_V.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
            ) {
                errorMessage?.let { msg ->
                    Row(
                        Modifier
                            .clip(shapeOf(theme.radius_full))
                            .background(theme.danger_bg)
                            .border(STROKE_WIDTH.dp, theme.danger.copy(alpha = ERROR_BORDER_ALPHA), shapeOf(theme.radius_full))
                            .padding(horizontal = theme.gap.dp, vertical = PILL_PAD_V.dp)
                            .testTag("qr-scanner-error"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)
                    ) {
                        KitIcon("circle-alert", ERROR_ICON_SIZE, theme.danger)
                        Text(
                            msg,
                            color = theme.danger,
                            style = kitStyle(theme.size_secondary, FontWeight.Medium, theme.danger, LINE_SECONDARY)
                        )
                    }
                }
                if (hasCameraPermission && !cameraUnavailable) {
                    KitText(
                        stringResource(R.string.contacts_scan_hint),
                        textAlign = TextAlign.Center,
                        style = kitStyle(theme.size_secondary, FontWeight.Normal, Color.White.copy(alpha = HINT_ALPHA), LINE_SECONDARY)
                    )
                }
                Row(
                    Modifier
                        .clip(shapeOf(theme.radius_full))
                        .background(Color.White.copy(alpha = ALBUM_PILL_BG_ALPHA))
                        .border(STROKE_WIDTH.dp, Color.White.copy(alpha = ALBUM_PILL_BORDER_ALPHA), shapeOf(theme.radius_full))
                        .clickable(enabled = !decodingPhoto, role = Role.Button) {
                            albumPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }
                        .padding(horizontal = ALBUM_PILL_PAD_H.dp, vertical = ALBUM_PILL_PAD_V.dp)
                        .testTag("qr-scanner-album"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((theme.gap / 2).dp)
                ) {
                    if (decodingPhoto) {
                        KitSpinner(ALBUM_ICON_SIZE, Color.White)
                    } else {
                        KitIcon("images", ALBUM_ICON_SIZE, Color.White)
                    }
                    KitText(
                        stringResource(
                            if (decodingPhoto) R.string.contacts_scan_decoding else R.string.contacts_scan_from_photos
                        ),
                        style = kitStyle(theme.size_button, FontWeight.SemiBold, Color.White, LINE_TITLE)
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannerPermissionPrompt(
    cameraUnavailable: Boolean,
    onAllowCamera: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    val cardShape = RoundedCornerShape(theme.radius_lg.dp)
    Column(
        modifier
            .widthIn(max = PROMPT_MAX_WIDTH.dp)
            .fillMaxWidth()
            .clip(cardShape)
            .background(Color.White.copy(alpha = PROMPT_CARD_BG_ALPHA))
            .border(STROKE_WIDTH.dp, Color.White.copy(alpha = PROMPT_CARD_BORDER_ALPHA), cardShape)
            .padding(PROMPT_PAD.dp)
            .testTag("qr-scanner-permission-card"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(theme.gap.dp)
    ) {
        Box(
            Modifier
                .size(PROMPT_ICON_BADGE.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = PROMPT_ICON_BG_ALPHA)),
            contentAlignment = Alignment.Center
        ) {
            KitIcon(if (cameraUnavailable) "camera-off" else "camera", PROMPT_ICON_SIZE, Color.White)
        }
        KitText(
            stringResource(R.string.contacts_scan_permission_title),
            textAlign = TextAlign.Center,
            style = kitStyle(theme.size_title, FontWeight.SemiBold, Color.White, LINE_TITLE)
        )
        KitText(
            stringResource(
                if (cameraUnavailable) R.string.contacts_scan_camera_unavailable else R.string.contacts_scan_permission_body
            ),
            textAlign = TextAlign.Center,
            style = kitStyle(theme.size_body, FontWeight.Normal, Color.White.copy(alpha = HINT_ALPHA), LINE_BODY)
        )
        if (!cameraUnavailable) {
            Spacer(Modifier.height((theme.gap / 4).dp))
            KitButton(
                stringResource(R.string.contacts_scan_permission_allow),
                onAllowCamera,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Primary,
                tag = "qr-scanner-allow-camera"
            )
            KitButton(
                stringResource(R.string.contacts_scan_permission_settings),
                onOpenSettings,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Secondary,
                tag = "qr-scanner-open-settings"
            )
        }
    }
}

private fun decodeUriBitmap(context: Context, uri: Uri): String? = runCatching {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > MAX_ALBUM_EDGE) {
            val scale = MAX_ALBUM_EDGE.toFloat() / longest.toFloat()
            decoder.setTargetSize(
                (info.size.width * scale).toInt().coerceAtLeast(1),
                (info.size.height * scale).toInt().coerceAtLeast(1)
            )
        }
    }
    try {
        QrCodeDecoder.decodeBitmap(bitmap)
    } finally {
        bitmap.recycle()
    }
}.getOrNull()

private const val MAX_ALBUM_EDGE = 1600
private const val INVALID_DEBOUNCE_MS = 2_000L
private const val ERROR_DISPLAY_MS = 3_000L

private const val TOP_BAR_PAD_V = 12f
private const val BOTTOM_AREA_PAD_V = 28f
private const val CIRCLE_BUTTON_SIZE = 44f
private const val TOP_ICON_SIZE = 20f
private const val ALBUM_ICON_SIZE = 18f
private const val ERROR_ICON_SIZE = 16f
private const val STROKE_WIDTH = 1f
private const val PILL_PAD_V = 8f
private const val ALBUM_PILL_PAD_H = 20f
private const val ALBUM_PILL_PAD_V = 12f
private const val PROMPT_MAX_WIDTH = 340f
private const val PROMPT_PAD = 24f
private const val PROMPT_ICON_BADGE = 56f
private const val PROMPT_ICON_SIZE = 26f
private const val LINE_TITLE = 1.3f
private const val LINE_BODY = 1.45f
private const val LINE_SECONDARY = 1.4f
private const val HINT_ALPHA = 0.86f
private const val ALBUM_PILL_BG_ALPHA = 0.18f
private const val ALBUM_PILL_BORDER_ALPHA = 0.28f
private const val ERROR_BORDER_ALPHA = 0.4f
private const val PROMPT_CARD_BG_ALPHA = 0.12f
private const val PROMPT_CARD_BORDER_ALPHA = 0.2f
private const val PROMPT_ICON_BG_ALPHA = 0.14f
