package com.example.adas

import android.Manifest
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.adas.dms.DmsPhase
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.guard.GuardMode
import com.example.adas.guard.GuardVerdict
import com.example.adas.obd.ObdConnectionState
import com.example.adas.theme.AdasTheme
import com.example.adas.theme.HudFontFamily
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    viewModel: AdasViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = AdasTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.background,
        contentColor = colors.textPrimary,
        dragHandle = null
    ) {
        SettingsContent(viewModel, onDismiss)
    }
}

@Composable
internal fun SettingsContent(viewModel: AdasViewModel, onDismiss: () -> Unit) {
    val colors = AdasTheme.colors
    val location by viewModel.location.collectAsState()
    val health by viewModel.health.collectAsState()
    val isDarkTheme by viewModel.isDarkTheme.collectAsState()
    val voiceWarnings by viewModel.voiceWarnings.collectAsState()
    val useGpu by viewModel.useGpuDelegate.collectAsState()
    val inferenceInfo by viewModel.inferenceInfo.collectAsState()
    Column(Modifier.fillMaxWidth().background(colors.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Settings", Modifier.weight(1f), color = colors.textPrimary, style = MaterialTheme.typography.headlineMedium)
            RoundAction(Symbol.Close, "Close settings", onDismiss)
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (viewModel.guard.available) {
                SettingsGroup { AdasGuardSection(viewModel) }
            }
            SettingsGroup {
                SettingsSwitchRow(
                    title = "Voice warnings",
                    description = if (voiceWarnings) "Speaks collision, lane and driver warnings."
                        else "Off. Warnings appear on screen only.",
                    checked = voiceWarnings,
                    onCheckedChange = viewModel::setVoiceWarnings
                )
            }
            SettingsGroup {
                SettingsSwitchRow(
                    title = "Dark mode",
                    description = if (isDarkTheme) "Use a dark background for night driving."
                        else "Use a light background for daylight.",
                    checked = isDarkTheme,
                    onCheckedChange = { viewModel.toggleTheme() }
                )
            }
            SettingsGroup { ObdTelemetrySection(viewModel) }
            SettingsGroup { ObdFeatureSection(viewModel) }
            SettingsGroup { DriverMonitoringSection(viewModel) }
            SettingsGroup {
                SettingsSectionHeader("Detection")
                Spacer(Modifier.height(8.dp))
                SettingsInfoRow("Collision alerts", health.label)
                location?.let { SettingsInfoRow("GPS", "%.5f, %.5f".format(it.latitude, it.longitude)) }
                SettingsInfoRow("Confidence filter", "${(viewModel.confidenceThreshold * 100).toInt()}%")
                SettingsInfoRow("Distance estimates", "Off · uncalibrated")
                val precision = if (inferenceInfo.isQuantized) "INT8" else "FP16/FP32"
                SettingsInfoRow("Model", "${inferenceInfo.modelVersion} · $precision")
                SettingsInfoRow("Input resolution", "${inferenceInfo.inputWidth} × ${inferenceInfo.inputHeight} px")
                val procLabel = if (inferenceInfo.accelerator == InferenceEngine.Accelerator.GPU)
                    "GPU delegate" else "CPU · 4 threads"
                SettingsInfoRow("Processor", procLabel)
                if (inferenceInfo.avgInferenceMs > 0f) {
                    SettingsInfoRow("Inference", "${"%.1f".format(inferenceInfo.avgInferenceMs)} ms/frame")
                }
                SettingsInfoRow("Object classes", "12")
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("GPU delegate", fontFamily = HudFontFamily, fontSize = 15.sp, color = colors.textPrimary)
                        Text(
                            "Accelerate FP16/INT8 on GPU (falls back to CPU if unsupported).",
                            fontFamily = HudFontFamily,
                            fontSize = 12.sp,
                            color = colors.hudDim
                        )
                    }
                    Switch(
                        checked = useGpu,
                        onCheckedChange = viewModel::setUseGpuDelegate,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = colors.cyan,
                            checkedTrackColor = colors.cyan.copy(alpha = 0.3f),
                            uncheckedThumbColor = colors.hudDim,
                            uncheckedTrackColor = colors.hudDim.copy(alpha = 0.2f)
                        )
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text("Alerts may miss hazards. Check clips for visible faces before sharing.",
                    style = MaterialTheme.typography.bodyMedium, color = colors.hudDim)
            }
            if (viewModel.localUploadEnabled) {
                SettingsGroup { LocalCloudSection(viewModel) }
            }
        }
    }
}

@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(AdasTheme.colors.surface, RoundedCornerShape(20.dp))
        .padding(18.dp), content = content)
}

@Composable
private fun LocalCloudSection(viewModel: AdasViewModel) {
    val colors = AdasTheme.colors
    val savedUrl by viewModel.cloudBaseUrl.collectAsState()
    val savedKey by viewModel.cloudApiKey.collectAsState()
    val syncStatus by viewModel.modelSyncStatus.collectAsState()
    var serverUrl by remember(savedUrl) { mutableStateOf(savedUrl) }
    var apiKey by remember(savedKey) { mutableStateOf(savedKey) }
    val normalizedUrl = AdasViewModel.normalizeCloudBaseUrl(serverUrl)
    val unsaved = normalizedUrl != savedUrl || apiKey.trim() != savedKey

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeader("Cloud flywheel · Local")
        OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Server URL") },
            placeholder = { Text("http://localhost:8137") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            isError = normalizedUrl == null,
            supportingText = if (normalizedUrl == null) {
                { Text("Enter a valid HTTP or HTTPS server URL.") }
            } else null
        )
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("API key (optional)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation()
        )
        TextButton(
            onClick = { viewModel.setCloudServer(serverUrl, apiKey) },
            enabled = normalizedUrl != null && unsaved,
            modifier = Modifier.align(Alignment.End)
        ) { Text("Save") }

        OutlinedButton(
            onClick = { viewModel.syncLatestModel() },
            enabled = !unsaved && syncStatus != AdasViewModel.ModelSyncStatus.SYNCING,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Sync latest model (OTA)") }
        val (statusText, statusColor) = when (syncStatus) {
            AdasViewModel.ModelSyncStatus.IDLE -> "Idle" to colors.hudDim
            AdasViewModel.ModelSyncStatus.SYNCING -> "Syncing…" to colors.cyan
            AdasViewModel.ModelSyncStatus.UPDATED -> "Model up to date" to colors.green
            AdasViewModel.ModelSyncStatus.FAILED -> "Sync failed (check Wi-Fi/server)" to colors.danger
        }
        Text(
            text = statusText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = statusColor
        )
    }
}

/**
 * OBD-II telemetry controls: adapter status + live speed, a bench-test simulator
 * toggle, and Connect/Disconnect for a real ELM327 BLE adapter (which requests the
 * Bluetooth runtime permissions on first use).
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun ObdTelemetrySection(viewModel: AdasViewModel) {
    val colors = AdasTheme.colors
    val obdState by viewModel.obdConnectionState.collectAsState()
    val speedKmh by viewModel.speedKmh.collectAsState()
    val speedSource by viewModel.speedSource.collectAsState()
    val rpm by viewModel.rpm.collectAsState()
    val coolantC by viewModel.coolantC.collectAsState()
    val throttlePct by viewModel.throttlePct.collectAsState()
    val obdError by viewModel.obdError.collectAsState()
    val isSimulated by viewModel.isObdSimulated.collectAsState()

    val btPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    val btPermissionState = rememberMultiplePermissionsState(btPermissions)
    var pendingConnect by remember { mutableStateOf(false) }
    // Auto-connect once the user has both asked to connect and granted permissions.
    LaunchedEffect(btPermissionState.allPermissionsGranted, pendingConnect) {
        if (pendingConnect && btPermissionState.allPermissionsGranted) {
            pendingConnect = false
            viewModel.connectObd()
        }
    }

    val isActive = obdState != ObdConnectionState.DISCONNECTED &&
        obdState != ObdConnectionState.ERROR
    val statusText = when (obdState) {
        ObdConnectionState.DISCONNECTED -> "Disconnected"
        ObdConnectionState.SCANNING     -> "Scanning…"
        ObdConnectionState.CONNECTING   -> "Connecting…"
        ObdConnectionState.INITIALIZING -> "Initializing…"
        ObdConnectionState.CONNECTED    -> "Connected"
        ObdConnectionState.ERROR        -> "Error"
    }
    val statusColor = when (obdState) {
        ObdConnectionState.CONNECTED    -> colors.green
        ObdConnectionState.ERROR        -> colors.offline
        ObdConnectionState.DISCONNECTED -> colors.hudDim
        else                            -> colors.amber
    }

    SettingsSectionHeader("Vehicle telemetry · OBD-II")
    Spacer(modifier = Modifier.height(12.dp))

    // Status + live speed
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Adapter Status",
            fontFamily = HudFontFamily,
            fontSize = 14.sp,
            color = colors.hudText,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = speedKmh?.let { "$statusText  ·  $it km/h (${speedSource.name})" } ?: statusText,
            fontFamily = HudFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = statusColor
        )
    }
    if (obdState == ObdConnectionState.ERROR || obdState == ObdConnectionState.INITIALIZING) {
        obdError?.let {
            Text(
                text = it,
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = colors.offline.copy(alpha = 0.85f)
            )
        }
    }

    // Secondary PIDs (RPM / coolant / throttle) — shown once each has been read.
    val secondary = listOfNotNull(
        rpm?.let { "$it rpm" },
        coolantC?.let { "$it °C" },
        throttlePct?.let { "$it% throttle" }
    )
    if (secondary.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Engine",
                fontFamily = HudFontFamily,
                fontSize = 14.sp,
                color = colors.hudText,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = secondary.joinToString("  ·  "),
                fontFamily = HudFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = colors.cyan
            )
        }
    }

    Spacer(modifier = Modifier.height(10.dp))

    // Simulator toggle (no hardware needed)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Simulated Telemetry",
                fontFamily = HudFontFamily,
                fontSize = 16.sp,
                color = colors.textPrimary
            )
            Text(
                text = "Bench test with a synthetic speed curve (no car)",
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = colors.hudDim
            )
        }
        Switch(
            checked = isSimulated,
            onCheckedChange = { viewModel.setObdSimulated(it) },
            colors = SwitchDefaults.colors(
                checkedThumbColor   = colors.amber,
                checkedTrackColor   = colors.amber.copy(alpha = 0.3f),
                uncheckedThumbColor = colors.hudDim,
                uncheckedTrackColor = colors.hudDim.copy(alpha = 0.2f)
            )
        )
    }

    Spacer(modifier = Modifier.height(12.dp))

    // Connect / Disconnect a real ELM327 adapter (disabled while simulating)
    val buttonEnabled = !isSimulated
    val buttonLabel = if (isActive) "Disconnect adapter" else "Connect Bluetooth adapter"
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(
                if (buttonEnabled) colors.cyan.copy(alpha = 0.15f)
                else colors.hudDim.copy(alpha = 0.08f)
            )
            .then(
                if (buttonEnabled) {
                    Modifier.clickable(role = Role.Button) {
                        when {
                            isActive -> viewModel.disconnectObd()
                            btPermissionState.allPermissionsGranted -> viewModel.connectObd()
                            else -> {
                                pendingConnect = true
                                btPermissionState.launchMultiplePermissionRequest()
                            }
                        }
                    }
                } else Modifier
            )
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = buttonLabel,
            fontFamily = HudFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            letterSpacing = 1.sp,
            color = if (buttonEnabled) colors.cyan else colors.hudDim
        )
    }
}

/**
 * ADAS-Guard: connect to the RA6E2 trust-monitor board over BLE (requests the
 * Bluetooth runtime permissions on first use) or run the in-app simulated board,
 * show its verdict, and open the full console (fault drawer, metrics, MQTT relay).
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun AdasGuardSection(viewModel: AdasViewModel) {
    val colors = AdasTheme.colors
    val guard = viewModel.guard
    val mode by guard.mode.collectAsState()
    val verdict by guard.verdict.collectAsState()
    var showConsole by remember { mutableStateOf(false) }

    val btPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    val btPermissionState = rememberMultiplePermissionsState(btPermissions)
    var pendingConnect by remember { mutableStateOf(false) }
    LaunchedEffect(btPermissionState.allPermissionsGranted, pendingConnect) {
        if (pendingConnect && btPermissionState.allPermissionsGranted) {
            pendingConnect = false
            guard.setMode(GuardMode.BOARD)
        }
    }

    val reasons = verdict.reasons.takeIf { it.isNotEmpty() }?.joinToString(", ", " (", ")") ?: ""
    val (verdictText, verdictColor) = when (verdict.kind) {
        GuardVerdict.Kind.OFF       -> "Off" to colors.hudDim
        GuardVerdict.Kind.STALE     -> "No status · treat as NOT TRUSTED" to colors.hudDim
        GuardVerdict.Kind.TRUSTED   -> "Trusted · ${verdict.score}" to colors.green
        GuardVerdict.Kind.DEGRADED  -> "Degraded · ${verdict.score}$reasons" to colors.amber
        GuardVerdict.Kind.UNTRUSTED -> "NOT TRUSTED$reasons" to colors.danger
    }

    SettingsSectionHeader("ADAS-GUARD (RA6E2 TRUST MONITOR)")
    Spacer(modifier = Modifier.height(12.dp))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Board status",
            fontFamily = HudFontFamily,
            fontSize = 14.sp,
            color = colors.hudText,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = verdictText + if (verdict.simulated) " · SIM" else "",
            modifier = Modifier.weight(1.4f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            fontFamily = HudFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = verdictColor
        )
    }
    Text(
        text = "The board pauses alerts if it loses trust or stops responding. Start a drive to send camera heartbeats.",
        fontFamily = HudFontFamily,
        fontSize = 13.sp,
        color = colors.hudDim,
        lineHeight = 18.sp
    )

    Spacer(modifier = Modifier.height(10.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Simulated Board",
                fontFamily = HudFontFamily,
                fontSize = 16.sp,
                color = colors.textPrimary
            )
            Text(
                text = "Try the monitor without hardware.",
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = colors.hudDim
            )
        }
        Switch(
            checked = mode == GuardMode.SIMULATED,
            onCheckedChange = { guard.setMode(if (it) GuardMode.SIMULATED else GuardMode.OFF) },
            colors = SwitchDefaults.colors(
                checkedThumbColor   = colors.amber,
                checkedTrackColor   = colors.amber.copy(alpha = 0.3f),
                uncheckedThumbColor = colors.hudDim,
                uncheckedTrackColor = colors.hudDim.copy(alpha = 0.2f)
            )
        )
    }

    Spacer(modifier = Modifier.height(12.dp))

    GuardButton(
        label = if (mode == GuardMode.BOARD) "DISCONNECT GUARD BOARD" else "CONNECT GUARD BOARD",
        enabled = mode != GuardMode.SIMULATED
    ) {
        when {
            mode == GuardMode.BOARD -> guard.setMode(GuardMode.OFF)
            btPermissionState.allPermissionsGranted -> guard.setMode(GuardMode.BOARD)
            else -> {
                pendingConnect = true
                btPermissionState.launchMultiplePermissionRequest()
            }
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
    GuardButton(label = "OPEN GUARD CONSOLE", enabled = mode != GuardMode.OFF) { showConsole = true }

    if (showConsole) guard.Console(onClose = { showConsole = false })
}

@Composable
private fun GuardButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = AdasTheme.colors
    androidx.compose.material3.Button(
        onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(13.dp),
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = colors.cyan, contentColor = colors.background,
            disabledContainerColor = colors.glassStroke.copy(alpha = 0.65f), disabledContentColor = colors.hudDim
        )
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 21.sp,
        color = AdasTheme.colors.cyan)
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = AdasTheme.colors.textPrimary
            )
            Text(
                text = description,
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = AdasTheme.colors.hudDim
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor   = AdasTheme.colors.cyan,
                checkedTrackColor   = AdasTheme.colors.cyan.copy(alpha = 0.3f),
                uncheckedThumbColor = AdasTheme.colors.hudDim,
                uncheckedTrackColor = AdasTheme.colors.hudDim.copy(alpha = 0.2f)
            )
        )
    }
}

/** One switch per OBD feature, all off by default. */
@Composable
private fun ObdFeatureSection(viewModel: AdasViewModel) {
    val enabled by viewModel.obdFeatures.collectAsState()
    SettingsSectionHeader("Car data features · Experimental")
    ObdFeature.entries.forEach { feature ->
        Spacer(Modifier.height(10.dp))
        SettingsSwitchRow(feature.title, feature.description, feature in enabled) {
            viewModel.setObdFeature(feature, it)
        }
    }
    val obdState by viewModel.obdConnectionState.collectAsState()
    if (needsSlowCarData(enabled) && obdState == ObdConnectionState.CONNECTED) {
        val sample by viewModel.carSample.collectAsState()
        val simulated by viewModel.isObdSimulated.collectAsState()
        Spacer(Modifier.height(10.dp))
        Text(carReadings(sample, simulated), fontFamily = HudFontFamily, fontSize = 13.sp,
            color = if (simulated) AdasTheme.colors.amber else AdasTheme.colors.cyan)
    }
}

@Composable
private fun DriverMonitoringSection(viewModel: AdasViewModel) {
    val colors = AdasTheme.colors
    val dms by viewModel.dmsState.collectAsState()
    val live by viewModel.liveDms.collectAsState()
    val source by viewModel.dmsSourceState.collectAsState()
    val isSimulated by viewModel.isDmsSimulated.collectAsState()

    val phaseText = when (dms.phase) {
        DmsPhase.IDLE -> "Inactive"
        DmsPhase.CALIBRATING -> "Calibrating ${(dms.calibrationProgress * 100).toInt()}%"
        DmsPhase.MONITORING -> "Monitoring"
        DmsPhase.NO_FACE -> "Driver not visible"
    }
    val phaseColor = when {
        dms.alert == DriverAlertLevel.DANGER -> colors.offline
        dms.alert == DriverAlertLevel.CAUTION -> colors.amber
        dms.phase == DmsPhase.MONITORING -> colors.green
        dms.phase == DmsPhase.IDLE -> colors.hudDim
        else -> colors.amber
    }

    SettingsSectionHeader("Driver monitoring · Experimental")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Front camera", color = colors.hudText, fontSize = 13.sp)
            Text(
                if (live && source == com.example.adas.dms.DmsSourceState.ERROR)
                    "Unavailable · dual cameras or face tracking unsupported"
                else "Requires concurrent cameras. Driver images stay in memory.",
                color = colors.hudDim, fontSize = 11.sp
            )
        }
        Switch(checked = live, onCheckedChange = viewModel::setLiveDms)
    }
    Spacer(modifier = Modifier.height(12.dp))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Driver State",
            fontFamily = HudFontFamily,
            fontSize = 14.sp,
            color = colors.hudText,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = phaseText,
            fontFamily = HudFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = phaseColor
        )
    }

    // Live metrics, shown only once there is a calibrated baseline to compare against.
    if (dms.phase == DmsPhase.MONITORING) {
        val metrics = listOfNotNull(
            "PERCLOS ${(dms.perclos * 100).toInt()}%",
            dms.ear?.let { "EAR ${"%.2f".format(it)}" },
            if (dms.yawns > 0) "${dms.yawns} yawns" else null
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Fatigue",
                fontFamily = HudFontFamily,
                fontSize = 14.sp,
                color = colors.hudText,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = metrics.joinToString("  ·  "),
                fontFamily = HudFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = colors.cyan
            )
        }
    }

    if (dms.message.isNotEmpty()) {
        Text(
            text = dms.message,
            fontFamily = HudFontFamily,
            fontSize = 13.sp,
            color = phaseColor.copy(alpha = 0.85f)
        )
    }

    Spacer(modifier = Modifier.height(10.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Simulated Driver",
                fontFamily = HudFontFamily,
                fontSize = 16.sp,
                color = colors.textPrimary
            )
            Text(
                text = "Bench test a scripted drowsy driver (no camera)",
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = colors.hudDim
            )
        }
        Switch(
            checked = isSimulated,
            onCheckedChange = { viewModel.setDmsSimulated(it) },
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.amber,
                checkedTrackColor = colors.amber.copy(alpha = 0.3f),
                uncheckedThumbColor = colors.hudDim,
                uncheckedTrackColor = colors.hudDim.copy(alpha = 0.2f)
            )
        )
    }
}

@Composable
private fun SettingsInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontFamily = HudFontFamily,
            fontSize = 14.sp,
            color = AdasTheme.colors.hudText,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            fontFamily = HudFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = AdasTheme.colors.cyan
        )
    }
}
