package com.example.adas

import com.example.adas.braking.HardBrake
import com.example.adas.braking.HardBrakeConfig
import com.example.adas.braking.HardBrakeDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import kotlin.random.Random

/** Hard braking against whole-km/h OBD speeds with ±1 km/h jitter. */
class HardBrakeDetectorTest {

    private fun feed(
        samples: List<Pair<Int, Long>>,
        detector: HardBrakeDetector = HardBrakeDetector()
    ): List<HardBrake> = samples.mapNotNull { detector.update(it.first, it.second) }

    private fun feedNullable(
        samples: List<Pair<Int?, Long?>>
    ): List<HardBrake> {
        val detector = HardBrakeDetector()
        return samples.mapNotNull { detector.update(it.first, it.second) }
    }

    /**
     * Samples of constant deceleration per segment: (g, durationMs) pairs run
     * back to back starting at [startKmh]. Speeds are whole km/h, with
     * [jitter] (in km/h) added per sample index.
     */
    private fun scenario(
        startKmh: Double,
        spacingMs: Long,
        segments: List<Pair<Double, Long>>,
        jitter: (Int) -> Int = { 0 }
    ): List<Pair<Int, Long>> {
        val out = mutableListOf<Pair<Int, Long>>()
        var tMs = 0L
        var speed = startKmh
        var index = 0
        fun addSample() {
            out += (speed.roundToInt() + jitter(index)) to tMs
            index++
        }
        addSample()
        for ((g, durationMs) in segments) {
            var elapsed = 0L
            while (elapsed < durationMs) {
                elapsed += spacingMs
                tMs += spacingMs
                speed -= g * KMH_PER_SEC_PER_G * (spacingMs / 1000.0)
                addSample()
            }
        }
        return out
    }

    private fun randomJitter(seed: Int): (Int) -> Int {
        val random = Random(seed)
        return { random.nextInt(-1, 2) }
    }

    // -- The jitter arithmetic: 0.3 g must not trigger, 0.45 g must ---------

    @Test
    fun `mild braking never triggers and hard braking triggers once, for every jitter phase and spacing`() {
        val patterns: List<Pair<String, (Int) -> Int>> = listOf(
            "no jitter" to { 0 },
            "constant +1" to { 1 },
            "constant -1" to { -1 },
            "alternating +1 first" to { index -> if (index % 2 == 0) 1 else -1 },
            "alternating -1 first" to { index -> if (index % 2 == 0) -1 else 1 },
            "blocks of three +1" to { index -> if ((index / 3) % 2 == 0) 1 else -1 },
            "blocks of three -1" to { index -> if ((index / 3) % 2 == 0) -1 else 1 }
        )
        for (spacingMs in listOf(400L, 500L, 600L, 700L)) {
            for ((name, jitter) in patterns) {
                val mild = feed(scenario(120.0, spacingMs, listOf(0.3 to 4_000L), jitter))
                assertTrue("0.3g spacing=$spacingMs jitter=$name gave $mild", mild.isEmpty())
                val hard = feed(scenario(120.0, spacingMs, listOf(0.45 to 3_000L), jitter))
                assertTrue("0.45g spacing=$spacingMs jitter=$name gave $hard", hard.size == 1)
            }
        }
    }

    @Test
    fun `seeded random jitter does not trigger when mild and triggers once when hard`() {
        for (seed in listOf(42, 7, 2024, 99)) {
            for (spacingMs in listOf(400L, 500L, 600L, 700L)) {
                val mild = feed(scenario(120.0, spacingMs, listOf(0.3 to 4_000L), randomJitter(seed)))
                assertTrue("0.3g seed=$seed spacing=$spacingMs gave $mild", mild.isEmpty())
                val hard = feed(scenario(200.0, spacingMs, listOf(0.45 to 8_000L), randomJitter(seed)))
                assertTrue("0.45g seed=$seed spacing=$spacingMs gave $hard", hard.size == 1)
            }
        }
    }

    @Test
    fun `cruising, braking to a stop and standing, with any sample phase and jitter`() {
        for (spacingMs in listOf(400L, 500L, 600L, 700L)) for (seed in 0 until 500) {
            val random = Random(seed)
            val phaseMs = random.nextLong(spacingMs)
            fun stop(g: Double) = (0L..12_000L step spacingMs).map { t ->
                val brakingSec = (t + phaseMs - 4_000L).coerceAtLeast(0L) / 1000.0
                val kmh = (50.0 - g * KMH_PER_SEC_PER_G * brakingSec).coerceAtLeast(0.0)
                (if (kmh == 0.0) 0 else (kmh.roundToInt() + random.nextInt(-1, 2)).coerceAtLeast(0)) to t
            }
            assertEquals("mild, seed $seed, spacing $spacingMs", 0, feed(stop(0.3)).size)
            assertEquals("hard, seed $seed, spacing $spacingMs", 1, feed(stop(0.45)).size)
            assertEquals("emergency, seed $seed, spacing $spacingMs", 1, feed(stop(0.9)).size)
        }
    }

    @Test
    fun `clean hard braking gives one event with the window speeds and reason`() {
        val events = feed(scenario(100.0, 500L, listOf(0.5 to 3_000L)))
        assertEquals(1, events.size)
        val event = events[0]
        assertEquals(100, event.fromKmh)
        assertEquals(82, event.toKmh)
        assertEquals(1_000L, event.atMs)
        assertEquals(0.51f, event.peakG, 0.02f)
        assertEquals("HARD BRAKING · 0.5 g · 100 to 82 km/h", event.reason)
    }

    @Test
    fun `gentle braking, constant speed and accelerating never trigger`() {
        assertTrue(feed(scenario(120.0, 500L, listOf(0.2 to 5_000L))).isEmpty())
        assertTrue(feed(scenario(120.0, 500L, listOf(0.0 to 5_000L))).isEmpty())
        assertTrue(feed(scenario(30.0, 500L, listOf(-0.3 to 5_000L))).isEmpty())
    }

    @Test
    fun `reason format uses the measured peak and speeds`() {
        assertEquals(
            "HARD BRAKING · 0.5 g · 62 to 31 km/h",
            HardBrake(0.5f, 62, 31, 123L).reason
        )
    }

    // -- Repeats, bad readings ----------------------------------------------

    @Test
    fun `the same sample fed many times is ignored`() {
        val base = scenario(120.0, 500L, listOf(0.5 to 3_000L))
        val repeated = base.flatMap { sample -> listOf(sample, sample, sample) }
        val expected = feed(base)
        val events = feed(repeated)
        assertEquals(1, events.size)
        assertEquals(expected[0].atMs, events[0].atMs)
        assertEquals(expected[0].fromKmh, events[0].fromKmh)
        assertEquals(expected[0].toKmh, events[0].toKmh)
    }

    @Test
    fun `a different speed at the same time as the last sample is also ignored`() {
        val samples = listOf(
            100 to 0L, 90 to 500L, 0 to 500L, 0 to 500L, 80 to 1_000L, 70 to 1_500L, 60 to 2_000L
        )
        val events = feed(samples)
        assertEquals(1, events.size)
        assertEquals(80, events[0].toKmh)
    }

    @Test
    fun `one impossible jump to zero or down is a bad reading, not braking`() {
        val toZero = scenario(80.0, 500L, listOf(0.0 to 4_000L)).toMutableList()
        toZero[4] = 0 to toZero[4].second
        assertTrue(feed(toZero).isEmpty())

        val jumpDown = scenario(80.0, 500L, listOf(0.0 to 4_000L)).toMutableList()
        jumpDown[4] = 20 to jumpDown[4].second
        assertTrue(feed(jumpDown).isEmpty())
    }

    @Test
    fun `a persistent step to a wrong speed is a bad episode, not braking`() {
        val samples = listOf(
            100 to 0L, 100 to 500L, 100 to 1_000L,
            30 to 1_500L, 30 to 2_000L, 30 to 2_500L, 30 to 3_000L, 30 to 3_500L
        )
        assertTrue(feed(samples).isEmpty())
    }

    @Test
    fun `one bad reading inside real braking does not break the manoeuvre`() {
        val samples = scenario(120.0, 500L, listOf(0.45 to 4_000L)).toMutableList()
        samples[2] = 0 to samples[2].second // before the window is full: it must not trigger or break anything
        val events = feed(samples)
        assertEquals(1, events.size)
        assertEquals(1_500L, events[0].atMs)
    }

    // -- Restarted history ----------------------------------------------------

    @Test
    fun `null speed restarts the history`() {
        val samples: List<Pair<Int?, Long?>> = listOf(
            100 to 0L, 95 to 500L, null to 1_000L, 50 to 1_500L, 45 to 2_000L, 40 to 2_500L
        )
        assertTrue(feedNullable(samples).isEmpty())
    }

    @Test
    fun `null time restarts the history`() {
        val samples: List<Pair<Int?, Long?>> = listOf(
            100 to 0L, 95 to 500L, 50 to null, 50 to 1_500L, 45 to 2_000L, 40 to 2_500L
        )
        assertTrue(feedNullable(samples).isEmpty())
    }

    @Test
    fun `time going backwards restarts the history`() {
        val samples: List<Pair<Int?, Long?>> = listOf(
            100 to 1_000L, 95 to 1_500L, 90 to 1_200L, 85 to 1_700L, 80 to 2_200L
        )
        assertTrue(feedNullable(samples).isEmpty())
    }

    @Test
    fun `a gap above the maximum restarts the history`() {
        val samples = listOf(
            100 to 0L, 95 to 500L, 50 to 2_500L, 45 to 3_000L, 40 to 3_500L
        )
        assertTrue(feed(samples).isEmpty())
    }

    // -- One event per manoeuvre, cooldown, re-arming -------------------------

    @Test
    fun `braking that continues past the cooldown is still one manoeuvre`() {
        val events = feed(scenario(400.0, 500L, listOf(0.45 to 25_000L)))
        assertEquals(1, events.size)
    }

    @Test
    fun `braking again well inside the cooldown does not retrigger`() {
        val events = feed(
            scenario(120.0, 500L, listOf(0.5 to 3_000L, 0.0 to 3_000L, 0.5 to 3_000L))
        )
        assertEquals(1, events.size)
    }

    @Test
    fun `braking again after the cooldown and a pause is a second event`() {
        val events = feed(
            scenario(120.0, 500L, listOf(0.5 to 3_000L, 0.0 to 22_000L, 0.5 to 3_000L))
        )
        assertEquals(2, events.size)
        assertTrue(events[1].atMs > events[0].atMs + 20_000L)
    }

    @Test
    fun `reset clears the history, the latch and the cooldown`() {
        val detector = HardBrakeDetector()
        val before = feed(scenario(100.0, 500L, listOf(0.5 to 500L)), detector)
        assertTrue(before.isEmpty())
        detector.reset()
        // New history starts at the first sample after the reset.
        val after = feed(
            listOf(82 to 1_000L, 73 to 1_500L, 64 to 2_000L, 55 to 2_500L),
            detector
        )
        assertEquals(1, after.size)
        assertEquals(82, after[0].fromKmh)

        // A fresh hard stop right after a reset is not held back by cooldown.
        detector.reset()
        val again = feed(scenario(100.0, 500L, listOf(0.5 to 3_000L)), detector)
        assertEquals(1, again.size)
    }

    // -- Config ----------------------------------------------------------------

    @Test
    fun `a window shorter than the configured minimum does not trigger`() {
        val config = HardBrakeConfig(minWindowMs = 1_000L, maxWindowMs = 1_000L)
        val shortBurst = feed(
            scenario(120.0, 400L, listOf(0.5 to 800L, 0.0 to 2_000L)),
            HardBrakeDetector(config)
        )
        assertTrue(shortBurst.isEmpty())
        val longEnough = feed(
            scenario(120.0, 500L, listOf(0.5 to 3_000L)),
            HardBrakeDetector(config)
        )
        assertEquals(1, longEnough.size)
    }

    @Test
    fun `the configured threshold is respected`() {
        val detector = HardBrakeDetector(HardBrakeConfig(thresholdG = 0.6f))
        assertTrue(feed(scenario(150.0, 500L, listOf(0.5 to 4_000L)), detector).isEmpty())
        val stronger = HardBrakeDetector(HardBrakeConfig(thresholdG = 0.6f))
        assertEquals(1, feed(scenario(150.0, 500L, listOf(0.7 to 4_000L)), stronger).size)
    }

    private companion object {
        const val KMH_PER_SEC_PER_G = 35.316
    }

    @Test
    fun `another hard stop after lost speed and a full cooldown is a new event`() {
        val first = listOf(80 to 0L, 72 to 500L, 64 to 1_000L, null to 1_500L)
        assertEquals(2, feedNullable(first + listOf(100 to 30_000L, 92 to 30_500L, 84 to 31_000L)).size)
        // Within the cooldown it still counts as the same one.
        assertEquals(1, feedNullable(first + listOf(100 to 10_000L, 92 to 10_500L, 84 to 11_000L)).size)
    }

    @Test
    fun `speeds more than one and a half seconds apart are not compared`() {
        assertEquals(1, feed(listOf(100 to 0L, 70 to 1_500L)).size)
        assertEquals(0, feed(listOf(100 to 0L, 70 to 1_501L)).size)
    }
}
