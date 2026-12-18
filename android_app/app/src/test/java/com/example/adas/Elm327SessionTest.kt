package com.example.adas

import com.example.adas.obd.Elm327Link
import com.example.adas.obd.Elm327Listener
import com.example.adas.obd.VehicleTelemetry
import com.example.adas.obd.isCarAnswering
import com.example.adas.obd.isElm327Name
import com.example.adas.obd.runElm327Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ELM327 session against a scripted adapter that behaves like the real chip. No Bluetooth, no car. */
@OptIn(ExperimentalCoroutinesApi::class)
class Elm327SessionTest {

    /**
     * Answers one command at a time. The first request to the car starts a protocol search of [searchMs],
     * and any byte received while busy aborts it, as the ELM327 data sheet describes.
     */
    private class FakeAdapter(private val scope: CoroutineScope, private val searchMs: Long) {
        var ignition = true
        var mute = false
        var speed = 60
        val received = mutableListOf<String>()
        var aborted = 0
        private var protocolFound = false
        private var busy: Job? = null
        val link = Elm327Link(::receive)

        private fun receive(bytes: ByteArray) {
            val command = String(bytes, Charsets.US_ASCII).trimEnd('\r')
            received += command
            if (mute) return
            if (busy?.isActive == true) {
                busy?.cancel()
                aborted++
                reply("STOPPED\r\r>")
                return
            }
            busy = scope.launch {
                if (command.startsWith("AT")) {
                    delay(if (command == "ATZ") 800 else 30)
                    reply(if (command == "ATZ") "\r\rELM327 v1.5\r\r>" else "OK\r\r>")
                    return@launch
                }
                var prefix = ""
                if (!protocolFound) {
                    delay(searchMs)
                    prefix = "SEARCHING...\r"
                    if (!ignition) { reply(prefix + "UNABLE TO CONNECT\r\r>"); return@launch }
                    protocolFound = true
                }
                delay(80)
                if (!ignition) { protocolFound = false; reply("NO DATA\r\r>"); return@launch }
                reply(prefix + when (command) {
                    "0100" -> "4100BE3EB811"
                    "010D" -> "410D%02X".format(speed)
                    "010C" -> "410C1AF8"
                    "0105" -> "41057B"
                    "0111" -> "411180"
                    else -> "?"
                } + "\r\r>")
            }
        }

        /** Delivered in three-byte pieces, as a serial link may do. */
        private fun reply(text: String) = text.chunked(3).forEach { link.onBytes(it.toByteArray(Charsets.US_ASCII)) }
    }

    private class Recorder : Elm327Listener {
        var telemetry = VehicleTelemetry()
        val events = mutableListOf<String>()
        override fun onCarConnected() { events += "connected" }
        override fun onWaitingForCar() { events += "waiting" }
        override fun onTelemetry(transform: (VehicleTelemetry) -> VehicleTelemetry) { telemetry = transform(telemetry) }
    }

    @Test fun `a slow protocol search is not interrupted and the values arrive`() = runTest {
        val car = FakeAdapter(this, searchMs = 9_000)
        val seen = Recorder()
        val session = launch { runElm327Session(car.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(20_000)
        assertEquals(listOf("connected"), seen.events)
        assertEquals(0, car.aborted)
        assertEquals(60, seen.telemetry.speedKmh)
        assertEquals(1726, seen.telemetry.rpm)
        assertEquals(83, seen.telemetry.coolantC)
        assertEquals(50, seen.telemetry.throttlePct)
        session.cancel()
    }

    @Test fun `it waits for the ignition and then connects`() = runTest {
        val car = FakeAdapter(this, searchMs = 6_000).apply { ignition = false }
        val seen = Recorder()
        val session = launch { runElm327Session(car.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(20_000)
        assertTrue(seen.events.isNotEmpty() && seen.events.all { it == "waiting" })
        assertNull(seen.telemetry.speedKmh)
        car.ignition = true
        advanceTimeBy(20_000)
        assertEquals("connected", seen.events.last())
        assertEquals(60, seen.telemetry.speedKmh)
        session.cancel()
    }

    @Test fun `losing the car clears the values and it recovers`() = runTest {
        val car = FakeAdapter(this, searchMs = 3_000)
        val seen = Recorder()
        val session = launch { runElm327Session(car.link, seen) { testScheduler.currentTime } }
        advanceTimeBy(15_000)
        car.ignition = false
        advanceTimeBy(40_000)
        assertEquals("waiting", seen.events.last())
        assertNull(seen.telemetry.speedKmh)
        assertNull(seen.telemetry.rpm)
        car.ignition = true
        car.speed = 25
        advanceTimeBy(20_000)
        assertEquals("connected", seen.events.last())
        assertEquals(25, seen.telemetry.speedKmh)
        session.cancel()
    }

    @Test fun `an adapter that never answers ends the session`() = runTest {
        val car = FakeAdapter(this, searchMs = 0).apply { mute = true }
        assertFalse(runElm327Session(car.link, Recorder()) { testScheduler.currentTime })
        assertFalse(car.received.contains("0100"))
    }

    @Test fun `a late answer is not taken for the next command`() = runTest {
        val link = Elm327Link { }
        assertNull(link.send("010D", 1_000))
        link.onBytes("410D3C\r\r>".toByteArray())
        val next = async { link.send("010C", 1_000) }
        testScheduler.runCurrent()
        link.onBytes("410C1AF8\r\r>".toByteArray())
        assertEquals("410C1AF8\r\r>", next.await())
    }

    @Test fun `adapter names and car answers are recognised`() {
        listOf("OBDII", "obd2", "V-LINK", "ELM327 v1.5").forEach { assertTrue(it, isElm327Name(it)) }
        listOf("My Car", "Airdopes 148", "LAPTOP-1", "", null).forEach { assertFalse("$it", isElm327Name(it)) }
        assertTrue(isCarAnswering("SEARCHING...\r41 00 BE 3E B8 11\r\r>"))
        assertFalse(isCarAnswering("SEARCHING...\rUNABLE TO CONNECT\r\r>"))
    }
}
