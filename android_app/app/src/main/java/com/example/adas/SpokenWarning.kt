package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.dms.DriverWarning
import com.example.adas.lane.DepartureSide

internal data class SpokenWarning(val text: String, val urgent: Boolean = false)

/** Use the gated banner severity. Speed, TTC and other changing HUD values stay silent. */
internal fun spokenWarning(
    level: AlertLevel,
    label: String?,
    departure: DepartureSide,
    driver: DriverWarning?,
    simulatedDriver: Boolean
): SpokenWarning? {
    if (level == AlertLevel.UNAVAILABLE) return null
    val subject = when (label) {
        "person" -> "pedestrian"
        "vehicle_fallback" -> "vehicle"
        "autorickshaw" -> "auto rickshaw"
        "traffic_sign" -> "traffic sign"
        "traffic_light" -> "traffic light"
        null, "object" -> "obstacle"
        else -> label
    }
    if (level == AlertLevel.DANGER) {
        return SpokenWarning("Warning! $subject ahead. Brake!", urgent = true)
    }
    if (level == AlertLevel.CAUTION) {
        return SpokenWarning("Warning. $subject too close. Slow down.")
    }
    return when (departure) {
        DepartureSide.LEFT -> SpokenWarning("Warning. Lane departure left.")
        DepartureSide.RIGHT -> SpokenWarning("Warning. Lane departure right.")
        DepartureSide.NONE -> driver?.let {
            val prefix = if (simulatedDriver) "Simulation. " else ""
            SpokenWarning(prefix + it.speech, !simulatedDriver && it.level == DriverAlertLevel.DANGER)
        }
    }
}

/** One announcement per continuous hazard, with a cooldown across brief detection gaps. */
internal class WarningCadence {
    private var active: SpokenWarning? = null
    private val lastSpoken = mutableMapOf<SpokenWarning, Long>()
    private var nextCautionMs = 0L

    fun shouldSpeak(warning: SpokenWarning?, nowMs: Long): Boolean {
        if (warning == null) {
            active = null
            return false
        }
        if (warning == active) return false
        if (!warning.urgent && nowMs < nextCautionMs) return false
        val escalating = warning.urgent && active?.urgent == false
        val previous = lastSpoken[warning]
        if (!escalating && previous != null && nowMs - previous < 5_000L) return false

        active = warning
        lastSpoken[warning] = nowMs
        nextCautionMs = nowMs + 2_500L
        return true
    }
}
