package com.example.adas

import com.example.adas.carhealth.CarHealthKind
import com.example.adas.carhealth.CarHealthMessage
import com.example.adas.carhealth.CarHealthMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Car health: holds proven by distinct samples, by engine state, and fault codes. */
class CarHealthTest {

    private data class Step(
        val coolantC: Int? = 90,
        val coolantAtMs: Long? = null,
        val batteryVolts: Float? = 12.8f,
        val batteryAtMs: Long? = null,
        val rpm: Int? = 800,
        val faultCodes: List<String>? = emptyList()
    )

    /** A step whose coolant and battery samples are both stamped [tMs], unless overridden. */
    private fun step(
        tMs: Long,
        coolantC: Int? = 90,
        coolantAtMs: Long? = tMs,
        batteryVolts: Float? = 12.8f,
        batteryAtMs: Long? = tMs,
        rpm: Int? = 800,
        faultCodes: List<String>? = emptyList()
    ): Step = Step(coolantC, coolantAtMs, batteryVolts, batteryAtMs, rpm, faultCodes)

    private fun runSteps(
        steps: List<Step>,
        monitor: CarHealthMonitor = CarHealthMonitor()
    ): List<List<CarHealthMessage>> = steps.map {
        monitor.update(it.coolantC, it.coolantAtMs, it.batteryVolts, it.batteryAtMs, it.rpm, it.faultCodes)
    }

    private fun runLast(steps: List<Step>, monitor: CarHealthMonitor = CarHealthMonitor()) =
        runSteps(steps, monitor).last()

    // -- The two review scenarios ---------------------------------------------------

    @Test
    fun `voltage seen while cranking does not count once the engine is running`() {
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 9.5f, rpm = 250),
                step(1_000L, batteryVolts = 9.5f, batteryAtMs = 0L),
                step(31_000L, batteryVolts = 9.5f),
                step(60_999L, batteryVolts = 9.5f),
                step(61_000L, batteryVolts = 9.5f)
            )
        )
        assertTrue(results[1].isEmpty()) // the already-seen sample waiting for a new state
        assertTrue(results[2].isEmpty()) // first new sample under running revs: the hold starts here
        assertTrue(results[3].isEmpty())
        assertEquals(1, results[4].size)
        assertEquals("Battery low 9.5 V · charge soon", results[4][0].text)
    }

    @Test
    fun `one coolant sample repeated many times never fills the urgent hold`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 120),
                step(500L, coolantC = 120, coolantAtMs = 0L),
                step(1_000L, coolantC = 120, coolantAtMs = 0L),
                step(1_999L, coolantC = 120),
                step(2_000L, coolantC = 120)
            )
        )
        assertTrue(results[2].isEmpty())
        assertTrue(results[3].isEmpty())
        assertEquals(true, results[4][0].urgent)
    }

    @Test
    fun `the same battery sample repeated does not build a hold`() {
        val monitor = CarHealthMonitor()
        var at30Seconds: List<CarHealthMessage> = emptyList()
        for (tMs in 0L..30_000L step 500L) {
            at30Seconds = monitor.update(90, 0L, 12.1f, 0L, 800, emptyList())
        }
        assertTrue(at30Seconds.isEmpty()) // repeats of one sample prove nothing, however long they run
        // The first new sample proves the hold from the original sample at time zero.
        val firstNew = monitor.update(90, 31_000L, 12.1f, 31_000L, 800, emptyList())
        assertEquals(1, firstNew.size)
        assertEquals("Battery low 12.1 V · charge soon", firstNew[0].text)
    }

    @Test
    fun `a repeated sample time counts for nothing until a new sample arrives`() {
        val coolant = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(5_000L, coolantC = 112),
                step(5_000L, coolantC = 90),
                step(6_000L, coolantC = 90)
            )
        )
        assertEquals("Engine hot 112 °C · ease off", coolant[2][0].text) // duplicate time: no clearing
        assertTrue(coolant[3].isEmpty()) // a new sample below the clear limit clears

        val battery = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(30_000L, batteryVolts = 12.0f),
                step(30_000L, batteryVolts = 12.8f),
                step(31_000L, batteryVolts = 12.8f)
            )
        )
        assertEquals(1, battery[2].size)
        assertTrue(battery[3].isEmpty())
    }

    // -- Coolant ----------------------------------------------------------------------

    @Test
    fun `coolant needs five seconds at or above 110 to be hot`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(4_999L, coolantC = 112),
                step(5_000L, coolantC = 112)
            )
        )
        assertTrue(results[0].isEmpty())
        assertTrue(results[1].isEmpty())
        assertEquals(1, results[2].size)
        assertEquals(CarHealthKind.ENGINE_HOT, results[2][0].kind)
        assertEquals("Engine hot 112 °C · ease off", results[2][0].text)
        assertEquals(false, results[2][0].urgent)

        val atLimit = runLast(listOf(step(0L, coolantC = 110), step(5_000L, coolantC = 110)))
        assertEquals(1, atLimit.size)
        val below = runLast(listOf(step(0L, coolantC = 109), step(60_000L, coolantC = 109)))
        assertTrue(below.isEmpty())
    }

    @Test
    fun `urgent needs two seconds at or above 118 and one hot reading is not enough`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 118),
                step(1_999L, coolantC = 118),
                step(2_000L, coolantC = 118)
            )
        )
        assertTrue(results[1].isEmpty())
        assertEquals(1, results[2].size)
        assertEquals(true, results[2][0].urgent)
        assertEquals("Engine overheating · stop safely", results[2][0].text)

        val single = runSteps(listOf(step(0L, coolantC = 118), step(500L, coolantC = 90)))
        assertTrue(single.all { it.isEmpty() })
    }

    @Test
    fun `hot clears below 105 and urgent steps down to hot first`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 120),
                step(2_000L, coolantC = 120),
                step(2_500L, coolantC = 112),
                step(3_000L, coolantC = 106),
                step(3_500L, coolantC = 105),
                step(4_000L, coolantC = 104)
            )
        )
        assertEquals(true, results[1][0].urgent)
        assertEquals(false, results[2][0].urgent)
        assertEquals("Engine hot 112 °C · ease off", results[2][0].text)
        assertEquals("Engine hot 106 °C · ease off", results[3][0].text)
        assertEquals("Engine hot 105 °C · ease off", results[4][0].text)
        assertTrue(results[5].isEmpty())
    }

    @Test
    fun `null coolant or null coolant time restarts the hold without clearing`() {
        val restarted = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(2_000L, coolantC = 112),
                step(3_000L, coolantC = null),
                step(8_000L, coolantC = 112),
                step(12_999L, coolantC = 112),
                step(13_000L, coolantC = 112)
            )
        )
        assertTrue(restarted[4].isEmpty())
        assertEquals(1, restarted[5].size)

        val nullTime = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(2_000L, coolantC = 112),
                step(3_000L, coolantC = 112, coolantAtMs = null),
                step(8_000L, coolantC = 112),
                step(13_000L, coolantC = 112)
            )
        )
        assertTrue(nullTime[3].isEmpty())
        assertEquals(1, nullTime[4].size)

        val raised = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(5_000L, coolantC = 112),
                step(6_000L, coolantC = null),
                step(7_000L, coolantC = 104)
            )
        )
        assertEquals("Engine hot 112 °C · ease off", raised[2][0].text)
        assertTrue(raised[3].isEmpty())
    }

    @Test
    fun `coolant outside minus 40 to 150 is a bad reading and restarts the hold`() {
        val tooHot = runLast(listOf(step(0L, coolantC = 151), step(10_000L, coolantC = 151)))
        assertTrue(tooHot.isEmpty())
        val tooCold = runLast(listOf(step(0L, coolantC = -50), step(10_000L, coolantC = -50)))
        assertTrue(tooCold.isEmpty())

        val results = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(2_000L, coolantC = 112),
                step(3_000L, coolantC = 200),
                step(8_000L, coolantC = 112),
                step(12_999L, coolantC = 112),
                step(13_000L, coolantC = 112)
            )
        )
        assertTrue(results[4].isEmpty())
        assertEquals(1, results[5].size)

        val raised = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(5_000L, coolantC = 112),
                step(6_000L, coolantC = 200)
            )
        )
        assertEquals("Engine hot 112 °C · ease off", raised[2][0].text)
    }

    @Test
    fun `coolant sample time going backwards restarts the hold`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 112),
                step(4_000L, coolantC = 112),
                step(2_000L, coolantC = 112),
                step(6_999L, coolantC = 112),
                step(7_000L, coolantC = 112)
            )
        )
        assertTrue(results[3].isEmpty())
        assertEquals(1, results[4].size)
    }

    @Test
    fun `urgent hold restarts when the reading falls below 118`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 120),
                step(1_000L, coolantC = 120),
                step(1_500L, coolantC = 112),
                step(2_000L, coolantC = 120),
                step(3_999L, coolantC = 120),
                step(4_000L, coolantC = 120)
            )
        )
        assertTrue(results[4].isEmpty())
        assertEquals(true, results[5][0].urgent)
    }

    // -- Battery ------------------------------------------------------------------------

    @Test
    fun `battery running limit and clear limit`() {
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 12.1f),
                step(29_999L, batteryVolts = 12.1f),
                step(30_000L, batteryVolts = 12.1f),
                step(31_000L, batteryVolts = 12.4f),
                step(32_000L, batteryVolts = 12.5f)
            )
        )
        assertTrue(results[1].isEmpty())
        assertEquals(1, results[2].size)
        assertEquals(1, results[3].size)
        assertTrue(results[4].isEmpty())

        assertTrue(runLast(listOf(step(0L, batteryVolts = 12.2f), step(40_000L, batteryVolts = 12.2f))).isEmpty())
        assertTrue(runLast(listOf(step(0L, batteryVolts = 12.4f), step(40_000L, batteryVolts = 12.4f))).isEmpty())
    }

    @Test
    fun `battery off limit and clear limit`() {
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 11.7f, rpm = 0),
                step(29_999L, batteryVolts = 11.7f, rpm = 0),
                step(30_000L, batteryVolts = 11.7f, rpm = 0),
                step(31_000L, batteryVolts = 12.0f, rpm = 0),
                step(32_000L, batteryVolts = 12.1f, rpm = 0)
            )
        )
        assertTrue(results[1].isEmpty())
        assertEquals(1, results[2].size)
        assertEquals("Battery low 11.7 V · charge soon", results[2][0].text)
        assertEquals(1, results[3].size)
        assertTrue(results[4].isEmpty())

        assertTrue(
            runLast(listOf(step(0L, batteryVolts = 11.8f, rpm = 0), step(40_000L, batteryVolts = 11.8f, rpm = 0)))
                .isEmpty()
        )
    }

    @Test
    fun `battery message clears at the limit for the present engine state`() {
        val cleared = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(30_000L, batteryVolts = 12.0f),
                step(31_000L, batteryVolts = 12.3f, rpm = 0)
            )
        )
        assertEquals(1, cleared[1].size)
        assertTrue(cleared[2].isEmpty())

        val held = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(30_000L, batteryVolts = 12.0f),
                step(31_000L, batteryVolts = 12.0f, rpm = 0),
                step(32_000L, batteryVolts = 12.1f, rpm = 0)
            )
        )
        assertEquals(1, held[2].size)
        assertTrue(held[3].isEmpty())
    }

    @Test
    fun `switching engine state restarts the battery hold`() {
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(20_000L, batteryVolts = 12.0f),
                step(21_000L, batteryVolts = 11.7f, rpm = 0),
                step(50_999L, batteryVolts = 11.7f, rpm = 0),
                step(51_000L, batteryVolts = 11.7f, rpm = 0)
            )
        )
        assertTrue(results[3].isEmpty())
        assertEquals(1, results[4].size)
    }

    @Test
    fun `cranking dip never triggers and breaks the battery hold`() {
        val crankingOnly = runLast(
            listOf(
                step(0L, batteryVolts = 9.5f, rpm = 250),
                step(20_000L, batteryVolts = 9.5f, rpm = 250),
                step(40_000L, batteryVolts = 9.5f, rpm = 250)
            )
        )
        assertTrue(crankingOnly.isEmpty())

        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(20_000L, batteryVolts = 12.0f),
                step(21_000L, batteryVolts = 9.5f, rpm = 250),
                step(22_000L, batteryVolts = 12.0f),
                step(51_999L, batteryVolts = 12.0f),
                step(52_000L, batteryVolts = 12.0f)
            )
        )
        assertTrue(results[4].isEmpty())
        assertEquals(1, results[5].size)
    }

    @Test
    fun `null battery value or time or revs restarts the hold without clearing`() {
        val nullVolts = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(10_000L, batteryVolts = 12.0f),
                step(11_000L, batteryVolts = null),
                step(41_000L, batteryVolts = 12.0f),
                step(70_999L, batteryVolts = 12.0f),
                step(71_000L, batteryVolts = 12.0f),
                step(72_000L, batteryVolts = null)
            )
        )
        assertTrue(nullVolts[3].isEmpty())
        assertTrue(nullVolts[4].isEmpty())
        assertEquals(1, nullVolts[5].size)
        assertEquals(1, nullVolts[6].size)

        val nullTime = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(10_000L, batteryVolts = 12.0f),
                step(11_000L, batteryVolts = 12.0f, batteryAtMs = null),
                step(41_000L, batteryVolts = 12.0f),
                step(71_000L, batteryVolts = 12.0f)
            )
        )
        assertTrue(nullTime[3].isEmpty())
        assertEquals(1, nullTime[4].size)

        val nullRpm = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(10_000L, batteryVolts = 12.0f),
                step(20_000L, batteryVolts = 12.0f, rpm = null),
                step(41_000L, batteryVolts = 12.0f),
                step(70_999L, batteryVolts = 12.0f),
                step(71_000L, batteryVolts = 12.0f)
            )
        )
        assertTrue(nullRpm[4].isEmpty())
        assertEquals(1, nullRpm[5].size)
    }

    @Test
    fun `a normal battery sample restarts the hold`() {
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(10_000L, batteryVolts = 12.0f),
                step(11_000L, batteryVolts = 12.8f),
                step(41_000L, batteryVolts = 12.0f),
                step(70_999L, batteryVolts = 12.0f),
                step(71_000L, batteryVolts = 12.0f)
            )
        )
        assertTrue(results[4].isEmpty())
        assertEquals(1, results[5].size)
    }

    @Test
    fun `battery sample time going backwards restarts the hold`() {
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(20_000L, batteryVolts = 12.0f),
                step(10_000L, batteryVolts = 12.0f),
                step(39_999L, batteryVolts = 12.0f),
                step(40_000L, batteryVolts = 12.0f)
            )
        )
        assertTrue(results[3].isEmpty())
        assertEquals(1, results[4].size)
    }

    @Test
    fun `battery voltage outside 6 to 18 volts is a bad reading and restarts the hold`() {
        assertTrue(
            runLast(listOf(step(0L, batteryVolts = 5.9f), step(40_000L, batteryVolts = 5.9f))).isEmpty()
        )
        assertTrue(
            runLast(listOf(step(0L, batteryVolts = Float.NaN), step(40_000L, batteryVolts = Float.NaN)))
                .isEmpty()
        )

        val restarted = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(10_000L, batteryVolts = 12.0f),
                step(11_000L, batteryVolts = 18.1f),
                step(41_000L, batteryVolts = 12.0f),
                step(71_000L, batteryVolts = 12.0f)
            )
        )
        assertTrue(restarted[3].isEmpty())
        assertEquals(1, restarted[4].size)

        // An implausible reading does not clear a raised message; the limit itself is valid.
        val results = runSteps(
            listOf(
                step(0L, batteryVolts = 12.0f),
                step(30_000L, batteryVolts = 12.0f),
                step(31_000L, batteryVolts = 18.1f),
                step(32_000L, batteryVolts = 18.0f)
            )
        )
        assertEquals(1, results[2].size)
        assertTrue(results[3].isEmpty())

        val veryLow = runLast(listOf(step(0L, batteryVolts = 6.0f), step(30_000L, batteryVolts = 6.0f)))
        assertEquals(1, veryLow.size)
        assertEquals("Battery low 6.0 V · charge soon", veryLow[0].text)
    }

    @Test
    fun `negative revs are unknown and restart the battery hold`() {
        val messages = runLast(
            listOf(
                step(0L, batteryVolts = 12.0f, rpm = -50),
                step(40_000L, batteryVolts = 12.0f, rpm = -50)
            )
        )
        assertTrue(messages.isEmpty())
    }

    // -- Fault codes ------------------------------------------------------------------------

    @Test
    fun `fault codes are listed up to three and null makes them unknown`() {
        assertTrue(runLast(listOf(step(0L, faultCodes = null))).isEmpty())
        assertTrue(runLast(listOf(step(0L, faultCodes = emptyList()))).isEmpty())

        val one = runLast(listOf(step(0L, faultCodes = listOf("P0301"))))
        assertEquals(1, one.size)
        assertEquals(CarHealthKind.FAULT_CODES, one[0].kind)
        assertEquals("Fault codes P0301", one[0].text)

        val three = runLast(listOf(step(0L, faultCodes = listOf("P0301", "P0202", "P0433"))))
        assertEquals("Fault codes P0301, P0202, P0433", three[0].text)

        val five = runLast(
            listOf(step(0L, faultCodes = listOf("P0301", "P0202", "P0433", "P0420", "P0442")))
        )
        assertEquals("Fault codes P0301, P0202, P0433 +2 more", five[0].text)
        assertTrue(five[0].text.length <= 45)

        val gone = runSteps(
            listOf(
                step(0L, faultCodes = listOf("P0301")),
                step(500L, faultCodes = null)
            )
        )
        assertEquals(1, gone[0].size)
        assertTrue(gone[1].isEmpty())

        val cleared = runSteps(
            listOf(
                step(0L, faultCodes = listOf("P0301")),
                step(500L, faultCodes = emptyList())
            )
        )
        assertTrue(cleared[1].isEmpty())
    }

    // -- Order, reset, text lengths -----------------------------------------------------------

    @Test
    fun `messages are ordered urgent engine then battery then codes`() {
        val results = runSteps(
            listOf(
                step(0L, coolantC = 120, batteryVolts = 12.0f, faultCodes = listOf("P0301")),
                step(30_000L, coolantC = 120, batteryVolts = 12.0f, faultCodes = listOf("P0301")),
                step(31_000L, coolantC = 90, batteryVolts = 12.0f)
            )
        )
        val kinds = results[1].map { it.kind }
        assertEquals(
            listOf(CarHealthKind.ENGINE_HOT, CarHealthKind.BATTERY_LOW, CarHealthKind.FAULT_CODES),
            kinds
        )
        assertEquals(true, results[1][0].urgent)
        assertEquals(false, results[1][1].urgent)
        assertTrue(results[1].all { it.text.length <= 45 })
        assertEquals(listOf(CarHealthKind.BATTERY_LOW), results[2].map { it.kind })
    }

    @Test
    fun `reset clears holds and raised messages`() {
        val monitor = CarHealthMonitor()
        val raised = runLast(
            listOf(
                step(0L, coolantC = 112, batteryVolts = 12.0f, faultCodes = listOf("P0301")),
                step(30_000L, coolantC = 112, batteryVolts = 12.0f, faultCodes = listOf("P0301"))
            ),
            monitor
        )
        assertEquals(3, raised.size)

        monitor.reset()
        val fresh = runLast(
            listOf(step(0L, coolantC = 112, batteryVolts = 12.0f)),
            monitor
        )
        assertTrue(fresh.isEmpty())
        val rebuilt = runLast(
            listOf(step(5_000L, coolantC = 112, batteryVolts = 12.8f)),
            monitor
        )
        assertEquals(1, rebuilt.size)
        assertEquals(CarHealthKind.ENGINE_HOT, rebuilt[0].kind)
    }

    @Test
    fun `battery message goes when the voltage is no longer read at all`() {
        val monitor = CarHealthMonitor()
        monitor.update(null, null, 11.5f, 20_000L, 800, null)
        assertEquals(1, monitor.update(null, null, 11.5f, 50_000L, 800, null).size)
        assertTrue(monitor.update(null, null, null, null, 800, null).isEmpty())
    }
}
