package io.github.luissuarez.frama.mobile.platform

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure CameraX + ZXing QR viewfinder for scanning the living-room Android TV LAN pairing QR code
 * (`http://<tv-lan-ip>:<port>/pair/<token>`). Uses zero proprietary Play Services.
 *
 * [onQrScanned] returns `true` when the scanned payload is accepted (stops further scans) or
 * `false` when an unrelated QR code was scanned (throttled retry without closing the viewfinder).
 */
@Composable
fun TvQrScannerView(
    onQrScanned: (String) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) {
            cameraError = "未获得相机权限，可直接在下方粘贴电视配服地址"
        }
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val grantedNow = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                if (grantedNow != hasCameraPermission) {
                    hasCameraPermission = grantedNow
                    if (grantedNow) {
                        cameraError = null
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val containerHeight = if (hasCameraPermission) 168.dp else 108.dp
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(containerHeight)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0E0E14))
            .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (!hasCameraPermission) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = cameraError ?: "需要相机权限以扫描客厅 Android TV 屏幕上的配服二维码",
                    color = Color(0xFFA8A8B8),
                    fontSize = 12.5.sp,
                )
                androidx.compose.foundation.layout.Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF08080A),
                        ),
                    ) {
                        Text(
                            text = "开启相机扫码",
                            color = Color(0xFF08080A),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (cameraError != null) {
                        Button(
                            onClick = {
                                runCatching {
                                    val intent = android.content.Intent(
                                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.fromParts("package", context.packageName, null),
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(intent)
                                }
                            },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0x1CFFFFFF),
                                contentColor = Color(0xFFF4F4F8),
                            ),
                        ) {
                            Text(
                                text = "前往设置",
                                color = Color(0xFFF4F4F8),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        } else {
            val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
            val delivered = remember { AtomicBoolean(false) }
            val lastInvalidAtMs = remember { AtomicLong(0L) }
            val disposed = remember { AtomicBoolean(false) }
            val boundProviderRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
            val boundPreviewRef = remember { AtomicReference<Preview?>(null) }
            val boundAnalysisRef = remember { AtomicReference<ImageAnalysis?>(null) }

            DisposableEffect(Unit) {
                onDispose {
                    disposed.set(true)
                    val analysis = boundAnalysisRef.getAndSet(null)
                    val preview = boundPreviewRef.getAndSet(null)
                    val provider = boundProviderRef.getAndSet(null)
                    runCatching { analysis?.clearAnalyzer() }
                    runCatching {
                        val useCases = listOfNotNull(preview, analysis).toTypedArray()
                        if (useCases.isNotEmpty()) {
                            provider?.unbind(*useCases)
                        } else {
                            provider?.unbindAll()
                        }
                    }
                    analyzerExecutor.shutdownNow()
                }
            }

            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }
                    val providerFuture = ProcessCameraProvider.getInstance(ctx)
                    providerFuture.addListener(
                        {
                            if (disposed.get()) return@addListener
                            runCatching {
                                val cameraProvider = providerFuture.get()
                                if (disposed.get()) return@addListener
                                val preview = Preview.Builder().build().also {
                                    it.surfaceProvider = previewView.surfaceProvider
                                }
                                val reader = MultiFormatReader().apply {
                                    setHints(
                                        mapOf(
                                            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                                            DecodeHintType.TRY_HARDER to true,
                                        ),
                                    )
                                }
                                val analysis = ImageAnalysis.Builder()
                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                    .build()
                                    .also { imageAnalysis ->
                                        imageAnalysis.setAnalyzer(analyzerExecutor) { image ->
                                            val decoded = try {
                                                if (disposed.get()) null else decodeQrFromImageProxy(image, reader)
                                            } catch (_: Throwable) {
                                                null
                                            } finally {
                                                runCatching { image.close() }
                                            }
                                            if (!decoded.isNullOrBlank() &&
                                                !disposed.get() &&
                                                !delivered.get()
                                            ) {
                                                val nowMs = System.currentTimeMillis()
                                                if (nowMs - lastInvalidAtMs.get() >= 1_200L &&
                                                    delivered.compareAndSet(false, true)
                                                ) {
                                                    previewView.post {
                                                        if (disposed.get()) return@post
                                                        val accepted = onQrScanned(decoded)
                                                        if (!accepted) {
                                                            lastInvalidAtMs.set(System.currentTimeMillis())
                                                            delivered.set(false)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                if (disposed.get()) {
                                    runCatching { analysis.clearAnalyzer() }
                                    return@addListener
                                }
                                cameraProvider.unbindAll()
                                cameraProvider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis,
                                )
                                boundProviderRef.set(cameraProvider)
                                boundPreviewRef.set(preview)
                                boundAnalysisRef.set(analysis)
                                if (disposed.get()) {
                                    runCatching { analysis.clearAnalyzer() }
                                    runCatching { cameraProvider.unbind(preview, analysis) }
                                }
                            }.onFailure {
                                if (!disposed.get()) {
                                    cameraError = "相机初始化失败，请检查相机权限或直接填写下方电视配服地址"
                                }
                            }
                        },
                        ContextCompat.getMainExecutor(ctx),
                    )
                    previewView
                },
            )

            // Properly proportioned square amber-gold QR viewfinder with clean breathing margin
            Box(
                modifier = Modifier
                    .size(124.dp)
                    .border(2.dp, Color(0xCCF5C542), RoundedCornerShape(14.dp)),
            )

            cameraError?.let { err ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xD90E0E14))
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = err, color = Color(0xFFFF9C9C), fontSize = 12.5.sp)
                }
            }
        }
    }
}

private fun decodeQrFromImageProxy(image: ImageProxy, reader: MultiFormatReader): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    if (width <= 0 || height <= 0) return null
    val buffer = plane.buffer
    val rawBytes = ByteArray(buffer.remaining())
    buffer.get(rawBytes)
    val compactLuma = extractCompactLumaPlane(
        src = rawBytes,
        width = width,
        height = height,
        rowStride = plane.rowStride,
        pixelStride = plane.pixelStride,
    ) ?: return null
    return try {
        val source = PlanarYUVLuminanceSource(
            compactLuma,
            width,
            height,
            0,
            0,
            width,
            height,
            false,
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        reader.decodeWithState(bitmap).text
    } catch (_: Throwable) {
        null
    } finally {
        reader.reset()
    }
}

/**
 * Safely repack a CameraX `YUV_420_888` Y plane (where `rowStride > width` and many Qualcomm /
 * Samsung HALs omit trailing row padding on the final scanline) into a tight `width * height`
 * buffer so `PlanarYUVLuminanceSource` NEVER throws `IllegalArgumentException` or OOB.
 */
internal fun extractCompactLumaPlane(
    src: ByteArray,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int = 1,
): ByteArray? {
    if (width <= 0 || height <= 0 || rowStride < width || pixelStride <= 0) return null
    val minRequired = (height - 1).toLong() * rowStride.toLong() + (width - 1).toLong() * pixelStride.toLong() + 1L
    if (src.size.toLong() < minRequired) return null
    if (rowStride == width && pixelStride == 1) {
        return if (src.size == width * height) src else src.copyOf(width * height)
    }
    val out = ByteArray(width * height)
    if (pixelStride == 1) {
        for (row in 0 until height) {
            System.arraycopy(src, row * rowStride, out, row * width, width)
        }
    } else {
        var dstIdx = 0
        for (row in 0 until height) {
            var srcIdx = row * rowStride
            for (col in 0 until width) {
                out[dstIdx++] = src[srcIdx]
                srcIdx += pixelStride
            }
        }
    }
    return out
}
