package com.example.adas.gap

import com.example.adas.fcw.Threat
import kotlin.math.exp

/** Labels followed as the vehicle ahead; people on foot or cycle are excluded. */
private val VEHICLE_LABELS = setOf(
    "motorcycle", "autorickshaw", "car", "truck", "bus", "vehicle_fallback"
)

/** Nearest vehicle in the ego path that has a distance estimate, or null. People and animals are not followed. */
fun leadVehicle(threats: List<Threat>): Threat? =
    threats
        .filter { threat ->
            val distance = threat.distanceMeters
            threat.inEgoPath && threat.label in VEHICLE_LABELS &&
                distance != null && distance.isFinite() && distance > 0f
        }
        .minByOrNull { it.distanceMeters ?: Float.MAX_VALUE }

data class FollowingGapConfig(
    val minSpeedKmh: Int = 30,
    val smoothingMs: Long = 1_000,
    /** Keep the last value this long when the vehicle is missed for a few frames. */
    val holdMs: Long = 700,
    val maxGapSeconds: Float = 6f
)

/** Time gap to the vehicle ahead. Information only: the camera distance is a rough estimate. */
class FollowingGap(private val config: FollowingGapConfig = FollowingGapConfig()) {

    private var smoothedGapSeconds: Float? = null
    private var smoothedTrackId: Int? = null
    private var lastSampleMs: Long? = null

    /** @return smoothed gap in seconds, or null when there is nothing to show. */
    fun update(lead: Threat?, speedKmh: Int?, tMs: Long): Float? {
        // Without a usable speed there is no gap to show, and any older
        // smoothed value would be stale when speed returns.
        if (speedKmh == null || speedKmh < config.minSpeedKmh || speedKmh <= 0) {
            clear()
            return null
        }

        val distanceMeters = lead?.distanceMeters
        if (lead == null || distanceMeters == null ||
            !distanceMeters.isFinite() || distanceMeters <= 0f
        ) {
            // A different lead without a usable distance ends the
            // previous vehicle's hold; a brief miss of the same lead does not.
            if (lead != null && lead.trackId != smoothedTrackId) clear()
            val held = smoothedGapSeconds
            val last = lastSampleMs
            if (held != null && last != null && tMs - last in 0..config.holdMs) {
                return held
            }
            clear()
            return null
        }

        // Smoothing is per vehicle: blending across a track change would
        // show a gap belonging to neither vehicle.
        if (lead.trackId != smoothedTrackId) clear()

        val rawGapSeconds = distanceMeters / (speedKmh / 3.6f)
        if (!rawGapSeconds.isFinite() || rawGapSeconds > config.maxGapSeconds) {
            clear()
            return null
        }

        val previous = smoothedGapSeconds
        val previousMs = lastSampleMs
        val dtMs = if (previousMs == null) 0L else tMs - previousMs
        val smoothed = when {
            previous == null || previousMs == null -> rawGapSeconds
            config.smoothingMs <= 0L || dtMs < 0L -> rawGapSeconds
            dtMs == 0L -> previous
            else -> {
                // Exponential smoothing with a time constant, so the
                // effect of a sample depends on elapsed time, not frame rate.
                val alpha = (1.0 - exp(-dtMs.toDouble() / config.smoothingMs.toDouble())).toFloat()
                previous + alpha * (rawGapSeconds - previous)
            }
        }

        smoothedGapSeconds = smoothed
        smoothedTrackId = lead.trackId
        lastSampleMs = tMs
        return smoothed
    }

    fun reset(): Unit = clear()

    private fun clear() {
        smoothedGapSeconds = null
        smoothedTrackId = null
        lastSampleMs = null
    }
}
