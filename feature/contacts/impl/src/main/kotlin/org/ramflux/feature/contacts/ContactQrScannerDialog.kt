// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.designsystem.CoverAwareDialog
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitSpinner
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.QrCodeDecoder
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.kit.shapeOf
import org.ramflux.designsystem.rememberAppLockCheckedResult
import org.ramflux.feature.contacts.impl.R

/** First-party [TextureView] subclass for the Camera2 QR viewfinder (satisfies app-lock view host guard). */
private class ContactQrTextureView(context: Context) : TextureView(context)

@Composable
internal fun ContactQrScannerDialog(onScanned: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val theme = LocalRFTheme.current

    val latestOnScanned by rememberUpdatedState(onScanned)
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    var hasCameraPermission by remember { mutableStateOf(hasCameraGrant(context)) }
    var decodingPhoto by remember { mutableStateOf(false) }
    var isResumed by remember { mutableStateOf(true) }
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
        hasCameraPermission = granted || hasCameraGrant(context)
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
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    hasCameraPermission = hasCameraGrant(context)
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    isResumed = false
                    torchOn = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val controller = remember(context) {
        QrCameraController(
            context = context.applicationContext,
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
            }
        )
    }

    DisposableEffect(controller) {
        onDispose { controller.release() }
    }

    LaunchedEffect(controller, hasCameraPermission, isResumed) {
        if (hasCameraPermission && isResumed) {
            controller.startIfReady()
        } else {
            controller.stop()
        }
    }

    LaunchedEffect(controller, torchOn) {
        controller.setTorch(torchOn)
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
                AndroidView(
                    factory = { viewContext ->
                        ContactQrTextureView(viewContext).also { view ->
                            controller.attachTextureView(view)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                ScannerViewfinderOverlay(Modifier.fillMaxSize())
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
                ScannerCircleButton(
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
                    ScannerCircleButton(
                        description = torchDesc,
                        highlighted = torchOn,
                        tag = "qr-scanner-torch",
                        onClick = { torchOn = !torchOn }
                    ) {
                        TorchGlyph(active = torchOn)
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
private fun ScannerCircleButton(
    description: String,
    tag: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
    content: @Composable () -> Unit
) {
    val bg = if (highlighted) Color.White else Color.Black.copy(alpha = CIRCLE_BG_ALPHA)
    val border = if (highlighted) Color.White else Color.White.copy(alpha = CIRCLE_BORDER_ALPHA)
    Box(
        Modifier
            .size(CIRCLE_BUTTON_SIZE.dp)
            .clip(CircleShape)
            .background(bg)
            .border(STROKE_WIDTH.dp, border, CircleShape)
            .semantics { contentDescription = description }
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun TorchGlyph(active: Boolean) {
    val tint = if (active) Color.Black else Color.White
    Canvas(Modifier.size(TOP_ICON_SIZE.dp)) {
        val w = size.width
        val h = size.height
        val bolt = Path().apply {
            moveTo(w * BOLT_X1, h * BOLT_Y1)
            lineTo(w * BOLT_X2, h * BOLT_Y2)
            lineTo(w * BOLT_X3, h * BOLT_Y2)
            lineTo(w * BOLT_X4, h * BOLT_Y3)
            lineTo(w * BOLT_X5, h * BOLT_Y4)
            lineTo(w * BOLT_X6, h * BOLT_Y4)
            close()
        }
        drawPath(
            path = bolt,
            color = tint,
            style = Stroke(width = TORCH_STROKE.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
private fun ScannerViewfinderOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
        val cutout = (size.minDimension * VIEWFINDER_FRACTION).coerceIn(
            VIEWFINDER_MIN_DP.dp.toPx(),
            VIEWFINDER_MAX_DP.dp.toPx()
        )
        val left = (size.width - cutout) / 2f
        val top = (size.height - cutout) / 2f - VIEWFINDER_LIFT_DP.dp.toPx()
        val rect = Rect(left, top, left + cutout, top + cutout)
        val radius = VIEWFINDER_RADIUS_DP.dp.toPx()

        drawRect(Color.Black.copy(alpha = SCRIM_ALPHA))
        drawRoundRect(
            color = Color.Transparent,
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = CornerRadius(radius, radius),
            blendMode = BlendMode.Clear
        )

        // Subtle inner frame hairline.
        drawRoundRect(
            color = Color.White.copy(alpha = FRAME_HAIRLINE_ALPHA),
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = CornerRadius(radius, radius),
            style = Stroke(width = STROKE_WIDTH.dp.toPx())
        )

        // Crisp Grok Titanium corner brackets.
        val cornerLen = CORNER_LEN_DP.dp.toPx()
        val stroke = Stroke(width = CORNER_STROKE_DP.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val bracketColor = Color.White

        fun drawCorner(corner: Path) = drawPath(corner, bracketColor, style = stroke)

        drawCorner(
            Path().apply {
                moveTo(rect.left, rect.top + cornerLen)
                lineTo(rect.left, rect.top + radius)
                quadraticTo(rect.left, rect.top, rect.left + radius, rect.top)
                lineTo(rect.left + cornerLen, rect.top)
            }
        )
        drawCorner(
            Path().apply {
                moveTo(rect.right - cornerLen, rect.top)
                lineTo(rect.right - radius, rect.top)
                quadraticTo(rect.right, rect.top, rect.right, rect.top + radius)
                lineTo(rect.right, rect.top + cornerLen)
            }
        )
        drawCorner(
            Path().apply {
                moveTo(rect.left, rect.bottom - cornerLen)
                lineTo(rect.left, rect.bottom - radius)
                quadraticTo(rect.left, rect.bottom, rect.left + radius, rect.bottom)
                lineTo(rect.left + cornerLen, rect.bottom)
            }
        )
        drawCorner(
            Path().apply {
                moveTo(rect.right - cornerLen, rect.bottom)
                lineTo(rect.right - radius, rect.bottom)
                quadraticTo(rect.right, rect.bottom, rect.right, rect.bottom - radius)
                lineTo(rect.right, rect.bottom - cornerLen)
            }
        )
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

private fun hasCameraGrant(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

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

private class QrCameraController(
    private val context: Context,
    private val onTorchAvailable: (Boolean) -> Unit,
    private val onCameraUnavailable: (Boolean) -> Unit,
    private val onDecoded: (String) -> Boolean
) {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val delivered = AtomicBoolean(false)

    private var textureView: TextureView? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var viewWidth = 0
    private var viewHeight = 0

    private var handlerThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var previewSize: Size = Size(TARGET_PREVIEW_W, TARGET_PREVIEW_H)
    private var sensorOrientation = 90
    private var active = false
    private var torchEnabled = false
    private var supportsContinuousAf = false
    private var lastDecodeAt = 0L

    fun attachTextureView(view: TextureView) {
        synchronized(lock) {
            textureView = view
            if (view.isAvailable && view.surfaceTexture != null) {
                surfaceTexture = view.surfaceTexture
                viewWidth = view.width
                viewHeight = view.height
            }
        }
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                synchronized(lock) {
                    surfaceTexture = surface
                    viewWidth = width
                    viewHeight = height
                }
                startIfReady()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                synchronized(lock) {
                    viewWidth = width
                    viewHeight = height
                }
                applyPreviewTransform()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stop()
                synchronized(lock) {
                    if (surfaceTexture === surface) surfaceTexture = null
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        if (view.isAvailable) startIfReady()
    }

    @SuppressLint("MissingPermission")
    fun startIfReady() {
        val manager = context.getSystemService(CameraManager::class.java)
        if (manager == null) {
            mainHandler.post { onCameraUnavailable(true) }
            return
        }
        if (!hasCameraGrant(context)) return

        synchronized(lock) {
            if (active || surfaceTexture == null) return
            val cameraId = selectRearCamera(manager)
            if (cameraId == null) {
                mainHandler.post { onCameraUnavailable(true) }
                return
            }
            val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            if (characteristics == null) {
                mainHandler.post { onCameraUnavailable(true) }
                return
            }
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                mainHandler.post { onCameraUnavailable(true) }
                return
            }

            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val flashAvailable = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            supportsContinuousAf = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes

            previewSize = chooseBestSize(
                map.getOutputSizes(SurfaceTexture::class.java),
                TARGET_PREVIEW_W,
                TARGET_PREVIEW_H
            )
            val analysisSize = chooseBestSize(
                map.getOutputSizes(ImageFormat.YUV_420_888),
                TARGET_ANALYSIS_W,
                TARGET_ANALYSIS_H
            )

            mainHandler.post {
                onTorchAvailable(flashAvailable)
                onCameraUnavailable(false)
            }

            val thread = HandlerThread("rf-qr-scanner").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(
                analysisSize.width,
                analysisSize.height,
                ImageFormat.YUV_420_888,
                MAX_IMAGES
            )
            reader.setOnImageAvailableListener({ r -> processFrame(r) }, handler)

            handlerThread = thread
            backgroundHandler = handler
            imageReader = reader
            active = true

            applyPreviewTransform()

            val opened = runCatching {
                manager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            synchronized(lock) {
                                if (!active) {
                                    runCatching { camera.close() }
                                    return
                                }
                                cameraDevice = camera
                            }
                            openSession(camera)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            runCatching { camera.close() }
                            stop()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            runCatching { camera.close() }
                            stop()
                            mainHandler.post { onCameraUnavailable(true) }
                        }
                    },
                    handler
                )
            }.isSuccess

            if (!opened) {
                stopLocked()
                mainHandler.post { onCameraUnavailable(true) }
            }
        }
    }

    fun setTorch(enabled: Boolean) {
        synchronized(lock) {
            torchEnabled = enabled
            updateRepeatingRequestLocked()
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    fun release() {
        stop()
        synchronized(lock) {
            textureView?.surfaceTextureListener = null
            textureView = null
            surfaceTexture = null
        }
    }

    private fun openSession(camera: CameraDevice) {
        val surfaces: List<Surface>
        val handler: Handler
        synchronized(lock) {
            val st = surfaceTexture ?: return
            val reader = imageReader ?: return
            val bg = backgroundHandler ?: return
            if (!active) return
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface?.let { runCatching { it.release() } }
            val preview = Surface(st)
            previewSurface = preview
            surfaces = listOf(preview, reader.surface)
            handler = bg
        }
        @Suppress("DEPRECATION")
        runCatching {
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(lock) {
                            if (!active) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession?.let { runCatching { it.close() } }
                            captureSession = session
                            updateRepeatingRequestLocked()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                    }
                },
                handler
            )
        }.onFailure { stop() }
    }

    private fun updateRepeatingRequestLocked() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val preview = previewSurface?.takeIf { it.isValid } ?: return
        val readerSurface = imageReader?.surface?.takeIf { it.isValid } ?: return
        val handler = backgroundHandler ?: return
        runCatching {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.addTarget(readerSurface)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (supportsContinuousAf) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            session.setRepeatingRequest(builder.build(), null, handler)
        }
    }

    private fun processFrame(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            if (delivered.get()) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastDecodeAt < DECODE_INTERVAL_MS) return
            lastDecodeAt = now

            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val data = ByteArray(buffer.remaining())
            buffer.get(data)
            val decoded = QrCodeDecoder.decodeYuv420(data, plane.rowStride, image.width, image.height) ?: return
            mainHandler.post {
                if (delivered.get()) return@post
                if (onDecoded(decoded)) {
                    delivered.set(true)
                    stop()
                }
            }
        } finally {
            runCatching { image.close() }
        }
    }

    private fun applyPreviewTransform() {
        val view: TextureView
        val vw: Int
        val vh: Int
        val size: Size
        val orientation: Int
        synchronized(lock) {
            view = textureView ?: return
            vw = viewWidth
            vh = viewHeight
            size = previewSize
            orientation = sensorOrientation
        }
        if (vw <= 0 || vh <= 0 || size.width <= 0 || size.height <= 0) return
        val bufferW = if (orientation % HALF_TURN == QUARTER_TURN) size.height else size.width
        val bufferH = if (orientation % HALF_TURN == QUARTER_TURN) size.width else size.height
        val viewRatio = vw.toFloat() / vh.toFloat()
        val contentRatio = bufferW.toFloat() / bufferH.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (contentRatio > viewRatio) {
            scaleX = contentRatio / viewRatio
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewRatio / contentRatio
        }
        val matrix = Matrix().apply { setScale(scaleX, scaleY, vw / 2f, vh / 2f) }
        mainHandler.post { view.setTransform(matrix) }
    }

    private fun stopLocked() {
        active = false
        captureSession?.let { runCatching { it.close() } }
        captureSession = null
        cameraDevice?.let { runCatching { it.close() } }
        cameraDevice = null
        imageReader?.let { runCatching { it.close() } }
        imageReader = null
        previewSurface?.let { runCatching { it.release() } }
        previewSurface = null
        handlerThread?.let { runCatching { it.quitSafely() } }
        handlerThread = null
        backgroundHandler = null
    }

    private fun selectRearCamera(manager: CameraManager): String? {
        val ids = runCatching { manager.cameraIdList }.getOrNull().orEmpty()
        for (id in ids) {
            val facing = runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            }.getOrNull()
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
        }
        return ids.firstOrNull()
    }

    private fun chooseBestSize(sizes: Array<Size>?, targetW: Int, targetH: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(targetW, targetH)
        val bounded = sizes.filter { it.width <= MAX_CAMERA_W && it.height <= MAX_CAMERA_H }
        val pool = bounded.ifEmpty { sizes.toList() }
        val targetArea = targetW * targetH
        return pool.minByOrNull { abs(it.width * it.height - targetArea) } ?: Size(targetW, targetH)
    }
}

private const val TARGET_PREVIEW_W = 1280
private const val TARGET_PREVIEW_H = 720
private const val TARGET_ANALYSIS_W = 1280
private const val TARGET_ANALYSIS_H = 720
private const val MAX_CAMERA_W = 1920
private const val MAX_CAMERA_H = 1080
private const val MAX_ALBUM_EDGE = 1600
private const val MAX_IMAGES = 2
private const val DECODE_INTERVAL_MS = 180L
private const val INVALID_DEBOUNCE_MS = 2_000L
private const val ERROR_DISPLAY_MS = 3_000L
private const val HALF_TURN = 180
private const val QUARTER_TURN = 90

private const val TOP_BAR_PAD_V = 12f
private const val BOTTOM_AREA_PAD_V = 28f
private const val CIRCLE_BUTTON_SIZE = 44f
private const val TOP_ICON_SIZE = 20f
private const val ALBUM_ICON_SIZE = 18f
private const val ERROR_ICON_SIZE = 16f
private const val STROKE_WIDTH = 1f
private const val TORCH_STROKE = 1.8f
private const val PILL_PAD_V = 8f
private const val ALBUM_PILL_PAD_H = 20f
private const val ALBUM_PILL_PAD_V = 12f
private const val VIEWFINDER_FRACTION = 0.66f
private const val VIEWFINDER_MIN_DP = 220f
private const val VIEWFINDER_MAX_DP = 280f
private const val VIEWFINDER_LIFT_DP = 24f
private const val VIEWFINDER_RADIUS_DP = 20f
private const val CORNER_LEN_DP = 32f
private const val CORNER_STROKE_DP = 3.5f
private const val PROMPT_MAX_WIDTH = 340f
private const val PROMPT_PAD = 24f
private const val PROMPT_ICON_BADGE = 56f
private const val PROMPT_ICON_SIZE = 26f
private const val LINE_TITLE = 1.3f
private const val LINE_BODY = 1.45f
private const val LINE_SECONDARY = 1.4f
private const val SCRIM_ALPHA = 0.58f
private const val FRAME_HAIRLINE_ALPHA = 0.22f
private const val CIRCLE_BG_ALPHA = 0.48f
private const val CIRCLE_BORDER_ALPHA = 0.24f
private const val HINT_ALPHA = 0.86f
private const val ALBUM_PILL_BG_ALPHA = 0.18f
private const val ALBUM_PILL_BORDER_ALPHA = 0.28f
private const val ERROR_BORDER_ALPHA = 0.4f
private const val PROMPT_CARD_BG_ALPHA = 0.12f
private const val PROMPT_CARD_BORDER_ALPHA = 0.2f
private const val PROMPT_ICON_BG_ALPHA = 0.14f

private const val BOLT_X1 = 0.56f
private const val BOLT_Y1 = 0.12f
private const val BOLT_X2 = 0.22f
private const val BOLT_Y2 = 0.54f
private const val BOLT_X3 = 0.48f
private const val BOLT_X4 = 0.44f
private const val BOLT_Y3 = 0.88f
private const val BOLT_X5 = 0.78f
private const val BOLT_Y4 = 0.46f
private const val BOLT_X6 = 0.52f
