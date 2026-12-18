package com.example.adas.reaction

/** UNKNOWN whenever the evidence is missing or stale: the app then behaves as if this feature were off. */
enum class ThrottleState { UNKNOWN, RELEASED, PRESSED }

data class DriverReactionConfig(
    /** Above learned idle by at least this many percentage points = pressed. */
    val pressedMarginPct: Int = 5,
    val maxSampleAgeMs: Long = 3_000,
    val idleLearnMs: Long = 2_000
)

private const val STEADY_BAND_PCT = 4

// Learned idle rises by at most this much per completed steady run. A foot
// resting lightly at, say, 25% while standing must not ratchet the learned
// idle up quickly and then be read as released forever; a genuine change in
// idle still tracks slowly, one point per run, while a lower steady value
// is taken straight away because the lowest steady value wins.
private const val MAX_RISE_PER_RUN_PCT = 1

class DriverReaction(private val config: DriverReactionConfig = DriverReactionConfig()) {
    private var learnedIdlePct: Int? = null

    /** Idle throttle learned so far, or null. */
    val idleThrottlePct: Int? get() = learnedIdlePct

    // The latest distinct throttle sample (by its own sample time).
    private var lastSampleThrottlePct: Int? = null
    private var lastSampleAtMs: Long? = null

    // Current steady candidate run, proven only by distinct samples.
    private var candidateStartMs: Long? = null
    private var candidateMinPct: Int? = null
    private var candidateMaxPct: Int? = null
    /** Lowest level held by two samples in a row: one low reading must not lower an idle already learned. */
    private var candidateIdlePct: Int? = null
    private var candidateCompleted = false

    /** Real OBD values only. [throttleAtMs] is when the throttle value was read. */
    fun update(throttlePct: Int?, throttleAtMs: Long?, rpm: Int?, speedKmh: Int?, nowMs: Long): ThrottleState {
        val eligibleForLearning = speedKmh == 0 && rpm != null && rpm >= 300 && rpm <= 1200
        if (!eligibleForLearning) resetCandidate()
        processThrottleSample(throttlePct, throttleAtMs, nowMs, eligibleForLearning)

        if (throttlePct == null || throttleAtMs == null) return ThrottleState.UNKNOWN
        val samplePct = lastSampleThrottlePct ?: return ThrottleState.UNKNOWN
        val sampleAtMs = lastSampleAtMs ?: return ThrottleState.UNKNOWN
        if (sampleAtMs > nowMs) return ThrottleState.UNKNOWN // a sample from the future
        if (nowMs - sampleAtMs > config.maxSampleAgeMs) return ThrottleState.UNKNOWN // stale
        val idle = learnedIdlePct ?: return ThrottleState.UNKNOWN
        return if (samplePct >= idle + config.pressedMarginPct) {
            ThrottleState.PRESSED
        } else {
            ThrottleState.RELEASED
        }
    }

    fun reset() {
        learnedIdlePct = null
        lastSampleThrottlePct = null
        lastSampleAtMs = null
        resetCandidate()
    }

    private fun resetCandidate() {
        candidateStartMs = null
        candidateMinPct = null
        candidateMaxPct = null
        candidateIdlePct = null
        candidateCompleted = false
    }

    private fun startCandidate(atMs: Long, valuePct: Int) {
        candidateStartMs = atMs
        candidateMinPct = valuePct
        candidateMaxPct = valuePct
        candidateIdlePct = null
        candidateCompleted = false
    }

    /**
     * Records the sample and feeds idle learning. A sample counts once,
     * when its sample time is new: the same sample passed in again, however
     * much later, proves no steadiness. Learning only runs while standing
     * still at idling revs, with samples that are present, in range, not
     * from the future, and not going backwards in time.
     */
    private fun processThrottleSample(valuePct: Int?, atMs: Long?, nowMs: Long, eligible: Boolean) {
        if (atMs == null) {
            resetCandidate()
            return
        }
        // An expired value says nothing about the present, also when it is the one already seen.
        if (nowMs - atMs > config.maxSampleAgeMs) resetCandidate()
        val seenMs = lastSampleAtMs
        if (seenMs == atMs) return // same sample again: no new evidence
        val backwards = seenMs != null && atMs < seenMs
        val previousPct = lastSampleThrottlePct
        lastSampleAtMs = atMs
        // A sample older than one already seen must not replace it: unknown until the next.
        lastSampleThrottlePct = if (!backwards && valuePct != null && valuePct in 0..100) valuePct else null
        if (backwards || atMs > nowMs || nowMs - atMs > config.maxSampleAgeMs) {
            resetCandidate()
            return
        }
        if (!eligible || valuePct == null || valuePct !in 0..100) {
            resetCandidate()
            return
        }
        val startMs = candidateStartMs
        if (startMs == null) {
            startCandidate(atMs, valuePct)
            return
        }
        val newMin = minOf(candidateMinPct!!, valuePct)
        val newMax = maxOf(candidateMaxPct!!, valuePct)
        if (newMax - newMin > STEADY_BAND_PCT) {
            startCandidate(atMs, valuePct) // the foot moved: a new steady run starts here
            return
        }
        candidateMinPct = newMin
        candidateMaxPct = newMax
        val held = maxOf(valuePct, previousPct ?: valuePct)
        val idle = minOf(candidateIdlePct ?: held, held)
        candidateIdlePct = idle
        if (!candidateCompleted && atMs - startMs >= config.idleLearnMs) {
            candidateCompleted = true
            learnedIdlePct = when {
                learnedIdlePct == null -> newMin
                idle < learnedIdlePct!! -> idle
                else -> minOf(idle, learnedIdlePct!! + MAX_RISE_PER_RUN_PCT)
            }
        } else if (candidateCompleted) {
            val learned = learnedIdlePct
            if (learned != null && idle < learned) learnedIdlePct = idle
        }
    }
}

/** True only when a warning is already active, the vehicle is closing in, and the throttle is still pressed. */
fun shouldStrengthen(warningActive: Boolean, ttcSeconds: Float?, throttle: ThrottleState): Boolean =
    warningActive && throttle == ThrottleState.PRESSED &&
        ttcSeconds != null && ttcSeconds > 0f && ttcSeconds < Float.POSITIVE_INFINITY
