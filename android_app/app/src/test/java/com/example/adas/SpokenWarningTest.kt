package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.AdasViewModel.AlertState
import com.example.adas.dms.DriverWarning
import com.example.adas.guard.GuardVerdict
import com.example.adas.guard.guardGate
import com.example.adas.lane.DepartureSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenWarningTest {
    private val caution = spokenWarning(AlertLevel.CAUTION, "car", DepartureSide.NONE, null, false)
    private val danger = spokenWarning(AlertLevel.DANGER, "car", DepartureSide.NONE, null, false)

    @Test fun continuousFramesAndBriefGapsDoNotRepeatTheWarning() {
        val cadence = WarningCadence()
        assertEquals("Warning. car too close. Slow down.", caution?.text)
        assertTrue(cadence.shouldSpeak(caution, 0))
        assertFalse(cadence.shouldSpeak(caution, 100))
        assertFalse(cadence.shouldSpeak(null, 200))
        assertFalse(cadence.shouldSpeak(caution, 300))
        assertTrue(cadence.shouldSpeak(caution, 5_000))
        assertFalse(cadence.shouldSpeak(caution, 15_000))
    }

    @Test fun escalationInterruptsCautionAndDangerWinsOverOtherWarnings() {
        val cadence = WarningCadence()
        assertTrue(cadence.shouldSpeak(caution, 0))
        assertTrue(cadence.shouldSpeak(danger, 50))
        assertFalse(cadence.shouldSpeak(caution, 100))
        val pedestrian = spokenWarning(
            AlertLevel.DANGER, "person", DepartureSide.LEFT, DriverWarning.DROWSY, false
        )
        assertEquals("Warning! pedestrian ahead. Brake!", pedestrian?.text)
        assertTrue(cadence.shouldSpeak(pedestrian, 150))
    }

    @Test fun rejectedGuardVerdictsSuppressAllHazardSpeech() {
        for (kind in GuardVerdict.Kind.entries) {
            val gated = guardGate(AlertState(AlertLevel.DANGER), GuardVerdict(kind))
            val warning = spokenWarning(gated.level, "car", DepartureSide.RIGHT, DriverWarning.FATIGUE, false)
            when (kind) {
                GuardVerdict.Kind.UNTRUSTED, GuardVerdict.Kind.STALE -> assertNull(warning)
                else -> assertEquals(danger, warning)
            }
        }
    }

    @Test fun laneAndSimulatedDriverWarningsAreDistinctFromClearFrames() {
        assertNull(spokenWarning(AlertLevel.NONE, null, DepartureSide.NONE, null, false))
        val left = spokenWarning(AlertLevel.NONE, null, DepartureSide.LEFT, null, false)
        assertEquals("Warning. Lane departure left.", left?.text)
        val driver = spokenWarning(AlertLevel.NONE, null, DepartureSide.NONE, DriverWarning.MICROSLEEP, true)
        assertEquals("Simulation. Warning. Eyes closed.", driver?.text)
    }
}
