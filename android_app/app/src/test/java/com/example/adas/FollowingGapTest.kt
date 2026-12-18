package com.example.adas

import com.example.adas.fcw.Box
import com.example.adas.fcw.Threat
import com.example.adas.gap.FollowingGap
import com.example.adas.gap.FollowingGapConfig
import com.example.adas.gap.leadVehicle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowingGapTest {

    private fun threat(
        trackId: Int = 1,
        label: String = "car",
        distanceMeters: Float? = 36f,
        inEgoPath: Boolean = true
    ): Threat = Threat(
        trackId = trackId,
        label = label,
        box = Box(0.4f, 0.4f, 0.6f, 0.9f),
        ttcSeconds = null,
        inEgoPath = inEgoPath,
        distanceMeters = distanceMeters
    )

    private fun assertGap(expected: Float, actual: Float?) {
        assertNotNull(actual)
        assertEquals(expected, actual!!, 1e-3f)
    }

    // At 36 km/h the ego speed is 10 m/s, so 36 m is a 3.6 s gap.

    // -- leadVehicle ----------------------------------------------------

    @Test
    fun `leadVehicle picks nearest vehicle in ego path with a distance`() {
        val lead = leadVehicle(
            listOf(
                threat(trackId = 1, distanceMeters = 80f),
                threat(trackId = 2, distanceMeters = 30f),
                threat(trackId = 3, label = "truck", distanceMeters = 50f)
            )
        )
        assertEquals(2, lead?.trackId)
    }

    @Test
    fun `leadVehicle ignores nearer people animals and cyclists`() {
        val lead = leadVehicle(
            listOf(
                threat(trackId = 1, label = "person", distanceMeters = 5f),
                threat(trackId = 2, label = "animal", distanceMeters = 6f),
                threat(trackId = 3, label = "rider", distanceMeters = 7f),
                threat(trackId = 4, label = "bicycle", distanceMeters = 8f),
                threat(trackId = 5, distanceMeters = 40f)
            )
        )
        assertEquals(5, lead?.trackId)
    }

    @Test
    fun `leadVehicle follows motorized labels`() {
        for (label in listOf("motorcycle", "autorickshaw", "car", "truck", "bus", "vehicle_fallback")) {
            val lead = leadVehicle(listOf(threat(label = label, distanceMeters = 20f)))
            assertEquals(label, lead?.label)
        }
    }

    @Test
    fun `leadVehicle ignores vehicles outside ego path or without usable distance`() {
        val lead = leadVehicle(
            listOf(
                threat(trackId = 1, distanceMeters = 10f, inEgoPath = false),
                threat(trackId = 2, distanceMeters = null),
                threat(trackId = 3, distanceMeters = Float.NaN),
                threat(trackId = 4, distanceMeters = 0f),
                threat(trackId = 5, distanceMeters = 25f)
            )
        )
        assertEquals(5, lead?.trackId)
        assertNull(leadVehicle(emptyList()))
        assertNull(leadVehicle(listOf(threat(label = "person", distanceMeters = 5f))))
    }

    // -- update: basic conversion and null cases -------------------------

    @Test
    fun `first sample is the raw gap distance over speed`() {
        val gap = FollowingGap()
        assertGap(3.6f, gap.update(threat(distanceMeters = 36f), speedKmh = 36, tMs = 0L))
        // Speed is converted with /3.6: at 72 km/h (20 m/s), 36 m is 1.8 s.
        val faster = FollowingGap()
        assertGap(1.8f, faster.update(threat(distanceMeters = 36f), speedKmh = 72, tMs = 0L))
    }

    @Test
    fun `null or below-minimum speed shows nothing`() {
        val gap = FollowingGap()
        assertNull(gap.update(threat(), speedKmh = null, tMs = 0L))
        assertNull(gap.update(threat(), speedKmh = 29, tMs = 100L))
        assertNull(gap.update(threat(), speedKmh = 0, tMs = 200L))
        // Exactly the minimum speed is shown.
        assertGap(4.8f, gap.update(threat(distanceMeters = 40f), speedKmh = 30, tMs = 300L))
    }

    @Test
    fun `gap above maximum shows nothing but exactly maximum is shown`() {
        val gap = FollowingGap()
        assertNull(gap.update(threat(distanceMeters = 100f), speedKmh = 36, tMs = 0L)) // 10 s
        assertGap(6f, gap.update(threat(distanceMeters = 60f), speedKmh = 36, tMs = 100L))
    }

    @Test
    fun `missing lead and unusable distance show nothing without prior value`() {
        val gap = FollowingGap()
        assertNull(gap.update(null, speedKmh = 36, tMs = 0L))
        assertNull(gap.update(threat(distanceMeters = null), speedKmh = 36, tMs = 100L))
        assertNull(gap.update(threat(distanceMeters = 0f), speedKmh = 36, tMs = 200L))
        assertNull(gap.update(threat(distanceMeters = Float.NaN), speedKmh = 36, tMs = 300L))
    }

    // -- update: smoothing ------------------------------------------------

    @Test
    fun `smoothing is time based and moves part of the way to a new sample`() {
        val gap = FollowingGap() // smoothingMs = 1000
        assertGap(3.6f, gap.update(threat(distanceMeters = 36f), 36, tMs = 0L))
        // After one time constant at a new raw gap of 1.8 s, the smoothed
        // value moves by 1-exp(-1), not all the way.
        val afterOneSecond = gap.update(threat(distanceMeters = 18f), 36, tMs = 1_000L)
        assertGap(2.4621f, afterOneSecond)

        // The same change after only 100 ms moves much less.
        val quick = FollowingGap()
        quick.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        val after100ms = quick.update(threat(distanceMeters = 18f), 36, tMs = 100L)
        assertGap(3.4287f, after100ms)
        assertTrue(after100ms!! > afterOneSecond!!)
    }

    @Test
    fun `repeated samples converge toward the raw gap without overshoot`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        var value = 3.6f
        for (step in 1..10) {
            val next = gap.update(threat(distanceMeters = 18f), 36, tMs = step * 500L)!!
            assertTrue(next < value)
            assertTrue(next > 1.8f)
            value = next
        }
        assertTrue(value < 1.85f)
    }

    @Test
    fun `sample at the same time does not move the smoothed value`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 1_000L)
        assertGap(3.6f, gap.update(threat(distanceMeters = 18f), 36, tMs = 1_000L))
    }

    @Test
    fun `zero smoothing time uses each raw sample`() {
        val gap = FollowingGap(FollowingGapConfig(smoothingMs = 0L))
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        assertGap(1.8f, gap.update(threat(distanceMeters = 18f), 36, tMs = 10L))
    }

    @Test
    fun `smoothing resets when the lead track changes`() {
        val gap = FollowingGap()
        gap.update(threat(trackId = 1, distanceMeters = 36f), 36, tMs = 0L)
        // A new vehicle 100 ms later starts from its own raw gap, not a
        // blend with the previous vehicle's 3.6 s.
        assertGap(
            1.8f,
            gap.update(threat(trackId = 2, distanceMeters = 18f), 36, tMs = 100L)
        )
    }

    // -- update: hold, reset and stale state ------------------------------

    @Test
    fun `last value is held for holdMs when the vehicle is missed`() {
        val gap = FollowingGap() // holdMs = 700
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        assertGap(3.6f, gap.update(null, 36, tMs = 500L))
        assertGap(3.6f, gap.update(null, 36, tMs = 700L))
        // Misses do not extend the hold: 701 ms after the last sample ends it.
        assertNull(gap.update(null, 36, tMs = 701L))
    }

    @Test
    fun `unusable distance for the same lead is held briefly then dropped`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        assertGap(3.6f, gap.update(threat(distanceMeters = null), 36, tMs = 300L))
        assertNull(gap.update(threat(distanceMeters = null), 36, tMs = 701L))
    }

    @Test
    fun `a different lead without distance does not hold the old value`() {
        val gap = FollowingGap()
        gap.update(threat(trackId = 1, distanceMeters = 36f), 36, tMs = 0L)
        assertNull(gap.update(threat(trackId = 2, distanceMeters = null), 36, tMs = 100L))
    }

    @Test
    fun `after the hold expires the next sample starts fresh`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        assertNull(gap.update(null, 36, tMs = 800L))
        assertGap(1.8f, gap.update(threat(distanceMeters = 18f), 36, tMs = 900L))
    }

    @Test
    fun `losing usable speed clears the smoothed value`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        assertNull(gap.update(threat(distanceMeters = 36f), null, tMs = 100L))
        // When speed returns the raw gap is used, not the stale blend.
        assertGap(1.8f, gap.update(threat(distanceMeters = 18f), 36, tMs = 200L))
    }

    @Test
    fun `a sample beyond the maximum gap clears the smoothed value`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        assertNull(gap.update(threat(distanceMeters = 100f), 36, tMs = 100L))
        assertGap(1.8f, gap.update(threat(distanceMeters = 18f), 36, tMs = 200L))
    }

    @Test
    fun `reset clears held and smoothed state`() {
        val gap = FollowingGap()
        gap.update(threat(distanceMeters = 36f), 36, tMs = 0L)
        gap.reset()
        assertNull(gap.update(null, 36, tMs = 100L))
        assertGap(1.8f, gap.update(threat(distanceMeters = 18f), 36, tMs = 200L))
    }

    @Test
    fun `custom config limits are honoured`() {
        val gap = FollowingGap(
            FollowingGapConfig(minSpeedKmh = 50, holdMs = 100L, maxGapSeconds = 2f)
        )
        assertNull(gap.update(threat(distanceMeters = 36f), 49, tMs = 0L))
        assertGap(1.8f, gap.update(threat(distanceMeters = 25f), 50, tMs = 100L))
        assertGap(1.8f, gap.update(null, 50, tMs = 200L))
        assertNull(gap.update(null, 50, tMs = 201L))
    }
}
