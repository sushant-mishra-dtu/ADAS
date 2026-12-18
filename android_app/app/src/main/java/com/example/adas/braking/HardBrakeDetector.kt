package com.example.adas.braking

import java.util.Locale
import kotlin.math.abs

data class HardBrake(val peakG: Float, val fromKmh: Int, val toKmh: Int, val atMs: Long) {
    /** Reason stored with the clip, e.g. "HARD BRAKING · 0.5 g · 62 to 31 km/h". */
    val reason: String
        get() = String.format(Locale.ROOT, "HARD BRAKING · %.1f g · %d to %d km/h", peakG, fromKmh, toKmh)
}

data class HardBrakeConfig(
    val thresholdG: Float = 0.4f,
    /** Deceleration is measured over a window at least this long: OBD speed is whole km/h about every 0.5 s. */
    val minWindowMs: Long = 800,
    val maxWindowMs: Long = 1_600,
    val maxSampleGapMs: Long = 1_500,
    val cooldownMs: Long = 20_000
)

class HardBrakeDetector(private val config: HardBrakeConfig = HardBrakeConfig()) {
    // Accepted samples only, oldest first, pruned to the last maxWindowMs.
    private val samples = mutableListOf<Pair<Long, Int>>()
    private var lastSampleMs: Long? = null
    // The last reading rejected as impossible. Samples still consistent with
    // it are part of the same bad episode, however long ago the last
    // accepted sample was; the gap rule eventually restarts the history.
    private var suspectSample: Pair<Long, Int>? = null
    private var cooldownUntilMs = Long.MIN_VALUE
    // After an event the manoeuvre is latched: braking that merely continues
    // past the cooldown must not raise a second event for the same stop.
    private var latched = false

    /**
     * Feed the latest real OBD sample; the same sample may be fed many times.
     * @param sampleMs when the car answered, monotonic. Null speed or null time = no valid sample.
     * @return an event once per braking manoeuvre, otherwise null.
     */
    fun update(obdSpeedKmh: Int?, sampleMs: Long?): HardBrake? {
        if (obdSpeedKmh == null || sampleMs == null) {
            restartHistory()
            return null
        }
        val lastMs = lastSampleMs
        if (lastMs != null) {
            // The same sample fed again: not a new measurement.
            if (sampleMs == lastMs) return null
            if (sampleMs < lastMs || sampleMs - lastMs > config.maxSampleGapMs) restartHistory()
        }
        val previous = samples.lastOrNull()
        val suspect = suspectSample
        if (previous != null && suspect != null && !isImpossibleJump(suspect, sampleMs, obdSpeedKmh)) {
            // Still consistent with the rejected reading: same bad episode.
            suspectSample = sampleMs to obdSpeedKmh
            return null
        }
        if (previous != null && isImpossibleJump(previous, sampleMs, obdSpeedKmh)) {
            // One wild reading (e.g. a jump to 0): drop it, keep the history
            // so the next sane sample is still compared with the last good one.
            suspectSample = sampleMs to obdSpeedKmh
            return null
        }
        suspectSample = null
        // After a lost signal and a full cooldown this is another manoeuvre, even if it begins with braking.
        if (samples.isEmpty() && sampleMs >= cooldownUntilMs) latched = false
        samples += sampleMs to obdSpeedKmh
        lastSampleMs = sampleMs
        val cutoff = sampleMs - config.maxWindowMs
        while (samples.isNotEmpty() && samples.first().first < cutoff) samples.removeAt(0)

        val decelG = windowDecelG() ?: return null
        if (latched) {
            if (decelG < config.thresholdG * REARM_FRACTION) latched = false else return null
        }
        if (decelG < config.thresholdG || sampleMs < cooldownUntilMs) return null
        val fromKmh = samples.first().second
        val toKmh = samples.last().second
        if (toKmh >= fromKmh) return null
        latched = true
        cooldownUntilMs = sampleMs + config.cooldownMs
        return HardBrake(decelG.toFloat(), fromKmh, toKmh, sampleMs)
    }

    fun reset() {
        restartHistory()
        latched = false
        cooldownUntilMs = Long.MIN_VALUE
    }

    // Only the samples are history; cooldown/latch survive a lost sample,
    // because losing the signal is not the end of the manoeuvre.
    private fun restartHistory() {
        samples.clear()
        lastSampleMs = null
        suspectSample = null
    }

    /**
     * Least-squares slope over the current window, in g. A slope through all
     * samples in the window is far less moved by whole-km/h rounding and
     * ±1 km/h jitter at the two ends than a single end-to-end difference:
     * over a 1.6 s window those errors are worth only a few hundredths of a
     * g, so 0.3 g stays below the 0.4 g threshold while 0.45 g clears it.
     */
    private fun windowDecelG(): Double? {
        if (samples.size < 2) return null
        val first = samples.first()
        val last = samples.last()
        if (last.first - first.first < config.minWindowMs) return null
        var sumT = 0.0
        var sumV = 0.0
        for ((tMs, kmh) in samples) {
            sumT += (tMs - first.first).toDouble()
            sumV += kmh
        }
        val meanT = sumT / samples.size
        val meanV = sumV / samples.size
        var numerator = 0.0
        var denominator = 0.0
        for ((tMs, kmh) in samples) {
            val dt = (tMs - first.first).toDouble() - meanT
            numerator += dt * (kmh - meanV)
            denominator += dt * dt
        }
        if (denominator == 0.0) return null
        val slopeKmhPerSec = numerator / denominator * 1000.0
        return -slopeKmhPerSec / KMH_PER_SEC_PER_G
    }

    /**
     * A jump from the previous accepted sample faster than any car brakes
     * (with 3 km/h of slack for rounding and jitter between the two
     * readings) is a bad reading, not braking.
     */
    private fun isImpossibleJump(previous: Pair<Long, Int>, sampleMs: Long, kmh: Int): Boolean {
        val dtSec = (sampleMs - previous.first) / 1000.0
        if (dtSec <= 0.0) return false
        val allowedKmh = MAX_PLAUSIBLE_G * KMH_PER_SEC_PER_G * dtSec + JUMP_SLACK_KMH
        return abs(kmh - previous.second) > allowedKmh
    }

    private companion object {
        const val KMH_PER_SEC_PER_G = 35.316 // 9.81 m/s² in km/h per second
        const val MAX_PLAUSIBLE_G = 1.3
        const val JUMP_SLACK_KMH = 3.0
        const val REARM_FRACTION = 0.5f
    }
}
