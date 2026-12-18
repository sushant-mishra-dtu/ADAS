package com.example.adas.guard

import android.app.Application
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.adasguard.guard.GuardClient
import com.adasguard.guard.Trust
import com.adasguard.guard.imu.PhoneImu
import com.adasguard.guard.relay.MqttRelay
import com.adasguard.guard.transport.BleGuardTransport
import com.adasguard.guard.transport.SimulatedGuardTransport
import com.adasguard.guard.ui.GuardColors
import com.adasguard.guard.ui.GuardScreen
import com.adasguard.guard.ui.GuardScreenModel
import com.adasguard.guard.ui.StateIcon
import com.adasguard.guard.ui.reasonLabel
import com.adasguard.protocol.GuardFault
import com.adasguard.protocol.GuardState
import com.example.adas.theme.HudFontFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Build with the ADAS-Guard modules (com.adasguard.guard from the ADAS-Guard repo). */
fun createAdasGuard(app: Application, scope: CoroutineScope, doerAlive: () -> Boolean): AdasGuard =
    BoardGuard(app, scope, doerAlive)

private class BoardGuard(
    private val app: Application,
    private val scope: CoroutineScope,
    private val doerAlive: () -> Boolean,
) : AdasGuard {
    private val clock: () -> Long = SystemClock::elapsedRealtime

    override val available = true

    private val _mode = MutableStateFlow(GuardMode.OFF)
    override val mode: StateFlow<GuardMode> = _mode.asStateFlow()

    private val _verdict = MutableStateFlow(GuardVerdict.Off)
    override val verdict: StateFlow<GuardVerdict> = _verdict.asStateFlow()

    // Compose state, so an open console follows a mode switch.
    private var model by mutableStateOf<GuardScreenModel?>(null)
    private var pollJob: Job? = null

    override fun setMode(mode: GuardMode) {
        if (mode == _mode.value) return
        stop()
        if (mode == GuardMode.OFF) return
        val relay = MqttRelay(scope)
        val sim = if (mode == GuardMode.SIMULATED) SimulatedGuardTransport(scope, clock) else null
        val transport = sim ?: BleGuardTransport(app)
        val client = GuardClient(scope, transport, PhoneImu(app), clock, relay, doerAlive = doerAlive)
        model = GuardScreenModel(
            client = client,
            relay = relay,
            simBoard = sim,
            clock = clock,
            recordingDir = app.getExternalFilesDir("guard-metrics") ?: app.filesDir,
            onSwitchTransport = null,
        )
        _mode.value = mode
        client.start()
        // Trust goes stale with time alone (500 ms without a status), so poll it.
        pollJob = scope.launch {
            while (isActive) {
                _verdict.value = verdictOf(client.trust(clock()), simulated = sim != null)
                delay(100)
            }
        }
    }

    override fun stop() {
        pollJob?.cancel()
        pollJob = null
        model?.let { it.client.stop(); it.relay.stop() }
        model = null
        _mode.value = GuardMode.OFF
        _verdict.value = GuardVerdict.Off
    }

    @Composable
    override fun HudChip(modifier: Modifier) {
        val v by verdict.collectAsState()
        GuardHudChip(v, modifier)
    }

    @Composable
    override fun Console(onClose: () -> Unit) {
        Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("ADAS-Guard console", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = onClose) { Text("Close") }
                    }
                    val m = model
                    if (m != null) GuardScreen(m, Modifier.weight(1f))
                    else Text("Guard is off. Turn it on in Settings.", Modifier.padding(16.dp))
                }
            }
        }
    }
}

private fun verdictOf(t: Trust, simulated: Boolean): GuardVerdict = when (t) {
    is Trust.Stale -> GuardVerdict(GuardVerdict.Kind.STALE, simulated = simulated)
    is Trust.Live -> GuardVerdict(
        kind = when (t.status.state) {
            GuardState.TRUSTED -> GuardVerdict.Kind.TRUSTED
            GuardState.DEGRADED -> GuardVerdict.Kind.DEGRADED
            GuardState.UNTRUSTED -> GuardVerdict.Kind.UNTRUSTED
        },
        score = t.status.score,
        reasons = t.status.reasonList.map(::reasonLabel),
        simulated = simulated,
        cabinTempC = t.status.tempC.toFloat().takeIf { cabinAirValid(t.status.faultList) },
        cabinRhPct = t.status.rhPct.toFloat().takeIf { cabinAirValid(t.status.faultList) },
    )
}

private fun cabinAirValid(faults: List<GuardFault>): Boolean =
    faults.none { it == GuardFault.ENV_COMM || it == GuardFault.ENV_RANGE || it == GuardFault.ENV_STALE }

/** Small HUD pill: status color + icon + label (never color alone); grey hatch when stale. */
@Composable
private fun GuardHudChip(v: GuardVerdict, modifier: Modifier) {
    if (v.kind == GuardVerdict.Kind.OFF) return
    val shape = RoundedCornerShape(6.dp)
    val sim = if (v.simulated) " · SIM" else ""
    val state = when (v.kind) {
        GuardVerdict.Kind.TRUSTED -> GuardState.TRUSTED
        GuardVerdict.Kind.DEGRADED -> GuardState.DEGRADED
        GuardVerdict.Kind.UNTRUSTED -> GuardState.UNTRUSTED
        else -> null
    }
    if (state == null) {
        Box(
            modifier.clip(shape).border(1.dp, GuardColors.NoData, shape).background(Color(0xCC202020))
                .semantics { contentDescription = "Guard status stale. Treat as not trusted." },
        ) {
            Canvas(Modifier.matchParentSize()) {
                var x = -size.height
                while (x < size.width) {
                    drawLine(GuardColors.NoData.copy(alpha = 0.35f), Offset(x, size.height), Offset(x + size.height, 0f), 3f)
                    x += 10f
                }
            }
            ChipRow(null, Color.White, "GUARD STALE$sim")
        }
        return
    }
    val label = when (state) {
        GuardState.TRUSTED -> "AI TRUSTED"
        GuardState.DEGRADED -> "AI DEGRADED"
        GuardState.UNTRUSTED -> "AI NOT TRUSTED"
    }
    Box(
        modifier.clip(shape).background(GuardColors.of(state))
            .semantics { contentDescription = "$label, score ${v.score}. ${v.reasons.joinToString(", ")}" },
    ) {
        ChipRow(state, GuardColors.on(state), "$label ${v.score ?: ""}$sim")
    }
}

@Composable
private fun ChipRow(state: GuardState?, fg: Color, text: String) {
    Row(
        Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        StateIcon(state, fg, Modifier.size(14.dp))
        Text(text, fontFamily = HudFontFamily, fontWeight = FontWeight.Bold, fontSize = 10.sp, color = fg)
    }
}
