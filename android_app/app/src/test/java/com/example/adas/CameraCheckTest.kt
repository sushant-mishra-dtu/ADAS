package com.example.adas

import com.example.adas.camcheck.CameraCheck
import com.example.adas.camcheck.CameraStatus
import com.example.adas.camcheck.CameraStatus.COVERED
import com.example.adas.camcheck.CameraStatus.FROZEN
import com.example.adas.camcheck.CameraStatus.OK
import com.example.adas.camcheck.GRID_H
import com.example.adas.camcheck.GRID_W
import com.example.adas.camcheck.GrayFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Synthetic pictures only: no real night or tunnel footage has been checked. */
class CameraCheckTest {
    private val step = 100L

    private fun picture(cell: (x: Int, y: Int) -> Float) =
        GrayFrame(FloatArray(GRID_W * GRID_H) { cell(it % GRID_W, it / GRID_W).coerceIn(0f, 255f) })

    private fun flat(luma: Float) = picture { _, _ -> luma }

    /** Bright sky, darker road, and blocks that move with [shift]. */
    private fun road(shift: Int) = picture { x, y ->
        (if (y < GRID_H / 2) 190f else 90f) + (if ((x + shift) / 3 % 2 == 0) 25f else -25f)
    }

    /** Sensor noise at night: dark but never exactly the same twice. */
    private fun night(seed: Int, lamp: Float) = Random(seed).let { random ->
        picture { x, y -> 5f + random.nextFloat() + if (y == 8 && x % 8 == seed % 8) lamp else 0f }
    }

    /** Feeds one frame per 100 ms from [from] up to and including [to]; returns the last status. */
    private fun CameraCheck.run(from: Long, to: Long, speed: Int? = 30, frame: (Int) -> GrayFrame): CameraStatus {
        var status = OK
        for (t in from..to step step) status = update(frame((t / step).toInt()), t, speed)
        return status
    }

    @Test fun `normal driving stays OK from the first frame on`() {
        val check = CameraCheck()
        for (t in 0L..10_000L step step) assertEquals("at $t ms", OK, check.update(road((t / step).toInt()), t, 30))
    }

    @Test fun `an even picture of any brightness is covered after the hold and not before`() {
        for (luma in listOf(0f, 12f, 60f, 128f, 255f)) {
            val check = CameraCheck()
            assertEquals("luma $luma", OK, check.run(0, 1_400) { flat(luma) })
            assertEquals("luma $luma", COVERED, check.run(1_500, 1_500) { flat(luma) })
        }
    }

    @Test fun `a hand with soft shading over a moving road is covered`() {
        val check = CameraCheck()
        assertEquals(OK, check.run(0, 3_000) { road(it) })
        assertEquals(OK, check.run(3_100, 4_500) { i -> picture { x, _ -> 60f + x * 0.8f + i % 3 } })
        assertEquals(COVERED, check.run(4_600, 4_600) { i -> picture { x, _ -> 60f + x * 0.8f + i % 3 } })
    }

    @Test fun `a repeated day picture is frozen, timed from its first frame`() {
        val check = CameraCheck()
        check.run(0, 2_000) { road(it) }
        // The frame at 2000 ms is the one that then repeats.
        assertEquals(OK, check.run(2_100, 3_400) { road(20) })
        assertEquals(FROZEN, check.run(3_500, 3_500) { road(20) })
    }

    @Test fun `an exactly repeated night picture is frozen`() =
        assertEquals(FROZEN, CameraCheck().run(0, 1_500) { night(1, 150f) })

    @Test fun `slow drift is not frozen`() =
        assertEquals(OK, CameraCheck().run(0, 5_000) { i -> picture { x, y -> road(0).luma[y * GRID_W + x] + i * 0.1f } })

    @Test fun `night roads and tunnels stay OK`() {
        assertEquals("lamps", OK, CameraCheck().run(0, 6_000) { night(it, 150f) })
        assertEquals("faint headlights", OK, CameraCheck().run(0, 6_000) { i ->
            val random = Random(i)
            picture { x, y -> 6f + random.nextFloat() + if (y > 14 && x in 8..23) 7f else 0f }
        })
        assertEquals("tunnel", OK, CameraCheck().run(0, 6_000) { i ->
            picture { x, y -> 35f + if (y < 5 && (x + i) % 8 < 2) 120f else (x + y + i) % 4 * 4f }
        })
    }

    @Test fun `no speed, a slow car and a stopped car never raise anything`() {
        for (speed in listOf(null, 0, 9)) {
            assertEquals("speed $speed", OK, CameraCheck().run(0, 6_000, speed) { flat(0f) })
            assertEquals("speed $speed", OK, CameraCheck().run(0, 6_000, speed) { road(0) })
        }
        assertEquals(COVERED, CameraCheck().run(0, 1_500, 10) { flat(0f) })
    }

    @Test fun `a short drop in speed starts the hold again`() {
        for (low in listOf(null, 9)) {
            val check = CameraCheck()
            check.run(0, 1_400) { flat(0f) }
            check.run(1_500, 1_500, low) { flat(0f) }
            assertEquals(OK, check.run(1_600, 3_000) { flat(0f) })
            assertEquals(COVERED, check.run(3_100, 3_100) { flat(0f) })
        }
    }

    @Test fun `one black or white frame is ignored`() {
        for (luma in listOf(0f, 255f)) {
            val check = CameraCheck()
            for (t in 0L..5_000L step step) {
                val frame = if (t == 2_000L) flat(luma) else road((t / step).toInt())
                assertEquals(OK, check.update(frame, t, 30))
            }
        }
    }

    @Test fun `a long gap or a clock that does not advance starts the hold again`() {
        val gap = CameraCheck()
        gap.run(0, 1_000) { flat(0f) }
        assertEquals(OK, gap.update(flat(0f), 2_001, 30)) // 1001 ms later
        assertEquals(OK, gap.update(flat(0f), 3_001, 30)) // 1000 ms is still one run
        assertEquals(COVERED, gap.update(flat(0f), 3_501, 30))

        for (next in listOf(1_400L, 200L)) {
            val check = CameraCheck()
            check.run(0, 1_400) { flat(0f) }
            assertEquals(OK, check.update(flat(0f), next, 30))
            assertEquals(OK, check.update(flat(0f), next + 900, 30))
            assertEquals(COVERED, check.update(flat(0f), next + 1_500, 30))
        }
    }

    @Test fun `a raised status outlasts a stop, a lost speed and a gap`() {
        val covered = CameraCheck()
        covered.run(0, 1_500) { flat(0f) }
        assertEquals(COVERED, covered.run(1_600, 4_000, 0) { flat(0f) })
        assertEquals(COVERED, covered.run(4_100, 6_000, null) { flat(0f) })
        assertEquals(COVERED, covered.update(flat(0f), 20_000, 30))

        val frozen = CameraCheck()
        frozen.run(0, 1_500) { road(0) }
        assertEquals(FROZEN, frozen.run(1_600, 4_000, null) { road(0) })
    }

    @Test fun `it recovers when the picture changes again, also without speed`() {
        for (speed in listOf(30, 0, null)) for (bad in listOf(flat(0f), road(0))) {
            val check = CameraCheck()
            assertTrue(check.run(0, 1_500) { bad } != OK)
            assertTrue(check.run(1_600, 2_000, speed) { road(it) } != OK)
            assertEquals(OK, check.run(2_100, 2_100, speed) { road(it) })
        }
    }

    @Test fun `a finger lifted for a moment does not clear it`() {
        val check = CameraCheck()
        check.run(0, 1_500) { flat(0f) }
        check.run(1_600, 1_900) { road(it) }
        check.run(2_000, 2_000) { flat(0f) }
        assertEquals(COVERED, check.run(2_100, 2_500) { road(it) })
        assertEquals(OK, check.run(2_600, 2_600) { road(it) })
    }

    @Test fun `frozen can become covered but covered never becomes frozen`() {
        val check = CameraCheck()
        assertEquals(FROZEN, check.run(0, 1_500) { road(0) })
        assertEquals(FROZEN, check.run(1_600, 3_000) { flat(0f) })
        assertEquals(COVERED, check.run(3_100, 3_100) { flat(0f) })
        assertEquals(COVERED, check.run(3_200, 9_000) { flat(0f) })
        assertEquals(COVERED, check.run(9_100, 15_000) { road(0) })
    }

    @Test fun `reset forgets everything`() {
        val check = CameraCheck()
        check.run(0, 1_500) { flat(0f) }
        check.reset()
        assertEquals(OK, check.run(1_600, 3_000) { flat(0f) })
        assertEquals(COVERED, check.run(3_100, 3_100) { flat(0f) })
    }

    @Test fun `pixels are averaged per cell with luma weights`() {
        val red = GrayFrame.fromArgb(IntArray(160 * 120) { 0xFFFF0000.toInt() }, 160, 120)
        assertTrue(red.luma.all { kotlin.math.abs(it - 0.299f * 255f) < 0.01f })
        // Left half white, right half black; two pixels per cell.
        val halves = GrayFrame.fromArgb(
            IntArray(64 * 24) { if (it % 64 < 32) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }, 64, 24)
        assertEquals(255f, halves.luma[15], 0.01f)
        assertEquals(0f, halves.luma[16], 0.01f)
        // Alternating pixels average out inside each cell.
        val stripes = GrayFrame.fromArgb(IntArray(64 * 48) { if (it % 2 == 0) 0xFFFFFF else 0 }, 64, 48)
        assertTrue(stripes.luma.all { kotlin.math.abs(it - 127.5f) < 0.01f })
    }

    @Test fun `sizes that do not divide evenly still fill every cell`() {
        for ((w, h) in listOf(161 to 121, 33 to 25, 10 to 10, 1 to 1)) {
            val grid = GrayFrame.fromArgb(IntArray(w * h) { 0x808080 }, w, h)
            assertTrue("$w x $h", grid.luma.all { kotlin.math.abs(it - 128f) < 0.01f })
        }
    }
}
