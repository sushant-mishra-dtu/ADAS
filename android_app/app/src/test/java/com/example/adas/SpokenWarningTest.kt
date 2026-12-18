package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.AdasViewModel.AlertState
import com.example.adas.dms.DmsState
import com.example.adas.dms.DriverAlertLevel
import com.example.adas.dms.DriverWarning
import com.example.adas.guard.GuardVerdict
import com.example.adas.guard.guardGate
import com.example.adas.lane.DepartureSide
import com.example.adas.lane.LaneState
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

    @Test fun speechAlwaysMatchesTheBanner() {
        for (level in AlertLevel.entries) for (side in DepartureSide.entries)
            for (driver in DriverWarning.entries + null) for (simulated in listOf(false, true)) {
                val case = "$level $side $driver simulated=$simulated"
                val banner = selectBanner(
                    AlertState(level, "collision"),
                    LaneState(departure = side, message = if (side == DepartureSide.NONE) "" else "lane"),
                    DmsState(
                        alert = driver?.level ?: DriverAlertLevel.NONE,
                        warning = driver,
                        message = if (driver == null) "" else "driver"
                    ),
                    simulated
                )
                val spoken = spokenWarning(level, "car", side, driver, simulated)
                when {
                    level == AlertLevel.UNAVAILABLE -> assertNull(case, spoken)
                    banner.level == AlertLevel.NONE ->
                        assertEquals(case, driver?.let { "Simulation. ${it.speech}" }, spoken?.text)
                    banner.message == "collision" ->
                        assertEquals(case, if (level == AlertLevel.DANGER) danger else caution, spoken)
                    banner.message == "lane" ->
                        assertEquals(case, "Warning. Lane departure ${side.name.lowercase()}.", spoken?.text)
                    else -> assertEquals(case, driver?.speech, spoken?.text)
                }
                if (banner.level == AlertLevel.DANGER) assertTrue(case, spoken!!.urgent)
            }
    }

    @Test fun laneDepartureNeedsARealSpeed() {
        val drifting = LaneState(departure = DepartureSide.LEFT, message = "lane")
        assertEquals(drifting, shownLane(drifting, 80, simulatedSpeed = false))
        assertEquals(DepartureSide.NONE, shownLane(drifting, null, simulatedSpeed = false).departure)
        assertEquals(DepartureSide.NONE, shownLane(drifting, 80, simulatedSpeed = true).departure)
    }

    @Test fun aHazardThatOutlivesADetectorStallIsSpokenAgain() {
        val cadence = WarningCadence()
        assertTrue(cadence.shouldSpeak(danger, 0))
        assertFalse(cadence.shouldSpeak(danger, 1_600))
        cadence.reset()
        assertTrue(cadence.shouldSpeak(danger, 2_000))
        assertFalse(cadence.shouldSpeak(danger, 2_100))
    }

    @Test fun aRefusedSpeechRequestIsRetriedOncePerSecond() {
        val cadence = WarningCadence()
        assertTrue(cadence.shouldSpeak(danger, 0))
        cadence.speechFailed(0)
        assertFalse(cadence.shouldSpeak(danger, 999))
        assertTrue(cadence.shouldSpeak(danger, 1_000))
        assertFalse(cadence.shouldSpeak(danger, 1_100))
    }

    @Test fun simulatedDriverNeverDelaysARealWarning() {
        val simulated = spokenWarning(AlertLevel.NONE, null, DepartureSide.NONE, DriverWarning.MICROSLEEP, true)
        val lane = spokenWarning(AlertLevel.NONE, null, DepartureSide.LEFT, DriverWarning.MICROSLEEP, true)
        val cadence = WarningCadence()
        assertTrue(cadence.shouldSpeak(simulated, 0))
        assertTrue(cadence.shouldSpeak(lane, 100))
    }
}
