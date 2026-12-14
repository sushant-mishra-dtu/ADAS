package com.example.adas

import com.example.adas.fcw.Box
import com.example.adas.fcw.CollisionAssessment
import com.example.adas.fcw.CollisionEstimator
import com.example.adas.fcw.ThreatLevel
import org.junit.Assert.assertEquals
import org.junit.Test

/** Synthetic tracks for the standalone ADAS app. No Android device or model required. */
class CollisionReviewTest {
    // Under constant closing speed, width is proportional to inverse time remaining.
    private fun box(label: String, seconds: Float): Box {
        val car = label == "car"
        val x = if (car) 0.46f else 0.56f
        val width = (if (car) 0.12f else 0.04f) / seconds
        val height = (if (car) 0.11f else 0.13f) / seconds
        return Box(x - width / 2, 0.65f - height, x + width / 2, 0.65f)
    }

    private fun scene(car: Float?, person: Float?): CollisionAssessment {
        val estimator = CollisionEstimator()
        return (0..20).map { i ->
            val remaining = (20 - i) * 0.1f
            val objects = listOfNotNull(
                car?.let { "car" to box("car", it + remaining) },
                person?.let { "person" to box("person", it + remaining) }
            )
            estimator.update(objects, i * 100L, 54)
        }.last()
    }

    private fun verifyPriority(car: Float, person: Float, expected: ThreatLevel) {
        val carAlone = scene(car, null)
        val personAlone = scene(null, person)
        val both = scene(car, person)
        val times = both.threats.map { it.label to it.ttcSeconds }
        println("TTC $times, car alone ${carAlone.level}, person alone ${personAlone.level}, both ${both.level}")
        assertEquals(expected, personAlone.level)
        assertEquals("Adding a less severe car must preserve the pedestrian warning", expected, both.level)
        assertEquals("person", both.primary?.label)
    }

    @Test fun carCautionMustNotHidePedestrianDanger() {
        verifyPriority(1.65f, 1.85f, ThreatLevel.DANGER)
    }

    @Test fun carOutsideCautionThresholdMustNotHidePedestrianCaution() {
        verifyPriority(3.25f, 3.65f, ThreatLevel.CAUTION)
    }

    @Test fun missedDetectionsUseElapsedTimeSinceLastObservation() {
        // Both estimators see exactly the same boxes at the same timestamps.
        // Only the number of empty intermediate frames differs.
        val sparse = CollisionEstimator()
        val dense = CollisionEstimator()
        for (i in 0..10) {
            val t = i * 300L
            val detection = listOf("car" to box("car", 5.2f - i * 0.3f))
            val a = sparse.update(detection, t, 54)
            val b = dense.update(detection, t, 54)
            if (i == 10) {
                val s = a.threats.single().ttcSeconds!!
                val d = b.threats.single().ttcSeconds!!
                println("True TTC 2.2s, sparse $s (${a.level}), with empty frames $d (${b.level})")
                assertEquals("Identical timed observations should yield similar TTC", s, d, 0.15f)
                assertEquals(a.level, b.level)
            } else {
                dense.update(emptyList(), t + 100L, 54)
                dense.update(emptyList(), t + 200L, 54)
            }
        }
    }
}
