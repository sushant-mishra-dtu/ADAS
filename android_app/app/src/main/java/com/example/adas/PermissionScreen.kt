package com.example.adas

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.adas.theme.AdasTheme

@Composable
fun PermissionScreen(onRequest: () -> Unit, onBack: () -> Unit, onAppSettings: () -> Unit) {
    val c = AdasTheme.colors
    Box(Modifier.fillMaxSize().background(c.background).safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 500.dp).fillMaxHeight().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 14.dp)) {
            RoundAction(Symbol.Back, "Back", onBack)
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.height(24.dp))
            Box(Modifier.size(80.dp).background(c.cyan.copy(alpha = 0.12f), RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center) {
                Glyph(Symbol.Camera, c.cyan, Modifier.size(39.dp))
            }
            Spacer(Modifier.height(24.dp))
            Text("Camera access", color = c.textPrimary, style = MaterialTheme.typography.headlineLarge)
            Spacer(Modifier.height(12.dp))
            Text("ADAS uses your rear camera to detect vehicles, pedestrians and lane markings while you drive.",
                color = c.hudText, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth().background(c.surface, RoundedCornerShape(16.dp)).padding(18.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Glyph(Symbol.Privacy, c.cyan)
                Text("Video is processed on your phone. You can review and delete clips in Saved events.",
                    color = c.hudText, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(32.dp))
            Spacer(Modifier.weight(1f))
            PrimaryAction("Allow camera access", onRequest)
            TextButton(onClick = onAppSettings, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text("Open app settings")
            }
        }
    }
}
