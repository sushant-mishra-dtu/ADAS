package com.example.adas

import com.example.adas.obd.ObdConnectionState
import com.example.adas.obd.ObdSourceState
import com.example.adas.obd.VehicleTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/** Late callbacks of a closed connection must not bring it back. */
class ObdSourceStateTest {
    private val state = ObdSourceState()

    private fun connected() = state.begin().also {
        it.onCarConnected()
        it.onTelemetry { t -> t.copy(speedKmh = 60, batteryVolts = 12.6f) }
    }

    private fun lateCallbacks(session: ObdSourceState.Session) {
        session.onTelemetry { it.copy(speedKmh = 99) }
        session.onCarConnected()
        session.onWaitingForCar()
        session.enter(ObdConnectionState.INITIALIZING)
        session.fail("late")
    }

    @Test fun `a running connection is published`() {
        val session = connected()
        assertTrue(session.isCurrent)
        assertEquals(ObdConnectionState.CONNECTED, state.connectionState.value)
        assertEquals(60, state.telemetry.value.speedKmh)
        session.onWaitingForCar()
        assertEquals(ObdConnectionState.INITIALIZING, state.connectionState.value)
    }

    @Test fun `an unplugged adapter stays unplugged`() {
        val session = connected()
        session.fail("Adapter disconnected")
        lateCallbacks(session)
        assertFalse(session.isCurrent)
        assertEquals(ObdConnectionState.ERROR, state.connectionState.value)
        assertEquals("Adapter disconnected", state.lastError.value)
        assertEquals(VehicleTelemetry(), state.telemetry.value)
    }

    @Test fun `a stopped source stays stopped`() {
        val session = connected()
        state.end()
        lateCallbacks(session)
        assertEquals(ObdConnectionState.DISCONNECTED, state.connectionState.value)
        assertNull(state.lastError.value)
        assertEquals(VehicleTelemetry(), state.telemetry.value)
    }

    @Test fun `an old connection cannot touch the next one`() {
        val old = connected()
        state.end()
        connected()
        lateCallbacks(old)
        assertEquals(ObdConnectionState.CONNECTED, state.connectionState.value)
        assertEquals(60, state.telemetry.value.speedKmh)
    }

    @Test fun `nothing is left behind when the end races with new values`() {
        repeat(300) {
            val session = connected()
            val polling = thread { repeat(50) { n -> session.onTelemetry { it.copy(speedKmh = n) }; session.onCarConnected() } }
            session.fail("Adapter disconnected")
            polling.join()
            assertEquals(VehicleTelemetry(), state.telemetry.value)
            assertEquals(ObdConnectionState.ERROR, state.connectionState.value)
        }
    }
}
