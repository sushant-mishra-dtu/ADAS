package com.example.adas

import com.example.adas.obd.Elm327Link
import com.example.adas.obd.Elm327Listener
import com.example.adas.obd.VehicleTelemetry
import com.example.adas.obd.isCanProtocolReply
import com.example.adas.obd.parseBatteryVolts
import com.example.adas.obd.parseFaultCodes
import com.example.adas.obd.parseOutsideTempC
import com.example.adas.obd.parseSpeedKmh
import com.example.adas.obd.parseStoredCodeCount
import com.example.adas.obd.runElm327Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slow OBD data (outside temperature, battery voltage, fault codes)
 * against a scripted adapter. No Bluetooth and no car: the adapter at
 * this commit has not been tested in a car.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObdSlowDataTest {

    /** Answers one command at a time; unknown commands get "?", like the real chip. */
    private class ScriptedAdapter(
        private val scope: CoroutineScope,
        private val nowMs: () -> Long,
        private val replyDelayMs: Long = 10L,
        private val searchMs: Long = 0L
    ) {
        var protocolReply = "A6" // ATDPN answer: A6 = CAN, A3 = older ISO 9141-2
        var carPresent = true
        var speedKmh = 60
        val replies = mutableMapOf<String, String>()
        val silentCommands = mutableSetOf<String>()
        val received = mutableListOf<String>()
        val receivedAt = mutableListOf<Long>()
        var aborted = 0
        private var protocolFound = false
        private var busy: Job? = null
        val link = Elm327Link(::receive)

        fun count(command: String): Int = received.count { it == command }

        private fun defaultReply(command: String): String = when (command) {
            "0100" -> if (carPresent) "4100BE3EB811" else "UNABLE TO CONNECT"
            "010D" -> if (carPresent) "410D%02X".format(speedKmh) else "NO DATA"
            "010C" -> "410C1AF8"
            "0105" -> "41057B"
            "0111" -> "411180"
            "0146" -> "414640" // 0x40 - 40 = 24 °C
            "ATRV" -> "12.6V"
            "0101" -> "410100"
            "03" -> "4300"
            else -> "?"
        }

        private fun receive(bytes: ByteArray) {
            val command = String(bytes, Charsets.US_ASCII).trimEnd('\r')
            received += command
            receivedAt += nowMs()
            if (command in silentCommands) return
            if (busy?.isActive == true) {
                busy?.cancel()
                aborted++
                reply("STOPPED")
                return
            }
            busy = scope.launch {
                delay(replyDelayMs)
                when {
                    command == "ATDPN" -> reply(protocolReply)
                    command == "ATRV" -> reply(replies[command] ?: defaultReply(command))
                    command.startsWith("AT") ->
                        reply(if (command == "ATZ") "\r\rELM327 v1.5" else "OK")
                    else -> {
                        var prefix = ""
                        if (!protocolFound) {
                            if (searchMs > 0) delay(searchMs)
                            prefix = "SEARCHING...\r"
                            if (!carPresent) {
                                reply(prefix + "UNABLE TO CONNECT")
                                return@launch
                            }
                            protocolFound = true
                        }
                        if (!carPresent) {
                            protocolFound = false
                            reply("NO DATA")
                            return@launch
                        }
                        reply(prefix + (replies[command] ?: defaultReply(command)))
                    }
                }
            }
        }

        private fun reply(text: String) =
            link.onBytes((text + "\r\r>").toByteArray(Charsets.US_ASCII))
    }

    private class Recorder : Elm327Listener {
        var telemetry = VehicleTelemetry()
        val events = mutableListOf<String>()
        val snapshots = mutableListOf<VehicleTelemetry>()
        override fun onCarConnected() {
            events += "connected"
        }

        override fun onWaitingForCar() {
            events += "waiting"
        }

        override fun onTelemetry(transform: (VehicleTelemetry) -> VehicleTelemetry) {
            telemetry = transform(telemetry)
            snapshots += telemetry
        }
    }

    // -- Direct parsers ---------------------------------------------------

    @Test
    fun `outside temperature battery and code count parsers`() {
        assertEquals(24, parseOutsideTempC("41 46 40"))
        assertEquals(-10, parseOutsideTempC("41461E"))
        assertNull(parseOutsideTempC("?"))
        assertNull(parseOutsideTempC("NO DATA"))

        assertEquals(12.6f, parseBatteryVolts("12.6V\r\r>")!!, 1e-4f)
        assertEquals(13.8f, parseBatteryVolts("13.8")!!, 1e-4f)
        assertNull(parseBatteryVolts("?"))
        assertNull(parseBatteryVolts("OK"))

        assertEquals(2, parseStoredCodeCount("410182")) // 0x82 & 0x7F
        assertEquals(0, parseStoredCodeCount("41 01 00"))
        assertNull(parseStoredCodeCount("NO DATA"))
    }

    @Test
    fun `ATDPN tells CAN from older protocols`() {
        assertEquals(true, isCanProtocolReply("A6\r\r>"))
        assertEquals(true, isCanProtocolReply("9"))
        assertEquals(false, isCanProtocolReply("A3\r\r>"))
        assertEquals(false, isCanProtocolReply("5"))
        assertNull(isCanProtocolReply("OK")) // unparseable: caller falls back
        assertNull(isCanProtocolReply("?"))
    }

    @Test
    fun `CAN fault code replies with count and assembly lines`() {
        // Count 3, split across "0:" / "1:" assembly lines.
        assertEquals(
            listOf("P0301", "P0202", "P0433"),
            parseFaultCodes("0: 43 03 03 01 02 02 04\r1: 33", canProtocol = true)
        )
        // As the adapter really sends it: spaces off, length line first, padded at the end.
        assertEquals(
            listOf("P0301", "P0202", "P0433", "U0100"),
            parseFaultCodes("00A\r0:430403010202\r1:0433C100000000\r\r>", canProtocol = true)
        )
        // Count zero is a valid empty answer, a short frame is not.
        assertEquals(emptyList<String>(), parseFaultCodes("4300", canProtocol = true))
        assertNull(parseFaultCodes("43 02 03 01", canProtocol = true))
        assertNull(parseFaultCodes("GARBAGE", canProtocol = true))
    }

    @Test
    fun `older protocol fault code replies have no count and pad with zeros`() {
        assertEquals(
            listOf("P0301", "P0202"),
            parseFaultCodes("43 03 01 02 02 00 00", canProtocol = false)
        )
        assertEquals(
            listOf("P0301", "P0202"),
            parseFaultCodes("43030102020000", canProtocol = false)
        )
        // With no ATDPN answer the older layout is still recognised.
        assertEquals(
            listOf("P0301", "P0202"),
            parseFaultCodes("43 03 01 02 02 00 00", canProtocol = null)
        )
        assertNull(parseFaultCodes("?\r\r>", canProtocol = false))
    }

    @Test
    fun `stored code count sums over every answering ECU`() {
        // First ECU says 0, second says 2: the total is 2, not 0.
        assertEquals(2, parseStoredCodeCount("410100\r410182"))
        assertEquals(2, parseStoredCodeCount("410182\r410100"))
        assertEquals(3, parseStoredCodeCount("41 01 01\r41 01 82"))
        assertEquals(0, parseStoredCodeCount("410100\r410100"))
        assertEquals(2, parseStoredCodeCount("410182"))
        assertNull(parseStoredCodeCount("NO DATA"))
    }

    @Test
    fun `truncated CAN frame containing 43 in a code is not a valid empty reply`() {
        // Count 4 claims four codes but only P0143's bytes follow: the
        // "43" inside P0143 must not be rescanned as a count-0 frame.
        assertNull(parseFaultCodes("43 04 01 43 00", canProtocol = true))
        assertNull(parseFaultCodes("4304014300", canProtocol = true))
        // A genuine P0143 still decodes.
        assertEquals(listOf("P0143"), parseFaultCodes("43 01 01 43", canProtocol = true))
        // Nothing decoded but a frame was malformed: unknown, never empty,
        // even beside a valid count-0 frame from another ECU.
        assertNull(parseFaultCodes("4300\r43 04 01 43 00", canProtocol = true))
        // A malformed frame does not hide codes decoded from a valid one.
        assertEquals(
            listOf("P0301"),
            parseFaultCodes("43 04 01 43 00\r43 01 03 01", canProtocol = true)
        )
    }

    @Test
    fun `parts of two ECUs that cannot be told apart are not mixed`() {
        val first = "0:430403010202" to "1:043301430000"
        val second = "0:430401010102" to "1:010301040000"
        // One after the other is fine.
        assertEquals(8, parseFaultCodes(
            "${first.first}\r${first.second}\r${second.first}\r${second.second}", canProtocol = true)!!.size)
        assertNull(parseFaultCodes(
            "${first.first}\r${second.first}\r${first.second}\r${second.second}", canProtocol = true))
        // A part is missing.
        assertNull(parseFaultCodes("0:430603010202\r2:04330143000000", canProtocol = true))
        assertNull(parseFaultCodes("1:04330143000000", canProtocol = true))
    }

    @Test
    fun `unknown protocol is decided by frame length not by the first code byte`() {
        // 7 bytes: older layout, P0133 — not CAN count 1 giving P3300.
        assertEquals(
            listOf("P0133"),
            parseFaultCodes("43 01 33 00 00 00 00", canProtocol = null)
        )
        // 2 + 2*count bytes: CAN layout.
        assertEquals(listOf("P0301"), parseFaultCodes("43 01 03 01", canProtocol = null))
        assertEquals(emptyList<String>(), parseFaultCodes("4300", canProtocol = null))
        assertEquals(
            listOf("P0301", "P0202", "P0433"),
            parseFaultCodes("0: 43 03 03 01 02 02 04\r1: 33", canProtocol = null)
        )
        // Fitting neither length is malformed, in either layout.
        assertNull(parseFaultCodes("43 04 01 43 00", canProtocol = null))
    }

    // -- Session: slow values arrive --------------------------------------

    @Test
    fun `outside temperature battery and throttle time arrive`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(35_000)
        assertTrue(seen.events.contains("connected"))
        assertEquals(24, seen.telemetry.outsideTempC)
        assertEquals(12.6f, seen.telemetry.batteryVolts!!, 1e-4f)
        // The time is that of the reading, not of the latest speed.
        val batteryAt = adapter.receivedAt[adapter.received.lastIndexOf("ATRV")]
        assertEquals(batteryAt + 10, seen.telemetry.batteryElapsedMs)
        assertNotNull(seen.telemetry.coolantElapsedMs)
        assertEquals(1, adapter.count("ATDPN"))
        assertTrue(adapter.count("0146") >= 1)
        assertTrue(adapter.count("ATRV") >= 1)
        // Every throttle value arrives with the time it was read.
        assertTrue(
            seen.snapshots.any { it.throttlePct == 50 && it.throttleElapsedMs != null }
        )
        session.cancel()
    }

    @Test
    fun `speed requests per minute are not lower than before slow requests`() = runTest {
        // 50 ms per reply: before slow requests a tick took
        // 50 (speed) + 50 (secondary) + 400 (delay) = 500 ms, i.e. 120
        // speed requests per minute. A slow request replacing the
        // secondary in its tick keeps that period and rate exactly.
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime }, replyDelayMs = 50L)
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(90_000)
        val window = adapter.received.zip(adapter.receivedAt)
            .filter { (_, at) -> at in 20_000L until 80_000L }
        val speedCount = window.count { (command, _) -> command == "010D" }
        val otherCount = window.count { (command, _) -> command != "010D" }
        assertEquals(120, speedCount)
        assertEquals(speedCount, otherCount)
        assertEquals(0, adapter.aborted)
        session.cancel()
    }

    @Test
    fun `nothing new is asked while no feature wants it, and old values do not come back`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val seen = Recorder()
        var wanted = false
        val session = launch { runElm327Session(adapter.link, seen, { wanted }) { testScheduler.currentTime } }
        val slow = listOf("ATDPN", "0146", "ATRV", "0101", "03")
        advanceTimeBy(130_000)
        assertEquals(60, seen.telemetry.speedKmh)
        slow.forEach { assertEquals(it, 0, adapter.count(it)) }

        wanted = true
        advanceTimeBy(25_000)
        assertEquals(24, seen.telemetry.outsideTempC)
        assertNotNull(seen.telemetry.batteryVolts)

        wanted = false
        val asked = slow.map { adapter.count(it) }
        advanceTimeBy(60_000)
        assertEquals(asked, slow.map { adapter.count(it) })
        assertNull(seen.telemetry.outsideTempC)
        assertNull(seen.telemetry.batteryVolts)
        assertEquals(60, seen.telemetry.speedKmh)
        session.cancel()
    }

    @Test
    fun `an adapter that never answers the slow requests does not let the speed go stale`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime }, replyDelayMs = 100L)
        adapter.silentCommands += listOf("ATDPN", "0146", "ATRV", "0101")
        val session = launch { runElm327Session(adapter.link, Recorder()) { testScheduler.currentTime } }
        advanceTimeBy(150_000)
        session.cancel()
        val speedAt = adapter.received.indices.filter { adapter.received[it] == "010D" }.map { adapter.receivedAt[it] }
        // SpeedSelection.kt drops a speed older than 3 s.
        assertTrue(speedAt.zipWithNext { a, b -> b - a }.max() < 2_500)
    }

    @Test
    fun `fault codes that contain a speed frame are not read as speed`() {
        assertNull(parseSpeedKmh("4302410D3200\r>"))
        assertEquals(50, parseSpeedKmh("410D32\r>"))
    }

    @Test
    fun `damaged replies do not count as no codes`() {
        for (error in listOf("<RX ERROR", "<DATA ERROR", "BUFFER FULL", "STOPPED", "CAN ERROR", "LV RESET", "ACT ALERT", "?")) {
            assertNull(error, parseStoredCodeCount("410100076504\r$error\r\r>"))
            assertNull(error, parseStoredCodeCount("410182076504$error\r\r>"))
            assertNull(error, parseFaultCodes("4300\r$error\r\r>", canProtocol = true))
            assertNull(error, parseFaultCodes("43000000000000\r43030102020000$error\r\r>", canProtocol = false))
        }
        assertNull(parseStoredCodeCount("410100076504\r41018\r\r>"))
        assertEquals(listOf("P0301"), parseFaultCodes("43010301\r<RX ERROR\r\r>", canProtocol = true))
    }

    @Test
    fun `status lines echo and response pending do not damage a reply`() {
        assertEquals(0, parseStoredCodeCount("SEARCHING...\r0101\r410100076504\r\r>"))
        assertEquals(0, parseStoredCodeCount("BUS INIT: ...OK\r410100076504\r\r>"))
        assertEquals(emptyList<String>(), parseFaultCodes("SEARCHING...\r03\r4300\r\r>", canProtocol = true))
        assertEquals(emptyList<String>(), parseFaultCodes("7F0378\r4300\r\r>", canProtocol = true))
        assertEquals(emptyList<String>(), parseFaultCodes("03\r43000000000000\r\r>", canProtocol = false))
    }

    @Test
    fun `parts that could belong to either of two ECUs are not joined`() {
        assertNull(parseFaultCodes("0:430303010202\r0:430301010102\r1:04330000000000\r\r>", canProtocol = true))
        assertEquals(
            listOf("P0301", "P0202", "P0103", "P0101", "P0102", "P0433"),
            parseFaultCodes("008\r0:430303010202\r1:01030000000000\r008\r0:430301010102\r1:04330000000000\r\r>", true)
        )
    }

    @Test
    fun `only a whole line is a voltage or a protocol`() {
        for (other in listOf("ELM327 1.5", "ERROR 1", "41 0D 14", "12F", "1E1", "12.6V <DATA ERROR")) {
            assertNull(other, parseBatteryVolts("$other\r\r>"))
        }
        assertEquals(12.6f, parseBatteryVolts("ATRV\r12.6 V\r\r>")!!, 1e-4f)
        for (other in listOf("CAN 11 BIT 500 KBAUD", "41 0D 12", "41 0D 3C", "AD", "F")) {
            assertNull(other, isCanProtocolReply("$other\r\r>"))
        }
        assertEquals(true, isCanProtocolReply("ATDPN\rA6\r\r>"))
    }

    @Test
    fun `a dropped battery reading loses its time as well`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(25_000)
        assertNotNull(seen.telemetry.batteryElapsedMs)
        adapter.replies["ATRV"] = "?"
        advanceTimeBy(60_000)
        session.cancel()
        assertNull(seen.telemetry.batteryVolts)
        assertNull(seen.telemetry.batteryElapsedMs)
    }

    @Test
    fun `a lost car gets no extra requests and is noticed after five missed speeds`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val session = launch { runElm327Session(adapter.link, Recorder()) { testScheduler.currentTime } }
        advanceTimeBy(5_000)
        val before = adapter.received.size
        adapter.replies["010D"] = "NO DATA"
        // Two minutes: without speed the session starts over again and again, and every slot falls due.
        advanceTimeBy(120_000)
        session.cancel()
        val slow = setOf("ATDPN", "0146", "ATRV", "0101", "03")
        assertTrue(adapter.received.drop(before).none { it in slow })
    }

    @Test
    fun `the protocol is asked again once when the first answer is unusable`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.protocolReply = "STOPPED"
        val session = launch { runElm327Session(adapter.link, Recorder()) { testScheduler.currentTime } }
        advanceTimeBy(60_000)
        session.cancel()
        assertEquals(2, adapter.count("ATDPN"))
    }

    @Test
    fun `settings an adapter may have lost are sent again when the car is back`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val session = launch { runElm327Session(adapter.link, Recorder(), { false }) { testScheduler.currentTime } }
        advanceTimeBy(10_000)
        assertEquals(1, adapter.count("ATE0"))
        adapter.carPresent = false
        advanceTimeBy(20_000)
        adapter.carPresent = true
        advanceTimeBy(10_000)
        session.cancel()
        for (command in listOf("ATE0", "ATL0", "ATS0")) assertEquals(command, 2, adapter.count(command))
        // No full reset and no new protocol search: both would only cost time.
        for (command in listOf("ATZ", "ATSP0")) assertEquals(command, 1, adapter.count(command))
        assertEquals(0, adapter.aborted)
    }

    @Test
    fun `an adapter back at its defaults is still understood`() = runTest {
        // Echo, line feeds and spaces, as after a restart that was too short to lose the car.
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.protocolReply = "ATDPN\r\nA6"
        adapter.replies += mapOf(
            "0100" to "0100\r\n41 00 BE 3E B8 11 ", "010D" to "010D\r\n41 0D 3C ", "010C" to "010C\r\n41 0C 0C 80 ",
            "0105" to "0105\r\n41 05 7B ", "0111" to "0111\r\n41 11 80 ", "0146" to "0146\r\n41 46 40 ",
            "ATRV" to "ATRV\r\n12.6V", "0101" to "0101\r\n41 01 81 07 65 04 ", "03" to "03\r\n43 01 03 01 "
        )
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(75_000)
        session.cancel()
        with(seen.telemetry) {
            assertEquals(listOf(60, 800, 83, 50, 24), listOf(speedKmh, rpm, coolantC, throttlePct, outsideTempC))
            assertEquals(12.6f, batteryVolts!!, 1e-4f)
            assertEquals(listOf("P0301"), faultCodes)
        }
    }

    // -- Session: fault codes ---------------------------------------------

    @Test
    fun `CAN codes are decoded from a multi-line reply`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0101"] = "410182"
        adapter.replies["03"] = "0: 43 03 03 01 02 02 04\r1: 33"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertEquals(listOf("P0301", "P0202", "P0433"), seen.telemetry.faultCodes)
        assertEquals(1, adapter.count("ATDPN"))
        assertEquals(1, adapter.count("0101"))
        assertEquals(1, adapter.count("03"))
        session.cancel()
    }

    @Test
    fun `two CAN ECUs answering are merged without duplicates`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0101"] = "410182"
        adapter.replies["03"] = "43 02 03 01 02 02\r43 01 03 01"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertEquals(listOf("P0301", "P0202"), seen.telemetry.faultCodes)
        session.cancel()
    }

    @Test
    fun `older protocol codes are decoded including a second ECU`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.protocolReply = "A3"
        adapter.replies["0101"] = "410182"
        adapter.replies["03"] = "43 03 01 02 02 00 00\r43 03 01 04 20 00 00"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertEquals(listOf("P0301", "P0202", "P0420"), seen.telemetry.faultCodes)
        assertEquals(1, adapter.count("ATDPN"))
        session.cancel()
    }

    @Test
    fun `zero stored codes gives an empty list and Mode 03 is never asked`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertNotNull(seen.telemetry.faultCodes)
        assertTrue(seen.telemetry.faultCodes!!.isEmpty())
        assertEquals(1, adapter.count("0101"))
        assertEquals(0, adapter.count("03"))
        session.cancel()
    }

    @Test
    fun `codes reported but Mode 03 failing leaves the list unknown`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0101"] = "410181"
        adapter.replies["03"] = "43010301"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertEquals(listOf("P0301"), seen.telemetry.faultCodes)

        adapter.replies["03"] = "?" // next minute's Mode 03 gets no usable frame
        advanceTimeBy(70_000)
        assertNull(seen.telemetry.faultCodes)
        assertEquals(2, adapter.count("03"))
        session.cancel()
    }

    @Test
    fun `second ECU reporting codes makes Mode 03 be asked even when the first says none`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0101"] = "410100\r410182" // 0 + 2 stored codes
        adapter.replies["03"] = "43010301"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertEquals(listOf("P0301"), seen.telemetry.faultCodes)
        assertEquals(1, adapter.count("03"))
        session.cancel()
    }

    @Test
    fun `codes reported but Mode 03 validly empty is unknown not none`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0101"] = "410181" // one stored code...
        adapter.replies["03"] = "4300" // ...but Mode 03 validly replies with none
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertNull(seen.telemetry.faultCodes)
        assertEquals(1, adapter.count("03"))

        // A second contradiction drops the request like any other failure.
        advanceTimeBy(70_000)
        assertNull(seen.telemetry.faultCodes)
        assertEquals(2, adapter.count("03"))
        advanceTimeBy(70_000)
        assertEquals(2, adapter.count("03"))
        assertEquals(2, adapter.count("0101"))
        session.cancel()
    }

    // -- Session: unsupported car ------------------------------------------

    @Test
    fun `unsupported slow requests stay null and are dropped after two failures`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0146"] = "NO DATA"
        adapter.replies["ATRV"] = "?"
        adapter.replies["0101"] = "NO DATA"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(130_000)
        assertEquals(60, seen.telemetry.speedKmh)
        assertNull(seen.telemetry.outsideTempC)
        assertNull(seen.telemetry.batteryVolts)
        assertNull(seen.telemetry.faultCodes)
        assertEquals(2, adapter.count("0146"))
        assertEquals(2, adapter.count("ATRV"))
        assertEquals(2, adapter.count("0101"))

        advanceTimeBy(70_000)
        assertEquals(2, adapter.count("0146"))
        assertEquals(2, adapter.count("ATRV"))
        assertEquals(2, adapter.count("0101"))
        assertEquals(60, seen.telemetry.speedKmh)
        session.cancel()
    }

    @Test
    fun `a slow request that times out stays null and is dropped after two failures`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.silentCommands += "0146"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(45_000)
        assertNull(seen.telemetry.outsideTempC)
        assertEquals(60, seen.telemetry.speedKmh)
        assertEquals(2, adapter.count("0146"))
        session.cancel()
    }

    @Test
    fun `dropping a slow request that used to work clears its stale value`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(35_000)
        assertEquals(24, seen.telemetry.outsideTempC)
        assertEquals(12.6f, seen.telemetry.batteryVolts!!, 1e-4f)

        adapter.replies["0146"] = "NO DATA"
        adapter.replies["ATRV"] = "?"
        advanceTimeBy(90_000) // two failures each: both requests are dropped
        assertNull(seen.telemetry.outsideTempC)
        assertNull(seen.telemetry.batteryVolts)
        assertEquals(60, seen.telemetry.speedKmh)
        val outsideCount = adapter.count("0146")
        val batteryCount = adapter.count("ATRV")

        advanceTimeBy(50_000) // dropped requests stay dropped, values stay null
        assertEquals(outsideCount, adapter.count("0146"))
        assertEquals(batteryCount, adapter.count("ATRV"))
        assertNull(seen.telemetry.outsideTempC)
        assertNull(seen.telemetry.batteryVolts)
        session.cancel()
    }

    @Test
    fun `dropping the code count after it worked clears the stale code list`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0101"] = "410181"
        adapter.replies["03"] = "43010301"
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(70_000)
        assertEquals(listOf("P0301"), seen.telemetry.faultCodes)

        adapter.replies["0101"] = "NO DATA"
        advanceTimeBy(140_000) // two failed code counts: the request is dropped
        assertNull(seen.telemetry.faultCodes)
        assertEquals(3, adapter.count("0101")) // one success, then two failures
        assertEquals(1, adapter.count("03"))

        advanceTimeBy(70_000)
        assertEquals(3, adapter.count("0101"))
        assertNull(seen.telemetry.faultCodes)
        session.cancel()
    }

    @Test
    fun `losing the car clears slow values and reconnecting re-enables them`() = runTest {
        val adapter = ScriptedAdapter(this, { testScheduler.currentTime })
        adapter.replies["0146"] = "NO DATA" // unsupported: dropped after two tries
        val seen = Recorder()
        val session = launch { runElm327Session(adapter.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(35_000)
        assertEquals(2, adapter.count("0146"))
        assertEquals(12.6f, seen.telemetry.batteryVolts!!, 1e-4f)
        assertEquals(1, adapter.count("ATDPN"))

        adapter.carPresent = false
        advanceTimeBy(10_000)
        assertNull(seen.telemetry.batteryVolts)
        assertNull(seen.telemetry.outsideTempC)
        assertNull(seen.telemetry.throttleElapsedMs)
        assertNull(seen.telemetry.faultCodes)

        adapter.carPresent = true
        advanceTimeBy(20_000)
        assertEquals(60, seen.telemetry.speedKmh)
        assertEquals(2, adapter.count("ATDPN")) // once per connection
        assertEquals(3, adapter.count("0146")) // asked again after reconnecting
        session.cancel()
    }
}
