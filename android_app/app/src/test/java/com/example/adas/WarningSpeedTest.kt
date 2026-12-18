package com.example.adas

import org.junit.Assert.assertEquals
import org.junit.Test

/** The speed behind collision and lane warnings is never simulated. */
class WarningSpeedTest {
    private val simulated = SpeedReading(70, SpeedSource.SIM)

    @Test fun `without the simulator it is the speed on screen`() {
        for (shown in listOf(SpeedReading(40, SpeedSource.OBD), SpeedReading(38, SpeedSource.GPS), SpeedReading())) {
            assertEquals(shown, warningSpeed(shown, 5_000, 12, 4_999))
        }
    }

    @Test fun `while the simulator runs it is GPS`() {
        assertEquals(SpeedReading(75, SpeedSource.GPS), warningSpeed(simulated, 5_000, 75, 4_999))
        assertEquals(SpeedReading(0, SpeedSource.GPS), warningSpeed(simulated, 5_000, 0, 4_999))
    }

    @Test fun `while the simulator runs an old or missing GPS speed is no speed`() {
        assertEquals(SpeedReading(), warningSpeed(simulated, 5_000, 75, 1_999))
        assertEquals(SpeedReading(), warningSpeed(simulated, 5_000, null, null))
    }
}
