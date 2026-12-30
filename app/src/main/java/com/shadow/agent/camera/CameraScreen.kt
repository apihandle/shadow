package com.shadow.agent.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.shadow.agent.AppContainer
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.ui.theme.LocalShadowPalette
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch

/**
 * Camera tab (v1.5.19): CameraX preview (front/back switch,
 * torch toggle, freeze frame) streaming RAM-only JPEG frames
 * (<=720 px, ~60% quality, 0.5-1 FPS configurable) into the
 * existing Gemini Live session via sendScreenImage
 * (realtimeInput video path). No ImageCapture use case, no
 * Gallery writes, no disk writes. Every Bitmap is recycled and
 * every ImageProxy closed in finally (see captureJpeg /
 * captureFrozenBitmap). Unbinds on dispose / ON_STOP / severe
 * thermal tier.
 */
@Composable
fun CameraScreen(container: AppContainer) {
    val context = LocalContext.current
    val palette = LocalShadowPalette.current
    val scope = rememberCoroutineScope()
    val activity = remember(context) { context.findComponentActivity() }
    val connection by container.geminiLiveClient.connectionState
        .collectAsState()

    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var lens by remember { mutableStateOf(CameraFrameLogic.Lens.BACK) }
    var flashOn by remember { mutableStateOf(false) }
    var hasFlashUnit by remember { mutableStateOf(false) }
    var streaming by remember { mutableStateOf(false) }
    var frozen by remember { mutableStateOf(false) }
    var frozenBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var fps by remember { mutableStateOf(1.0f) }
    var framesSent by remember { mutableIntStateOf(0) }
    var status by remember {
        mutableStateOf(
            "Preview RAM-only hai. Streaming on karne par frame " +
                "Gemini Live ko jayega, Gallery me kuch nahi jayega."
        )
    }

    // Analyzer-thread view of UI state (volatile, never stale).
    val holder = remember {
        object {
            @Volatile var streaming = false
            @Volatile var frozen = false
            @Volatile var fps = 1.0f
            @Volatile var provider: ProcessCameraProvider? = null
            @Volatile var camera: Camera? = null
            val lastAttemptMs = AtomicLong(-1L)
            val freezeRequested = AtomicBoolean(false)
        }
    }
    LaunchedEffect(streaming, frozen, fps) {
        holder.streaming = streaming
        holder.frozen = frozen
        holder.fps = fps
    }

    val thermalGuard = remember(context) {
        (context.applicationContext as?
            com.shadow.agent.ShadowApplication)?.thermalGuard
    }

    fun unbindAll() {
        runCatching { holder.provider?.unbindAll() }
        holder.camera = null
    }

    fun stopStreaming(message: String? = null) {
        streaming = false
        holder.streaming = false
        if (message != null) status = message
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (!granted) {
            status = "Camera permission nahi mili. Bina iske " +
                "preview nahi chal sakta."
        }
    }

    LaunchedEffect(Unit) {
        if (!permissionGranted) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Severe heat: stop streaming and unbind immediately.
    LaunchedEffect(thermalGuard) {
        thermalGuard?.tier?.collect { tier ->
            if (tier == com.shadow.agent.core.ThermalTier.SEVERE) {
                stopStreaming(
                    "Phone zyada garam hai — camera band kar diya."
                )
                unbindAll()
            }
        }
    }

    val latestFrozenBitmap = rememberUpdatedState(frozenBitmap)
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                holder.streaming = false
                unbindAll()
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose {
            activity?.lifecycle?.removeObserver(observer)
            holder.streaming = false
            unbindAll()
            latestFrozenBitmap.value?.recycle()
        }
    }

    val previewView = remember { PreviewView(context) }

    // (Re)bind on permission / lens change.
    LaunchedEffect(permissionGranted, lens) {
        if (!permissionGranted || activity == null) return@LaunchedEffect
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                runCatching {
                    val provider = future.get()
                    holder.provider = provider
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setOutputImageFormat(
                            ImageAnalysis
                                .OUTPUT_IMAGE_FORMAT_YUV_420_888
                        )
                        .setBackpressureStrategy(
                            ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                        )
                        .build()
                    analysis.setAnalyzer(
                        Dispatchers.Default.asExecutor()
                    ) { imageProxy ->
                        when {
                            holder.freezeRequested
                                .compareAndSet(true, false) -> {
                                val bitmap = captureFrozenBitmap(
                                    imageProxy,
                                    thermalGuard?.policy
                                        ?.maxVisionPx
                                        ?: CameraFrameLogic
                                            .MAX_DIMENSION_PX
                                )
                                scope.launch(Dispatchers.Main) {
                                    if (bitmap != null) {
                                        frozenBitmap?.recycle()
                                        frozenBitmap = bitmap
                                        frozen = true
                                        holder.frozen = true
                                        status = "Frame freeze ho " +
                                            "gaya — streaming ruki " +
                                            "hui hai."
                                    } else {
                                        status = "Freeze nahi ho " +
                                            "paya, dobara try karo."
                                    }
                                }
                            }
                            CameraFrameLogic.shouldSendFrame(
                                nowMs = System.currentTimeMillis(),
                                lastSentMs = holder.lastAttemptMs.get(),
                                fps = holder.fps,
                                streaming = holder.streaming,
                                frozen = holder.frozen
                            ) -> {
                                holder.lastAttemptMs.set(
                                    System.currentTimeMillis()
                                )
                                val jpeg = captureJpeg(
                                    imageProxy,
                                    thermalGuard?.policy
                                        ?.maxVisionPx
                                        ?: CameraFrameLogic
                                            .MAX_DIMENSION_PX
                                )
                                if (jpeg != null &&
                                    container.geminiLiveClient
                                        .sendScreenImage(jpeg)
                                ) {
                                    scope.launch(Dispatchers.Main) {
                                        framesSent++
                                    }
                                }
                            }
                            else -> imageProxy.close()
                        }
                    }
                    provider.unbindAll()
                    val selector = if (
                        lens == CameraFrameLogic.Lens.BACK
                    ) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else {
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    }
                    val camera = provider.bindToLifecycle(
                        activity, selector, preview, analysis
                    )
                    holder.camera = camera
                    hasFlashUnit = camera.cameraInfo.hasFlashUnit()
                    if (CameraFrameLogic.flashEffective(
                            flashOn, hasFlashUnit
                        )
                    ) {
                        runCatching {
                            camera.cameraControl.enableTorch(true)
                        }
                    }
                }.onFailure {
                    status = "Camera khul nahi paya: " +
                        (it.message ?: it.javaClass.simpleName)
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

    // Torch follows the toggle only when a flash unit exists.
    LaunchedEffect(flashOn, hasFlashUnit, lens) {
        val camera = holder.camera ?: return@LaunchedEffect
        runCatching {
            camera.cameraControl.enableTorch(
                CameraFrameLogic.flashEffective(flashOn, hasFlashUnit)
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Text(
            "Camera",
            color = palette.textPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(4.dp))
        Text(status, color = palette.textSecondary, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            if (permissionGranted && activity != null) {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxSize()
                )
                frozenBitmap?.let { bitmap ->
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Frozen frame",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                if (streaming) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(8.dp).clip(CircleShape)
                                .background(Color(0xFFFF4D4D))
                        )
                        Text(
                            "  Live frame ${fps} FPS · $framesSent bheje",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                    }
                }
            } else {
                Text(
                    "Camera permission chahiye — tap karke do",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable {
                            permissionLauncher.launch(
                                Manifest.permission.CAMERA
                            )
                        }
                        .padding(20.dp)
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CameraControl(
                icon = Icons.Filled.Cameraswitch,
                label = if (lens == CameraFrameLogic.Lens.BACK) {
                    "Front"
                } else {
                    "Back"
                },
                active = false
            ) {
                lens = CameraFrameLogic.toggled(lens)
                if (lens == CameraFrameLogic.Lens.FRONT) {
                    flashOn = false
                }
            }
            CameraControl(
                icon = if (flashOn) {
                    Icons.Filled.FlashOn
                } else {
                    Icons.Filled.FlashOff
                },
                label = "Flash",
                active = CameraFrameLogic.flashEffective(
                    flashOn, hasFlashUnit
                )
            ) {
                if (!hasFlashUnit) {
                    status = "Is camera me flash nahi hai."
                    flashOn = false
                } else {
                    flashOn = !flashOn
                }
            }
            CameraControl(
                icon = if (frozen) {
                    Icons.Filled.PlayArrow
                } else {
                    Icons.Filled.Pause
                },
                label = if (frozen) "Unfreeze" else "Freeze",
                active = frozen
            ) {
                if (frozen) {
                    frozenBitmap?.recycle()
                    frozenBitmap = null
                    frozen = false
                    holder.frozen = false
                    status = "Freeze hat gaya."
                } else {
                    holder.freezeRequested.set(true)
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Frame rate:  ",
                color = palette.textSecondary,
                fontSize = 13.sp
            )
            CameraFrameLogic.FPS_OPTIONS.forEach { option ->
                val selected = fps == option
                Text(
                    "$option FPS",
                    color = if (selected) {
                        palette.onAccent
                    } else {
                        palette.textSecondary
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (selected) {
                                palette.accent
                            } else {
                                palette.surfaceRaised
                            }
                        )
                        .clickable {
                            fps = CameraFrameLogic.clampFps(option)
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Button(
            onClick = {
                if (streaming) {
                    stopStreaming("Streaming band kar di.")
                } else {
                    if (!permissionGranted) {
                        permissionLauncher.launch(
                            Manifest.permission.CAMERA
                        )
                        return@Button
                    }
                    if (connection != ConnectionState.CONNECTED) {
                        container.connectLive()
                        status = "Nova Live connect ho raha hai — " +
                            "connected hote hi frame jane lagenge."
                    } else {
                        status = "Frame Gemini Live ko ja rahe hain."
                    }
                    holder.lastAttemptMs.set(-1L)
                    streaming = true
                    holder.streaming = true
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (streaming) {
                    palette.safetyError
                } else {
                    palette.accent
                },
                contentColor = palette.onAccent
            ),
            shape = RoundedCornerShape(50),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                if (streaming) Icons.Filled.Stop
                else Icons.Filled.PlayArrow,
                contentDescription = null
            )
            Text(
                if (streaming) {
                    "  Streaming band karo"
                } else {
                    "  Nova ko dikhana shuru karo"
                },
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Frame sirf RAM me banta hai (max 720px JPEG), " +
                "Gallery/disk par kabhi save nahi hota.",
            color = palette.textSecondary,
            fontSize = 12.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
    }
}

@Composable
private fun CameraControl(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalShadowPalette.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(
                    if (active) palette.accent
                    else palette.surfaceRaised
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = if (active) palette.onAccent
                else palette.textPrimary
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(label, color = palette.textSecondary, fontSize = 12.sp)
    }
}

/**
 * One frozen frame kept in RAM for display: toBitmap -> rotate
 * -> downscale <=720 px. Intermediates recycled and the proxy
 * closed in finally; the returned bitmap is the caller's to
 * recycle on unfreeze/dispose.
 */
private fun captureFrozenBitmap(
    imageProxy: ImageProxy,
    maxDimensionPx: Int
): Bitmap? {
    var bitmap: Bitmap? = null
    var rotated: Bitmap? = null
    var scaled: Bitmap? = null
    var keep: Bitmap? = null
    return try {
        bitmap = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees
        rotated = if (rotation != 0) {
            val matrix = Matrix().apply {
                postRotate(rotation.toFloat())
            }
            Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height,
                matrix, true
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
        keep = scaled
        scaled
    } catch (t: Throwable) {
        null
    } finally {
        if (scaled != null && scaled !== keep &&
            scaled !== rotated
        ) {
            scaled.recycle()
        }
        if (rotated != null && rotated !== bitmap &&
            rotated !== keep
        ) {
            rotated.recycle()
        }
        if (bitmap != null && bitmap !== keep) bitmap.recycle()
        imageProxy.close()
    }
}
