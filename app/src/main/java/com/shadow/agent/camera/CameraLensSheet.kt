package com.shadow.agent.camera

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import com.shadow.agent.ocr.OcrFrameHolder
import com.shadow.agent.ocr.OcrLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * RAM-only CameraX lens sheet (v1.5.6, "see_camera_frame" UI
 * action — deliberately NOT a Gemini tool; the model cannot open
 * the camera, only the user's tap / typed request can).
 *
 * Preview + ImageAnalysis (YUV_420_888, KEEP_ONLY_LATEST). A frame
 * is converted only on explicit shutter tap: imageProxy.toBitmap()
 * on Dispatchers.Default, rotated, downscaled to <=720 px, JPEG
 * ~60% in RAM, handed to [onCaptureJpeg] (GeminiLiveClient
 * sendScreenImage path). bitmap.recycle() + imageProxy.close()
 * always run in finally. Zero disk writes, zero Gallery photos.
 *
 * Thermal/battery guard: 60 s idle auto-unbind (CameraIdleTimer)
 * and immediate unbindAll() on lifecycle ON_STOP / dispose.
 */
@Composable
fun CameraLensSheet(
    onDismiss: () -> Unit,
    /** Returns true when the JPEG reached the Live session. */
    onCaptureJpeg: (ByteArray) -> Boolean
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findComponentActivity() }
    val scope = rememberCoroutineScope()
    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var status by remember {
        mutableStateOf("Kitab/notebook par camera rakho, phir shutter dabao.")
    }
    val captureRequested = remember { AtomicBoolean(false) }
    // Latest callback: bind-time capture would freeze stale
    // connection state from when the sheet first composed.
    val captureCallback = rememberUpdatedState(onCaptureJpeg)
    val idleTimer = remember { CameraIdleTimer() }
    // Async-bind guard (v1.5.22): closing the sheet (or
    // ON_STOP) before the provider future completes must not
    // bind the sensor afterwards. Same generation pattern as
    // the Camera tab.
    val bindState = remember {
        object {
            val active = AtomicBoolean(false)
            val generation = AtomicInteger(0)
            @Volatile var provider: ProcessCameraProvider? = null
        }
    }
    var bindEpoch by remember { mutableStateOf(0) }

    fun unbindAll() {
        runCatching { bindState.provider?.unbindAll() }
        bindState.provider = null
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (!granted) {
            status = "Camera permission nahi mili. Bina iske photo " +
                "nahi le sakta — chaaho to sawal type kar do."
        }
    }

    LaunchedEffect(Unit) {
        idleTimer.start(System.currentTimeMillis())
        if (!permissionGranted) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Thermal guard (v1.5.11): SEVERE heat unbinds CameraX and
    // closes the sheet immediately; MODERATE caps frames at
    // 480px via the policy read at bind/capture time below.
    val thermalGuard = remember(context) {
        (context.applicationContext as?
            com.shadow.agent.ShadowApplication)?.thermalGuard
    }
    LaunchedEffect(thermalGuard) {
        thermalGuard?.tier?.collect { tier ->
            if (tier == com.shadow.agent.core
                    .ThermalTier.SEVERE
            ) {
                bindState.active.set(false)
                bindState.generation.incrementAndGet()
                unbindAll()
                onDismiss()
            }
        }
    }

    // 60 s idle auto-unbind + close.
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            if (idleTimer.shouldUnbind(System.currentTimeMillis())) {
                bindState.active.set(false)
                bindState.generation.incrementAndGet()
                unbindAll()
                onDismiss()
                break
            }
        }
    }

    // Visible-only sensor: dispose invalidates in-flight
    // binds first, then unbinds.
    DisposableEffect(Unit) {
        bindState.active.set(true)
        onDispose {
            bindState.active.set(false)
            bindState.generation.incrementAndGet()
            captureRequested.set(false)
            unbindAll()
        }
    }

    // Immediate unbind on ON_STOP; rebind on ON_START so
    // returning to the sheet is not a black preview.
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    bindState.generation.incrementAndGet()
                    captureRequested.set(false)
                    unbindAll()
                }
                Lifecycle.Event.ON_START -> {
                    if (bindState.active.get()) bindEpoch++
                }
                else -> Unit
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose {
            activity?.lifecycle?.removeObserver(observer)
        }
    }

    val previewView = remember { PreviewView(context) }

    // (Re)bind effect: permission grant, ON_START recovery.
    LaunchedEffect(permissionGranted, bindEpoch) {
        if (!permissionGranted || activity == null) {
            return@LaunchedEffect
        }
        if (thermalGuard?.tier?.value ==
            com.shadow.agent.core.ThermalTier.SEVERE
        ) {
            return@LaunchedEffect
        }
        val attempt = bindState.generation.incrementAndGet()
        bindCamera(
            context = context,
            activity = activity,
            previewView = previewView,
            captureRequested = captureRequested,
            maxDimensionPx = {
                thermalGuard?.policy?.maxVisionPx
                    ?: CameraLogic.MAX_DIMENSION_PX
            },
            shouldBind = {
                CameraFrameLogic.bindAllowed(
                    screenActive = bindState.active.get(),
                    attemptGeneration = attempt,
                    currentGeneration =
                        bindState.generation.get(),
                    lifecycleStarted = activity.lifecycle
                        .currentState
                        .isAtLeast(Lifecycle.State.STARTED)
                )
            },
            onProvider = { provider ->
                bindState.provider = provider
            },
            onCaptured = { jpeg ->
                if (!bindState.active.get()) {
                    return@bindCamera
                }
                // v1.5.7: one-shot RAM frame for
                // extract_text_from_image (source=camera);
                // consumed by first OCR, expires in 5 min.
                if (jpeg != null) {
                    OcrFrameHolder.deposit(
                        OcrLogic.Source.CAMERA, jpeg
                    )
                }
                scope.launch(Dispatchers.Main) {
                    if (!bindState.active.get()) {
                        return@launch
                    }
                    idleTimer.touch(System.currentTimeMillis())
                    if (jpeg != null &&
                        captureCallback.value(jpeg)
                    ) {
                        onDismiss()
                    } else {
                        status = "Photo Nova tak nahi gaya — " +
                            "pehle Nova connect karo, phir " +
                            "dobara shutter dabao."
                    }
                }
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable { onDismiss() },
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xFF141416))
                .clickable(enabled = false) {}
                .padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Camera lens",
                color = Color(0xFFFAFAFA),
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                status,
                color = Color(0xFF8E8E93),
                fontSize = 13.sp
            )
            Spacer(Modifier.height(14.dp))
            if (permissionGranted && activity != null) {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .clickable {
                            idleTimer.touch(
                                System.currentTimeMillis()
                            )
                        }
                )
                Spacer(Modifier.height(16.dp))
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFFAFAFA))
                        .semantics {
                            contentDescription = "see_camera_frame"
                        }
                        .clickable {
                            idleTimer.touch(System.currentTimeMillis())
                            status = "Photo le raha hun..."
                            captureRequested.set(true)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF141416))
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Shutter — sirf ek photo, RAM me hi rahega",
                    color = Color(0xFF8E8E93),
                    fontSize = 12.sp
                )
            } else if (!permissionGranted) {
                Text(
                    "Camera permission chahiye",
                    color = Color(0xFFF5B841),
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable {
                        permissionLauncher.launch(
                            Manifest.permission.CAMERA
                        )
                    }
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "Band karo",
                color = Color(0xFF8E8E93),
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onDismiss() }
            )
        }
    }
}

internal fun Context.findComponentActivity(): ComponentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        current = current.baseContext
    }
    return current as? ComponentActivity
}

private fun bindCamera(
    context: Context,
    activity: ComponentActivity,
    previewView: PreviewView,
    captureRequested: AtomicBoolean,
    maxDimensionPx: () -> Int = { CameraLogic.MAX_DIMENSION_PX },
    shouldBind: () -> Boolean = { true },
    onProvider: (ProcessCameraProvider) -> Unit,
    onCaptured: (ByteArray?) -> Unit
) {
    val future = ProcessCameraProvider.getInstance(context)
    future.addListener(
        {
            // Sheet closed / stopped / superseded while the
            // provider was loading: do not bind the sensor.
            if (!shouldBind()) return@addListener
            runCatching {
                val provider = future.get()
                onProvider(provider)
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setOutputImageFormat(
                        ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888
                    )
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                    )
                    .build()
                analysis.setAnalyzer(
                    Dispatchers.Default.asExecutor()
                ) { imageProxy ->
                    if (captureRequested.compareAndSet(true, false)) {
                        onCaptured(
                            captureJpeg(
                                imageProxy, maxDimensionPx()
                            )
                        )
                    } else {
                        imageProxy.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(
                    activity,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            }.onFailure { onCaptured(null) }
        },
        ContextCompat.getMainExecutor(context)
    )
}

/**
 * One RAM-only frame: toBitmap -> rotate -> downscale <=720 px ->
 * JPEG 60. Every bitmap recycled and the proxy closed in finally.
 */
internal fun captureJpeg(
    imageProxy: ImageProxy,
    maxDimensionPx: Int = CameraLogic.MAX_DIMENSION_PX
): ByteArray? {
    var bitmap: Bitmap? = null
    var rotated: Bitmap? = null
    var scaled: Bitmap? = null
    return try {
        bitmap = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees
        rotated = if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )
        } else {
            bitmap
        }
        val (targetW, targetH) = CameraLogic.downscaledSize(
            rotated.width, rotated.height, maxDimensionPx
        )
        scaled = if (targetW != rotated.width ||
            targetH != rotated.height
        ) {
            Bitmap.createScaledBitmap(rotated, targetW, targetH, true)
        } else {
            rotated
        }
        val out = ByteArrayOutputStream()
        scaled.compress(
            Bitmap.CompressFormat.JPEG, CameraLogic.JPEG_QUALITY, out
        )
        out.toByteArray()
    } catch (t: Throwable) {
        null
    } finally {
        if (scaled != null && scaled !== rotated) scaled.recycle()
        if (rotated != null && rotated !== bitmap) rotated.recycle()
        bitmap?.recycle()
        imageProxy.close()
    }
}
