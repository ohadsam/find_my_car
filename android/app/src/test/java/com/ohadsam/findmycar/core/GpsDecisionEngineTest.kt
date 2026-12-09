package com.ohadsam.findmycar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JUnit — no Robolectric needed, GpsDecisionEngine has zero Android
 * framework dependency. Each test mirrors one branch of js/app.js's
 * #checkGpsSpeed/#checkGpsDistance/#suggestGpsEnd; keep these in sync with
 * that file if its decision logic ever changes.
 */
class GpsDecisionEngineTest {
    private val threshold = 7.0     // m/s ≈ 25 km/h, matches CFG.gpsSpeedThreshold
    private val duration = 120_000L // ms accumulated, matches CFG.gpsSpeedDuration
    private val sampleCap = 15_000L // matches CFG.gpsSpeedSampleCapMs
    private val evidence = 10_000L  // matches CFG.gpsVehicleEvidenceMs
    private val distanceThreshold = 300.0 // meters, matches CFG.gpsDistanceThreshold
    private val minInterval = 5000L // matches CFG.gpsDerivedSpeedMinIntervalMs

    private fun effective(reported: Double?, moved: Double?, elapsed: Long?) =
        GpsDecisionEngine.effectiveSpeed(reported, moved, elapsed, minInterval)

    private val evidenceTtl = 600_000L  // matches CFG.gpsEvidenceTtlMs

    private fun speed(
        state: GpsDecisionState,
        speed: Double?,
        now: Long,
        hasCurrentParking: Boolean = true,
        gpsAutoEndEnabled: Boolean = true,
    ) = GpsDecisionEngine.checkSpeed(
        state, hasCurrentParking, gpsAutoEndEnabled,
        speed, threshold, duration, sampleCap, evidenceTtl, now,
    )

    private fun distance(
        state: GpsDecisionState,
        distanceMeters: Double,
        hasCurrentParking: Boolean = true,
        gpsAutoEndEnabled: Boolean = true,
    ) = GpsDecisionEngine.checkDistance(
        state, hasCurrentParking, gpsAutoEndEnabled,
        distanceMeters, distanceThreshold, evidence,
    )

    // ── effectiveSpeed ───────────────────────────────────────────

    @Test
    fun `reported speed is preferred when the platform supplies one`() {
        assertEquals(18.0, effective(18.0, 1.0, 1000L)!!, 0.0001)
    }

    @Test
    fun `speed is derived from distance over time when the platform reports none`() {
        // 300m in 20s = 15 m/s — this is the whole point: plenty of real
        // devices never populate coords.speed / Location.hasSpeed().
        assertEquals(15.0, effective(null, 300.0, 20_000L)!!, 0.0001)
    }

    @Test
    fun `zero reported speed still falls back to derivation`() {
        // Some devices report a hard 0.0 rather than "unknown".
        assertEquals(10.0, effective(0.0, 100.0, 10_000L)!!, 0.0001)
    }

    @Test
    fun `NaN reported speed falls back to derivation`() {
        assertEquals(5.0, effective(Double.NaN, 50.0, 10_000L)!!, 0.0001)
    }

    @Test
    fun `no previous fix means speed is genuinely unknown`() {
        assertNull(effective(null, null, null))
        assertNull(effective(null, 100.0, null))
        assertNull(effective(null, null, 10_000L))
    }

    @Test
    fun `non-positive or NaN interval cannot derive a speed`() {
        assertNull(effective(null, 100.0, 0L))
        assertNull(effective(null, 100.0, -5L))
        assertNull(effective(null, Double.NaN, 10_000L))
        assertNull(effective(null, -1.0, 10_000L))
    }

    @Test
    fun `too short an interval is unknown rather than jitter-derived speed`() {
        // 20m of GPS jitter one second apart would read as 20 m/s — past the
        // vehicle threshold — if this guard weren't here.
        assertNull(effective(null, 20.0, 1000L))
        assertNull(effective(null, 20.0, minInterval - 1))
        assertEquals(4.0, effective(null, 20.0, minInterval)!!, 0.0001)
    }

    @Test
    fun `a short interval never suppresses a speed the platform itself reported`() {
        assertEquals(20.0, effective(20.0, 20.0, 1000L)!!, 0.0001)
    }

    // ── checkSpeed ───────────────────────────────────────────────

    @Test
    fun `no current parking produces no decision and leaves state untouched`() {
        val state = GpsDecisionState(speedAccumMs = 111L)
        val (newState, decision) = speed(state, 20.0, now = 1000L, hasCurrentParking = false)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `setting disabled produces no decision and leaves state untouched`() {
        val state = GpsDecisionState()
        val (newState, decision) = speed(state, 20.0, now = 1000L, gpsAutoEndEnabled = false)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `already suggested this session produces no decision`() {
        val state = GpsDecisionState(endSuggested = true)
        val (newState, decision) = speed(state, 20.0, now = 1000L)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `first sample of the session accumulates nothing but records the clock`() {
        val (newState, decision) = speed(GpsDecisionState(), 20.0, now = 1000L)
        assertEquals(0L, newState.speedAccumMs)
        assertEquals(1000L, newState.lastSampleAt)
        assertNull(decision)
    }

    @Test
    fun `walking speed never accumulates any vehicle evidence`() {
        // ~1.4 m/s over ten minutes of walking — the real-world false positive.
        var state = GpsDecisionState()
        var now = 0L
        repeat(120) {
            val (next, decision) = speed(state, 1.4, now)
            assertNull(decision)
            state = next
            now += 5000L
        }
        assertEquals(0L, state.speedAccumMs)
    }

    @Test
    fun `ordinary city-traffic speed counts as a vehicle`() {
        // THE regression test for v1.42.0. The threshold was briefly set at
        // 13.9 m/s (50 km/h), which a real logged drive never sustained in
        // traffic: a full kilometre was covered with vehEvid stuck at 0s, so
        // the distance trigger stayed disarmed for the whole departure. 8 m/s
        // is ~29 km/h — unremarkable city driving, and it must accumulate.
        val (s1, _) = speed(GpsDecisionState(), 8.0, now = 0L)
        val (s2, _) = speed(s1, 8.0, now = 6000L)
        assertEquals(6000L, s2.speedAccumMs)
        val (s3, _) = speed(s2, 8.0, now = 12_000L)
        assertEquals(GpsDecision.SuggestEnd, distance(s3, 500.0).second)
    }

    @Test
    fun `running is still below the threshold`() {
        // 5 m/s is a fast run (18 km/h) — the bar has to clear walking and
        // running, and nothing more.
        var state = GpsDecisionState()
        var now = 0L
        repeat(40) {
            val (next, decision) = speed(state, 5.0, now)
            assertNull(decision)
            state = next
            now += 5000L
        }
        assertEquals(0L, state.speedAccumMs)
        assertNull(distance(state, 500.0).second)
    }

    @Test
    fun `sustained driving accumulates the interval between samples`() {
        var state = GpsDecisionState()
        val (s1, _) = speed(state, 20.0, now = 0L)
        val (s2, d2) = speed(s1, 20.0, now = 5000L)
        assertEquals(5000L, s2.speedAccumMs)
        assertNull(d2)
        val (s3, d3) = speed(s2, 20.0, now = 10_000L)
        assertEquals(10_000L, s3.speedAccumMs)
        assertNull(d3)
        state = s3
        assertEquals(10_000L, state.lastSampleAt)
    }

    @Test
    fun `a below-threshold sample does not reset accumulated evidence`() {
        // A red light must not undo the driving that preceded it — this is
        // exactly why the state is accumulated rather than "sustained since".
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, _) = speed(s1, 20.0, now = 6000L)
        assertEquals(6000L, s2.speedAccumMs)
        val (s3, decision) = speed(s2, 0.5, now = 12_000L)
        assertEquals(6000L, s3.speedAccumMs)
        assertEquals(12_000L, s3.lastSampleAt)
        assertNull(decision)
    }

    @Test
    fun `an unknown speed sample is ignored entirely, clock included`() {
        // Unknown is not evidence of being stationary either — and advancing
        // the sample clock here would shrink the interval credited to the next
        // known reading, which is derived over the time since the last KNOWN
        // one, not since the last fix of any kind.
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, _) = speed(s1, 20.0, now = 6000L)
        assertEquals(6000L, s2.speedAccumMs)
        val (s3, _) = speed(s2, null, now = 9000L)
        assertEquals(s2, s3)
        val (s4, _) = speed(s3, Double.NaN, now = 12_000L)
        assertEquals(s2, s4)
        // The next known sample is credited the full interval since s2.
        val (s5, _) = speed(s4, 20.0, now = 13_000L)
        assertEquals(13_000L, s5.speedAccumMs)
    }

    @Test
    fun `a long gap between two fast samples is not continuity and credits nothing`() {
        // A long gap with no fixes (app suspended while parked) followed by one
        // fast sample must not dump the whole gap into the accumulator — and
        // since v1.59.0 it must not even credit the cap: two unrelated moments
        // a minute apart are not one drive. Kept under evidenceTtl so this
        // isolates the continuity rule from the expiry rule.
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, decision) = speed(s1, 20.0, now = 60_000L)
        assertEquals(0L, s2.speedAccumMs)
        assertNull(decision)
    }

    @Test
    fun `a lone spike after below-threshold samples credits no evidence`() {
        // THE regression test for v1.59.0. A phone at home: slow samples, then
        // ONE noisy fix whose speed reads far above the vehicle threshold. It
        // used to be credited the whole interval since the previous sample
        // (up to the cap, 15s) — more than the 10s the distance trigger needs
        // — and with a car parked ~250m away, one position jump later fired
        // "your car seems to be driving" while the user sat in the living room.
        val (s1, _) = speed(GpsDecisionState(), 0.3, now = 0L)
        val (s2, _) = speed(s1, 0.4, now = 10_000L)
        val (s3, decision) = speed(s2, 15.0, now = 22_000L)
        assertEquals(0L, s3.speedAccumMs)
        assertNull(decision)
        assertNull(distance(s3, 500.0).second)
    }

    @Test
    fun `two isolated spikes with slow samples between them still credit nothing`() {
        var state = GpsDecisionState()
        var now = 0L
        repeat(6) {
            state = speed(state, 0.2, now).first; now += 5000L
            state = speed(state, 14.0, now).first; now += 5000L
        }
        assertEquals(0L, state.speedAccumMs)
    }

    @Test
    fun `the very next fast sample after a spike is what starts real accumulation`() {
        val (s1, _) = speed(GpsDecisionState(), 0.3, now = 0L)
        val (s2, _) = speed(s1, 12.0, now = 5000L)   // first fast sample: credits 0
        val (s3, _) = speed(s2, 12.0, now = 10_000L) // continuity: credits 5s
        assertEquals(5000L, s3.speedAccumMs)
    }

    // ── evidence expiry ────────────────────────────────

    @Test
    fun `evidence expires after the TTL with no further above-threshold sample`() {
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, _) = speed(s1, 20.0, now = 12_000L)
        assertEquals(12_000L, s2.speedAccumMs)

        // Much later, a walking sample: the ride has gone stale.
        val (s3, decision) = speed(s2, 1.4, now = 12_000L + evidenceTtl)
        assertEquals(0L, s3.speedAccumMs)
        assertNull(s3.lastAboveThresholdAt)
        assertNull(decision)
    }

    @Test
    fun `expired evidence disarms the distance trigger for a later walk`() {
        // THE regression test for the v1.41.0 half of the fix: a ride earlier
        // in the parking session must not leave 300m-on-foot armed forever.
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, _) = speed(s1, 20.0, now = 12_000L)
        assertEquals(GpsDecision.SuggestEnd, distance(s2, 500.0).second) // armed right now

        val (s3, _) = speed(s2, 1.4, now = 12_000L + evidenceTtl)
        val (_, decision) = distance(s3, 500.0)
        assertNull(decision)
    }

    @Test
    fun `an unknown-speed sample still expires stale evidence`() {
        // Expiry is a function of elapsed time, not of whether this particular
        // fix happened to carry a usable speed.
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, _) = speed(s1, 20.0, now = 12_000L)
        val (s3, _) = speed(s2, null, now = 12_000L + evidenceTtl)
        assertEquals(0L, s3.speedAccumMs)
    }

    @Test
    fun `a drive longer than the TTL never expires its own evidence`() {
        // Each sample is well inside the TTL, so a drive whose TOTAL span far
        // exceeds it still never self-expires — expiry measures the gap since
        // the last above-threshold sample, not how long the drive has run.
        var state = GpsDecisionState()
        var now = 0L
        var decision: GpsDecision? = null
        repeat(100) {
            val (next, d) = speed(state, 20.0, now)
            state = next
            if (d != null && decision == null) decision = d
            now += 10_000L
        }
        assertTrue(now > evidenceTtl) // the drive outlasted the TTL
        assertEquals(GpsDecision.SuggestEnd, decision)
    }

    @Test
    fun `evidence surviving a stop shorter than the TTL keeps the trigger armed`() {
        val (s1, _) = speed(GpsDecisionState(), 20.0, now = 0L)
        val (s2, _) = speed(s1, 20.0, now = 12_000L)
        // Stationary in traffic for half the TTL, then still armed.
        val (s3, _) = speed(s2, 0.0, now = 12_000L + evidenceTtl / 2)
        assertEquals(12_000L, s3.speedAccumMs)
        assertEquals(GpsDecision.SuggestEnd, distance(s3, 500.0).second)
    }

    // ── checkDistance ────────────────────────────────────────────

    @Test
    fun `distance below threshold produces no decision`() {
        val state = GpsDecisionState(speedAccumMs = duration)
        val (newState, decision) = distance(state, 100.0)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `walking past the distance threshold no longer suggests end`() {
        // THE regression test for v1.40.0: distance says how far, never how.
        // Without corroborating vehicle-speed evidence, 300m on foot is just
        // a walk — which is exactly what used to fire this suggestion.
        val state = GpsDecisionState(speedAccumMs = 0L)
        val (newState, decision) = distance(state, 500.0)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `partial vehicle evidence is still not enough for the distance trigger`() {
        val state = GpsDecisionState(speedAccumMs = evidence - 1, bestRunMs = evidence - 1)
        val (_, decision) = distance(state, 500.0)
        assertNull(decision)
    }

    @Test
    fun `distance past the threshold with vehicle evidence suggests end`() {
        // A real drive: the distance trigger still fires long before the
        // speed trigger's full accumulated duration is reached.
        val state = GpsDecisionState(speedAccumMs = evidence, bestRunMs = evidence, lastSampleAt = 5000L)
        val (newState, decision) = distance(state, 300.0)
        assertEquals(GpsDecision.SuggestEnd, decision)
        assertTrue(newState.endSuggested)
        assertEquals(evidence, newState.speedAccumMs)
    }

    @Test
    fun `a single far fix is not a departure when confirmation is required`() {
        // v1.59.0: one position 300m+ away — a jump on a phone indoors — must
        // not fire; the next fix back near the car restarts the count.
        val armed = GpsDecisionState(speedAccumMs = evidence, bestRunMs = evidence)
        fun far(s: GpsDecisionState, m: Double) = GpsDecisionEngine.checkDistance(
            s, true, true, m, distanceThreshold, evidence, confirmationsRequired = 2,
        )
        val (s1, d1) = far(armed, 400.0)
        assertNull(d1)
        assertEquals(1, s1.farStreak)
        val (s2, d2) = far(s1, 150.0) // back near the car: streak restarts
        assertNull(d2)
        assertEquals(0, s2.farStreak)
        val (s3, d3) = far(s2, 420.0)
        assertNull(d3)
        val (_, d4) = far(s3, 450.0)  // second consecutive far fix: a real departure
        assertEquals(GpsDecision.SuggestEnd, d4)
    }

    @Test
    fun `without vehicle evidence far fixes do not even build a streak`() {
        val (s, d) = GpsDecisionEngine.checkDistance(
            GpsDecisionState(), true, true, 500.0, distanceThreshold, evidence, confirmationsRequired = 2,
        )
        assertNull(d)
        assertEquals(0, s.farStreak)
    }

    @Test
    fun `distance check ignores no current parking`() {
        val state = GpsDecisionState(speedAccumMs = duration)
        val (newState, decision) = distance(state, 500.0, hasCurrentParking = false)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `distance check ignores the setting being disabled`() {
        val state = GpsDecisionState(speedAccumMs = duration)
        val (newState, decision) = distance(state, 500.0, gpsAutoEndEnabled = false)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `distance check honors the already-suggested race guard`() {
        val state = GpsDecisionState(speedAccumMs = duration, endSuggested = true)
        val (newState, decision) = distance(state, 500.0)
        assertEquals(state, newState)
        assertNull(decision)
    }

    @Test
    fun `speed and distance both crossing on the same update only suggests once`() {
        // Mirrors the real caller: speed is checked first, its resulting state
        // (both the fresh evidence and endSuggested) is what checkDistance sees.
        val initial = GpsDecisionState(speedAccumMs = duration - 5000L, lastSampleAt = 0L, lastSampleAbove = true)
        val (afterSpeed, speedDecision) = speed(initial, 20.0, now = 6000L)
        assertEquals(GpsDecision.SuggestEnd, speedDecision)

        val (afterDistance, distanceDecision) = distance(afterSpeed, 500.0)
        assertNull(distanceDecision)
        assertEquals(afterSpeed, afterDistance)
    }

    // ── corroboratedSpeed (v1.60.0) ──────────────────────────────

    private fun corroborated(reported: Double?, moved: Double?, beyond: Double?, elapsed: Long?) =
        GpsDecisionEngine.corroboratedSpeed(reported, moved, beyond, elapsed, minInterval, 0.6)

    @Test
    fun `a reported speed backed by real movement is believed`() {
        // 12 m/s over 6s = 72m expected; 70m measured.
        assertEquals(12.0, corroborated(12.0, 70.0, 70.0, 6000L)!!, 0.0001)
    }

    @Test
    fun `a reported vehicle speed on a phone that did not move is thrown away`() {
        // The receiver claims 14 m/s, the position moved 8m in 6s: standing still.
        assertNull(corroborated(14.0, 8.0, null, 6000L))
    }

    @Test
    fun `a reported speed cannot be checked over a short interval, so it is unknown`() {
        assertNull(corroborated(14.0, 50.0, 50.0, 3000L))
        assertNull(corroborated(14.0, 50.0, 50.0, null))
    }

    @Test
    fun `a real slow drive is not disarmed - modest shortfall still passes`() {
        // 8 m/s over 6s = 48m expected; a curved path measures 36m (75%).
        assertEquals(8.0, corroborated(8.0, 36.0, null, 6000L)!!, 0.0001)
    }

    @Test
    fun `without a reported speed only movement beyond the error circles counts`() {
        assertEquals(10.0, corroborated(null, 60.0, 60.0, 6000L)!!, 0.0001)
        assertNull(corroborated(null, 60.0, null, 6000L))
        assertNull(corroborated(0.0, 60.0, null, 6000L))
    }

    @Test
    fun `a stationary phone with two spurious fast readings builds no evidence`() {
        // The v1.60.0 scenario end to end: every reading is contradicted, so the
        // speed check never sees a known speed and the accumulator stays empty.
        var state = GpsDecisionState()
        var now = 0L
        repeat(6) {
            now += 6000L
            val v = corroborated(15.0, 5.0, null, 6000L)
            val (next, decision) = speed(state, v, now)
            state = next
            assertNull(decision)
        }
        assertEquals(0L, state.speedAccumMs)
    }

    // ── v1.61.0: evidence is one unbroken run; impossible speeds are glitches ──

    @Test
    fun `two separate blips never add up to distance evidence`() {
        var state = GpsDecisionState()
        var now = 0L
        // blip 1: two fast samples (credits 6s), then a slow one breaks the run
        for (v in listOf(12.0, 12.0, 1.0)) { now += 6000L; state = speed(state, v, now).first }
        // blip 2: the same again
        for (v in listOf(12.0, 12.0, 1.0)) { now += 6000L; state = speed(state, v, now).first }
        assertEquals(true, state.speedAccumMs >= 12_000L)
        assertEquals(6000L, state.bestRunMs)
        val (_, decision) = distance(state, 500.0)
        assertNull(decision)
    }

    @Test
    fun `an unbroken run arms the distance trigger`() {
        var state = GpsDecisionState()
        var now = 0L
        repeat(4) { now += 5000L; state = speed(state, 12.0, now).first }
        assertEquals(true, state.bestRunMs >= evidence)
        assertEquals(GpsDecision.SuggestEnd, distance(state, 500.0).second)
    }

    @Test
    fun `a position jump implying an impossible speed is ignored`() {
        // 2000m beyond the error circles in 6s = 333 m/s
        assertNull(corroborated(null, 2000.0, 2000.0, 6000L))
        assertNull(corroborated(150.0, 2000.0, null, 6000L))
    }
}
