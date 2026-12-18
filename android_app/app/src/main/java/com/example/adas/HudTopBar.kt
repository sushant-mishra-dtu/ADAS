package com.example.adas

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.adas.theme.AdasTheme

@Composable
fun HudTopBar(viewModel: AdasViewModel, onBack: () -> Unit) {
    val colors = AdasTheme.colors
    val fps by viewModel.fps.collectAsState()
    val count by viewModel.objectCount.collectAsState()
    val speed by viewModel.speedKmh.collectAsState()
    val source by viewModel.speedSource.collectAsState()
    val health by viewModel.health.collectAsState()
    val active = health == DetectorHealth.RUNNING

    Row(
        Modifier.fillMaxWidth().background(colors.glass, RoundedCornerShape(18.dp))
            .padding(start = 5.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RoundAction(Symbol.Back, "End drive", onBack)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(speed?.toString() ?: "—", fontSize = 24.sp, fontWeight = FontWeight.Bold,
                    color = colors.textPrimary, lineHeight = 26.sp)
                Text(if (source == SpeedSource.UNKNOWN) "km/h" else "km/h · ${source.name}",
                    color = if (source == SpeedSource.SIM) colors.amber else colors.hudDim, fontSize = 12.sp)
            }
            Box(Modifier.width(1.dp).height(28.dp).background(colors.glassStroke))
            Metric(if (active) "$count" else "—", "Objects")
            Metric(if (active) "$fps" else "—", "FPS")
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            val tint = if (active) colors.cyan else colors.amber
            Box(Modifier.size(8.dp).background(tint, CircleShape))
            Text(if (active) "Live" else "Idle", color = tint, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** One chip per active OBD feature reading; draws nothing while the features are off. Wraps, as a phone on its side is low. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ObdFeatureChips(viewModel: AdasViewModel) {
    val colors = AdasTheme.colors
    val chips by viewModel.featureChips.collectAsState()
    if (chips.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        chips.forEach { chip ->
            Text(chip.text, Modifier.background(colors.glass, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 5.dp),
                color = when (chip.tone) {
                    ChipTone.INFO -> colors.hudText
                    ChipTone.CAUTION -> colors.amber
                    ChipTone.DANGER -> colors.danger
                }, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Metric(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontSize = 19.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold,
            color = AdasTheme.colors.textPrimary)
        Text(label, fontSize = 12.sp, color = AdasTheme.colors.hudDim)
    }
}
