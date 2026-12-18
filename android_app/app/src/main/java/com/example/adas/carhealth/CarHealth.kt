package com.example.adas.carhealth

import java.util.Locale

enum class CarHealthKind { ENGINE_HOT, BATTERY_LOW, FAULT_CODES }

/** @param urgent the driver should act now (stop safely), not only visit a workshop. */
data class CarHealthMessage(val kind: CarHealthKind, val text: String, val urgent: Boolean = false)

private const val COOLANT_HOT_C = 110
private const val COOLANT_URGENT_C = 118
private const val COOLANT_CLEAR_BELOW_C = 105
private const val COOLANT_MIN_PLAUSIBLE_C = -40
private const val COOLANT_MAX_PLAUSIBLE_C = 150
private const val HOT_HOLD_MS = 5_000L
private const val URGENT_HOLD_MS = 2_000L

private const val BATTERY_HOLD_MS = 30_000L
private const val BATTERY_RUNNING_LIMIT_V = 12.2f
private const val BATTERY_RUNNING_CLEAR_V = 12.5f
private const val BATTERY_OFF_LIMIT_V = 11.8f
private const val BATTERY_OFF_CLEAR_V = 12.1f
private const val BATTERY_MIN_PLAUSIBLE_V = 6f
private const val BATTERY_MAX_PLAUSIBLE_V = 18f

class CarHealthMonitor {
    private enum class CoolantLevel { NONE, HOT, URGENT }
    private enum class EngineState { RUNNING, OFF, CRANKING, UNKNOWN }

    private var coolantLevel = CoolantLevel.NONE
    private var lastValidCoolantC: Int? = null
    // First sample time of the current run beyond each limit; null = no run.
    private var hotSinceMs: Long? = null
    private var urgentSinceMs: Long? = null
    private var lastCoolantSeenMs: Long? = null

    private var batteryActive = false
    private var batterySinceMs: Long? = null
    private var lastBatterySeenMs: Long? = null
    private var lastEngineState = EngineState.UNKNOWN
    private var lastValidBatteryVolts: Float? = null

    /**
     * Each value is judged by its own sample time: a value counts once,
     * when its sample time is new, because the same last-known value may
     * be passed in again and again between fresh readings.
     * @param faultCodes null = not read, empty = the car reports none.
     * @return current messages, most important first.
     */
    fun update(
        coolantC: Int?,
        coolantAtMs: Long?,
        batteryVolts: Float?,
        batteryAtMs: Long?,
        rpm: Int?,
        faultCodes: List<String>?
    ): List<CarHealthMessage> {
        updateCoolant(coolantC, coolantAtMs)
        updateBattery(batteryVolts, batteryAtMs, rpm)

        val messages = mutableListOf<CarHealthMessage>()
        when (coolantLevel) {
            CoolantLevel.URGENT -> messages += CarHealthMessage(
                CarHealthKind.ENGINE_HOT, "Engine overheating · stop safely", urgent = true
            )

            CoolantLevel.HOT -> messages += CarHealthMessage(
                CarHealthKind.ENGINE_HOT, "Engine hot $lastValidCoolantC °C · ease off"
            )

            CoolantLevel.NONE -> Unit
        }
        if (batteryActive) {
            val volts = lastValidBatteryVolts ?: 0f
            messages += CarHealthMessage(
                CarHealthKind.BATTERY_LOW,
                String.format(Locale.ROOT, "Battery low %.1f V · charge soon", volts)
            )
        }
        val codes = faultCodes
        if (codes != null && codes.isNotEmpty()) {
            val shown = codes.take(3)
            val extra = codes.size - shown.size
            val text = buildString {
                append("Fault codes ")
                append(shown.joinToString(", "))
                if (extra > 0) append(" +$extra more")
            }
            messages += CarHealthMessage(CarHealthKind.FAULT_CODES, text)
        }
        return messages
    }

    fun reset() {
        coolantLevel = CoolantLevel.NONE
        lastValidCoolantC = null
        hotSinceMs = null
        urgentSinceMs = null
        lastCoolantSeenMs = null
        batteryActive = false
        batterySinceMs = null
        lastBatterySeenMs = null
        lastEngineState = EngineState.UNKNOWN
        lastValidBatteryVolts = null
    }

    /**
     * A hold is proven by different samples: it runs from the first sample
     * at or beyond a limit to a later, new sample still beyond it. A normal
     * sample, a null or bad reading, or a backwards sample time restarts
     * the holds; only a normal valid sample can clear a raised message.
     */
    private fun updateCoolant(value: Int?, atMs: Long?) {
        if (atMs == null) {
            restartCoolantHolds()
            return
        }
        val seenMs = lastCoolantSeenMs
        val duplicate = seenMs == atMs
        val backwards = seenMs != null && atMs < seenMs
        lastCoolantSeenMs = atMs
        if (duplicate) return // the same sample again: no new evidence
        if (backwards) restartCoolantHolds()
        if (value == null || value !in COOLANT_MIN_PLAUSIBLE_C..COOLANT_MAX_PLAUSIBLE_C) {
            restartCoolantHolds()
            return
        }
        lastValidCoolantC = value
        when {
            value < COOLANT_CLEAR_BELOW_C -> {
                coolantLevel = CoolantLevel.NONE
                restartCoolantHolds()
            }

            value >= COOLANT_URGENT_C -> {
                if (urgentSinceMs == null) urgentSinceMs = atMs
                if (hotSinceMs == null) hotSinceMs = atMs
                if (atMs - urgentSinceMs!! >= URGENT_HOLD_MS) {
                    coolantLevel = CoolantLevel.URGENT
                } else if (atMs - hotSinceMs!! >= HOT_HOLD_MS) {
                    coolantLevel = CoolantLevel.HOT
                }
            }

            value >= COOLANT_HOT_C -> {
                urgentSinceMs = null
                if (hotSinceMs == null) hotSinceMs = atMs
                if (coolantLevel == CoolantLevel.URGENT) {
                    coolantLevel = CoolantLevel.HOT
                } else if (atMs - hotSinceMs!! >= HOT_HOLD_MS) {
                    coolantLevel = CoolantLevel.HOT
                }
            }

            else -> {
                // 105..109: a raised message holds, but no new hold builds.
                restartCoolantHolds()
                if (coolantLevel == CoolantLevel.URGENT) coolantLevel = CoolantLevel.HOT
            }
        }
    }

    private fun restartCoolantHolds() {
        hotSinceMs = null
        urgentSinceMs = null
    }

    private fun updateBattery(volts: Float?, atMs: Long?, rpm: Int?) {
        val seenMs = lastBatterySeenMs
        val duplicate = atMs != null && seenMs == atMs
        val backwards = atMs != null && seenMs != null && atMs < seenMs
        if (atMs != null) lastBatterySeenMs = atMs
        // Value and time gone together: the adapter is no longer asked, so no sample could ever clear the message.
        if (volts == null && atMs == null) batteryActive = false

        val state = when {
            rpm == null -> EngineState.UNKNOWN
            rpm > 400 -> EngineState.RUNNING
            rpm == 0 -> EngineState.OFF
            rpm in 1..400 -> EngineState.CRANKING
            else -> EngineState.UNKNOWN
        }
        // Any change of engine state restarts the hold; cranking and
        // unknown restart it too, and a voltage sample already seen does
        // not count for the new state (the duplicate check below).
        if (state != lastEngineState) batterySinceMs = null
        lastEngineState = state
        if (state == EngineState.CRANKING || state == EngineState.UNKNOWN) {
            batterySinceMs = null
            return
        }

        if (volts == null || atMs == null || volts !in BATTERY_MIN_PLAUSIBLE_V..BATTERY_MAX_PLAUSIBLE_V) {
            batterySinceMs = null
            return
        }
        if (backwards) batterySinceMs = null
        if (duplicate) return // already counted under the previous state, or never counted

        lastValidBatteryVolts = volts
        val limit = if (state == EngineState.RUNNING) BATTERY_RUNNING_LIMIT_V else BATTERY_OFF_LIMIT_V
        val clearLimit = if (state == EngineState.RUNNING) BATTERY_RUNNING_CLEAR_V else BATTERY_OFF_CLEAR_V
        when {
            volts >= clearLimit -> {
                batteryActive = false
                batterySinceMs = null
            }

            volts < limit -> {
                if (batterySinceMs == null) batterySinceMs = atMs
                if (atMs - batterySinceMs!! >= BATTERY_HOLD_MS) batteryActive = true
            }

            else -> batterySinceMs = null // inside the clear band: a normal sample restarts the hold
        }
    }
}
