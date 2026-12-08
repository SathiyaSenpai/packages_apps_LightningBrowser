package com.lightning.browser.ui.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.lightning.browser.R
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

@Composable
fun QrScannerDialog(
    onResult: (String) -> Unit,
    onDismiss: () -> Unit,
    onUnavailable: () -> Unit,
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(context.mainLooper) }
    val latestOnResult by rememberUpdatedState(onResult)
    val latestOnUnavailable by rememberUpdatedState(onUnavailable)
    val delivered = remember { AtomicBoolean(false) }
    var torchEnabled by remember { mutableStateOf(false) }
    var hasFlash by remember { mutableStateOf(false) }
    var activeSession by remember { mutableStateOf<CameraCaptureSession?>(null) }
    var activePreviewRequestBuilder by remember { mutableStateOf<CaptureRequest.Builder?>(null) }
    var cameraHandler by remember { mutableStateOf<Handler?>(null) }

    val qrReader = remember {
        QRCodeReader()
    }
    val decodeHints = remember {
        mapOf(DecodeHintType.TRY_HARDER to true)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            var cameraDeviceRef by remember { mutableStateOf<CameraDevice?>(null) }
            var imageReaderRef by remember { mutableStateOf<ImageReader?>(null) }
            var handlerThreadRef by remember { mutableStateOf<HandlerThread?>(null) }

            DisposableEffect(Unit) {
                onDispose {
                    runCatching { activeSession?.close() }
                    runCatching { cameraDeviceRef?.close() }
                    runCatching { imageReaderRef?.close() }
                    runCatching { handlerThreadRef?.quitSafely() }
                    activeSession = null
                    cameraDeviceRef = null
                    imageReaderRef = null
                    handlerThreadRef = null
                }
            }

            AndroidView(
                factory = { ctx ->
                    val textureView = TextureView(ctx)
                    val thread = HandlerThread("QrScannerCamera").apply { start() }
                    val bgHandler = Handler(thread.looper)
                    handlerThreadRef = thread
                    cameraHandler = bgHandler

                    textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                            openQrCamera(
                                context = ctx,
                                textureView = textureView,
                                surfaceTexture = surfaceTexture,
                                viewWidth = width,
                                viewHeight = height,
                                bgHandler = bgHandler,
                                onCameraOpened = { device, reader, flashAvailable ->
                                    cameraDeviceRef = device
                                    imageReaderRef = reader
                                    mainHandler.post { hasFlash = flashAvailable }
                                },
                                onSessionReady = { session, builder ->
                                    mainHandler.post {
                                        activeSession = session
                                        activePreviewRequestBuilder = builder
                                    }
                                },
                                onFrame = { image ->
                                    if (delivered.get()) return@openQrCamera
                                    val decoded = decodeQrFromYuv(image, qrReader, decodeHints)
                                    if (!decoded.isNullOrBlank() && delivered.compareAndSet(false, true)) {
                                        mainHandler.post { latestOnResult(decoded.trim()) }
                                    }
                                },
                                onError = {
                                    mainHandler.post { latestOnUnavailable() }
                                },
                            )
                        }

                        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
                    }
                    textureView
                },
                modifier = Modifier.fillMaxSize(),
            )

            Canvas(modifier = Modifier.fillMaxSize()) {
                val frameSize = size.minDimension * 0.64f
                val left = (size.width - frameSize) / 2f
                val top = (size.height - frameSize) / 2f - 24.dp.toPx()
                val rect = Rect(left, top, left + frameSize, top + frameSize)
                val cutout = Path().apply {
                    addRoundRect(RoundRect(rect, CornerRadius(24.dp.toPx(), 24.dp.toPx())))
                }
                clipPath(cutout, clipOp = ClipOp.Difference) {
                    drawRect(Color.Black.copy(alpha = 0.56f))
                }
                val stroke = 3.5.dp.toPx()
                val cornerLen = 28.dp.toPx()
                val bracketColor = Color.White
                // Top-left
                drawLine(bracketColor, Offset(left, top + cornerLen), Offset(left, top), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(bracketColor, Offset(left, top), Offset(left + cornerLen, top), strokeWidth = stroke, cap = StrokeCap.Round)
                // Top-right
                drawLine(bracketColor, Offset(rect.right - cornerLen, top), Offset(rect.right, top), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(bracketColor, Offset(rect.right, top), Offset(rect.right, top + cornerLen), strokeWidth = stroke, cap = StrokeCap.Round)
                // Bottom-left
                drawLine(bracketColor, Offset(left, rect.bottom - cornerLen), Offset(left, rect.bottom), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(bracketColor, Offset(left, rect.bottom), Offset(left + cornerLen, rect.bottom), strokeWidth = stroke, cap = StrokeCap.Round)
                // Bottom-right
                drawLine(bracketColor, Offset(rect.right - cornerLen, rect.bottom), Offset(rect.right, rect.bottom), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(bracketColor, Offset(rect.right, rect.bottom), Offset(rect.right, rect.bottom - cornerLen), strokeWidth = stroke, cap = StrokeCap.Round)
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Surface(
                    onClick = onDismiss,
                    color = Color.Black.copy(alpha = 0.45f),
                    shape = CircleShape,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.dns_custom_cancel),
                            tint = Color.White,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.qr_scanner_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                if (hasFlash) {
                    Surface(
                        onClick = {
                            val next = !torchEnabled
                            torchEnabled = next
                            val builder = activePreviewRequestBuilder
                            val session = activeSession
                            val handler = cameraHandler
                            if (builder != null && session != null && handler != null) {
                                runCatching {
                                    builder.set(
                                        CaptureRequest.FLASH_MODE,
                                        if (next) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                                    )
                                    session.setRepeatingRequest(builder.build(), null, handler)
                                }
                            }
                        },
                        color = if (torchEnabled) Color.White.copy(alpha = 0.28f) else Color.Black.copy(alpha = 0.45f),
                        shape = CircleShape,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (torchEnabled) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                                contentDescription = stringResource(R.string.qr_scanner_torch),
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.size(44.dp))
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 72.dp, start = 24.dp, end = 24.dp),
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.55f),
                    shape = CircleShape,
                ) {
                    Text(
                        text = stringResource(R.string.qr_scanner_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@SuppressLint("MissingPermission")
private fun openQrCamera(
    context: Context,
    textureView: TextureView,
    surfaceTexture: SurfaceTexture,
    viewWidth: Int,
    viewHeight: Int,
    bgHandler: Handler,
    onCameraOpened: (CameraDevice, ImageReader, Boolean) -> Unit,
    onSessionReady: (CameraCaptureSession, CaptureRequest.Builder) -> Unit,
    onFrame: (android.media.Image) -> Unit,
    onError: () -> Unit,
) {
    val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: run {
        onError()
        return
    }
    val cameraId = manager.cameraIdList.firstOrNull { id ->
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    } ?: manager.cameraIdList.firstOrNull() ?: run {
        onError()
        return
    }

    val characteristics = manager.getCameraCharacteristics(cameraId)
    val flashAvailable = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
    val previewSize = chooseBestSize(previewSizes, 1280, 720)
    val analysisSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
    val analysisSize = chooseBestSize(analysisSizes, 640, 480)

    surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
    configurePreviewTransform(textureView, viewWidth, viewHeight, previewSize, sensorOrientation)

    val imageReader = ImageReader.newInstance(analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 2)
    imageReader.setOnImageAvailableListener({ reader ->
        val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
        try {
            onFrame(img)
        } finally {
            img.close()
        }
    }, bgHandler)

    runCatching {
        manager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    onCameraOpened(camera, imageReader, flashAvailable)
                    val previewSurface = Surface(surfaceTexture)
                    val readerSurface = imageReader.surface
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                        addTarget(readerSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(
                        listOf(previewSurface, readerSurface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                runCatching {
                                    session.setRepeatingRequest(builder.build(), null, bgHandler)
                                    onSessionReady(session, builder)
                                }.onFailure { onError() }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                onError()
                            }
                        },
                        bgHandler,
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    onError()
                }
            },
            bgHandler,
        )
    }.onFailure {
        imageReader.close()
        onError()
    }
}

private fun chooseBestSize(sizes: List<Size>, targetW: Int, targetH: Int): Size {
    if (sizes.isEmpty()) return Size(targetW, targetH)
    return sizes.minByOrNull { abs(it.width - targetW) + abs(it.height - targetH) } ?: sizes.first()
}

private fun configurePreviewTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    previewSize: Size,
    sensorOrientation: Int,
) {
    if (viewWidth == 0 || viewHeight == 0) return
    val matrix = Matrix()
    val bufferW = if (sensorOrientation == 90 || sensorOrientation == 270) previewSize.height else previewSize.width
    val bufferH = if (sensorOrientation == 90 || sensorOrientation == 270) previewSize.width else previewSize.height
    val scale = maxOf(viewWidth.toFloat() / bufferW, viewHeight.toFloat() / bufferH)
    val scaledW = bufferW * scale
    val scaledH = bufferH * scale
    matrix.setScale(scaledW / viewWidth, scaledH / viewHeight, viewWidth / 2f, viewHeight / 2f)
    textureView.post { textureView.setTransform(matrix) }
}

private fun decodeQrFromYuv(
    image: android.media.Image,
    reader: QRCodeReader,
    hints: Map<DecodeHintType, Any>,
): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val width = image.width
    val height = image.height
    val yData = ByteArray(width * height)
    if (rowStride == width) {
        buffer.get(yData, 0, width * height)
    } else {
        for (row in 0 until height) {
            buffer.position(row * rowStride)
            buffer.get(yData, row * width, width)
        }
    }
    val source = PlanarYUVLuminanceSource(yData, width, height, 0, 0, width, height, false)
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    return try {
        reader.decode(bitmap, hints).text
    } catch (_: Exception) {
        null
    } finally {
        reader.reset()
    }
}
