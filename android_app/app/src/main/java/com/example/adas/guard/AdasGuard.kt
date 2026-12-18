package com.example.adas.guard

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.AdasViewModel.AlertState
import kotlinx.coroutines.flow.StateFlow

/**
 * ADAS-Guard: an independent RA6E2 board that decides whether this phone's ADAS
 * output can be trusted (heartbeat freshness, mount tilt and vibration, cabin
 * fog risk, sensor health) and drives its own LEDs and buzzer.
 *
 * The real implementation lives in src/guard and is compiled only when the
 * build finds the ADAS-Guard checkout (adasguard.dir in local.properties);
 * src/noguard provides a no-op, so the app also builds on its own.
 */
interface AdasGuard {
    /** False in builds without the ADAS-Guard modules: the UI hides the guard. */
    val available: Boolean
    val mode: StateFlow<GuardMode>
    val verdict: StateFlow<GuardVerdict>

    /** BOARD needs the Bluetooth runtime permissions already granted. */
    fun setMode(mode: GuardMode)
    fun stop()

    /** Compact trust chip for the camera HUD; draws nothing while OFF. */
    @Composable
    fun HudChip(modifier: Modifier)

    /** Full guard console: link, telemetry, fault-injection drawer, metrics, MQTT relay. */
    @Composable
    fun Console(onClose: () -> Unit)
}

enum class GuardMode { OFF, BOARD, SIMULATED }

/** The board's verdict as the ADAS app uses it. STALE = no fresh status: never trusted. */
data class GuardVerdict(
    val kind: Kind,
    val score: Int? = null,
    val reasons: List<String> = emptyList(),
    /** From the in-app simulated board, not hardware. */
    val simulated: Boolean = false,
    /** Cabin air measured by the board; null without a fresh status or with a sensor fault. */
    val cabinTempC: Float? = null,
    val cabinRhPct: Float? = null,
) {
    enum class Kind { OFF, TRUSTED, DEGRADED, UNTRUSTED, STALE }

    companion object {
        val Off = GuardVerdict(Kind.OFF)
    }
}

/**
 * Heartbeats go to the board only while the detection pipeline is producing
 * output. A hung camera or interpreter therefore stops the heartbeat, and the
 * board alarms on its own (heartbeat_expired) even if this app can no longer
 * draw anything.
 */
const val DOER_ALIVE_MS = 1000L

/**
 * What the driver sees under each verdict. With the guard OFF the app behaves
 * exactly as before. UNTRUSTED and STALE replace collision alerts with a steady
 * "alerts off" notice, so a driver is never shown warnings from a pipeline the
 * board has rejected (the same rule production FCW follows when its camera is
 * blocked). Event recording is not affected.
 */
fun guardGate(alert: AlertState, verdict: GuardVerdict): AlertState = when (verdict.kind) {
    GuardVerdict.Kind.OFF, GuardVerdict.Kind.TRUSTED -> alert
    GuardVerdict.Kind.DEGRADED ->
        if (alert.level == AlertLevel.NONE) alert
        else alert.copy(message = alert.message + "  ·  GUARD DEGRADED")
    GuardVerdict.Kind.UNTRUSTED -> AlertState(
        AlertLevel.UNAVAILABLE,
        "ADAS ALERTS OFF · AI NOT TRUSTED" +
            (if (verdict.reasons.isEmpty()) "" else " (${verdict.reasons.joinToString(", ")})") +
            " · DRIVE ON YOUR OWN JUDGEMENT",
    )
    GuardVerdict.Kind.STALE -> AlertState(
        AlertLevel.UNAVAILABLE,
        "ADAS ALERTS OFF · NO GUARD STATUS · DRIVE ON YOUR OWN JUDGEMENT",
    )
}
