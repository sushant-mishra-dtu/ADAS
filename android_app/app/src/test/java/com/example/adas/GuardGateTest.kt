package com.example.adas

import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.AdasViewModel.AlertState
import com.example.adas.guard.GuardVerdict
import com.example.adas.guard.GuardVerdict.Kind
import com.example.adas.guard.guardGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The driver-facing policy under each ADAS-Guard verdict (guard/AdasGuard.kt). */
class GuardGateTest {
    private val danger = AlertState(AlertLevel.DANGER, "PEDESTRIAN AHEAD · TTC 1.4 s")
    private val none = AlertState()

    @Test fun guardOffChangesNothing() {
        assertEquals(danger, guardGate(danger, GuardVerdict.Off))
        assertEquals(none, guardGate(none, GuardVerdict.Off))
    }

    @Test fun trustedPassesAlertsThrough() {
        val v = GuardVerdict(Kind.TRUSTED, score = 96)
        assertEquals(danger, guardGate(danger, v))
        assertEquals(none, guardGate(none, v))
    }

    @Test fun degradedLabelsAlertsButAddsNoBanner() {
        val v = GuardVerdict(Kind.DEGRADED, score = 70, reasons = listOf("Mount tilt"))
        val gated = guardGate(danger, v)
        assertEquals(AlertLevel.DANGER, gated.level)
        assertTrue(gated.message.startsWith(danger.message))
        assertTrue(gated.message.endsWith("GUARD DEGRADED"))
        assertEquals(none, guardGate(none, v))
    }

    @Test fun untrustedTurnsAlertsOffAndSaysWhy() {
        val v = GuardVerdict(Kind.UNTRUSTED, score = 0, reasons = listOf("Heartbeat expired"))
        for (alert in listOf(danger, none)) {
            val gated = guardGate(alert, v)
            assertEquals(AlertLevel.UNAVAILABLE, gated.level)
            assertTrue(gated.message.contains("AI NOT TRUSTED (Heartbeat expired)"))
            assertTrue(!gated.message.contains("PEDESTRIAN"))
        }
    }

    @Test fun staleIsNeverTrusted() {
        val gated = guardGate(danger, GuardVerdict(Kind.STALE))
        assertEquals(AlertLevel.UNAVAILABLE, gated.level)
        assertTrue(gated.message.contains("NO GUARD STATUS"))
    }
}
