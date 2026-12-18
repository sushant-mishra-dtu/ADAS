package com.example.adas.obd

import java.util.UUID
import kotlin.math.roundToInt

/**
 * Pure, Android-free helpers for the OBD-II / ELM327 layer.
 *
 * Kept transport-agnostic and side-effect-free so the PID parsers can be
 * exercised by plain JVM unit tests (see `ObdParsingTest`).
 */

// ── ELM327 response parsing ──────────────────────────────────────────────────

// Status strings an ELM327 can return in place of a data frame. Compared against
// whitespace-stripped, uppercased lines, so no spaces here.
private val NON_DATA_TOKENS = listOf(
    "NODATA", "SEARCHING", "STOPPED", "UNABLETOCONNECT",
    "BUSINIT", "BUSERROR", "CANERROR", "ERROR", "?", "OK"
)

private const val HEX_DIGITS = "0123456789ABCDEF"

/**
 * True for a line that says a reply is incomplete: "<DATA ERROR", "BUFFER FULL", "STOPPED", "LV RESET", …
 * [line] is uppercase without spaces. "SEARCHING..." and "BUS INIT: OK" are normal.
 */
private fun isErrorLine(line: String): Boolean =
    line.any { it !in HEX_DIGITS && it != ':' } &&
        !line.startsWith("SEARCHING") && line != "OK" && !(line.startsWith("BUSINIT") && line.endsWith("OK"))

/**
 * Parse the ELM327 reply to a Mode 01 request for [pidHex], reading [dataBytes]
 * data bytes as one big-endian unsigned value.
 *
 * A positive response echoes the mode with +0x40 and the PID, followed by the
 * data bytes: `41 <PID> XX [YY …]`. We tolerate spaces on/off, command echo,
 * header/prompt characters, and interleaved status lines ("SEARCHING...",
 * "NO DATA", …).
 *
 * @return the raw unsigned value, or null if the reply holds no valid frame.
 */
fun parseMode01(raw: String, pidHex: String, dataBytes: Int): Int? {
    if (raw.isBlank()) return null
    val marker = "41" + pidHex.uppercase()
    // ELM327 delimits frames with CR; '>' is the ready prompt.
    val lines = raw.uppercase().split('\r', '\n', '>')
    for (line in lines) {
        val compact = line.replace(" ", "").trim()
        if (compact.isEmpty()) continue
        if (NON_DATA_TOKENS.any { compact.contains(it) }) continue
        if (!compact.all { it in HEX_DIGITS }) continue // not a data frame
        // A late fault-code reply: its codes may contain the marker by chance.
        if (compact.startsWith("43")) continue
        val idx = compact.indexOf(marker)
        val end = idx + marker.length + dataBytes * 2
        if (idx >= 0 && end <= compact.length) {
            return compact.substring(idx + marker.length, end).toIntOrNull(16)
        }
    }
    return null
}

// SAE J1979 Mode-01 conversions. Each parser returns null when the reply holds
// no valid frame for its PID.

/** PID 010D — vehicle speed: one byte, km/h as-is (0–255). */
fun parseSpeedKmh(raw: String): Int? = parseMode01(raw, "0D", 1)

/** PID 010C — engine RPM: two bytes, ((A*256)+B)/4. */
fun parseRpm(raw: String): Int? = parseMode01(raw, "0C", 2)?.let { it / 4 }

/** PID 0105 — coolant temperature: one byte, A−40 °C (−40…215). */
fun parseCoolantC(raw: String): Int? = parseMode01(raw, "05", 1)?.let { it - 40 }

/** PID 0111 — throttle position: one byte, A*100/255 %. */
fun parseThrottlePct(raw: String): Int? =
    parseMode01(raw, "11", 1)?.let { (it * 100f / 255f).roundToInt() }

/** PID 0146 — outside air temperature: one byte, A−40 °C. */
fun parseOutsideTempC(raw: String): Int? = parseMode01(raw, "46", 1)?.let { it - 40 }

/** ATRV — adapter supply voltage, replied as e.g. "12.6V". */
fun parseBatteryVolts(raw: String): Float? =
    raw.uppercase().split('\r', '\n', '>').firstNotNullOfOrNull { line ->
        // The whole line, so that "ELM327 v1.5" or a late "41 0D 14" is not a voltage.
        VOLTS.matchEntire(line.filterNot { it.isWhitespace() })?.groupValues?.get(1)?.toFloat()
            ?.takeIf { it > 0f && it <= 30f }
    }

private val VOLTS = Regex("""(\d{1,2}(?:\.\d+)?)V?""")

/**
 * PID 0101 — number of stored fault codes: low seven bits of the data byte.
 * Several ECUs may answer, so sum over every line starting with "4101";
 * a first answering ECU reporting zero must not hide codes on another, and
 * neither must one whose reply was damaged: then the number is unknown.
 */
fun parseStoredCodeCount(raw: String): Int? {
    var total: Int? = null
    for (line in raw.uppercase().split('\r', '\n', '>')) {
        val compact = line.filterNot { it.isWhitespace() }
        if (isErrorLine(compact)) return null
        if (!compact.startsWith("4101")) continue
        val value = compact.drop(4).take(2).takeIf { it.length == 2 }?.toIntOrNull(16) ?: return null
        total = (total ?: 0) + (value and 0x7F)
    }
    return total
}

/**
 * ATDPN — current protocol number as a single hex digit (0–12), e.g. the
 * "6" of "A6" for auto-selected ISO 15765-4 CAN. Null when no line is
 * exactly that (e.g. a bare "OK", or a late "41 0D 12").
 */
fun parseProtocolNumber(raw: String): Int? =
    raw.uppercase().split('\r', '\n', '>').map { line -> line.filterNot { it.isWhitespace() } }
        .lastOrNull { PROTOCOL.matches(it) }?.let { HEX_DIGITS.indexOf(it.last()) }

private val PROTOCOL = Regex("A?[0-9A-C]")

/**
 * True for CAN protocols (ISO 15765-4 and the CAN user/J1939 variants,
 * numbers 6–12), false for the older J1850/ISO 9141/KWP protocols (1–5),
 * null when [raw] does not say.
 */
fun isCanProtocolReply(raw: String): Boolean? =
    when (parseProtocolNumber(raw)) {
        null -> null
        in 1..5 -> false
        in 6..12 -> true
        else -> null
    }

/** True if [raw] answers PID 0100 (supported PIDs), which every OBD-II car must support. */
fun isCarAnswering(raw: String): Boolean =
    raw.uppercase().filterNot { it.isWhitespace() }.contains("4100")

/**
 * Decode a Mode 03 reply to fault codes such as "P0301". The codes of all
 * answering ECUs are merged, first seen first.
 *
 * On CAN a count byte follows the "43"; the older protocols send three codes
 * per line instead, padded with "0000".
 *
 * @param canProtocol from ATDPN (see [isCanProtocolReply]); if null, the length
 *        decides: an older frame is 7 bytes, a CAN one 2 + 2 per code.
 * @return the codes, or null when none could be read and any part was damaged:
 *         the app must not say "no codes" on the strength of a broken reply.
 */
fun parseFaultCodes(raw: String, canProtocol: Boolean?): List<String>? {
    val codes = linkedSetOf<String>()
    var answered = false
    var damaged = false
    for (frame in mode03Frames(raw)) {
        val can = canProtocol ?: (frame.length != OLDER_CODES_DIGITS)
        val first = if (can) 4 else 2
        val count = if (can) frame.drop(2).take(2).toIntOrNull(16) else 3
        if (!frame.startsWith("43") || count == null || frame.length < first + count * 4) {
            damaged = true
            continue
        }
        answered = true
        for (i in 0 until count) {
            val code = frame.substring(first + i * 4, first + i * 4 + 4)
            if (code != "0000") codes += decodeDtc(code)
        }
    }
    return if (answered && (codes.isNotEmpty() || !damaged)) codes.toList() else null
}

/** "43" and three codes of two bytes, as hex digits. */
private const val OLDER_CODES_DIGITS = 14

/**
 * The frames of a Mode 03 reply as plain hex, one per ECU or line. A long CAN
 * reply comes as its length ("00A") and numbered parts ("0:…", "1:…"), which are
 * joined here. Without headers, parts of two ECUs that arrive interleaved cannot
 * be told apart: then nothing is returned, rather than codes mixed from both.
 * An error line counts as a damaged frame: another ECU may have had codes.
 */
private fun mode03Frames(raw: String): List<String> {
    val frames = mutableListOf<String>()
    var joining = -1
    var nextPart = 0
    for (rawLine in raw.uppercase().split('\r', '\n', '>')) {
        val line = rawLine.filterNot { it.isWhitespace() }
        if (isErrorLine(line)) {
            frames += ""
            continue
        }
        // Nothing to read: a status line, the command echoed, or "wait, the answer follows".
        if (line.isEmpty() || line.any { it !in HEX_DIGITS && it != ':' } || line == "03" || line == "7F0378") continue
        val data = line.substringAfter(':')
        if (':' !in line) {
            if (line.length != 3) frames += data
            continue
        }
        val part = line.substringBefore(':').toIntOrNull(16)
        if (part == 0) {
            // The one before is not finished: the parts that follow could belong to either.
            if (joining >= 0 && !isCompleteCanFrame(frames[joining])) return emptyList()
            frames += data
            joining = frames.lastIndex
        } else if (part == nextPart && joining >= 0) {
            frames[joining] += data
        } else {
            return emptyList()
        }
        nextPart = (part ?: 0) + 1
    }
    return frames
}

private fun isCompleteCanFrame(frame: String): Boolean {
    val count = frame.drop(2).take(2).toIntOrNull(16) ?: return false
    return frame.length >= 4 + count * 4
}

/** Two code bytes to a DTC label: top two bits pick P/C/B/U, the rest is hex. */
private fun decodeDtc(codeHex: String): String {
    val value = codeHex.toIntOrNull(16) ?: return codeHex
    val kind = charArrayOf('P', 'C', 'B', 'U')[value ushr 14]
    return "$kind" + "%04X".format(value and 0x3FFF)
}

// ── GATT layout discovery ────────────────────────────────────────────────────

/** A candidate ELM327 GATT layout: the service and its write/notify characteristics. */
data class GattUuidTriple(
    val service: UUID,
    val notify: UUID,
    val write: UUID
)

private fun uuid16(short: String): UUID =
    UUID.fromString("0000$short-0000-1000-8000-00805F9B34FB")

/**
 * Known ELM327-BLE GATT layouts, tried before falling back to property-based
 * auto-discovery (find any writable characteristic + any notifiable one).
 */
val KNOWN_ELM327_GATT: List<GattUuidTriple> = listOf(
    // Veepeak OBDCheck BLE and many FFF0 clones: notify FFF1, write FFF2.
    GattUuidTriple(uuid16("FFF0"), uuid16("FFF1"), uuid16("FFF2")),
    // Vgate iCar Pro BLE 4.0 / FFE0 clones: a single FFE1 (write + notify).
    GattUuidTriple(uuid16("FFE0"), uuid16("FFE1"), uuid16("FFE1")),
    // Nordic UART Service, used by some ELM327 BLE bridges.
    GattUuidTriple(
        UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E"),
        UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E"),
        UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
    )
)

/** Client Characteristic Configuration Descriptor — used to enable notifications. */
val CCCD_UUID: UUID = uuid16("2902")

/** Advertised-name fragments that identify an ELM327-class adapter (uppercased match). */
val ELM327_NAME_HINTS = listOf(
    "OBD", "ELM", "VLINK", "VGATE", "ICAR", "VEEPEAK", "OBDII", "IOS-VLINK", "V-LINK"
)

fun isElm327Name(name: String?): Boolean {
    val upper = name?.uppercase() ?: return false
    return ELM327_NAME_HINTS.any { upper.contains(it) }
}

/** Shown while the adapter is connected but the car does not answer. */
const val WAITING_FOR_CAR = "Adapter connected, the car does not answer yet. Turn the ignition on."
