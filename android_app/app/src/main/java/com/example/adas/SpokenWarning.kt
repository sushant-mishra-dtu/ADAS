package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.dms.DriverWarning
import com.example.adas.lane.DepartureSide

internal data class SpokenWarning(
    val text: String,
    val urgent: Boolean = false,
    val simulated: Boolean = false
)

/**
 * Use the gated banner severity. Speed, TTC and other changing HUD values stay silent.
 *
 * Same priority as [selectBanner], so the voice and the banner never disagree. The one
 * difference: a simulated driver is spoken (and says so) although the banner omits it.
 */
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
    if (!simulatedDriver && driver?.level == DriverAlertLevel.DANGER) {
        return SpokenWarning(driver.speech, urgent = true)
    }
    return when (departure) {
        DepartureSide.LEFT -> SpokenWarning("Warning. Lane departure left.")
        DepartureSide.RIGHT -> SpokenWarning("Warning. Lane departure right.")
        DepartureSide.NONE -> driver?.let {
            if (simulatedDriver) SpokenWarning("Simulation. ${it.speech}", simulated = true)
            else SpokenWarning(it.speech)
        }
    }
}

/** One announcement per continuous hazard, with a cooldown across brief detection gaps. */
internal class WarningCadence {
    private var active: SpokenWarning? = null
    private val lastSpoken = mutableMapOf<SpokenWarning, Long>()
    private var nextCautionMs = 0L
    private var retryAtMs = 0L

    fun shouldSpeak(warning: SpokenWarning?, nowMs: Long): Boolean {
        if (warning == null) {
            active = null
            return false
        }
        if (warning == active || nowMs < retryAtMs) return false
        if (!warning.urgent && nowMs < nextCautionMs) return false
        val escalating = warning.urgent && active?.urgent == false
        val previous = lastSpoken[warning]
        if (!escalating && previous != null && nowMs - previous < 5_000L) return false

        active = warning
        lastSpoken[warning] = nowMs
        // A bench simulation must never hold back a real warning.
        if (!warning.simulated) nextCautionMs = nowMs + 2_500L
        return true
    }

    /** Speech was cut off (stall, guard rejection): a hazard that is still there is new again. */
    fun reset() {
        active = null
        lastSpoken.clear()
        nextCautionMs = 0L
    }

    /** The engine refused the last warning, so nobody heard it: try again in a second. */
    fun speechFailed(nowMs: Long) {
        reset()
        retryAtMs = nowMs + 1_000L
    }
}
