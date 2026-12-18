package com.example.adas.fog

import kotlin.math.ln

enum class FogLevel { NONE, POSSIBLE, LIKELY }

/** @param marginC estimated inner glass temperature minus cabin dew point; small or negative = fog. */
data class FogRisk(val level: FogLevel, val marginC: Float)

private const val LIKELY_MARGIN_C = 1f
private const val POSSIBLE_MARGIN_C = 3f

/** Extra margin demanded before dropping to a lower level, so the level does not flicker. */
private const val HYSTERESIS_C = 0.7f

/** Cabin dew point by the Magnus formula, in °C. */
internal fun dewPointC(tempC: Float, rhPct: Float): Float {
    val a = 17.27
    val b = 237.7
    val alpha = ln(rhPct / 100.0) + (a * tempC) / (b + tempC)
    return (b * alpha / (a - alpha)).toFloat()
}

/**
 * Level for [marginC] given the previous level. Going up a level is
 * immediate; leaving a level for a lower one needs the margin to clear
 * that level's threshold by [HYSTERESIS_C], so the level holds through
 * the band just above its own threshold.
 */
internal fun fogLevelForMargin(marginC: Float, previous: FogLevel): FogLevel {
    val likelyLimit = if (previous == FogLevel.LIKELY) LIKELY_MARGIN_C + HYSTERESIS_C else LIKELY_MARGIN_C
    val possibleLimit = if (previous == FogLevel.NONE) POSSIBLE_MARGIN_C else POSSIBLE_MARGIN_C + HYSTERESIS_C
    return when {
        marginC <= likelyLimit -> FogLevel.LIKELY
        marginC <= possibleLimit -> FogLevel.POSSIBLE
        else -> FogLevel.NONE
    }
}

/** Stateful only for hysteresis, so the chip does not flicker. */
class FogMonitor {
    private var currentLevel: FogLevel? = null

    /** @return null when any input is missing or out of range: then the app shows nothing. */
    fun update(cabinTempC: Float?, cabinRhPct: Float?, outsideTempC: Int?): FogRisk? {
        // NaN and infinity are in no range.
        if (cabinTempC == null || cabinRhPct == null || outsideTempC == null ||
            cabinTempC !in -30f..85f || cabinRhPct !in 1f..100f || outsideTempC !in -40..60
        ) {
            // No trustworthy reading: showing nothing, and forgetting the
            // old level so hysteresis does not resume across the gap.
            currentLevel = null
            return null
        }
        // The inner glass sits between cabin and outside air, closer to outside.
        val innerGlassC = outsideTempC + 0.35f * (cabinTempC - outsideTempC)
        val marginC = innerGlassC - dewPointC(cabinTempC, cabinRhPct)
        val level = fogLevelForMargin(marginC, currentLevel ?: FogLevel.NONE)
        currentLevel = level
        return FogRisk(level, marginC)
    }

    fun reset() {
        currentLevel = null
    }
}

/** Short driver text, or null for NONE. */
fun fogMessage(risk: FogRisk?): String? = when (risk?.level) {
    null, FogLevel.NONE -> null
    FogLevel.POSSIBLE -> "Windscreen may fog · turn on the demister"
    FogLevel.LIKELY -> "Windscreen likely to fog · turn on the demister"
}
