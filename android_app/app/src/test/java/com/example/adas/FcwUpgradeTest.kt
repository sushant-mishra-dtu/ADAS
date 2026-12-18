package com.example.adas

import com.example.adas.fcw.Box
import com.example.adas.fcw.CollisionEstimator
import com.example.adas.fcw.FcwConfig
import com.example.adas.fcw.ScoredDetection
import com.example.adas.fcw.ThreatLevel
import com.example.adas.fcw.isInEgoPath
import com.example.adas.lane.LaneLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FcwUpgradeTest {
    private val car = Box(0.40f, 0.55f, 0.60f, 0.80f)
    private val shifted = Box(0.525f, 0.55f, 0.725f, 0.80f) // IoU ~0.23

    @Test fun lowConfidenceRecoversTrackAtLowerIouWithoutSpawningTracks() {
        val estimator = CollisionEstimator(FcwConfig(maxMissedFrames = 0))
        assertTrue(estimator.updateScored(listOf(ScoredDetection("car", car, 0.39f)), 0).threats.isEmpty())
        val track = estimator.updateScored(listOf(ScoredDetection("car", car, 0.40f)), 100).threats.single()
        val distant = Box(0.05f, 0.70f, 0.15f, 0.90f)
        val recovered = estimator.updateScored(listOf(
            ScoredDetection("car", shifted, 0.15f),
            ScoredDetection("person", distant, 0.39f)
        ), 200).threats.single()
        assertEquals(track.trackId, recovered.trackId)
        assertEquals(shifted, recovered.box)
        assertTrue(estimator.updateScored(listOf(ScoredDetection("car", shifted, 0.149f)), 300).threats.isEmpty())
    }

    @Test fun highConfidenceWinsEvenWhenLowConfidenceHasBetterIou() {
        val estimator = CollisionEstimator()
        val first = estimator.updateScored(listOf(ScoredDetection("car", car, 0.9f)), 0).threats.single()
        val highBox = car.copy(right = 0.65f)
        val distant = Box(0.05f, 0.70f, 0.15f, 0.90f)
        val threats = estimator.updateScored(listOf(
            ScoredDetection("car", car, 0.39f),
            ScoredDetection("car", highBox, 0.40f),
            ScoredDetection("person", distant, 0.8f)
        ), 100).threats
        assertEquals(listOf(first.trackId, first.trackId + 1), threats.map { it.trackId })
        assertEquals(listOf(highBox, distant), threats.map { it.box })
    }

    @Test fun highConfidenceAssociationKeepsTheOriginalIouThreshold() {
        val estimator = CollisionEstimator(FcwConfig(maxMissedFrames = 0))
        val first = estimator.updateScored(listOf(ScoredDetection("car", car, 0.9f)), 0).threats.single()
        val second = estimator.updateScored(listOf(ScoredDetection("car", shifted, 0.9f)), 100).threats.single()
        assertEquals(first.trackId + 1, second.trackId)
    }

    @Test fun scoredMatchingRanksCandidatesByIou() {
        val estimator = CollisionEstimator()
        val first = estimator.updateScored(listOf(ScoredDetection("car", car, 0.9f)), 0).threats.single()
        val threats = estimator.updateScored(listOf(
            ScoredDetection("car", car.copy(right = 0.7f), 0.8f),
            ScoredDetection("truck", car, 0.8f)
        ), 100).threats
        assertEquals("truck", threats.single { it.trackId == first.trackId }.label)
    }

    @Test fun laneCorridorUsesGroundContactAndFallsBackForInvalidBoundaries() {
        val left = LaneLine(0.5f, 0.25f, 10)
        val right = LaneLine(0f, 0.90f, 10)
        val sideBox = Box(0.78f, 0.46f, 0.86f, 0.80f)
        assertFalse(isInEgoPath(sideBox))
        assertTrue(isInEgoPath(sideBox, left, right))
        assertFalse(isInEgoPath(car, left, right))
        assertTrue(isInEgoPath(car, right, left))
        assertTrue(isInEgoPath(car, leftLane = left))
        assertTrue(isInEgoPath(car, left, LaneLine(0f, 0.66f, 10)))
        assertFalse(isInEgoPath(sideBox.copy(top = 0.1f, bottom = 0.4f), left, right))
    }

    @Test fun laneAwareAssessmentGatesCollisionWarning() {
        val config = FcwConfig(minHits = 2, minTrackAgeMs = 0, vehicleDangerTtc = 10f)
        val original = CollisionEstimator(config)
        val laneAware = CollisionEstimator(config)
        val left = LaneLine(0f, 0.67f, 10)
        val right = LaneLine(0f, 0.91f, 10)
        for (estimator in listOf(original, laneAware)) {
            estimator.updateScored(listOf(ScoredDetection("car", car, 0.9f)), 0)
        }
        val growing = car.copy(left = 0.35f, right = 0.65f)
        val detections = listOf(ScoredDetection("car", growing, 0.3f))
        assertEquals(ThreatLevel.DANGER, original.updateScored(detections, 100).level)
        val assessment = laneAware.updateScored(detections, 100, leftLane = left, rightLane = right)
        assertEquals(ThreatLevel.NONE, assessment.level)
        assertFalse(assessment.threats.single().inEgoPath)
    }
}
