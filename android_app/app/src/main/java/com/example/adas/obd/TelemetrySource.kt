package com.example.adas.obd

import kotlinx.coroutines.flow.StateFlow

/**
 * Vehicle telemetry infrastructure — deliberately decoupled from the detector.
 *
 * This package reads OBD-II data from an ELM327 adapter and knows nothing about
 * the TFLite model, the IDD dataset, or inference. It is model-agnostic edge
 * infrastructure: a [TelemetrySource] produces a live [VehicleTelemetry] stream,
 * and the app renders it on the HUD. Three implementations sit behind this one
 * interface — [ObdBleManager] (real ELM327 over Bluetooth LE), [ObdClassicManager]
 * (real ELM327 over classic Bluetooth) and [SimulatedTelemetrySource] (a synthetic speed curve for bench testing without
 * a car) — so callers never depend on the transport.
 */

/** Connection lifecycle of a [TelemetrySource]. */
enum class ObdConnectionState {
    /** No source active / adapter released. */
    DISCONNECTED,
    /** BLE scan in progress, looking for an ELM327 adapter. */
    SCANNING,
    /** Adapter found; GATT connection + service discovery underway. */
    CONNECTING,
    /** GATT ready; running the ELM327 AT init handshake. */
    INITIALIZING,
    /** Streaming valid telemetry. */
    CONNECTED,
    /** Fatal error (see [TelemetrySource.lastError]). */
    ERROR
}

/**
 * A snapshot of vehicle telemetry. Each field is null until its PID has been
 * read at least once; further PIDs become additional nullable fields plus one
 * line in the poller.
 *
 * @param speedKmh    Vehicle speed from OBD-II PID 010D, or null if not yet read.
 * @param rpm         Engine RPM from PID 010C.
 * @param coolantC    Engine coolant temperature (°C) from PID 0105.
 * @param throttlePct Throttle position (0–100 %) from PID 0111.
 * @param updatedAtMs [System.currentTimeMillis] when this snapshot was produced.
 */
data class VehicleTelemetry(
    val speedKmh: Int? = null,
    val rpm: Int? = null,
    val coolantC: Int? = null,
    val throttlePct: Int? = null,
    val updatedAtMs: Long = 0L,
    val speedElapsedMs: Long? = null,
    /** When [throttlePct] was read, on the same clock as [speedElapsedMs]. */
    val throttleElapsedMs: Long? = null,
    /** When [rpm] was read, same clock: a value the car stopped sending must not count for ever. */
    val rpmElapsedMs: Long? = null,
    /** When [coolantC] was read, same clock. */
    val coolantElapsedMs: Long? = null,
    /** Outside air temperature (°C), PID 0146. Null when the car does not support it. */
    val outsideTempC: Int? = null,
    /** Adapter supply voltage (ATRV). */
    val batteryVolts: Float? = null,
    /** When [batteryVolts] was read, same clock: it is asked for only every 20 to 40 s. */
    val batteryElapsedMs: Long? = null,
    /** Stored fault codes such as "P0301". Null = not read, empty = the car reports none. */
    val faultCodes: List<String>? = null
)

/**
 * A live source of [VehicleTelemetry]. All state is exposed as [StateFlow] so the
 * ViewModel can mirror whichever source is currently active.
 */
interface TelemetrySource {
    val connectionState: StateFlow<ObdConnectionState>
    val telemetry: StateFlow<VehicleTelemetry>
    /** Why the source is in [ObdConnectionState.ERROR], or what it waits for while INITIALIZING; else null. */
    val lastError: StateFlow<String?>

    /** Begin connecting / producing telemetry. Idempotent. */
    fun start()

    /** Stop, release the transport, and reset to [ObdConnectionState.DISCONNECTED]. */
    fun stop()
}
