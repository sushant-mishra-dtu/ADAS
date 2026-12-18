package com.example.adas

enum class SpeedSource { OBD, GPS, SIM, UNKNOWN }

data class SpeedReading(val kmh: Int? = null, val source: SpeedSource = SpeedSource.UNKNOWN)

// Use the sample clock, never the time a cached fix was read or another PID arrived.
internal fun selectSpeed(
    nowMs: Long,
    connected: Boolean,
    simulated: Boolean,
    obd: Int?,
    obdAtMs: Long?,
    gps: Int?,
    gpsAtMs: Long?
): SpeedReading {
    fun fresh(at: Long?) = at != null && nowMs - at in 0L..3_000L
    return when {
        connected && obd != null && fresh(obdAtMs) ->
            SpeedReading(obd, if (simulated) SpeedSource.SIM else SpeedSource.OBD)
        simulated -> SpeedReading(null, SpeedSource.SIM)
        gps != null && fresh(gpsAtMs) -> SpeedReading(gps, SpeedSource.GPS)
        else -> SpeedReading()
    }
}
