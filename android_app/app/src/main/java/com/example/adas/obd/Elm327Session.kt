package com.example.adas.obd

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One ELM327 command channel over any byte transport (GATT or an RFCOMM socket).
 *
 * An ELM327 answers one command at a time and ends every reply with a '>'
 * prompt. [write] sends raw bytes; the transport passes what it receives to
 * [onBytes], from any thread and in pieces of any size.
 */
class Elm327Link(private val write: (ByteArray) -> Unit) {
    private val lock = Any()
    private val reply = StringBuilder()
    private var pending: CompletableDeferred<String>? = null

    fun onBytes(bytes: ByteArray, length: Int = bytes.size) {
        val waiting: CompletableDeferred<String>?
        val text: String
        synchronized(lock) {
            reply.append(String(bytes, 0, length, Charsets.US_ASCII))
            if (!reply.contains('>')) return
            text = reply.toString()
            reply.setLength(0)
            waiting = pending
            pending = null
        }
        waiting?.complete(text)
    }

    /** Sends [command] and returns the reply, or null if no prompt came within [timeoutMs]. */
    suspend fun send(command: String, timeoutMs: Long): String? {
        val answer = CompletableDeferred<String>()
        synchronized(lock) {
            reply.setLength(0)
            pending = answer
        }
        write((command + "\r").toByteArray(Charsets.US_ASCII))
        return withTimeoutOrNull(timeoutMs) { answer.await() }
    }
}

/** What a running session reports back to its [TelemetrySource]. */
interface Elm327Listener {
    /** The car answers and speed is being read. */
    fun onCarConnected()

    /** The adapter answers but the car does not: ignition off, or the link to the ECU was lost. */
    fun onWaitingForCar()

    fun onTelemetry(transform: (VehicleTelemetry) -> VehicleTelemetry)
}

/**
 * Sets the adapter up, then polls the car until cancelled.
 *
 * @param slowDataWanted false while no feature uses the slow values: then none of their requests is sent.
 * @param elapsedMs monotonic clock for [VehicleTelemetry.speedElapsedMs].
 * @return false if the adapter never answered a setup command; otherwise it does not return.
 */
suspend fun runElm327Session(
    link: Elm327Link,
    listener: Elm327Listener,
    slowDataWanted: () -> Boolean = { true },
    elapsedMs: () -> Long
): Boolean {
    var answered = false
    for (command in INIT_COMMANDS) {
        if (link.send(command, INIT_TIMEOUT_MS) != null) answered = true
        delay(INIT_GAP_MS)
    }
    if (!answered) return false

    // Speed is safety-relevant, so it is polled every tick; the slower
    // secondary PIDs (RPM, coolant, throttle) round-robin one per tick.
    val secondaries = listOf<Pair<String, (String) -> Unit>>(
        PID_RPM to { raw ->
            parseRpm(raw)?.let { v -> listener.onTelemetry { it.copy(rpm = v, rpmElapsedMs = elapsedMs()) } }
        },
        PID_COOLANT to { raw ->
            parseCoolantC(raw)?.let { v ->
                listener.onTelemetry { it.copy(coolantC = v, coolantElapsedMs = elapsedMs()) }
            }
        },
        PID_THROTTLE to { raw ->
            parseThrottlePct(raw)?.let { v ->
                listener.onTelemetry { it.copy(throttlePct = v, throttleElapsedMs = elapsedMs()) }
            }
        },
    )
    var nextSecondary = 0
    var mayHaveRestarted = false
    while (true) {
        // With automatic protocol selection the first request makes the adapter try every bus, which
        // takes several seconds, and any byte sent meanwhile aborts the search ("STOPPED"). So ask
        // once with a long timeout, and poll at the normal rate only after the car has answered.
        while (link.send(PID_SUPPORTED, SEARCH_TIMEOUT_MS)?.let(::isCarAnswering) != true) {
            listener.onWaitingForCar()
            mayHaveRestarted = true
            delay(SEARCH_RETRY_MS)
        }
        // Starting the engine can pull the voltage down so far that the adapter restarts ("LV RESET")
        // and forgets its settings. It keeps the protocol, so that is not searched for again.
        if (mayHaveRestarted) for (command in FORMAT_COMMANDS) link.send(command, CMD_TIMEOUT_MS)
        // ATDPN until it is answered, twice at most per connection: Mode 03
        // replies are laid out differently on CAN than on the older protocols.
        var canProtocol: Boolean? = null
        var protocolRequests = 0
        var slowWasWanted = false
        var connected = false
        var misses = 0
        // Slow state is per connection: a request the car does not support
        // is dropped after two failures in a row, until the car reconnects.
        var outsideFailures = 0
        var batteryFailures = 0
        var codesFailures = 0
        var outsideDisabled = false
        var batteryDisabled = false
        var codesDisabled = false
        var pendingCodes = false
        var slowSlot = 0
        var nextSlowAtMs = elapsedMs() + SLOW_INTERVAL_MS
        while (misses < MAX_SPEED_MISSES) {
            val speed = link.send(PID_SPEED, CMD_TIMEOUT_MS)?.let(::parseSpeedKmh)
            if (speed != null) {
                misses = 0
                listener.onTelemetry { it.copy(speedKmh = speed, speedElapsedMs = elapsedMs()) }
                if (!connected) {
                    connected = true
                    listener.onCarConnected()
                }
            } else {
                misses++
                listener.onTelemetry { it.copy(speedKmh = null, speedElapsedMs = null) }
            }
            // Exactly one non-speed request per tick: a due slow request
            // takes the secondary's place in that tick, it is never added
            // on top, so the speed tick rate cannot drop. A pending
            // Mode 03 (queued by a 0101 that reported codes) takes the
            // next tick's slot the same way. Slots run about every 10 s;
            // every sixth slot asks for codes, i.e. about every 60 s.
            var slowKind: SlowRequest? = null
            val slowWanted = slowDataWanted()
            if (slowWasWanted && !slowWanted) {
                // Switched off: an old value must not reappear when it is switched on again.
                pendingCodes = false
                listener.onTelemetry {
                    it.copy(outsideTempC = null, batteryVolts = null, batteryElapsedMs = null, faultCodes = null)
                 }
            }
            slowWasWanted = slowWanted
            if (!slowWanted) {
                // Exactly the requests the app sent before these values existed.
            } else if (speed == null) {
                // The car may be gone: nothing extra may make noticing that take longer.
            } else if (canProtocol == null && protocolRequests < MAX_SLOW_FAILURES) {
                protocolRequests++
                slowKind = SlowRequest.PROTOCOL
            } else if (pendingCodes) {
                slowKind = SlowRequest.CODES
            } else if (elapsedMs() >= nextSlowAtMs) {
                val kind = when {
                    slowSlot % CODES_SLOT_PERIOD == CODES_SLOT_PERIOD - 1 -> SlowRequest.CODES_COUNT
                    slowSlot % 2 == 0 -> SlowRequest.OUTSIDE_TEMP
                    else -> SlowRequest.BATTERY
                }
                slowSlot++
                nextSlowAtMs = elapsedMs() + SLOW_INTERVAL_MS
                val disabled = when (kind) {
                    SlowRequest.OUTSIDE_TEMP -> outsideDisabled
                    SlowRequest.BATTERY -> batteryDisabled
                    else -> codesDisabled
                }
                if (!disabled) slowKind = kind
            }
            if (slowKind != null) {
                when (slowKind) {
                    SlowRequest.PROTOCOL ->
                        canProtocol = link.send(CMD_PROTOCOL, SLOW_TIMEOUT_MS)?.let(::isCanProtocolReply)
                    SlowRequest.OUTSIDE_TEMP -> {
                        val value = link.send(PID_OUTSIDE_TEMP, SLOW_TIMEOUT_MS)?.let(::parseOutsideTempC)
                        if (value != null) {
                            outsideFailures = 0
                            listener.onTelemetry { it.copy(outsideTempC = value) }
                        } else if (++outsideFailures >= MAX_SLOW_FAILURES) {
                            outsideDisabled = true
                            // Dropped: clear the stale last value, not report it forever.
                            listener.onTelemetry { it.copy(outsideTempC = null) }
                        }
                    }
                    SlowRequest.BATTERY -> {
                        val value = link.send(CMD_BATTERY, SLOW_TIMEOUT_MS)?.let(::parseBatteryVolts)
                        if (value != null) {
                            batteryFailures = 0
                            listener.onTelemetry { it.copy(batteryVolts = value, batteryElapsedMs = elapsedMs()) }
                        } else if (++batteryFailures >= MAX_SLOW_FAILURES) {
                            batteryDisabled = true
                            listener.onTelemetry { it.copy(batteryVolts = null, batteryElapsedMs = null) }
                        }
                    }
                    SlowRequest.CODES_COUNT -> {
                        val count = link.send(PID_STORED_CODES, SLOW_TIMEOUT_MS)?.let(::parseStoredCodeCount)
                        when {
                            count == null -> {
                                if (++codesFailures >= MAX_SLOW_FAILURES) {
                                    codesDisabled = true
                                    listener.onTelemetry { it.copy(faultCodes = null) }
                                }
                            }
                            count == 0 -> {
                                codesFailures = 0
                                pendingCodes = false
                                listener.onTelemetry { it.copy(faultCodes = emptyList()) }
                            }
                            else -> {
                                // Codes exist: Mode 03 goes in the next tick's slot.
                                // The failure streak only resets when a codes
                                // request completes, so repeated 03 failures
                                // still count even though 0101 keeps answering.
                                pendingCodes = true
                            }
                        }
                    }
                    SlowRequest.CODES -> {
                        val codes = link.send(CMD_CODES, SLOW_TIMEOUT_MS)
                            ?.let { parseFaultCodes(it, canProtocol) }
                        pendingCodes = false
                        if (codes != null && codes.isNotEmpty()) {
                            codesFailures = 0
                            listener.onTelemetry { it.copy(faultCodes = codes) }
                        } else {
                            // Null, or a valid empty reply contradicting the
                            // 0101 count that queued this request: unknown, not none.
                            listener.onTelemetry { it.copy(faultCodes = null) }
                            if (++codesFailures >= MAX_SLOW_FAILURES) codesDisabled = true
                        }
                    }
                }
            } else {
                val (command, handle) = secondaries[nextSecondary]
                nextSecondary = (nextSecondary + 1) % secondaries.size
                link.send(command, CMD_TIMEOUT_MS)?.let(handle)
            }
            delay(POLL_INTERVAL_MS)
        }
        listener.onTelemetry { VehicleTelemetry() }
        listener.onWaitingForCar()
        mayHaveRestarted = true
    }
}

/** The slow requests that share the secondary slot, about one per 10 s. */
private enum class SlowRequest { PROTOCOL, OUTSIDE_TEMP, BATTERY, CODES_COUNT, CODES }

private const val PID_SUPPORTED = "0100"
private const val PID_SPEED = "010D"
private const val PID_RPM = "010C"
private const val PID_COOLANT = "0105"
private const val PID_THROTTLE = "0111"
private const val PID_OUTSIDE_TEMP = "0146"
private const val PID_STORED_CODES = "0101"
private const val CMD_PROTOCOL = "ATDPN"
private const val CMD_BATTERY = "ATRV"
private const val CMD_CODES = "03"
/** No echo, no line feeds, no spaces. */
private val FORMAT_COMMANDS = listOf("ATE0", "ATL0", "ATS0")
private val INIT_COMMANDS = listOf("ATZ") + FORMAT_COMMANDS + "ATSP0"
private const val INIT_TIMEOUT_MS = 5_000L
private const val INIT_GAP_MS = 120L
private const val SEARCH_TIMEOUT_MS = 15_000L
private const val SEARCH_RETRY_MS = 1_500L
private const val CMD_TIMEOUT_MS = 2_500L
private const val POLL_INTERVAL_MS = 400L
private const val MAX_SPEED_MISSES = 5
private const val SLOW_INTERVAL_MS = 10_000L
/** Short, so that even an adapter that never answers leaves the last speed younger than 3 s (SpeedSelection.kt). */
private const val SLOW_TIMEOUT_MS = 1_500L
private const val CODES_SLOT_PERIOD = 6
private const val MAX_SLOW_FAILURES = 2
