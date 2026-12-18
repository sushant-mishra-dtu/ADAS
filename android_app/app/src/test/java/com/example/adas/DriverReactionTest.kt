package com.example.adas

import com.example.adas.reaction.DriverReaction
import com.example.adas.reaction.DriverReactionConfig
import com.example.adas.reaction.ThrottleState
import com.example.adas.reaction.shouldStrengthen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Driver reaction: idle learning from distinct samples, and classification. */
class DriverReactionTest {

    /** A reaction that has learned an idle throttle of 15 percent. */
    private fun learnedReaction(): DriverReaction {
        val reaction = DriverReaction()
        reaction.update(15, 0L, 800, 0, 0L)
        reaction.update(15, 2_000L, 800, 0, 2_000L)
        return reaction
    }

    @Test
    fun `idle is learned only after two seconds of distinct steady samples`() {
        val reaction = DriverReaction()
        assertEquals(ThrottleState.UNKNOWN, reaction.update(15, 0L, 800, 0, 0L))
        assertEquals(ThrottleState.UNKNOWN, reaction.update(15, 1_000L, 800, 0, 1_000L))
        assertNull(reaction.idleThrottlePct)
        assertEquals(ThrottleState.RELEASED, reaction.update(15, 2_000L, 800, 0, 2_000L))
        assertEquals(15, reaction.idleThrottlePct)

        val justShort = DriverReaction()
        justShort.update(15, 0L, 800, 0, 0L)
        justShort.update(15, 1_999L, 800, 0, 1_999L)
        assertNull(justShort.idleThrottlePct)
    }

    @Test
    fun `repeating the same throttle sample does not prove steadiness`() {
        val reaction = DriverReaction()
        reaction.update(15, 0L, 800, 0, 0L)
        reaction.update(15, 0L, 800, 0, 1_000L)
        reaction.update(15, 0L, 800, 0, 2_000L)
        assertNull(reaction.idleThrottlePct)
        assertEquals(ThrottleState.RELEASED, reaction.update(15, 2_001L, 800, 0, 2_001L))
        assertEquals(15, reaction.idleThrottlePct)
    }

    @Test
    fun `idle learning needs the car standing at idling revs throughout`() {
        // Moving again breaks the run: the clock restarts when it stops.
        val moving = DriverReaction()
        moving.update(15, 0L, 800, 0, 0L)
        moving.update(15, 1_000L, 800, 10, 1_000L)
        moving.update(15, 2_000L, 800, 0, 2_000L)
        moving.update(15, 3_999L, 800, 0, 3_999L)
        assertNull(moving.idleThrottlePct)
        moving.update(15, 4_000L, 800, 0, 4_000L)
        assertEquals(15, moving.idleThrottlePct)

        // Revs outside the idling range break it the same way.
        val revving = DriverReaction()
        revving.update(15, 0L, 800, 0, 0L)
        revving.update(15, 1_000L, 250, 0, 1_000L)
        revving.update(15, 2_000L, 800, 0, 2_000L)
        revving.update(15, 3_999L, 800, 0, 3_999L)
        assertNull(revving.idleThrottlePct)

        // So does a missing speed reading.
        val noSpeed = DriverReaction()
        noSpeed.update(15, 0L, 800, 0, 0L)
        noSpeed.update(15, 1_000L, 800, null, 1_000L)
        noSpeed.update(15, 2_000L, 800, 0, 2_000L)
        noSpeed.update(15, 3_999L, 800, 0, 3_999L)
        assertNull(noSpeed.idleThrottlePct)

        // The ends of the rev range themselves are eligible.
        for (rpm in listOf(300, 1_200)) {
            val atEdge = DriverReaction()
            atEdge.update(15, 0L, rpm, 0, 0L)
            atEdge.update(15, 2_000L, rpm, 0, 2_000L)
            assertEquals(15, atEdge.idleThrottlePct)
        }
    }

    @Test
    fun `a blip does not become idle and a slight wobble is still steady`() {
        val reaction = DriverReaction()
        reaction.update(15, 0L, 800, 0, 0L)
        reaction.update(60, 1_000L, 800, 0, 1_000L)
        reaction.update(15, 2_000L, 800, 0, 2_000L)
        reaction.update(15, 3_999L, 800, 0, 3_999L)
        assertNull(reaction.idleThrottlePct)
        reaction.update(15, 4_000L, 800, 0, 4_000L)
        assertEquals(15, reaction.idleThrottlePct)

        val wobbling = DriverReaction()
        wobbling.update(15, 0L, 800, 0, 0L)
        wobbling.update(17, 1_000L, 800, 0, 1_000L)
        wobbling.update(15, 2_000L, 800, 0, 2_000L)
        assertEquals(15, wobbling.idleThrottlePct)

        // A blip after learning does not raise the learned idle either.
        val learned = learnedReaction()
        learned.update(60, 2_500L, 800, 0, 2_500L)
        assertEquals(15, learned.idleThrottlePct)
    }

    @Test
    fun `the lowest steady value wins and idle rises only slowly`() {
        val reaction = DriverReaction()
        reaction.update(25, 0L, 800, 0, 0L)
        reaction.update(25, 2_000L, 800, 0, 2_000L)
        assertEquals(25, reaction.idleThrottlePct) // a light foot at first is learned, for now

        reaction.update(60, 2_500L, 800, 50, 2_500L) // driving breaks any candidate run
        reaction.update(15, 10_000L, 800, 0, 10_000L)
        reaction.update(15, 12_000L, 800, 0, 12_000L)
        assertEquals(15, reaction.idleThrottlePct) // the true idle takes over at once

        reaction.update(60, 12_500L, 800, 50, 12_500L)
        reaction.update(18, 20_000L, 800, 0, 20_000L)
        reaction.update(18, 22_000L, 800, 0, 22_000L)
        assertEquals(16, reaction.idleThrottlePct) // rising is capped at one point per run

        reaction.update(60, 22_500L, 800, 50, 22_500L)
        reaction.update(18, 30_000L, 800, 0, 30_000L)
        reaction.update(18, 32_000L, 800, 0, 32_000L)
        assertEquals(17, reaction.idleThrottlePct)

        reaction.update(60, 32_500L, 800, 50, 32_500L)
        reaction.update(18, 40_000L, 800, 0, 40_000L)
        reaction.update(18, 42_000L, 800, 0, 42_000L)
        assertEquals(18, reaction.idleThrottlePct)
    }

    @Test
    fun `five points above learned idle is pressed and less is released`() {
        val reaction = learnedReaction()
        assertEquals(ThrottleState.PRESSED, reaction.update(20, 10_000L, 800, 50, 10_000L))
        assertEquals(ThrottleState.RELEASED, reaction.update(19, 11_000L, 800, 50, 11_000L))
        assertEquals(ThrottleState.RELEASED, reaction.update(15, 12_000L, 800, 50, 12_000L))
        assertEquals(ThrottleState.RELEASED, reaction.update(0, 13_000L, 800, 50, 13_000L))
    }

    @Test
    fun `the configured pressed margin is used`() {
        val reaction = DriverReaction(DriverReactionConfig(pressedMarginPct = 10))
        reaction.update(15, 0L, 800, 0, 0L)
        reaction.update(15, 2_000L, 800, 0, 2_000L)
        assertEquals(ThrottleState.RELEASED, reaction.update(24, 10_000L, 800, 50, 10_000L))
        assertEquals(ThrottleState.PRESSED, reaction.update(25, 11_000L, 800, 50, 11_000L))
    }

    @Test
    fun `stale future or missing throttle samples are unknown`() {
        assertEquals(
            ThrottleState.PRESSED,
            learnedReaction().update(50, 7_000L, 800, 50, 10_000L) // exactly at the age limit
        )
        assertEquals(
            ThrottleState.UNKNOWN,
            learnedReaction().update(50, 6_999L, 800, 50, 10_000L) // older than the limit
        )
        assertEquals(
            ThrottleState.UNKNOWN,
            learnedReaction().update(50, 11_000L, 800, 50, 10_000L) // from the future
        )
        assertEquals(
            ThrottleState.UNKNOWN,
            learnedReaction().update(null, 10_000L, 800, 50, 10_000L)
        )
        assertEquals(
            ThrottleState.UNKNOWN,
            learnedReaction().update(50, null, 800, 50, 10_000L)
        )
        assertEquals(
            ThrottleState.PRESSED,
            learnedReaction().update(50, 10_000L, 800, 50, 10_000L)
        )
    }

    @Test
    fun `a sample first seen while moving cannot learn idle later`() {
        val reaction = DriverReaction()
        reaction.update(15, 0L, 800, 50, 0L)
        assertEquals(ThrottleState.UNKNOWN, reaction.update(15, 0L, 800, 0, 1_000L))
        assertNull(reaction.idleThrottlePct)
        reaction.update(15, 2_000L, 800, 0, 2_000L)
        assertNull(reaction.idleThrottlePct)
        reaction.update(15, 4_000L, 800, 0, 4_000L)
        assertEquals(15, reaction.idleThrottlePct)
    }

    @Test
    fun `a backwards throttle time restarts idle learning`() {
        val reaction = DriverReaction()
        reaction.update(15, 2_000L, 800, 0, 2_000L)
        reaction.update(15, 1_000L, 800, 0, 1_000L)
        reaction.update(15, 2_500L, 800, 0, 2_500L)
        reaction.update(15, 4_499L, 800, 0, 4_499L)
        assertNull(reaction.idleThrottlePct)
        reaction.update(15, 4_500L, 800, 0, 4_500L)
        assertEquals(15, reaction.idleThrottlePct)
    }

    @Test
    fun `throttle outside zero to one hundred is unknown`() {
        val reaction = learnedReaction()
        assertEquals(ThrottleState.UNKNOWN, reaction.update(150, 10_000L, 800, 50, 10_000L))
        assertEquals(ThrottleState.UNKNOWN, reaction.update(-5, 11_000L, 800, 50, 11_000L))
        assertEquals(ThrottleState.PRESSED, reaction.update(100, 12_000L, 800, 50, 12_000L))

        val learning = DriverReaction()
        learning.update(150, 0L, 800, 0, 0L)
        learning.update(150, 2_000L, 800, 0, 2_000L)
        assertNull(learning.idleThrottlePct)
    }

    @Test
    fun `a call with all nulls keeps learned idle and reset clears it`() {
        val reaction = learnedReaction()
        assertEquals(ThrottleState.UNKNOWN, reaction.update(null, null, null, null, 3_000L))
        assertEquals(15, reaction.idleThrottlePct)
        assertEquals(ThrottleState.PRESSED, reaction.update(50, 4_000L, 800, 50, 4_000L))

        reaction.reset()
        assertNull(reaction.idleThrottlePct)
        assertEquals(ThrottleState.UNKNOWN, reaction.update(50, 5_000L, 800, 50, 5_000L))
    }

    @Test
    fun `strengthen needs a warning a positive finite time and a pressed throttle`() {
        assertEquals(true, shouldStrengthen(true, 1.5f, ThrottleState.PRESSED))
        assertEquals(true, shouldStrengthen(true, 0.001f, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(false, 1.5f, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, null, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, 0f, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, -1f, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, Float.NaN, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, Float.POSITIVE_INFINITY, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, Float.NEGATIVE_INFINITY, ThrottleState.PRESSED))
        assertEquals(false, shouldStrengthen(true, 1.5f, ThrottleState.RELEASED))
        assertEquals(false, shouldStrengthen(true, 1.5f, ThrottleState.UNKNOWN))
    }

    @Test
    fun `an expired sample neither starts nor bridges an idle run`() {
        val started = DriverReaction()
        started.update(12, 0L, 800, 0, 4_000L)
        assertEquals(ThrottleState.UNKNOWN, started.update(16, 4_100L, 800, 0, 4_100L))
        assertNull(started.idleThrottlePct)

        val bridged = DriverReaction()
        bridged.update(15, 0L, 800, 0, 0L)
        bridged.update(15, 0L, 800, 0, 4_000L)
        bridged.update(15, 4_100L, 800, 0, 4_100L)
        assertNull(bridged.idleThrottlePct)
    }

    @Test
    fun `one low reading does not lower the idle but two do`() {
        val reaction = learnedReaction()
        reaction.update(11, 2_500L, 800, 0, 2_500L)
        assertEquals(15, reaction.idleThrottlePct)
        reaction.update(15, 3_000L, 800, 0, 3_000L)
        assertEquals(ThrottleState.RELEASED, reaction.update(16, 3_500L, 800, 50, 3_500L))

        val lower = learnedReaction()
        lower.update(12, 2_500L, 800, 0, 2_500L)
        lower.update(12, 3_000L, 800, 0, 3_000L)
        assertEquals(12, lower.idleThrottlePct)
    }

    @Test
    fun `a late older sample cannot replace a newer one`() {
        val reaction = learnedReaction()
        assertEquals(ThrottleState.RELEASED, reaction.update(15, 5_000L, 800, 50, 5_000L))
        assertEquals(ThrottleState.UNKNOWN, reaction.update(50, 4_500L, 800, 50, 5_100L))
    }

    @Test
    fun `one low reading during a later stop does not lower the idle`() {
        val reaction = learnedReaction()
        reaction.update(20, 5_000L, 1_500, 25, 5_000L)
        reaction.update(15, 10_000L, 800, 0, 10_000L)
        reaction.update(11, 11_200L, 800, 0, 11_200L)
        reaction.update(15, 12_400L, 800, 0, 12_400L)
        assertEquals(15, reaction.idleThrottlePct)
        assertEquals(ThrottleState.RELEASED, reaction.update(16, 16_000L, 1_500, 25, 16_000L))
    }
}
