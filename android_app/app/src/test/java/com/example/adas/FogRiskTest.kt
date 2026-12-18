package com.example.adas

import com.example.adas.fog.FogLevel
import com.example.adas.fog.FogMonitor
import com.example.adas.fog.FogRisk
import com.example.adas.fog.dewPointC
import com.example.adas.fog.fogLevelForMargin
import com.example.adas.fog.fogMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Windscreen fog risk: dew point, glass margin, hysteresis and messages. */
class FogRiskTest {

    // -- Dew point ------------------------------------------------------------

    @Test
    fun `dew point matches known values`() {
        assertEquals(13.9f, dewPointC(25f, 50f), 0.1f)
        assertEquals(16.4f, dewPointC(20f, 80f), 0.1f)
        // Saturated air: dew point equals the air temperature.
        assertEquals(10f, dewPointC(10f, 100f), 0.01f)
    }

    @Test
    fun `margin is inner glass minus dew point`() {
        // Cabin at the outside temperature: glass equals cabin temperature,
        // so the margin is cabin temperature minus its dew point.
        val risk = FogMonitor().update(25f, 50f, 25)
        assertNotNull(risk)
        assertEquals(11.1f, risk!!.marginC, 0.15f)
        assertEquals(FogLevel.NONE, risk.level)
    }

    // -- Exact limits and hysteresis ------------------------------------------

    @Test
    fun `exact limits on both sides`() {
        // Rising to a level is immediate, judged against 1 and 3 degrees.
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(0.9f, FogLevel.NONE))
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(1.0f, FogLevel.NONE))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(1.1f, FogLevel.NONE))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(2.9f, FogLevel.NONE))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(3.0f, FogLevel.NONE))
        assertEquals(FogLevel.NONE, fogLevelForMargin(3.1f, FogLevel.NONE))
    }

    @Test
    fun `going up is immediate and needs no hysteresis`() {
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(1.7f, FogLevel.NONE))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(2.5f, FogLevel.NONE))
        assertEquals(FogLevel.NONE, fogLevelForMargin(3.7f, FogLevel.NONE))
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(0.5f, FogLevel.POSSIBLE))
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(-2f, FogLevel.POSSIBLE))
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(0.5f, FogLevel.NONE))
    }

    @Test
    fun `leaving LIKELY downwards needs a margin past the limit`() {
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(1.1f, FogLevel.LIKELY))
        assertEquals(FogLevel.LIKELY, fogLevelForMargin(1.7f, FogLevel.LIKELY))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(1.8f, FogLevel.LIKELY))
        // A big jump downwards still has to clear both bands.
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(3.5f, FogLevel.LIKELY))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(3.7f, FogLevel.LIKELY))
        assertEquals(FogLevel.NONE, fogLevelForMargin(3.8f, FogLevel.LIKELY))
    }

    @Test
    fun `leaving POSSIBLE downwards needs a margin past the limit`() {
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(3.1f, FogLevel.POSSIBLE))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(3.7f, FogLevel.POSSIBLE))
        assertEquals(FogLevel.NONE, fogLevelForMargin(3.8f, FogLevel.POSSIBLE))
        assertEquals(FogLevel.POSSIBLE, fogLevelForMargin(2f, FogLevel.POSSIBLE))
    }

    @Test
    fun `hysteresis works through the monitor in both directions`() {
        // Saturated cabin air at 10 C: dew point is 10 C, so the margin is
        // 0.65 degrees per degree the outside temperature is above the cabin.
        val monitor = FogMonitor()
        fun levelAt(outsideC: Int) = monitor.update(10f, 100f, outsideC)?.level

        assertEquals(FogLevel.LIKELY, levelAt(10)) // margin 0
        assertEquals(FogLevel.LIKELY, levelAt(12)) // margin 1.3: raw POSSIBLE, held by hysteresis
        assertEquals(FogLevel.POSSIBLE, levelAt(13)) // margin 1.95: past the band
        assertEquals(FogLevel.POSSIBLE, levelAt(15)) // margin 3.25: raw NONE, held by hysteresis
        assertEquals(FogLevel.NONE, levelAt(16)) // margin 3.9: past both bands
        // Back up again, immediately.
        assertEquals(FogLevel.POSSIBLE, levelAt(13)) // margin 1.95
        assertEquals(FogLevel.LIKELY, levelAt(10)) // margin 0
    }

    // -- Missing, invalid and out-of-range inputs -------------------------------

    @Test
    fun `every missing input gives null`() {
        assertNull(FogMonitor().update(null, 50f, 20))
        assertNull(FogMonitor().update(20f, null, 20))
        assertNull(FogMonitor().update(20f, 50f, null))
        assertNull(FogMonitor().update(null, null, null))
    }

    @Test
    fun `NaN and infinite inputs give null`() {
        assertNull(FogMonitor().update(Float.NaN, 50f, 20))
        assertNull(FogMonitor().update(20f, Float.NaN, 20))
        assertNull(FogMonitor().update(Float.POSITIVE_INFINITY, 50f, 20))
        assertNull(FogMonitor().update(Float.NEGATIVE_INFINITY, 50f, 20))
        assertNull(FogMonitor().update(20f, Float.POSITIVE_INFINITY, 20))
        assertNull(FogMonitor().update(20f, Float.NEGATIVE_INFINITY, 20))
    }

    @Test
    fun `inputs outside their ranges give null, limits themselves are valid`() {
        // Just outside each limit.
        assertNull(FogMonitor().update(-30.1f, 50f, 20))
        assertNull(FogMonitor().update(85.1f, 50f, 20))
        assertNull(FogMonitor().update(20f, 0f, 20))
        assertNull(FogMonitor().update(20f, 0.9f, 20))
        assertNull(FogMonitor().update(20f, 100.1f, 20))
        assertNull(FogMonitor().update(20f, 50f, -41))
        assertNull(FogMonitor().update(20f, 50f, 61))

        // Exactly on each limit.
        assertNotNull(FogMonitor().update(-30f, 50f, -40))
        assertNotNull(FogMonitor().update(85f, 50f, 60))
        assertNotNull(FogMonitor().update(20f, 1f, 20))
        assertNotNull(FogMonitor().update(20f, 100f, 20))
        assertNotNull(FogMonitor().update(-30f, 1f, -40))
        assertNotNull(FogMonitor().update(85f, 100f, 60))
    }

    @Test
    fun `a null input clears the hysteresis`() {
        val monitor = FogMonitor()
        assertEquals(FogLevel.LIKELY, monitor.update(10f, 100f, 10)?.level)
        assertNull(monitor.update(null, 100f, 12))
        // Margin 1.3 would have been held at LIKELY had the level survived.
        assertEquals(FogLevel.POSSIBLE, monitor.update(10f, 100f, 12)?.level)
    }

    @Test
    fun `every missing input clears the hysteresis`() {
        val brokenFeeds: List<Triple<Float?, Float?, Int?>> = listOf(
            Triple(null, 100f, 12),
            Triple(10f, null, 12),
            Triple(10f, 100f, null)
        )
        for ((cabin, rh, outside) in brokenFeeds) {
            val monitor = FogMonitor()
            assertEquals(FogLevel.LIKELY, monitor.update(10f, 100f, 10)?.level)
            assertNull(monitor.update(cabin, rh, outside))
            assertEquals(FogLevel.POSSIBLE, monitor.update(10f, 100f, 12)?.level)
        }
    }

    @Test
    fun `an invalid input clears the hysteresis too`() {
        val monitor = FogMonitor()
        assertEquals(FogLevel.LIKELY, monitor.update(10f, 100f, 10)?.level)
        assertNull(monitor.update(Float.NaN, 100f, 12))
        assertEquals(FogLevel.POSSIBLE, monitor.update(10f, 100f, 12)?.level)
    }

    @Test
    fun `reset clears the hysteresis`() {
        val monitor = FogMonitor()
        assertEquals(FogLevel.LIKELY, monitor.update(10f, 100f, 10)?.level)
        monitor.reset()
        assertEquals(FogLevel.POSSIBLE, monitor.update(10f, 100f, 12)?.level)
    }

    // -- Scenarios ----------------------------------------------------------------

    @Test
    fun `cold morning with a warm humid cabin is LIKELY`() {
        val risk = FogMonitor().update(22f, 90f, 2)
        assertNotNull(risk)
        assertEquals(FogLevel.LIKELY, risk!!.level)
        assertTrue(risk.marginC < 0f)
    }

    @Test
    fun `hot dry afternoon is NONE`() {
        val risk = FogMonitor().update(38f, 20f, 42)
        assertNotNull(risk)
        assertEquals(FogLevel.NONE, risk!!.level)
        assertTrue(risk!!.marginC > 3f)
    }

    @Test
    fun `warm humid outside air with a cold cabin is judged on the inside`() {
        // Outside fogging is out of scope: the warm glass keeps the inside clear.
        val risk = FogMonitor().update(10f, 90f, 30)
        assertNotNull(risk)
        assertEquals(FogLevel.NONE, risk!!.level)
    }

    @Test
    fun `dry cold cabin does not fog`() {
        val risk = FogMonitor().update(5f, 30f, 0)
        assertNotNull(risk)
        assertEquals(FogLevel.NONE, risk!!.level)
    }

    // -- Messages -------------------------------------------------------------------

    @Test
    fun `message is null for no risk and for NONE`() {
        assertNull(fogMessage(null))
        assertNull(fogMessage(FogRisk(FogLevel.NONE, 9f)))
        assertNull(fogMessage(FogRisk(FogLevel.NONE, -1f)))
    }

    @Test
    fun `messages are short and say what to do`() {
        assertEquals(
            "Windscreen may fog · turn on the demister",
            fogMessage(FogRisk(FogLevel.POSSIBLE, 2f))
        )
        assertEquals(
            "Windscreen likely to fog · turn on the demister",
            fogMessage(FogRisk(FogLevel.LIKELY, 0f))
        )
    }
}
