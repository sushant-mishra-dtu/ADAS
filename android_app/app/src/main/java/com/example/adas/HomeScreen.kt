package com.example.adas

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.adas.eventlog.EventLogLoadResult
import com.example.adas.eventlog.EventLogRepository
import com.example.adas.theme.AdasTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    onStartADAS: () -> Unit,
    onOpenLog: () -> Unit,
    onOpenSettings: () -> Unit,
    viewModel: AdasViewModel
) {
    val rec by viewModel.recorderState.collectAsState()
    val files = LocalContext.current.filesDir
    val count by produceState<Int?>(null, files, rec.clipsWritten) {
        value = withContext(Dispatchers.IO) {
            val result = EventLogRepository.loadEvents(EventLogRepository.eventsRoot(files))
            (result as? EventLogLoadResult.Success)?.events?.size ?: -1
        }
    }
    val summary = when {
        rec.pending > 0 -> "Saving clip…"
        rec.lastError != null -> rec.lastError!!
        count == null -> "Loading clips…"
        count == -1 -> "Check clip storage"
        count == 0 -> "No clips yet"
        count == 1 -> "1 clip on this device"
        else -> "$count clips on this device"
    }
    var about by remember { mutableStateOf(false) }
    val c = AdasTheme.colors
    BoxWithConstraints(Modifier.fillMaxSize().background(c.background).safeDrawingPadding()) {
        val wide = maxWidth > maxHeight && maxWidth >= 550.dp
        val height = maxHeight
        Column(Modifier.widthIn(max = 1000.dp).fillMaxSize().align(Alignment.Center)) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 14.dp, top = 6.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Wordmark()
                Spacer(Modifier.weight(1f))
                RoundAction(Symbol.Info, "About ADAS") { about = true }
                Spacer(Modifier.width(4.dp))
                RoundAction(Symbol.Settings, "Settings", onOpenSettings)
            }
            if (wide) {
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    RoadScene(Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.weight(1.1f).verticalScroll(rememberScrollState())) {
                        DriveActions(summary, onStartADAS, onOpenLog, compact = true)
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    RoadScene(Modifier.fillMaxWidth().height((height - 396.dp).coerceIn(192.dp, 490.dp)))
                    DriveActions(summary, onStartADAS, onOpenLog, compact = height < 680.dp)
                }
            }
        }
    }
    if (about) {
        AlertDialog(
            onDismissRequest = { about = false },
            title = { Text("About ADAS") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("Version ${BuildConfig.VERSION_NAME}  ·  Research build", color = c.cyan)
                    Text("ADAS uses your rear camera to detect road users and estimate closing speed. It can miss hazards and give false alerts. Stay focused on the road.")
                    Text("Clips stay on this device. People's faces may be visible. Check recordings before sharing.")
                    Text("Detector: YOLOv9-t (LibreYOLO, MIT licence), trained on photos from:\n" +
                        "• Indian Road Driving Dataset, ThirdEye Labs (CC BY 4.0)\n" +
                        "• UVH-26, AIM @ IISc (CC BY 4.0)\n" +
                        "• COCO 2017 and Open Images (labels CC BY 4.0; photos by their authors, CC BY and similar)\n" +
                        "Photos were resized and some labels were made by models. Full credits: training/open_road_v1 at github.com/sushant-mishra-dtu/ADAS", color = c.hudDim)
                }
            },
            confirmButton = { TextButton(onClick = { about = false }) { Text("Done") } }
        )
    }
}

@Composable
private fun DriveActions(summary: String, start: () -> Unit, log: () -> Unit, compact: Boolean) {
    val c = AdasTheme.colors
    Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Glyph(Symbol.Camera, c.cyan, Modifier.size(18.dp))
            Text("Camera off", color = c.cyan, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(if (compact) 4.dp else 10.dp))
        Text("Drive assist", style = MaterialTheme.typography.headlineLarge, color = c.textPrimary)
        Spacer(Modifier.height(6.dp))
        Text("Get live road alerts and save clips of critical moments on your phone.",
            style = MaterialTheme.typography.bodyLarge, color = c.hudDim)
        Spacer(Modifier.height(if (compact) 16.dp else 26.dp))
        PrimaryAction("Start drive", start)
        Spacer(Modifier.height(14.dp))
        Surface(onClick = log, shape = RoundedCornerShape(18.dp), color = c.surface) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Glyph(Symbol.Clips, c.cyan, Modifier.size(25.dp))
                Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                    Text("Saved events", style = MaterialTheme.typography.labelLarge, color = c.textPrimary)
                    Text(summary, color = c.hudDim, style = MaterialTheme.typography.bodyMedium)
                }
                Glyph(Symbol.Chevron, c.hudDim, Modifier.size(18.dp))
            }
        }
    }
}
