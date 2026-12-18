package com.example.adas

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.adas.theme.AdasTheme

@Composable
fun HudBottomBar(viewModel: AdasViewModel, onSettingsClick: () -> Unit, onLogClick: () -> Unit) {
    val c = AdasTheme.colors
    val rec by viewModel.recorderState.collectAsState()
    val health by viewModel.health.collectAsState()
    val simulated by viewModel.isObdSimulated.collectAsState()
    val upload by viewModel.uploadStatus.collectAsState()
    val enabled = rec.isRecording || health == DetectorHealth.RUNNING
    Row(Modifier.fillMaxWidth().background(c.glass, RoundedCornerShape(22.dp)).padding(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Tool(Symbol.Clips, "Events", onClick = onLogClick)
        Tool(if (rec.isRecording) Symbol.Stop else Symbol.Record,
            if (rec.isRecording) "Stop" else "Record", enabled,
            if (rec.isRecording) c.danger else c.cyan, onClick = viewModel::toggleRecording)
        if (viewModel.localUploadEnabled && !simulated) {
            val label = when (upload) {
                AdasViewModel.UploadStatus.IDLE -> "Metadata"
                AdasViewModel.UploadStatus.UPLOADING -> "Sending"
                AdasViewModel.UploadStatus.SUCCESS -> "Sent"
                AdasViewModel.UploadStatus.FAILED -> "Failed"
            }
            Tool(Symbol.Upload, label, upload == AdasViewModel.UploadStatus.IDLE, onClick = viewModel::triggerUpload)
        }
        Tool(Symbol.Settings, "Settings", onClick = onSettingsClick)
    }
}

@Composable
private fun RowScope.Tool(
    symbol: Symbol, label: String, enabled: Boolean = true,
    fill: Color = Color.Transparent, onClick: () -> Unit
) {
    val c = AdasTheme.colors
    val tint = when {
        !enabled -> c.hudDim
        fill != Color.Transparent -> c.background
        else -> c.textPrimary
    }
    Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
        .background(if (enabled) fill else c.glassStroke)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 58.dp).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Glyph(symbol, tint)
        Spacer(Modifier.height(3.dp))
        Text(label, color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}
