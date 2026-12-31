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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.shadow.agent.AppContainer
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.ui.common.CameraFpsPreference
import com.shadow.agent.ui.theme.LocalShadowPalette
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch

/**
 * Camera tab (v1.5.21 UI cleanup): large vertical 4:3
 * viewfinder, at most one tiny badge, Flip/Flash/Freeze row
 * and a Start Live Vision / Stop primary button. The FPS
 * selector lives in Settings -> Gemini API & Voice
 * (CameraFpsPreference); no FPS buttons or dev text here.
 * CameraX preview streaming RAM-only JPEG frames (<=720 px,
 * ~60% quality) into the existing Gemini Live session via
 * sendScreenImage. No ImageCapture use case, no Gallery or
 * disk writes. Every Bitmap is recycled and every ImageProxy
 * closed in finally. Unbinds on dispose / ON_STOP / severe
 * thermal tier and rebinds on ON_START / thermal recovery /
 * Start-while-unbound; async binds are generation-guarded so
 * leaving the tab can never leave the sensor on.
 */
/**
 * Hoisted Camera-tab state (v1.5.22): owned by the root so
 * lens/flash/frozen frame survive tab switches, while the
 * sensor itself is strictly bound only while the tab is
 * visible ([active] + [generation] guard every async bind).
 * Streaming never survives leaving the tab — on return the
 * preview rebinds and the user presses Start again, so the
 * badge can never claim Live Vision for a dead sensor.
 */
internal class CameraTabState {
    val lensState = mutableStateOf(CameraFrameLogic.Lens.BACK)
    val flashOnState = mutableStateOf(false)
    val hasFlashUnitState = mutableStateOf(false)
    val streamingState = mutableStateOf(false)
    val frozenState = mutableStateOf(false)
    val frozenBitmapState = mutableStateOf<Bitmap?>(null)
    val statusState = mutableStateOf<String?>(null)
    val boundState = mutableStateOf(false)
    val framesSentState = mutableStateOf(0L)
    val framesDroppedState = mutableStateOf(0L)
    val bindEpochState = mutableStateOf(0)
    val thermalBlockedState = mutableStateOf(false)

    /** True only while the Camera tab is composed/visible. */
    val active = AtomicBoolean(false)

    /**
     * Bumped on leave / ON_STOP / thermal / every new bind
     * attempt. An async provider callback from an older
     * generation must not bind (sensor-after-leave bug).
     */
    val generation = AtomicInteger(0)

    @Volatile var provider: ProcessCameraProvider? = null
    @Volatile var camera: Camera? = null
    @Volatile var fpsMirror: Float = 1.0f
    @Volatile var connectedMirror: Boolean = false
    val lastAttemptMs = AtomicLong(-1L)
    val freezeRequested = AtomicBoolean(false)
    val sentCount = AtomicLong(0L)
    val droppedCount = AtomicLong(0L)

    private var scopeRef: CoroutineScope? = null
    val scope: CoroutineScope
        get() = synchronized(this) {
            scopeRef ?: CoroutineScope(
                SupervisorJob() + Dispatchers.Main.immediate
            ).also { scopeRef = it }
        }

    fun noteSent() {
        framesSentState.value = sentCount.incrementAndGet()
    }

    fun noteDropped() {
        framesDroppedState.value =
            droppedCount.incrementAndGet()
    }

    fun resetFrameCounters() {
        sentCount.set(0L)
        droppedCount.set(0L)
        framesSentState.value = 0L
        framesDroppedState.value = 0L
        lastAttemptMs.set(-1L)
    }
}

@Composable
internal fun CameraScreen(
    container: AppContainer,
    state: CameraTabState = remember { CameraTabState() }
) {
    val context = LocalContext.current
    val palette = LocalShadowPalette.current
    val scope = state.scope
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
    var lens by state.lensState
    var flashOn by state.flashOnState
    var hasFlashUnit by state.hasFlashUnitState
    var streaming by state.streamingState
    var frozen by state.frozenState
    var frozenBitmap by state.frozenBitmapState
    // FPS chosen in Settings; re-read on every Camera entry.
    val fps = remember(context) {
        CameraFrameLogic.clampFps(
            CameraFpsPreference.load(context)
        )
    }
    // One tiny badge only: an important short message, or
    // null when there is nothing to say (no dev text).
    var status by state.statusState
    var bound by state.boundState
    val framesSent by state.framesSentState
    val framesDropped by state.framesDroppedState
    var bindEpoch by state.bindEpochState
    var thermalBlocked by state.thermalBlockedState

    LaunchedEffect(fps) { state.fpsMirror = fps }
    LaunchedEffect(connection) {
        state.connectedMirror =
            connection == ConnectionState.CONNECTED
    }

    val thermalGuard = remember(context) {
        (context.applicationContext as?
            com.shadow.agent.ShadowApplication)?.thermalGuard
    }

    fun unbindAll() {
        runCatching { state.provider?.unbindAll() }
        state.camera = null
        bound = false
        hasFlashUnit = false
    }

    fun stopStreaming(message: String? = null) {
        streaming = false
        if (message != null) status = message
    }

    // Visible-only sensor (v1.5.22): leaving the tab flips
    // active off and invalidates any in-flight async bind
    // BEFORE unbinding, so a late provider callback can
    // never re-bind behind the user's back. The frozen
    // bitmap is kept in the hoisted state for the return.
    DisposableEffect(Unit) {
        state.active.set(true)
        onDispose {
            state.active.set(false)
            state.generation.incrementAndGet()
            streaming = false
            state.freezeRequested.set(false)
            unbindAll()
        }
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
        // Permission may have been granted in Settings while
        // this tab was away; re-check before prompting.
        permissionGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!permissionGranted) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Severe heat: stop streaming and unbind immediately.
    // When the phone cools, rebind the preview (streaming
    // stays off until the user presses Start again) instead
    // of leaving a black viewfinder forever (v1.5.22).
    LaunchedEffect(thermalGuard) {
        thermalGuard?.tier?.collect { tier ->
            if (tier == com.shadow.agent.core.ThermalTier.SEVERE) {
                if (!thermalBlocked) {
                    thermalBlocked = true
                    state.generation.incrementAndGet()
                    stopStreaming(
                        "Phone zyada garam hai — " +
                            "camera band kar diya."
                    )
                    unbindAll()
                }
            } else if (thermalBlocked) {
                thermalBlocked = false
                status = null
                bindEpoch++
            }
        }
    }

    // ON_STOP unbinds (sensor off in background); ON_START
    // rebinds (v1.5.22 — before, returning left a black
    // viewfinder with a Live badge and Stop->Start could
    // not recover because nothing ever rebound).
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    state.generation.incrementAndGet()
                    streaming = false
                    state.freezeRequested.set(false)
                    unbindAll()
                }
                Lifecycle.Event.ON_START -> {
                    if (state.active.get()) bindEpoch++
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

    // (Re)bind on permission / lens / rebind epoch (ON_START,
    // thermal recovery, Start-while-unbound). Every attempt
    // takes a generation; the async provider callback binds
    // only if this attempt is still current, the tab is still
    // visible and the lifecycle is started — otherwise the
    // sensor stays off (v1.5.22 leave-tab/ON_STOP races).
    LaunchedEffect(permissionGranted, lens, bindEpoch) {
        if (!permissionGranted || activity == null) {
            return@LaunchedEffect
        }
        if (thermalGuard?.tier?.value ==
            com.shadow.agent.core.ThermalTier.SEVERE
        ) {
            thermalBlocked = true
            status = "Phone zyada garam hai — camera band hai."
            return@LaunchedEffect
        }
        val attempt = state.generation.incrementAndGet()
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                if (!CameraFrameLogic.bindAllowed(
                        screenActive = state.active.get(),
                        attemptGeneration = attempt,
                        currentGeneration = state.generation.get(),
                        lifecycleStarted = activity.lifecycle
                            .currentState
                            .isAtLeast(Lifecycle.State.STARTED)
                    )
                ) {
                    // Stale attempt: never bind. If this tab
                    // is gone, dispose already unbound; if a
                    // newer attempt exists, it owns binding.
                    return@addListener
                }
                runCatching {
                    val provider = future.get()
                    state.provider = provider
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(
                            previewView.surfaceProvider
                        )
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
                            state.freezeRequested
                                .compareAndSet(true, false) -> {
                                val bitmap = captureFrozenBitmap(
                                    imageProxy,
                                    thermalGuard?.policy
                                        ?.maxVisionPx
                                        ?: CameraFrameLogic
                                            .MAX_DIMENSION_PX
                                )
                                scope.launch(Dispatchers.Main) {
                                    if (!state.active.get()) {
                                        bitmap?.recycle()
                                    } else if (bitmap != null) {
                                        frozenBitmap?.recycle()
                                        frozenBitmap = bitmap
                                        frozen = true
                                        status = null
                                    } else {
                                        status =
                                            "Freeze nahi hua"
                                    }
                                }
                            }
                            CameraFrameLogic.shouldSendFrame(
                                nowMs = System.currentTimeMillis(),
                                lastSentMs =
                                    state.lastAttemptMs.get(),
                                fps = state.fpsMirror,
                                streaming =
                                    state.streamingState.value,
                                frozen = state.frozenState.value
                            ) -> {
                                state.lastAttemptMs.set(
                                    System.currentTimeMillis()
                                )
                                if (!state.connectedMirror) {
                                    // Honest drop accounting:
                                    // frames are NOT silently
                                    // discarded behind a Live
                                    // badge any more.
                                    state.noteDropped()
                                    imageProxy.close()
                                } else {
                                    val jpeg = captureJpeg(
                                        imageProxy,
                                        thermalGuard?.policy
                                            ?.maxVisionPx
                                            ?: CameraFrameLogic
                                                .MAX_DIMENSION_PX
                                    )
                                    val sent = jpeg != null &&
                                        container.geminiLiveClient
                                            .sendScreenImage(jpeg)
                                    if (sent) {
                                        state.noteSent()
                                    } else {
                                        state.noteDropped()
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
                    state.camera = camera
                    bound = true
                    hasFlashUnit = camera.cameraInfo.hasFlashUnit()
                    if (status?.startsWith(
                            "Camera khul nahi paya"
                        ) == true
                    ) {
                        status = null
                    }
                    if (CameraFrameLogic.flashEffective(
                            flashOn, hasFlashUnit
                        )
                    ) {
                        runCatching {
                            camera.cameraControl.enableTorch(true)
                        }
                    }
                }.onFailure {
                    bound = false
                    status = "Camera khul nahi paya: " +
                        (it.message ?: it.javaClass.simpleName)
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

    // Torch follows the toggle only when a flash unit exists.
    LaunchedEffect(flashOn, hasFlashUnit, lens, bound) {
        val camera = state.camera ?: return@LaunchedEffect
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
        // Large vertical 4:3 viewfinder, sized to the space
        // left above the controls (never pushes them off).
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            val viewfinderWidth = minOf(
                maxWidth, maxHeight * 0.75f
            )
            Box(
                modifier = Modifier
                    .width(viewfinderWidth)
                    .height(viewfinderWidth * (4f / 3f))
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (permissionGranted && activity != null) {
                    AndroidView(
                        factory = { previewView },
                        modifier = Modifier.fillMaxSize()
                    )
                    frozenBitmap?.takeIf {
                        !it.isRecycled
                    }?.let { bitmap ->
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Frozen frame",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    // At most one tiny badge, honest about
                    // state (v1.5.22): "Live Vision" only
                    // when frames are really being sent;
                    // connecting/disconnected/dropped frames
                    // are said out loud.
                    val actuallyLive =
                        CameraFrameLogic.isActuallyLive(
                            streaming = streaming,
                            bound = bound,
                            connected = connection ==
                                ConnectionState.CONNECTED,
                            framesSent = framesSent
                        )
                    val badge = CameraFrameLogic.liveBadge(
                        streaming = streaming,
                        bound = bound,
                        connected = connection ==
                            ConnectionState.CONNECTED,
                        framesSent = framesSent,
                        framesDropped = framesDropped,
                        frozen = frozen,
                        status = status
                    )
                    if (badge != null) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(12.dp)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    Color.Black.copy(
                                        alpha = 0.55f
                                    )
                                )
                                .padding(
                                    horizontal = 10.dp,
                                    vertical = 5.dp
                                ),
                            verticalAlignment =
                                Alignment.CenterVertically
                        ) {
                            if (actuallyLive) {
                                Box(
                                    Modifier.size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            Color(0xFFFF4D4D)
                                        )
                                )
                                Text(
                                    "  ",
                                    color = Color.White,
                                    fontSize = 11.sp
                                )
                            }
                            Text(
                                badge,
                                color = Color.White,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow =
                                    TextOverflow.Ellipsis
                            )
                        }
                    }
                } else {
                    Text(
                        "Camera permission chahiye — " +
                            "tap karke do",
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
        }

        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CameraControl(
                icon = Icons.Filled.Cameraswitch,
                label = "Flip",
                active = false
            ) {
                bound = false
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
                    status = null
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
                    status = null
                } else if (!bound) {
                    status = "Camera khul raha hai..."
                } else {
                    state.freezeRequested.set(true)
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Button(
            onClick = {
                if (streaming) {
                    stopStreaming()
                    status = null
                } else {
                    if (!permissionGranted) {
                        permissionLauncher.launch(
                            Manifest.permission.CAMERA
                        )
                        return@Button
                    }
                    if (connection !=
                        ConnectionState.CONNECTED
                    ) {
                        container.connectLive()
                    }
                    status = null
                    // Stop->Start after ON_STOP/thermal must
                    // recover: if the preview is unbound,
                    // force a rebind instead of streaming
                    // into a black viewfinder (v1.5.22).
                    if (!bound) bindEpoch++
                    state.resetFrameCounters()
                    streaming = true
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
                    "  Stop"
                } else {
                    "  Start Live Vision"
                },
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }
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
