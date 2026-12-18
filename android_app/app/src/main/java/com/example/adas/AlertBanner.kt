package com.example.adas

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.adas.camcheck.CameraStatus
import com.example.adas.dms.DmsState
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.lane.LaneState

/** Lane warnings need a real speed: the departure gate is meaningless without one. */
internal fun shownLane(lane: LaneState, speedKmh: Int?, simulatedSpeed: Boolean): LaneState =
    if (speedKmh == null || simulatedSpeed) LaneState() else lane

/**
 * Collision and unavailable notices take priority over ancillary alerts.
 * [spokenWarning] follows the same order; change both together.
 */
internal fun selectBanner(
    collision: AdasViewModel.AlertState,
    lane: LaneState,
    driver: DmsState,
    simulated: Boolean,
    camera: CameraStatus = CameraStatus.OK
): AdasViewModel.AlertState {
    val cameraProblem = cameraMessage(camera)
    if (collision.level == AdasViewModel.AlertLevel.UNAVAILABLE && cameraProblem != null) {
        return collision.copy(message = "$cameraProblem · ${collision.message}")
    }
    if (collision.level != AdasViewModel.AlertLevel.NONE) return collision
    if (!simulated && driver.alert == DriverAlertLevel.DANGER) {
        return AdasViewModel.AlertState(AdasViewModel.AlertLevel.DANGER, driver.message)
    }
    if (lane.message.isNotBlank()) {
        return AdasViewModel.AlertState(AdasViewModel.AlertLevel.CAUTION, lane.message)
    }
    if (!simulated && driver.alert == DriverAlertLevel.CAUTION) {
        return AdasViewModel.AlertState(AdasViewModel.AlertLevel.CAUTION, driver.message)
    }
    // Last, so that it never takes the place of a warning.
    if (cameraProblem != null) {
        return AdasViewModel.AlertState(AdasViewModel.AlertLevel.UNAVAILABLE,
            "$cameraProblem · ADAS CANNOT SEE THE ROAD")
    }
    return collision
}

@Composable
fun AlertBanner(viewModel: AdasViewModel) {
    val collision by viewModel.alertState.collectAsState()
    val lane by viewModel.laneState.collectAsState()
    val speed by viewModel.speedKmh.collectAsState()
    val simulatedSpeed by viewModel.isObdSimulated.collectAsState()
    val driver by viewModel.dmsState.collectAsState()
    val simulated by viewModel.isDmsSimulated.collectAsState()
    val camera by viewModel.cameraStatus.collectAsState()
    val alertState = selectBanner(collision, shownLane(lane, speed, simulatedSpeed), driver, simulated, camera)

    if (alertState.level == AdasViewModel.AlertLevel.NONE) return
    val background = when (alertState.level) {
        AdasViewModel.AlertLevel.DANGER -> Color(0xFFBA2F29)
        AdasViewModel.AlertLevel.CAUTION -> Color(0xFFFFCF72)
        else -> Color(0xFFE3E9F0)
    }
    val tint = if (alertState.level == AdasViewModel.AlertLevel.DANGER) Color.White else Color(0xFF121C27)
    Row(
        Modifier.fillMaxWidth().background(background, RoundedCornerShape(15.dp)).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Glyph(Symbol.Warn, tint)
        Text(alertState.message.removePrefix("⚠️").trim(), color = tint, fontSize = 16.sp,
            lineHeight = 21.sp, fontWeight = FontWeight.Bold)
    }
}
