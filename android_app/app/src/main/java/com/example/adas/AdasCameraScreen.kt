package com.example.adas

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.adas.dms.DmsSourceState
import com.example.adas.dms.DriverAnalyzer
import com.example.adas.theme.AdasTheme
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import java.util.concurrent.Executors

/**
 * Full-screen camera preview with ADAS HUD layers stacked on top.
 *
 * The preview and overlay share a FIT_CENTER coordinate space. The alert banner
 * is drawn last, below the status bar and telemetry rows.
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun AdasCameraScreen(
    viewModel: AdasViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // GNSS: request location once, then stream fixes while the camera is on screen.
    val locationPermissions = rememberMultiplePermissionsState(
        listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    )
    val locationGranted = locationPermissions.permissions.any { it.status.isGranted }
    LaunchedEffect(Unit) {
        if (!locationGranted) locationPermissions.launchMultiplePermissionRequest()
    }
    val detections by viewModel.detections.collectAsState()
    val liveDms by viewModel.liveDms.collectAsState()
    val useGpu by viewModel.useGpuDelegate.collectAsState()
    val voiceWarnings by viewModel.voiceWarnings.collectAsState()
    val rec by viewModel.recorderState.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    var showEventLog by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    BackHandler(enabled = !showSettings) {
        if (showEventLog) showEventLog = false else onBack()
    }
    if (showEventLog) {
        if (rec.pending > 0 || rec.isRecording) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Saving event…", color = AdasTheme.colors.textPrimary)
            }
        } else {
            val uploadStatus by viewModel.uploadStatus.collectAsState()
            EventLogScreen(
                onBack = { showEventLog = false },
                uploadStatus = uploadStatus,
                onUploadClip = if (viewModel.localUploadEnabled) {
                    { directory -> viewModel.triggerClipUpload(directory) }
                } else null
            )
        }
        return
    }

    LifecycleStartEffect(locationGranted) {
        if (locationGranted) viewModel.startGnss()
        onStopOrDispose { viewModel.stopGnss() }
    }
    // Below the event-log return, so opening the log also ends any speech in progress.
    // Switching voice off cancels this effect, which stops speech and frees the engine.
    LaunchedEffect(lifecycleOwner, viewModel, voiceWarnings) {
        if (!voiceWarnings) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            playWarnings(context.applicationContext, viewModel)
        }
    }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            keepScreenOn = true
        }
    }
    LifecycleStartEffect(attempt, liveDms, useGpu, previewView) {
        val main = ContextCompat.getMainExecutor(context)
        val session = viewModel.startCamera()
        val roadWorker = Executors.newSingleThreadExecutor()
        val driverWorker = Executors.newSingleThreadExecutor()
        val accelerator = if (useGpu) InferenceEngine.Accelerator.GPU else InferenceEngine.Accelerator.CPU
        val engine = InferenceEngine(context.applicationContext, viewModel.confidenceThreshold, accelerator)
        val analyzer = FrameAnalyzer(engine, session, viewModel.eventRecorder, main, viewModel)
        val driver = DriverAnalyzer(
            onSample = { face, time -> main.execute { viewModel.onDriverFace(session, face, time) } },
            onError = { main.execute { viewModel.driverUnavailable(session) } }
        )
        val future = try {
            ProcessCameraProvider.getInstance(context)
        } catch (e: Exception) {
            android.util.Log.e("ADAS", "Camera provider unavailable", e)
            viewModel.cameraFailed(session)
            null
        }
        var bound: ProcessCameraProvider? = null
        var disposed = false
        val road = analysisUseCase()
        val front = analysisUseCase()
        if (liveDms) viewModel.driverStarting(session)
        future?.addListener({
            if (disposed) return@addListener
            try {
                val provider = future.get()
                bound = provider
                val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                road.setAnalyzer(roadWorker, analyzer)
                val back = CameraSelector.DEFAULT_BACK_CAMERA
                provider.unbindAll()
                var concurrent = false
                if (liveDms) {
                    try {
                        val pair = provider.availableConcurrentCameraInfos.first { group ->
                            group.any { it.lensFacing == CameraSelector.LENS_FACING_BACK } &&
                                group.any { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
                        }
                        front.setAnalyzer(driverWorker, driver)
                        val configs = pair.map { info ->
                            val group = UseCaseGroup.Builder()
                            if (info.lensFacing == CameraSelector.LENS_FACING_BACK) {
                                group.addUseCase(preview).addUseCase(road)
                            } else {
                                group.addUseCase(front)
                            }
                            ConcurrentCamera.SingleCameraConfig(info.cameraSelector, group.build(), lifecycleOwner)
                        }
                        provider.bindToLifecycle(configs)
                        concurrent = true
                    } catch (e: Exception) {
                        android.util.Log.w("ADAS", "Driver camera unavailable", e)
                        provider.unbindAll()
                        front.clearAnalyzer()
                        viewModel.driverUnavailable(session)
                    }
                }
                if (!concurrent) provider.bindToLifecycle(lifecycleOwner, back, preview, road)
            } catch (e: Exception) {
                android.util.Log.e("ADAS", "Camera startup failed", e)
                viewModel.cameraFailed(session)
                if (liveDms) viewModel.driverUnavailable(session)
            }
        }, main)
        onStopOrDispose {
            disposed = true
            viewModel.stopCamera(session)
            road.clearAnalyzer()
            front.clearAnalyzer()
            bound?.unbindAll()
            // Release native objects only after the last worker callback returns.
            roadWorker.execute {
                analyzer.close()
                engine.close()
            }
            driverWorker.execute { driver.close() }
            roadWorker.shutdown()
            driverWorker.shutdown()
        }
    }

    Box(modifier = modifier.fillMaxSize().background(AdasTheme.colors.background)) {

        // ── Layer 1: Camera feed ───────────────────────────────────────────────
        AndroidView(
            factory  = { previewView },
            modifier = Modifier.fillMaxSize()
        )

        // ── Layer 2: Detection overlay + scanline ──────────────────────────────
        DetectionOverlay(
            detections = detections,
            viewModel  = viewModel,
            modifier   = Modifier.fillMaxSize()
        )

        DriveHud(viewModel, locationGranted, onBack, onRetry = { attempt++ },
            onSettings = { showSettings = true }, onLog = { showEventLog = true })
    }

    if (showSettings) SettingsSheet(viewModel, onDismiss = { showSettings = false })
}

private fun analysisUseCase() = ImageAnalysis.Builder()
    .setResolutionSelector(
        androidx.camera.core.resolutionselector.ResolutionSelector.Builder().setResolutionStrategy(
            androidx.camera.core.resolutionselector.ResolutionStrategy(
                android.util.Size(640, 480),
                androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
            )
        ).build()
    )
    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
    .build()

/** Keep controls within system insets and let the Guard chip determine its own height. */
@Composable
internal fun DriveHud(
    viewModel: AdasViewModel, locationGranted: Boolean, onBack: () -> Unit,
    onRetry: () -> Unit, onSettings: () -> Unit, onLog: () -> Unit
) {
    val c = AdasTheme.colors
    val health by viewModel.health.collectAsState()
    val location by viewModel.location.collectAsState()
    val driverStatus by viewModel.dmsSourceState.collectAsState()
    val liveDms by viewModel.liveDms.collectAsState()
    val rec by viewModel.recorderState.collectAsState()
    val gps = location?.let { "GPS ±${it.accuracyM.toInt()} m" }
        ?: if (locationGranted) "GPS searching" else "GPS off"
    val status = when {
        rec.lastError != null -> rec.lastError
        rec.pending > 0 -> "Saving clip…"
        rec.isRecording -> "Recording"
        liveDms && driverStatus == DmsSourceState.ERROR -> "Driver camera unavailable"
        liveDms -> "Driver camera · ${driverStatus.name.lowercase()}"
        else -> null
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(Modifier.align(Alignment.TopCenter).widthIn(max = 620.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HudTopBar(viewModel, onBack)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Row(Modifier.background(c.glass, RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Glyph(Symbol.Pin, if (location == null) c.hudDim else c.cyan, Modifier.size(14.dp))
                    Text(gps, color = c.hudText, fontSize = 12.sp)
                }
                viewModel.guard.HudChip(Modifier)
            }
            when (health) {
                DetectorHealth.UNAVAILABLE, DetectorHealth.STALLED ->
                    Button(onClick = onRetry) { Text("Alerts off · ${health.label} · Retry") }
                DetectorHealth.RUNNING -> AlertBanner(viewModel)
                else -> Text("Starting detection…", color = c.hudText,
                    modifier = Modifier.background(c.glass, RoundedCornerShape(14.dp)).padding(12.dp))
            }
            ObdFeatureChips(viewModel)
        }
        Column(Modifier.align(Alignment.BottomCenter).widthIn(max = 460.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (status != null) Text(status, Modifier.background(c.glass, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp), color = c.amber, fontSize = 14.sp)
            HudBottomBar(viewModel, onSettings, onLog)
        }
    }
}
