package com.example.adas.camcheck

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** Grid every camera frame is averaged down to before the check. */
const val GRID_W = 32
const val GRID_H = 24

private const val CELLS = GRID_W * GRID_H
/** Below this mean a picture counts as dark (night, tunnel, black cover). */
private const val DARK_MEAN = 25f

/** Row-major [GRID_W] x [GRID_H] luma, each cell the mean of its pixels, 0..255. */
class GrayFrame(val luma: FloatArray) {
    init { require(luma.size == GRID_W * GRID_H) }

    companion object {
        /** Averages ARGB pixels (as from Bitmap.getPixels) into the grid. Luma = 0.299 R + 0.587 G + 0.114 B. */
        fun fromArgb(pixels: IntArray, width: Int, height: Int): GrayFrame {
            require(width > 0 && height > 0) { "bad size $width x $height" }
            require(pixels.size >= width * height) { "pixel buffer too small" }
            val sums = FloatArray(CELLS)
            val counts = IntArray(CELLS)
            for (y in 0 until height) {
                // Map pixel row to grid row. Box average over the pixels of each cell.
                val gy = (y * GRID_H / height).coerceAtMost(GRID_H - 1)
                val row = y * width
                for (x in 0 until width) {
                    val gx = (x * GRID_W / width).coerceAtMost(GRID_W - 1)
                    val p = pixels[row + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val i = gy * GRID_W + gx
                    sums[i] += 0.299f * r + 0.587f * g + 0.114f * b
                    counts[i]++
                }
            }
            var filled = 0
            var total = 0f
            for (i in 0 until CELLS) {
                if (counts[i] > 0) { sums[i] /= counts[i]; filled++; total += sums[i] }
            }
            // An image smaller than the grid leaves some cells empty. Use the overall mean there.
            val fallback = if (filled > 0) total / filled else 0f
            for (i in 0 until CELLS) if (counts[i] == 0) sums[i] = fallback
            return GrayFrame(sums)
        }
    }
}

enum class CameraStatus { OK, COVERED, FROZEN }

data class CameraCheckConfig(
    val minSpeedKmh: Int = 10,
    val holdMs: Long = 1_500,
    val recoverMs: Long = 500,
    val maxGapMs: Long = 1_000
)

/**
 * Stateful, one instance per camera session, single thread. Not thread-safe.
 *
 * tools/camera_check/camera_check.py runs the same rules over recorded clips: change both together.
 */
class CameraCheck(private val config: CameraCheckConfig = CameraCheckConfig()) {
    /** First frame of the current unchanged run. Later frames are compared with it, not with each other. */
    private val reference = FloatArray(CELLS)
    private val scratch = FloatArray(CELLS)
    private var hasReference = false
    private var lastTimeMs: Long? = null

    private var uniformSinceMs: Long? = null
    private var sameSinceMs: Long? = null
    private var recoverSinceMs: Long? = null
    private var status = CameraStatus.OK

    // Statistics of the current frame, kept in fields so that a frame allocates nothing.
    private var mean = 0f
    private var std = 0f
    private var texture = 0f
    private var range = 0f
    private var brightest = 0f

    /** @param obdSpeedKmh real OBD speed, or null when there is none (no adapter, stale, or simulated). */
    fun update(frame: GrayFrame, tMs: Long, obdSpeedKmh: Int?): CameraStatus {
        val luma = frame.luma
        computeStats(luma)
        // On a black road a few small lamps fill less than 2 % of the cells, so the percentiles miss them:
        // the brightest cell counts as well.
        val uniform = if (mean < DARK_MEAN) range < 4f && brightest - mean < 5f else std < 20f && texture < 2f
        val same = !hasReference || isSameAsReference(luma)

        // Nothing is known about the time in between, so every run starts again.
        val last = lastTimeMs
        if (last != null && (tMs <= last || tMs - last > config.maxGapMs)) {
            uniformSinceMs = null
            sameSinceMs = null
            recoverSinceMs = null
        }
        lastTimeMs = tMs

        if (obdSpeedKmh != null && obdSpeedKmh >= config.minSpeedKmh) {
            uniformSinceMs = if (uniform) uniformSinceMs ?: tMs else null
            // A changed frame is itself the first frame of the next possible run.
            sameSinceMs = if (same) sameSinceMs ?: tMs else tMs
        } else {
            uniformSinceMs = null
            sameSinceMs = null
        }
        if (!hasReference || !same) {
            luma.copyInto(reference)
            hasReference = true
        }

        if (status == CameraStatus.OK) {
            if (held(uniformSinceMs, tMs)) status = CameraStatus.COVERED
            else if (held(sameSinceMs, tMs)) status = CameraStatus.FROZEN
            return status
        }

        // Once raised, only a changing picture clears it: a stop or a lost speed proves nothing.
        if (!uniform && !same) {
            val since = recoverSinceMs ?: tMs
            recoverSinceMs = since
            if (tMs - since >= config.recoverMs) {
                status = CameraStatus.OK
                recoverSinceMs = null
            }
        } else {
            recoverSinceMs = null
        }
        // Covering a frozen camera is the more useful message. The reverse never happens.
        if (status == CameraStatus.FROZEN && held(uniformSinceMs, tMs)) status = CameraStatus.COVERED
        return status
    }

    fun reset() {
        hasReference = false
        lastTimeMs = null
        uniformSinceMs = null
        sameSinceMs = null
        recoverSinceMs = null
        status = CameraStatus.OK
    }

    private fun held(sinceMs: Long?, tMs: Long): Boolean = sinceMs != null && tMs - sinceMs >= config.holdMs

    private fun isSameAsReference(luma: FloatArray): Boolean {
        if (mean < DARK_MEAN) {
            // Dark frames differ by so little that only an exact copy counts as unchanged.
            for (i in 0 until CELLS) if (luma[i] != reference[i]) return false
            return true
        }
        var sum = 0f
        var largest = 0f
        for (i in 0 until CELLS) {
            val d = abs(luma[i] - reference[i])
            sum += d
            if (d > largest) largest = d
        }
        return sum / CELLS <= 0.25f && largest <= 1.5f
    }

    private fun computeStats(luma: FloatArray) {
        var sum = 0f
        for (i in 0 until CELLS) sum += luma[i]
        val m = sum / CELLS
        mean = m

        var varSum = 0f
        for (i in 0 until CELLS) {
            val d = luma[i] - m
            varSum += d * d
        }
        std = sqrt(varSum / CELLS)

        // Mean absolute difference between horizontal neighbours, and between vertical neighbours.
        var hSum = 0f
        for (y in 0 until GRID_H) {
            val base = y * GRID_W
            for (x in 0 until GRID_W - 1) {
                hSum += abs(luma[base + x + 1] - luma[base + x])
            }
        }
        val hAvg = hSum / ((GRID_W - 1) * GRID_H)
        var vSum = 0f
        for (y in 0 until GRID_H - 1) {
            val base = y * GRID_W
            for (x in 0 until GRID_W) {
                vSum += abs(luma[base + GRID_W + x] - luma[base + x])
            }
        }
        val vAvg = vSum / (GRID_W * (GRID_H - 1))
        texture = (hAvg + vAvg) / 2f

        // 98th minus 2nd percentile, linear interpolation as in numpy.
        luma.copyInto(scratch)
        scratch.sort()
        range = percentile(scratch, 98f) - percentile(scratch, 2f)
        brightest = scratch[CELLS - 1]
    }

    private fun percentile(sorted: FloatArray, p: Float): Float {
        val idx = (p / 100f) * (sorted.size - 1)
        val lo = floor(idx).toInt()
        val hi = ceil(idx).toInt()
        if (lo == hi) return sorted[lo]
        val frac = idx - lo
        return sorted[lo] * (1f - frac) + sorted[hi] * frac
    }
}
