package com.example.adas

import com.example.adas.camcheck.CameraStatus
import com.example.adas.carhealth.CarHealthMessage
import com.example.adas.fog.FogRisk
import com.example.adas.fog.fogMessage
import com.example.adas.guard.DOER_ALIVE_MS
import com.example.adas.obd.VehicleTelemetry
import java.util.Locale

/** Optional features built on OBD data. Every one is off until the driver turns it on in Settings. */
enum class ObdFeature(val key: String, val title: String, val description: String) {
    CAMERA_CHECK("obd_camera_check", "Camera check",
        "Stops the guard board's heartbeat when the camera is covered or frozen at 10 km/h or more."),
    FOLLOWING_GAP("obd_following_gap", "Following gap",
        "Shows the rough time gap to the vehicle ahead from 30 km/h. Information only."),
    HARD_BRAKING("obd_hard_braking", "Hard braking clips",
        "Saves a clip when the car brakes at about 0.4 g or more."),
    FOG("obd_fog", "Windscreen fog",
        "Needs the guard board and a car that reports the outside temperature."),
    CAR_HEALTH("obd_car_health", "Car health",
        "Engine temperature, battery voltage and stored fault codes."),
    DRIVER_REACTION("obd_driver_reaction", "Throttle reminder",
        "Adds words to a collision warning while the throttle is still pressed.")
}

/** Only these two use the values that need extra requests to the car; otherwise none of those is sent. */
internal fun needsSlowCarData(enabled: Set<ObdFeature>): Boolean =
    ObdFeature.FOG in enabled || ObdFeature.CAR_HEALTH in enabled

/** The engine speed, unless the car stopped sending it: it answers about every 1.5 s, later on a slow adapter. */
internal fun freshRpm(sample: VehicleTelemetry, nowMs: Long): Int? =
    sample.rpm.takeIf { sample.rpmElapsedMs != null && nowMs - sample.rpmElapsedMs in 0L..10_000L }

/** Heartbeats to the board need fresh detector output and, with the camera check on, a usable picture. */
internal fun doerAlive(nowMs: Long, lastOutputMs: Long, camera: CameraStatus): Boolean =
    nowMs - lastOutputMs < DOER_ALIVE_MS && camera == CameraStatus.OK

/** The speed a real warning may depend on: from the car itself, never simulated. */
internal fun realObdSpeed(speed: SpeedReading): Int? = speed.kmh.takeIf { speed.source == SpeedSource.OBD }

internal fun cameraMessage(status: CameraStatus): String? = when (status) {
    CameraStatus.OK -> null
    CameraStatus.COVERED -> "CAMERA COVERED"
    CameraStatus.FROZEN -> "CAMERA PICTURE FROZEN"
}

internal enum class ChipTone { INFO, CAUTION, DANGER }

internal data class FeatureChip(val text: String, val tone: ChipTone)

/** HUD chips, most important first. Values from a simulator always say so. */
internal fun buildFeatureChips(
    camera: CameraStatus,
    gapSeconds: Float?,
    gapSimulated: Boolean,
    fog: FogRisk?,
    fogSimulated: Boolean,
    health: List<CarHealthMessage>,
    healthSimulated: Boolean
): List<FeatureChip> = buildList {
    fun label(text: String, simulated: Boolean) = if (simulated) "SIM · $text" else text
    cameraMessage(camera)?.let { add(FeatureChip(it, ChipTone.DANGER)) }
    health.forEach {
        add(FeatureChip(label(it.text, healthSimulated), if (it.urgent) ChipTone.DANGER else ChipTone.CAUTION))
    }
    fogMessage(fog)?.let { add(FeatureChip(label(it, fogSimulated), ChipTone.CAUTION)) }
    gapSeconds?.let {
        add(FeatureChip(label("Gap ~%.1f s".format(Locale.ROOT, it), gapSimulated), ChipTone.INFO))
    }
}

/** What the car has sent so far, for Settings. "No reading": not asked yet (codes take a minute), failed or not supported. */
internal fun carReadings(sample: VehicleTelemetry, simulated: Boolean): String {
    val outside = sample.outsideTempC?.let { "$it °C" } ?: "no reading"
    val battery = sample.batteryVolts?.let { "%.1f V".format(Locale.ROOT, it) } ?: "no reading"
    val codes = sample.faultCodes?.let { if (it.isEmpty()) "none" else it.joinToString(", ") } ?: "no reading"
    return (if (simulated) "SIM · " else "") + "Outside $outside · Battery $battery · Fault codes $codes"
}

internal const val THROTTLE_BANNER = "  ·  FOOT OFF THE THROTTLE"
internal const val THROTTLE_SPEECH = " Foot off the accelerator."

/** Adds to a warning that is already showing. The level and the original words stay as they are. */
internal fun strengthenAlert(alert: AdasViewModel.AlertState, stillPressed: Boolean): AdasViewModel.AlertState =
    if (stillPressed && (alert.level == AdasViewModel.AlertLevel.CAUTION || alert.level == AdasViewModel.AlertLevel.DANGER))
        alert.copy(message = alert.message + THROTTLE_BANNER)
    else alert
