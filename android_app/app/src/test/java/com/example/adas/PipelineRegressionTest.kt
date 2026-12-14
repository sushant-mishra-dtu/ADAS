package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.AdasViewModel.AlertState
import com.example.adas.dms.DmsState
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.lane.LaneState
import com.example.adas.rec.EventBuffer
import org.junit.Assert.*
import org.junit.Test

class PipelineRegressionTest {
    @Test fun freshStandstillWinsOverGps() {
        assertEquals(SpeedReading(0, SpeedSource.OBD),
            selectSpeed(5000, true, false, 0, 4900, 40, 4999))
    }

    @Test fun expiredSpeedFallsBackEvenIfOtherPidsStillArrive() {
        assertEquals(SpeedReading(40, SpeedSource.GPS),
            selectSpeed(5000, true, false, 0, 1999, 40, 4999))
    }

    @Test fun disconnectedOrMissingObdDoesNotBlockGps() {
        assertEquals(30, selectSpeed(5000, false, false, 0, 4999, 30, 4999).kmh)
        assertEquals(30, selectSpeed(5000, true, false, null, null, 30, 4999).kmh)
    }

    @Test fun expiredOrFutureZeroMeansUnknown() {
        assertNull(selectSpeed(5000, false, false, null, null, 0, 1000).kmh)
        assertNull(selectSpeed(5000, true, false, 0, 6000, null, null).kmh)
    }

    @Test fun simulationIsExplicitAndNeverMixedWithGps() {
        assertEquals(SpeedSource.SIM, selectSpeed(5000, true, true, 0, 4900, 30, 4999).source)
        assertNull(selectSpeed(5000, false, true, null, null, 30, 4999).kmh)
    }

    @Test fun startupAndStalledAreSeparateFromExplicitFailure() {
        assertFalse(isStalled(DetectorHealth.STARTING, 4000, 0, 0))
        assertTrue(isStalled(DetectorHealth.STARTING, 5001, 0, 0))
        assertTrue(isStalled(DetectorHealth.RUNNING, 7000, 0, 5000))
        assertFalse(isStalled(DetectorHealth.RUNNING, 7000, 0, 6999))
        assertFalse(isStalled(DetectorHealth.UNAVAILABLE, 7000, 0, 0))
    }

    @Test fun stopClosesManualClipImmediatelyAndAllowsAnotherManualClip() {
        val buffer = EventBuffer<Int>()
        buffer.add(1, 0)
        buffer.toggleManual(0)
        assertTrue(buffer.isRecording)
        buffer.add(2, 1000)
        assertEquals(2, buffer.toggleManual(1000)!!.frameCount)
        assertFalse(buffer.isRecording)
        buffer.toggleManual(1100)
        assertTrue(buffer.isRecording)
    }

    @Test fun sessionsCannotShareFramesOrCooldown() {
        val buffer = EventBuffer<Int>()
        buffer.add(1, 0)
        buffer.trigger("DANGER", 0)
        buffer.add(2, 1000)
        assertEquals(2, buffer.endSession(1000)!!.frameCount)
        assertEquals(0, buffer.bufferedFrames)
        assertFalse(buffer.isRecording)
        assertTrue(buffer.trigger("DANGER", 1100))
        buffer.add(3, 1200)
        assertEquals(3, buffer.endSession(1300)!!.frames.single().payload)
    }

    @Test fun laneWarningVisibleUnlessHigherPriorityMessageExists() {
        val lane = LaneState(message = "Lane")
        val danger = AlertState(AlertLevel.DANGER, "Collision")
        assertEquals("Lane", selectBanner(AlertState(), lane, DmsState(), false).message)
        assertEquals(danger, selectBanner(danger, lane, DmsState(), false))
        val unavailable = AlertState(AlertLevel.UNAVAILABLE, "Off")
        assertEquals(unavailable, selectBanner(unavailable, lane, DmsState(), false))
    }

    @Test fun onlyLiveDriverAlertsAppearDuringDriving() {
        val sleepy = DmsState(alert = DriverAlertLevel.DANGER, message = "Drowsy")
        assertEquals("Drowsy", selectBanner(AlertState(), LaneState(), sleepy, false).message)
        assertEquals(AlertLevel.NONE, selectBanner(AlertState(), LaneState(), sleepy, true).level)
    }
}
