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
 * @param elapsedMs monotonic clock for [VehicleTelemetry.speedElapsedMs].
 * @return false if the adapter never answered a setup command; otherwise it does not return.
 */
suspend fun runElm327Session(link: Elm327Link, listener: Elm327Listener, elapsedMs: () -> Long): Boolean {
    var answered = false
    for (command in INIT_COMMANDS) {
        if (link.send(command, INIT_TIMEOUT_MS) != null) answered = true
        delay(INIT_GAP_MS)
    }
    if (!answered) return false

    // Speed is safety-relevant, so it is polled every tick; the slower
    // secondary PIDs (RPM, coolant, throttle) round-robin one per tick.
    val secondaries = listOf<Pair<String, (String) -> Unit>>(
        PID_RPM to { raw -> parseRpm(raw)?.let { v -> listener.onTelemetry { it.copy(rpm = v) } } },
        PID_COOLANT to { raw -> parseCoolantC(raw)?.let { v -> listener.onTelemetry { it.copy(coolantC = v) } } },
        PID_THROTTLE to { raw -> parseThrottlePct(raw)?.let { v -> listener.onTelemetry { it.copy(throttlePct = v) } } },
    )
    var nextSecondary = 0
    while (true) {
        // With automatic protocol selection the first request makes the adapter try every bus, which
        // takes several seconds, and any byte sent meanwhile aborts the search ("STOPPED"). So ask
        // once with a long timeout, and poll at the normal rate only after the car has answered.
        while (link.send(PID_SUPPORTED, SEARCH_TIMEOUT_MS)?.let(::isCarAnswering) != true) {
            listener.onWaitingForCar()
            delay(SEARCH_RETRY_MS)
        }
        var connected = false
        var misses = 0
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
            val (command, handle) = secondaries[nextSecondary]
            nextSecondary = (nextSecondary + 1) % secondaries.size
            link.send(command, CMD_TIMEOUT_MS)?.let(handle)
            delay(POLL_INTERVAL_MS)
        }
        listener.onTelemetry { VehicleTelemetry() }
        listener.onWaitingForCar()
    }
}

private const val PID_SUPPORTED = "0100"
private const val PID_SPEED = "010D"
private const val PID_RPM = "010C"
private const val PID_COOLANT = "0105"
private const val PID_THROTTLE = "0111"
private val INIT_COMMANDS = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATSP0")
private const val INIT_TIMEOUT_MS = 5_000L
private const val INIT_GAP_MS = 120L
private const val SEARCH_TIMEOUT_MS = 15_000L
private const val SEARCH_RETRY_MS = 1_500L
private const val CMD_TIMEOUT_MS = 2_500L
private const val POLL_INTERVAL_MS = 400L
private const val MAX_SPEED_MISSES = 5
