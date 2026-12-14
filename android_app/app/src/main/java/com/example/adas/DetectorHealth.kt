package com.example.adas

enum class DetectorHealth(val label: String) {
    OFF("Off"), STARTING("Starting"), RUNNING("Active"), STALLED("Stalled"), UNAVAILABLE("Unavailable")
}

internal const val MAX_FRAME_AGE_MS = 1_500L

internal fun isStalled(state: DetectorHealth, now: Long, start: Long, last: Long): Boolean =
    when (state) {
        DetectorHealth.STARTING -> now - start > 5_000L
        DetectorHealth.RUNNING -> now - last > MAX_FRAME_AGE_MS
        else -> false
    }
