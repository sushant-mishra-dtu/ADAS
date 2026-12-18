package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.AdasViewModel.AlertState
import com.example.adas.camcheck.CameraStatus
import com.example.adas.carhealth.CarHealthKind
import com.example.adas.carhealth.CarHealthMessage
import com.example.adas.dms.DmsState
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.fog.FogLevel
import com.example.adas.fog.FogRisk
import com.example.adas.lane.LaneState
import com.example.adas.obd.VehicleTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the OBD features meet the rest of the app (ObdFeatures.kt, AlertBanner.kt). */
class ObdFeaturesTest {
    private val danger = AlertState(AlertLevel.DANGER, "CAR AHEAD")

    private fun chips(
        camera: CameraStatus = CameraStatus.OK, gap: Float? = null, gapSim: Boolean = false,
        fog: FogRisk? = null, fogSim: Boolean = false,
        health: List<CarHealthMessage> = emptyList(), healthSim: Boolean = false
    ) = buildFeatureChips(camera, gap, gapSim, fog, fogSim, health, healthSim)

    @Test fun `a blocked camera stops the heartbeat and a good one does not`() {
        assertTrue(doerAlive(5_000, 4_500, CameraStatus.OK))
        assertFalse(doerAlive(5_000, 4_500, CameraStatus.COVERED))
        assertFalse(doerAlive(5_000, 4_500, CameraStatus.FROZEN))
        assertFalse(doerAlive(5_000, 4_000, CameraStatus.OK))
    }

    @Test fun `only speed from the car counts as real`() {
        assertEquals(40, realObdSpeed(SpeedReading(40, SpeedSource.OBD)))
        listOf(SpeedSource.SIM, SpeedSource.GPS, SpeedSource.UNKNOWN).forEach {
            assertNull(realObdSpeed(SpeedReading(40, it)))
        }
    }

    @Test fun `a camera problem never takes the place of a warning`() {
        val lane = LaneState(message = "LANE DEPARTURE LEFT")
        val sleepy = DmsState(alert = DriverAlertLevel.DANGER, message = "WAKE UP")
        for (camera in CameraStatus.entries) {
            assertEquals(danger, selectBanner(danger, lane, sleepy, false, camera))
            assertEquals("WAKE UP", selectBanner(AlertState(), lane, sleepy, false, camera).message)
            assertEquals(lane.message, selectBanner(AlertState(), lane, DmsState(), false, camera).message)
        }
        val alone = selectBanner(AlertState(), LaneState(), DmsState(), false, CameraStatus.COVERED)
        assertEquals(AlertLevel.UNAVAILABLE, alone.level)
        assertTrue(alone.message.startsWith("CAMERA COVERED"))
        val rejected = selectBanner(AlertState(AlertLevel.UNAVAILABLE, "ALERTS OFF"), LaneState(), DmsState(), false, CameraStatus.FROZEN)
        assertEquals("CAMERA PICTURE FROZEN · ALERTS OFF", rejected.message)
    }

    @Test fun `car readings name what is missing and mark simulated data`() {
        assertEquals("Outside no reading · Battery no reading · Fault codes no reading",
            carReadings(VehicleTelemetry(), false))
        assertEquals("SIM · Outside 31 °C · Battery 14.1 V · Fault codes none",
            carReadings(VehicleTelemetry(outsideTempC = 31, batteryVolts = 14.12f, faultCodes = emptyList()), true))
    }

    @Test fun `only fog and car health cost extra requests to the car`() {
        assertFalse(needsSlowCarData(emptySet()))
        ObdFeature.entries.forEach {
            assertEquals(it.name, it == ObdFeature.FOG || it == ObdFeature.CAR_HEALTH, needsSlowCarData(setOf(it)))
        }
    }

    @Test fun `an engine speed the car stopped sending is not used`() {
        val sample = VehicleTelemetry(rpm = 800, rpmElapsedMs = 10_000)
        assertEquals(800, freshRpm(sample, 20_000))
        assertNull(freshRpm(sample, 20_001))
        assertNull(freshRpm(sample, 9_999))
        assertNull(freshRpm(VehicleTelemetry(rpm = 800), 10_000))
    }

    @Test fun `no readings means no chips`() = assertTrue(chips().isEmpty())

    @Test fun `simulated readings say so and the camera is never simulated`() {
        val all = chips(CameraStatus.COVERED, 1.84f, true, FogRisk(FogLevel.LIKELY, 0.2f), true,
            listOf(CarHealthMessage(CarHealthKind.ENGINE_HOT, "Engine hot", urgent = true)), true)
        assertEquals(FeatureChip("CAMERA COVERED", ChipTone.DANGER), all.first())
        assertEquals(4, all.size)
        assertTrue(all.drop(1).all { it.text.startsWith("SIM · ") })
        assertEquals(FeatureChip("Gap ~1.8 s", ChipTone.INFO), chips(gap = 1.84f).single())
    }

    @Test fun `the throttle reminder only adds words to a live warning`() {
        val stronger = strengthenAlert(danger, true)
        assertEquals(danger.level, stronger.level)
        assertTrue(stronger.message.startsWith(danger.message) && stronger.message.length > danger.message.length)
        assertEquals(danger, strengthenAlert(danger, false))
        assertEquals(AlertState(), strengthenAlert(AlertState(), true))
        val off = AlertState(AlertLevel.UNAVAILABLE, "ALERTS OFF")
        assertEquals(off, strengthenAlert(off, true))
    }
}
