package dev.fieldlab.probe

import dev.fieldlab.probe.capture.AudioSummaryEngine
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.LuxTracker
import dev.fieldlab.probe.capture.MonotonicClock
import dev.fieldlab.probe.evidence.ComparisonOutcome
import dev.fieldlab.probe.evidence.DiaryRatingEntry
import dev.fieldlab.probe.evidence.EvidenceAssembler
import dev.fieldlab.probe.evidence.EvidenceContext
import dev.fieldlab.probe.evidence.LinkComparison
import dev.fieldlab.probe.evidence.MotionScreenResult
import dev.fieldlab.probe.evidence.NextPoint
import dev.fieldlab.probe.evidence.OpticalEvidenceSummary
import dev.fieldlab.probe.evidence.PointSurveyStatus
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.ReferenceStatus
import dev.fieldlab.probe.evidence.ReferenceTrajectory
import dev.fieldlab.probe.evidence.Rules
import dev.fieldlab.probe.evidence.StillnessStatus
import dev.fieldlab.probe.evidence.WifiLegRole
import dev.fieldlab.probe.evidence.WifiLegSession
import dev.fieldlab.probe.evidence.WifiLegStatus
import dev.fieldlab.probe.evidence.WifiObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive JVM tests for W10 (passive Wi-Fi), W11 (lux & context), and W14 (EvidenceAssembler & NextPoint).
 * Covers F11, F13, G10, G11, and G14.
 */
class W10W11W14WifiContextRulesTest {

    private class FakeClock(var nowNs: Long) : MonotonicClock {
        override fun elapsedRealtimeNanos(): Long = nowNs
    }

    private fun wifiObs(
        receiptNs: Long,
        rssi: Int? = -55,
        rx: Int? = 400,
        tx: Int? = 300,
        freq: Int? = 5180,
        ageKnown: Boolean = true,
        ageMs: Long? = 200L,
        key: String? = "ap-a",
        vpnOnly: Boolean = false,
        multiLink: Boolean = false,
        observationKey: String? = null
    ) = WifiObservation(
        receiptElapsedNs = receiptNs,
        measurementAgeKnown = ageKnown,
        measurementAgeMs = if (ageKnown) ageMs else null,
        rssiDbm = rssi,
        freqMhz = freq,
        rxMbps = rx,
        txMbps = tx,
        linkKeyHashInMemory = key,
        isVpnOnly = vpnOnly,
        multiLinkAmbiguous = multiLink,
        observationKey = observationKey
    )

    private fun sec(s: Long): Long = s * 1_000_000_000L

    private fun comparisonOutcome(
        rawDelta: Double? = 3.4,
        changeIndex: Double? = 8.5,
        matched: Boolean = true,
        descriptiveOnly: Boolean = false,
        refStatus: ReferenceStatus = ReferenceStatus.STABLE,
        refStable: Boolean? = true,
        baselineIds: List<String> = listOf("b1", "b2", "b3"),
        refIds: List<String> = listOf("r1", "r2")
    ): ComparisonOutcome {
        val ref = ReferenceTrajectory(
            startValue = 40.0,
            midValue = 40.1,
            endValue = if (refStatus == ReferenceStatus.MOVED) 43.0 else 40.2,
            returnDelta = if (refStatus == ReferenceStatus.MOVED) 3.0 else 0.2,
            midExcursion = if (refStatus == ReferenceStatus.INCONSISTENT) 3.5 else 0.1,
            spread = 0.2,
            count = 2,
            stable = refStable,
            status = refStatus,
            scopeUsed = ReferenceScope.AS_OF_CUTOFF,
            referenceReadingIds = refIds,
            note = "test ref"
        )
        return ComparisonOutcome(
            matched = matched,
            mismatchReasons = emptyList(),
            unit = "uT",
            currentValue = 44.6,
            baselineMedian = 41.2,
            matchedBaselineIds = baselineIds,
            matchedBaselineCount = baselineIds.size,
            rawDelta = rawDelta,
            mad = 0.2,
            robustScale = 0.4,
            changeIndex = changeIndex,
            scaleRevision = "test-v1",
            indexWithheldReason = if (changeIndex == null) "repeatability_floor_unknown" else null,
            alertsEnabled = false,
            reference = ref,
            attributionNote = "test",
            descriptiveOnly = descriptiveOnly
        )
    }

    private fun motionResult(
        validated: Boolean = true,
        status: StillnessStatus = StillnessStatus.STATIONARY_CANDIDATE
    ) = MotionScreenResult(
        policyRevision = "test-motion-1",
        policyValidated = validated,
        overallStatus = status,
        windows = emptyList(),
        rejectedWindowCount = if (status == StillnessStatus.HANDLING_DETECTED) 1 else 0,
        vibrationMedianRmsMs2 = 0.01,
        reasons = emptyList()
    )

    // --- W10 / F13 / G10: Passive Wi-Fi ---

    @Test
    fun newestReceiptAgeUsesLargestTimestampNotOldest() {
        val nowNs = sec(10)
        val leg = LinkComparison.summarizeLeg(
            "ref",
            listOf(
                wifiObs(receiptNs = sec(3), ageMs = 100L),
                wifiObs(receiptNs = sec(9), ageMs = 100L)
            ),
            nowElapsedNs = nowNs
        )
        // Must be 10s - 9s = 1000 ms, NOT 10s - 3s = 7000 ms!
        assertEquals(1_000L, leg.newestReceiptAgeMs)
    }

    @Test
    fun backwardsClockWithholdsNewestAgeAndTrend() {
        val leg = LinkComparison.summarizeLeg(
            "ref",
            listOf(
                wifiObs(receiptNs = sec(12), ageMs = 100L),
                wifiObs(receiptNs = sec(11), ageMs = 100L),
                wifiObs(receiptNs = sec(10), ageMs = 100L)
            ),
            nowElapsedNs = sec(9)
        )
        assertNull(leg.newestReceiptAgeMs)
        assertEquals(WifiLegStatus.FRESHNESS_UNVERIFIED, leg.status)
        assertEquals("clock_backwards_receipt_in_future", leg.reason)
        assertEquals(0, leg.freshCount)
    }

    @Test
    fun adjustedMeasurementAgeAddsElapsedSinceReceipt() {
        val obsFresh = wifiObs(receiptNs = sec(9), ageMs = 4000L)
        val obsStale = wifiObs(receiptNs = sec(9), ageMs = 4001L)
        assertEquals(5000L, LinkComparison.adjustedMeasurementAgeMs(obsFresh, sec(10)))
        assertEquals(5001L, LinkComparison.adjustedMeasurementAgeMs(obsStale, sec(10)))
        assertNull(LinkComparison.adjustedMeasurementAgeMs(obsFresh, sec(8)))
        assertNull(LinkComparison.adjustedMeasurementAgeMs(wifiObs(sec(9), ageKnown = false), sec(10)))

        // Receipt at 4s with ageAtReceipt=500ms evaluated at 10s => 6500ms stale!
        val staleLeg = LinkComparison.summarizeLeg(
            "ref",
            listOf(
                wifiObs(receiptNs = sec(4), ageMs = 500L),
                wifiObs(receiptNs = sec(4) + 10_000_000L, ageMs = 500L),
                wifiObs(receiptNs = sec(4) + 20_000_000L, ageMs = 500L)
            ),
            nowElapsedNs = sec(10)
        )
        assertEquals(WifiLegStatus.FRESHNESS_UNVERIFIED, staleLeg.status)
        assertEquals("measurements_stale_over_5000ms", staleLeg.reason)
        assertEquals(0, staleLeg.freshCount)
    }

    @Test
    fun duplicateCallbacksDoNotCountTowardThreeFreshObservations() {
        val nowNs = sec(10)
        val sameTs = LinkComparison.summarizeLeg(
            "ref",
            listOf(
                wifiObs(receiptNs = sec(9), ageMs = 200L),
                wifiObs(receiptNs = sec(9), ageMs = 200L),
                wifiObs(receiptNs = sec(9), ageMs = 200L)
            ),
            nowElapsedNs = nowNs
        )
        assertEquals(1, sameTs.count)
        assertEquals(1, sameTs.freshCount)
        assertEquals(2, sameTs.duplicateDroppedCount)
        assertEquals(WifiLegStatus.INSUFFICIENT_OBSERVATIONS, sameTs.status)

        val sameKey = LinkComparison.summarizeLeg(
            "ref",
            listOf(
                wifiObs(receiptNs = sec(9), ageMs = 200L, observationKey = "evt-1"),
                wifiObs(receiptNs = sec(9) + 100_000_000L, ageMs = 300L, observationKey = "evt-1"),
                wifiObs(receiptNs = sec(9) + 200_000_000L, ageMs = 400L, observationKey = "evt-1")
            ),
            nowElapsedNs = nowNs
        )
        assertEquals(1, sameKey.freshCount)
        assertEquals(2, sameKey.duplicateDroppedCount)
        assertEquals(WifiLegStatus.INSUFFICIENT_OBSERVATIONS, sameKey.status)
    }

    @Test
    fun requiresThreeFreshObservationsPerRequiredField() {
        val nowNs = sec(10)
        val missingRx = LinkComparison.summarizeLeg(
            "ref",
            listOf(
                wifiObs(receiptNs = sec(9), rssi = -53, rx = 400, ageMs = 200L),
                wifiObs(receiptNs = sec(9) + 100_000_000L, rssi = -54, rx = 390, ageMs = 200L),
                wifiObs(receiptNs = sec(9) + 200_000_000L, rssi = -55, rx = null, ageMs = 200L)
            ),
            nowElapsedNs = nowNs
        )
        assertEquals(3, missingRx.freshCount)
        assertEquals(3, missingRx.freshRssiCount)
        assertEquals(2, missingRx.freshRxCount)
        assertEquals(WifiLegStatus.INSUFFICIENT_OBSERVATIONS, missingRx.status)
    }

    @Test
    fun wifiLegSessionLifecycleStaleReturnLossSwitchVpnAndRestart() {
        // Happy 3-leg session with matching band, link, and traffic.
        val s = WifiLegSession()
        s.startLeg(WifiLegRole.REFERENCE, sec(1), trafficContext = "idle")
        s.recordObservation(wifiObs(sec(1), rssi = -53, rx = 400, freq = 5180, ageMs = 100L, key = "ap1"))
        s.recordObservation(wifiObs(sec(2), rssi = -53, rx = 400, freq = 5180, ageMs = 100L, key = "ap1"))
        s.recordObservation(wifiObs(sec(3), rssi = -53, rx = 400, freq = 5180, ageMs = 100L, key = "ap1"))
        s.endLeg(sec(3))

        s.startLeg(WifiLegRole.CANDIDATE, sec(4), trafficContext = "idle")
        s.recordObservation(wifiObs(sec(4), rssi = -70, rx = 120, freq = 5180, ageMs = 100L, key = "ap1"))
        s.recordObservation(wifiObs(sec(4) + 200_000_000L, rssi = -70, rx = 120, freq = 5180, ageMs = 100L, key = "ap1"))
        s.recordObservation(wifiObs(sec(4) + 400_000_000L, rssi = -70, rx = 120, freq = 5180, ageMs = 100L, key = "ap1"))
        s.endLeg(sec(5))

        s.startLeg(WifiLegRole.RETURN, sec(5), trafficContext = "idle")
        s.recordObservation(wifiObs(sec(5), rssi = -54, rx = 390, freq = 5180, ageMs = 100L, key = "ap1"))
        s.recordObservation(wifiObs(sec(5) + 200_000_000L, rssi = -54, rx = 390, freq = 5180, ageMs = 100L, key = "ap1"))
        s.recordObservation(wifiObs(sec(5) + 400_000_000L, rssi = -54, rx = 390, freq = 5180, ageMs = 100L, key = "ap1"))
        s.endLeg(sec(6))

        val ok = s.evaluate(nowElapsedNs = sec(6))
        assertTrue(ok.threeLegComplete)
        assertTrue(ok.trafficMatched)
        assertNull(ok.incompleteReason)
        assertNotNull(ok.comparison)
        assertEquals(-17.0, ok.comparison!!.rssiDeltaDb!!, 1e-9)
        assertEquals(-1.0, ok.comparison!!.referenceReturnDeltaDb!!, 1e-9)
        assertTrue(ok.comparison!!.alternatives.contains("body_obstruction"))

        // Missing return precludes 3-leg completion.
        val missingRet = WifiLegSession()
        missingRet.startLeg(WifiLegRole.REFERENCE, sec(1), "idle")
        listOf(1L, 2L, 3L).forEach { missingRet.recordObservation(wifiObs(sec(it), ageMs = 100L, key = "ap1")) }
        missingRet.endLeg(sec(3))
        missingRet.startLeg(WifiLegRole.CANDIDATE, sec(4), "idle")
        listOf(4L, 5L, 6L).forEach { missingRet.recordObservation(wifiObs(sec(it), ageMs = 100L, key = "ap1")) }
        missingRet.endLeg(sec(6))
        val missRes = missingRet.evaluate(sec(6))
        assertFalse(missRes.threeLegComplete)
        assertEquals("missing_return_leg", missRes.incompleteReason)

        // Stale return precludes 3-leg completion even when reference and candidate were fresh at capture.
        val staleRet = WifiLegSession()
        staleRet.startLeg(WifiLegRole.REFERENCE, sec(10), "idle")
        listOf(10L, 11L, 12L).forEach { staleRet.recordObservation(wifiObs(sec(it), ageMs = 100L, key = "ap1")) }
        staleRet.endLeg(sec(12))
        staleRet.startLeg(WifiLegRole.CANDIDATE, sec(13), "idle")
        listOf(13L, 14L, 15L).forEach { staleRet.recordObservation(wifiObs(sec(it), ageMs = 100L, key = "ap1")) }
        staleRet.endLeg(sec(15))
        staleRet.startLeg(WifiLegRole.RETURN, sec(16), "idle")
        listOf(16L, 17L, 18L).forEach { staleRet.recordObservation(wifiObs(sec(it), ageMs = 4500L, key = "ap1")) }
        staleRet.endLeg(sec(19))
        // Evaluated at 20s: return obs at 16-18s with age 4.5s are now 6.5s-8.5s old!
        val staleRes = staleRet.evaluate(sec(20))
        assertFalse(staleRes.threeLegComplete)
        assertTrue(staleRes.incompleteReason!!.startsWith("return_leg_not_comparable:"))

        // Link switch / loss / VPN / restart clear ephemeral association state.
        val switched = WifiLegSession()
        switched.startLeg(WifiLegRole.REFERENCE, sec(1), "idle")
        switched.recordObservation(wifiObs(sec(1), key = "ap1"))
        assertEquals("ap1", switched.ephemeralAssociationKey)
        switched.recordObservation(wifiObs(sec(2), key = "ap2"))
        assertNull(switched.ephemeralAssociationKey)
        assertEquals("link_switched", switched.lastStopReason)

        val vpn = WifiLegSession()
        vpn.startLeg(WifiLegRole.REFERENCE, sec(1), "idle")
        vpn.recordObservation(wifiObs(sec(1), key = "ap1"))
        vpn.recordObservation(wifiObs(sec(2), vpnOnly = true, key = null))
        assertNull(vpn.ephemeralAssociationKey)
        assertEquals("vpn_only", vpn.lastStopReason)

        val lost = WifiLegSession()
        lost.startLeg(WifiLegRole.REFERENCE, sec(1), "idle")
        lost.recordObservation(wifiObs(sec(1), key = "ap1"))
        lost.onLinkLostOrReset("link_lost", sec(2))
        assertNull(lost.ephemeralAssociationKey)
        assertEquals("link_lost", lost.lastStopReason)

        val restarted = WifiLegSession()
        restarted.startLeg(WifiLegRole.REFERENCE, sec(1), "idle")
        restarted.recordObservation(wifiObs(sec(1), key = "ap1"))
        restarted.onRestart()
        assertNull(restarted.ephemeralAssociationKey)
        assertEquals("restarted", restarted.lastStopReason)
    }

    @Test
    fun compareLegsWithholdsOnCrossLegSwitchOrMissingBand() {
        val nowNs = sec(10)
        val ref = LinkComparison.summarizeLeg(
            "ref",
            listOf(wifiObs(sec(9), -53, 400, freq = 5180, key = "ap1"), wifiObs(sec(9) + 100_000_000L, -53, 400, freq = 5180, key = "ap1"), wifiObs(sec(9) + 200_000_000L, -53, 400, freq = 5180, key = "ap1")),
            nowNs
        )
        val candOtherAp = LinkComparison.summarizeLeg(
            "cand",
            listOf(wifiObs(sec(9), -70, 120, freq = 5180, key = "ap2"), wifiObs(sec(9) + 100_000_000L, -70, 120, freq = 5180, key = "ap2"), wifiObs(sec(9) + 200_000_000L, -70, 120, freq = 5180, key = "ap2")),
            nowNs
        )
        val resAp = LinkComparison.compareLegs(ref, candOtherAp)
        assertFalse(resAp.trendEligible)
        assertEquals("access_point_changed_between_legs", resAp.statusReason)

        val candNoBand = LinkComparison.summarizeLeg(
            "cand",
            listOf(wifiObs(sec(9), -70, 120, freq = null, key = "ap1"), wifiObs(sec(9) + 100_000_000L, -70, 120, freq = null, key = "ap1"), wifiObs(sec(9) + 200_000_000L, -70, 120, freq = null, key = "ap1")),
            nowNs
        )
        val resBand = LinkComparison.compareLegs(ref, candNoBand)
        assertFalse(resBand.trendEligible)
        assertEquals("band_unverified_between_legs", resBand.statusReason)
    }

    // --- W11 / F13 / G11: Lux & Context ---

    @Test
    fun luxQuietThirtySecondsAdvancesAgeWithoutIncrementingEventCountAndPreservesZero() {
        val clock = FakeClock(sec(100))
        val tracker = LuxTracker(clock, sensorAvailable = true, reportingMode = 1, maxRange = 40_000f, resolution = 0.5f)
        val gen1 = requireNotNull(tracker.start())
        // Re-entry while active does not register twice.
        assertNull(tracker.start())

        // Genuine 0.0f lux preserved!
        assertTrue(tracker.onSensorEvent(0.0f, eventTimeNs = sec(100), eventGeneration = gen1))
        assertEquals(0.0f, tracker.latest.lux!!, 0.0f)
        assertEquals(1L, tracker.eventCount)
        assertEquals(0L, tracker.latest.receiptAgeMs)
        assertEquals(0.5f, tracker.latest.resolution!!, 0.0f)
        assertFalse(tracker.latest.saturated)

        // Quiet 30 seconds advance displayed receiptAgeMs without incrementing eventCount.
        clock.nowNs = sec(130)
        val refreshed = tracker.refreshAge(clock.nowNs)
        assertEquals(30_000L, refreshed.receiptAgeMs)
        assertEquals(0.0f, refreshed.lux!!, 0.0f)
        assertEquals(1L, tracker.eventCount)
        assertEquals(1L, refreshed.eventCount)

        // Backwards clock sets receiptAgeMs = null without losing lux.
        val back = tracker.refreshAge(sec(90))
        assertNull(back.receiptAgeMs)
        assertEquals("clock_backwards", back.reason)
        assertEquals(0.0f, back.lux!!, 0.0f)

        // Saturation detected.
        assertTrue(tracker.onSensorEvent(40_000f, eventTimeNs = sec(130), eventGeneration = gen1))
        assertTrue(tracker.latest.saturated)
        assertEquals("sensor_saturated", tracker.latest.reason)
        assertEquals(2L, tracker.eventCount)

        // Stop invalidates generation so stale callback cannot publish.
        tracker.stop()
        assertFalse(tracker.onSensorEvent(250f, eventTimeNs = sec(135), eventGeneration = gen1))
        assertEquals(2L, tracker.eventCount)
        assertEquals(40_000f, tracker.latest.lux!!, 0.0f)

        // Re-entering starts cleanly once with a new generation.
        val gen2 = requireNotNull(tracker.start())
        assertTrue(gen2 > gen1)
        assertFalse(tracker.onSensorEvent(100f, eventTimeNs = sec(140), eventGeneration = gen1))
        assertTrue(tracker.onSensorEvent(100f, eventTimeNs = sec(140), eventGeneration = gen2))
        assertEquals(100f, tracker.latest.lux!!, 0.0f)
        assertEquals(3L, tracker.eventCount)
    }

    @Test
    fun audioRemainsDisabledByDefault() {
        assertFalse(AudioSummaryEngine.AUDIO_FEATURE_ENABLED_BY_DEFAULT)
    }

    // --- W14 / F11 / G14: EvidenceAssembler, Rules, Spoken Text & NextPoint ---

    @Test
    fun diaryPairsEnforceF11EqualUnpairedExplicitAndDeleted() {
        // Equal ratings 4 & 4 -> no C1
        val equalEntries = listOf(DiaryRatingEntry("d1", 4), DiaryRatingEntry("d2", 4))
        val equalFiltered = EvidenceAssembler.filterChangedDiaryPairs(listOf("d1" to "d2"), equalEntries)
        assertTrue(equalFiltered.isEmpty())
        val equalAssembled = EvidenceAssembler.assemble(changedDiaryPairs = equalFiltered)
        assertFalse(equalAssembled.cards.any { it.ruleId == "C1" })
        assertTrue(equalAssembled.cards.any { it.ruleId == "UNRESOLVED" })

        // Unrelated/unpaired 4 & 2 -> no C1
        val unpairedEntries = listOf(DiaryRatingEntry("d1", 4), DiaryRatingEntry("d2", 2))
        val unpairedFiltered = EvidenceAssembler.filterChangedDiaryPairs(emptyList(), unpairedEntries)
        assertTrue(unpairedFiltered.isEmpty())
        assertFalse(EvidenceAssembler.assemble(changedDiaryPairs = unpairedFiltered).cards.any { it.ruleId == "C1" })

        // Explicit pair 4 & 2 -> C1 with source IDs and spoken text
        val pairedFiltered = EvidenceAssembler.filterChangedDiaryPairs(listOf("d1" to "d2"), unpairedEntries)
        assertEquals(listOf("d1" to "d2"), pairedFiltered)
        val pairedAssembled = EvidenceAssembler.assemble(changedDiaryPairs = pairedFiltered)
        val c1 = pairedAssembled.cards.firstOrNull { it.ruleId == "C1" }
        assertNotNull(c1)
        assertEquals(listOf("d1", "d2"), c1!!.observationIds)
        assertTrue(c1.spokenText.contains("Rule C1"))
        assertTrue(pairedAssembled.dependencyIds.containsAll(listOf("d1", "d2")))

        // After delete of d2 -> pair dropped -> no C1
        val afterDelete = EvidenceAssembler.filterChangedDiaryPairs(listOf("d1" to "d2"), listOf(DiaryRatingEntry("d1", 4)))
        assertTrue(afterDelete.isEmpty())
        assertFalse(EvidenceAssembler.assemble(changedDiaryPairs = afterDelete).cards.any { it.ruleId == "C1" })
    }

    @Test
    fun evidenceAssemblerCoversEveryRulePositiveNegativeAndIncompatible() {
        // M1 positive
        val m1 = EvidenceAssembler.assemble(
            comparison = comparisonOutcome(rawDelta = 3.4, changeIndex = 8.5, refStatus = ReferenceStatus.STABLE, refStable = true),
            motion = motionResult(validated = true, status = StillnessStatus.STATIONARY_CANDIDATE),
            magneticObservationIds = listOf("mag1"),
            cutoffSeq = 42L
        )
        assertTrue(m1.cards.any { it.ruleId == "M1" && it.spokenText.contains("Rule M1") })
        assertEquals(42L, m1.cutoffSeq)
        assertTrue(m1.dependencyIds.containsAll(listOf("mag1", "b1", "b2", "b3", "r1", "r2")))

        // M1 negative: unvalidated motion policy suppresses M1
        val m1Unval = EvidenceAssembler.assemble(
            comparison = comparisonOutcome(rawDelta = 3.4, changeIndex = 8.5, refStatus = ReferenceStatus.STABLE, refStable = true),
            motion = motionResult(validated = false, status = StillnessStatus.STATIONARY_CANDIDATE),
            magneticObservationIds = listOf("mag1")
        )
        assertFalse(m1Unval.cards.any { it.ruleId == "M1" })

        // M1 negative: missing repeatability index suppresses M1
        val m1NoIdx = EvidenceAssembler.assemble(
            comparison = comparisonOutcome(rawDelta = 3.4, changeIndex = null, refStatus = ReferenceStatus.STABLE, refStable = true),
            motion = motionResult(validated = true, status = StillnessStatus.STATIONARY_CANDIDATE),
            magneticObservationIds = listOf("mag1")
        )
        assertFalse(m1NoIdx.cards.any { it.ruleId == "M1" })

        // M1 incompatible: moved reference emits UNRESOLVED_DRIFT
        val m1Moved = EvidenceAssembler.assemble(
            comparison = comparisonOutcome(rawDelta = 3.4, changeIndex = 8.5, refStatus = ReferenceStatus.MOVED, refStable = false),
            motion = motionResult(validated = true, status = StillnessStatus.STATIONARY_CANDIDATE),
            magneticObservationIds = listOf("mag1")
        )
        assertFalse(m1Moved.cards.any { it.ruleId == "M1" })
        assertTrue(m1Moved.cards.any { it.ruleId == "UNRESOLVED_DRIFT" && it.spokenText.contains("unresolved") })

        // M1 incompatible: inconsistent reference emits UNRESOLVED_DRIFT
        val m1Incon = EvidenceAssembler.assemble(
            comparison = comparisonOutcome(rawDelta = 3.4, changeIndex = 8.5, refStatus = ReferenceStatus.INCONSISTENT, refStable = false),
            motion = motionResult(validated = true, status = StillnessStatus.STATIONARY_CANDIDATE)
        )
        assertFalse(m1Incon.cards.any { it.ruleId == "M1" })
        assertTrue(m1Incon.cards.any { it.ruleId == "UNRESOLVED_DRIFT" })

        // M2 positive & negative
        val m2 = EvidenceAssembler.assemble(magneticFit50Ut = 0.05, magneticFitRateHz = 200.0, magneticObservationIds = listOf("mag2"))
        assertTrue(m2.cards.any { it.ruleId == "M2" && it.spokenText.contains("Rule M2") })
        val m2Neg = EvidenceAssembler.assemble(magneticFit50Ut = 0.05, magneticFitRateHz = null)
        assertFalse(m2Neg.cards.any { it.ruleId == "M2" })

        // O1 positive & incompatible clock
        val o1 = EvidenceAssembler.assemble(
            optical = OpticalEvidenceSummary(clockDomain = ClockDomain.CAMERA_REALTIME_NS, wholeFrameShiftPx = 1.5, imuGyroExcursion = true),
            opticalObservationIds = listOf("opt1")
        )
        assertTrue(o1.cards.any { it.ruleId == "O1" && it.spokenText.contains("Rule O1") })
        val o1BadClock = EvidenceAssembler.assemble(
            optical = OpticalEvidenceSummary(clockDomain = ClockDomain.CAMERA_UNKNOWN, wholeFrameShiftPx = 1.5, imuGyroExcursion = true)
        )
        assertFalse(o1BadClock.cards.any { it.ruleId == "O1" })

        // O2 positive, negative (edges not quiet), incompatible (< 75 central matches)
        val o2 = EvidenceAssembler.assemble(
            optical = OpticalEvidenceSummary(localDeltaP90Px = 0.8, edgesQuiet = true, pairedCentralMatches = 75),
            opticalObservationIds = listOf("opt2")
        )
        assertTrue(o2.cards.any { it.ruleId == "O2" && it.spokenText.contains("Rule O2") })
        val o2Few = EvidenceAssembler.assemble(
            optical = OpticalEvidenceSummary(localDeltaP90Px = 0.8, edgesQuiet = true, pairedCentralMatches = 74)
        )
        assertFalse(o2Few.cards.any { it.ruleId == "O2" })
        val o2Noisy = EvidenceAssembler.assemble(
            optical = OpticalEvidenceSummary(localDeltaP90Px = 0.8, edgesQuiet = false, pairedCentralMatches = 90)
        )
        assertFalse(o2Noisy.cards.any { it.ruleId == "O2" })

        // L1 positive & negative (never triggers W1)
        val l1 = EvidenceAssembler.assemble(optical = OpticalEvidenceSummary(lumaBandsChanged = true, exposureChanged = true))
        assertTrue(l1.cards.any { it.ruleId == "L1" && it.spokenText.contains("Rule L1") })
        assertFalse(l1.cards.any { it.ruleId == "W1" })
        val l1Neg = EvidenceAssembler.assemble(optical = OpticalEvidenceSummary(lumaBandsChanged = true, exposureChanged = false))
        assertFalse(l1Neg.cards.any { it.ruleId == "L1" })

        // W1 positive & stale incompatible
        val nowNs = sec(10)
        val ref = LinkComparison.summarizeLeg(
            "ref",
            listOf(wifiObs(sec(9), -53, 400, ageMs = 100L), wifiObs(sec(9) + 100_000_000L, -53, 400, ageMs = 100L), wifiObs(sec(9) + 200_000_000L, -53, 400, ageMs = 100L)),
            nowNs
        )
        val candCont = LinkComparison.summarizeLeg(
            "cand",
            listOf(wifiObs(sec(9), -54, 150, ageMs = 100L), wifiObs(sec(9) + 100_000_000L, -54, 150, ageMs = 100L), wifiObs(sec(9) + 200_000_000L, -54, 150, ageMs = 100L)),
            nowNs
        )
        val w1 = EvidenceAssembler.assemble(wifiComparison = LinkComparison.compareLegs(ref, candCont), wifiObservationIds = listOf("w1"))
        assertTrue(w1.cards.any { it.ruleId == "W1" && it.spokenText.contains("Rule W1") })

        val candStale = LinkComparison.summarizeLeg("cand", listOf(wifiObs(sec(1), -54, 150, ageMs = 100L)), nowNs)
        val w1Stale = EvidenceAssembler.assemble(wifiComparison = LinkComparison.compareLegs(ref, candStale))
        assertFalse(w1Stale.cards.any { it.ruleId == "W1" })

        // No eligible inputs -> UNRESOLVED
        val empty = Rules.evaluate(EvidenceContext())
        assertEquals(1, empty.size)
        assertEquals("UNRESOLVED", empty.first().ruleId)
        assertTrue(empty.first().spokenText.contains("unresolved"))
    }

    @Test
    fun nextPointPrioritiesTiesFourthStepCoverageStabilityAndAllBlocked() {
        // All blocked -> finish partial
        val blocked = listOf(PointSurveyStatus("p1", "A1", accessible = false, isReference = false))
        val blockedRec = NextPoint.recommend(blocked, referenceDrifting = true, roomId = "room1", passId = "pass1", passRevision = 3)
        assertTrue(blockedRec.finished)
        assertNull(blockedRec.pointId)
        assertEquals("room1", blockedRec.roomId)
        assertEquals("pass1", blockedRec.passId)
        assertEquals(3, blockedRec.passRevision)

        // Required control (missing/rejected/overdue) beats arbitrary rejected non-control attempt
        val ctrlBeatsNonCtrl = listOf(
            PointSurveyStatus("p_rej", "C1", accessible = true, isReference = false, hasRejectedAttempt = true, measuredCount = 1),
            PointSurveyStatus("p_ref", "B2", accessible = true, isReference = true, controlOverdue = true, measuredCount = 1, stopId = "stop-ref")
        )
        val ctrlRec = NextPoint.recommend(ctrlBeatsNonCtrl, referenceDrifting = false, explorationStepCounter = 3)
        assertEquals("B2", ctrlRec.label)
        assertEquals("stop-ref", ctrlRec.stopId)

        // 4th-step exploration does NOT override active route stop
        val activeRoutePts = listOf(
            PointSurveyStatus("p_old", "A1", accessible = true, isReference = false, measuredCount = 1, lastVisitedSeq = 1L),
            PointSurveyStatus("p_grad", "C3", accessible = true, isReference = false, measuredCount = 1, gradientMagnitude = 5.0, lastVisitedSeq = 10L)
        )
        val activeRouteRec = NextPoint.recommend(activeRoutePts, referenceDrifting = false, explorationStepCounter = 3, activeRouteInProgress = true)
        assertEquals("C3", activeRouteRec.label)

        // 4th-step exploration picks least recently visited (by durable lastVisitedSeq) when no required control or active route
        val exploreRec = NextPoint.recommend(activeRoutePts, referenceDrifting = false, explorationStepCounter = 3, activeRouteInProgress = false)
        assertEquals("A1", exploreRec.label)

        // Tie-break by durable local order (lastVisitedSeq) then stable pointId
        val ties = listOf(
            PointSurveyStatus("p_b", "B1", accessible = true, isReference = false, measuredCount = 0, lastVisitedSeq = 5L, lastVisitedNs = 1L),
            PointSurveyStatus("p_a", "A1", accessible = true, isReference = false, measuredCount = 0, lastVisitedSeq = 5L, lastVisitedNs = 999L),
            PointSurveyStatus("p_c", "C1", accessible = true, isReference = false, measuredCount = 0, lastVisitedSeq = 2L, lastVisitedNs = 999L)
        )
        assertEquals("C1", NextPoint.recommend(ties, referenceDrifting = false).label)
        assertEquals("A1", NextPoint.recommend(ties.filter { it.label != "C1" }, referenceDrifting = false).label)

        // Route-required retake precedes unmeasured point
        val routeRetake = listOf(
            PointSurveyStatus("p_new", "A2", accessible = true, isReference = false, measuredCount = 0),
            PointSurveyStatus("p_rt", "B3", accessible = true, isReference = false, measuredCount = 1, routeRequiredRetake = true, stopId = "stop-5")
        )
        val rtRec = NextPoint.recommend(routeRetake, referenceDrifting = false)
        assertEquals("B3", rtRec.label)
        assertEquals("stop-5", rtRec.stopId)

        // Coverage vs validated stability distinction
        val covered = listOf(PointSurveyStatus("p_ref", "B2", accessible = true, isReference = true, measuredCount = 2))
        val unvalDone = NextPoint.recommend(covered, referenceDrifting = false, stabilityValidated = false)
        assertTrue(unvalDone.finished)
        assertFalse(unvalDone.stabilityValidated)
        assertEquals("All accessible points are covered; stability unknown until controls are validated.", unvalDone.reason)

        val valDone = NextPoint.recommend(covered, referenceDrifting = false, stabilityValidated = true)
        assertTrue(valDone.finished)
        assertTrue(valDone.stabilityValidated)
        assertEquals("All accessible points are covered and stable under the validated control policy.", valDone.reason)
    }
}
