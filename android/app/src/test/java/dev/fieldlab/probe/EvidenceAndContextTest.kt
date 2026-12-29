package dev.fieldlab.probe

import dev.fieldlab.probe.capture.AudioSummaryEngine
import dev.fieldlab.probe.capture.CameraInventory
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.evidence.ComparableVisitReading
import dev.fieldlab.probe.evidence.ComparisonEngine
import dev.fieldlab.probe.evidence.EvidenceContext
import dev.fieldlab.probe.evidence.LinkComparison
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.NextPoint
import dev.fieldlab.probe.evidence.PointSurveyStatus
import dev.fieldlab.probe.evidence.Rules
import dev.fieldlab.probe.evidence.StillnessStatus
import dev.fieldlab.probe.evidence.WifiObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class EvidenceAndContextTest {
    private fun imuStill(startNs: Long, windows: Int = 6): List<ImuSampleEvent> {
        val out = mutableListOf<ImuSampleEvent>()
        val total = windows * 200 // 100 Hz
        for (i in 0 until total) {
            val t = startNs + i * 10_000_000L
            out.add(ImuSampleEvent("accel", t, t + 1000, 0f, 0f, 9.81f, 3))
            out.add(ImuSampleEvent("gyro", t, t + 1000, 0.001f, 0f, 0f, 3))
        }
        return out
    }

    @Test
    fun motionScreeningHandlesStillBriefTapMissingAndUnvalidatedPolicy() {
        val s0 = 1_000_000_000L
        val end = s0 + 12_000_000_000L
        val quiet = imuStill(s0)

        // Default policy is unvalidated -> STILLNESS_UNVERIFIED (never silently promotes claims).
        val unval = MagneticQuality.screenMotion(quiet, s0, end)
        assertEquals(StillnessStatus.STILLNESS_UNVERIFIED, unval.overallStatus)
        assertTrue(unval.reasons.contains("policy_unvalidated_on_device"))
        assertNotNull(unval.vibrationMedianRmsMs2)

        // With validated flag in controlled test, clean still passes.
        val valPolicy = MotionPolicy(validatedOnDevice = true)
        assertEquals(StillnessStatus.STATIONARY_CANDIDATE, MagneticQuality.screenMotion(quiet, s0, end, valPolicy).overallStatus)

        // Brief motion in middle window rejects entire visit (no silent trimming!).
        val tapped = quiet.toMutableList()
        tapped.add(ImuSampleEvent("gyro", s0 + 5_000_000_000L, s0 + 5_000_010_000L, 0.8f, 0f, 0f, 3))
        val tapRes = MagneticQuality.screenMotion(tapped, s0, end, valPolicy)
        assertEquals(StillnessStatus.HANDLING_DETECTED, tapRes.overallStatus)
        assertEquals(1, tapRes.rejectedWindowCount)
        assertNull(tapRes.vibrationMedianRmsMs2)

        // Missing gyro -> STILLNESS_UNVERIFIED.
        val noGyro = quiet.filter { it.sensorType == "accel" }
        assertEquals(StillnessStatus.STILLNESS_UNVERIFIED, MagneticQuality.screenMotion(noGyro, s0, end, valPolicy).overallStatus)

        // Uncalibrated bias subtraction done once.
        assertEquals(5.0, MagneticQuality.calibratedMagnitudeFromUncalibrated(13.0, 14.0, 10.0, 10.0, 10.0, 10.0), 1e-12)
    }

    @Test
    fun comparisonEngineReproducesSection14WorkedFixtureAndGuards() {
        fun visit(id: String, valUt: Double?, ts: Long, pose: String = "flat", state: FieldState = FieldState.DERIVED, passId: String? = "pass1") =
            ComparableVisitReading(
                readingId = id, visitId = "v_$id", roomId = "r1", geometryRev = 1, pointId = "B3",
                profileId = "ce4", mode = "mag_cal", quantity = "magnetic_total_median", unit = "uT",
                pose = pose, heightConvention = "table", conditionsSignature = "bat-50",
                processingRev = "core-2", fieldState = state, value = valUt, timestampNs = ts,
                passId = passId
            )
        val past = listOf(visit("p1", 41.0, 10, passId = "p0"), visit("p2", 41.2, 20, passId = "p0b"), visit("p3", 41.4, 30, passId = "p0c"))
        val cur = visit("cur", 44.6, 40, passId = "pass1")
        val refs = listOf(
            visit("rs", 40.0, 38, passId = "pass1").copy(pointId = "B2", isReference = true, referenceRole = "reference_start", stopOrdinal = 1),
            visit("re", 42.9, 42, passId = "pass1").copy(pointId = "B2", isReference = true, referenceRole = "reference_end", stopOrdinal = 11)
        )

        // Worked fixture with example validated floor 0.4 -> median 41.2, delta +3.4, MAD 0.2, scale 0.4, index 8.5, ref +2.9.
        val res = ComparisonEngine.compare(
            cur, past, refs,
            validatedRepeatabilityFloor = 0.4,
            referenceStabilityBand = 1.0,
            request = dev.fieldlab.probe.evidence.ComparisonRequest(
                currentReadingId = cur.readingId,
                referenceScope = dev.fieldlab.probe.evidence.ReferenceScope.RETROSPECTIVE_COMPLETE_PASS
            )
        )
        assertTrue(res.matched)
        assertEquals(41.2, res.baselineMedian!!, 1e-12)
        assertEquals(3.4, res.rawDelta!!, 1e-12)
        assertEquals(0.2, res.mad!!, 1e-12)
        assertEquals(0.4, res.robustScale!!, 1e-12)
        assertEquals(8.5, res.changeIndex!!, 1e-12)
        assertEquals(2.9, res.reference.returnDelta!!, 1e-12)
        assertEquals(false, res.reference.stable)
        assertFalse(res.alertsEnabled)

        // Unknown floor hides index.
        val noFloor = ComparisonEngine.compare(cur, past, refs, validatedRepeatabilityFloor = null)
        assertEquals(3.4, noFloor.rawDelta!!, 1e-12)
        assertNull(noFloor.changeIndex)

        // One baseline shows raw delta only, no index.
        val oneBase = ComparisonEngine.compare(cur, listOf(visit("p1", 41.2, 10)), emptyList(), validatedRepeatabilityFloor = 0.4)
        assertEquals(3.4, oneBase.rawDelta!!, 1e-12)
        assertNull(oneBase.changeIndex)
        assertEquals("fewer_than_3_baselines", oneBase.indexWithheldReason)

        // Pose mismatch rejected.
        val badPose = ComparisonEngine.compare(cur, listOf(visit("p1", 41.0, 10, pose = "vertical")))
        assertFalse(badPose.matched)
        assertTrue(badPose.mismatchReasons.contains("pose_mismatch"))

        // Future visit excluded.
        val future = ComparisonEngine.compare(cur, listOf(visit("pf", 50.0, 999)))
        assertFalse(future.matched)
        assertTrue(future.mismatchReasons.contains("excluded_future_visit"))

        // Genuine zero difference preserved!
        val zeroCur = visit("cz", 0.0, 40)
        val zeroRes = ComparisonEngine.compare(zeroCur, listOf(visit("pz", 0.0, 10)))
        assertTrue(zeroRes.matched)
        assertEquals(0.0, zeroRes.rawDelta!!, 0.0)
    }

    @Test
    fun wifiFreshnessDeltaAndInterpretationMatrix() {
        fun obs(ts: Long, rssi: Int, rx: Int, freq: Int = 5180, ageKnown: Boolean = true, ageMs: Long = 500, key: String? = "ap1") =
            WifiObservation(ts, ageKnown, if (ageKnown) ageMs else null, rssi, freq, rx, rx, key)

        val now = 10_000_000_000L
        val t1 = now - 600_000_000L
        val t2 = now - 500_000_000L
        val t3 = now - 400_000_000L
        val t4 = now - 300_000_000L
        val t5 = now - 200_000_000L
        val t6 = now - 100_000_000L
        // Stale / unknown age -> FRESHNESS_UNVERIFIED, no trend.
        val stale = LinkComparison.summarizeLeg("ref", listOf(obs(t1, -53, 400, ageKnown = false)), now)
        assertEquals(dev.fieldlab.probe.evidence.WifiLegStatus.FRESHNESS_UNVERIFIED, stale.status)

        // -53 to -70 dBm = -17 dB drop with rate drop -> obstruction/placement/roaming.
        val ref = LinkComparison.summarizeLeg("ref", listOf(obs(t1, -53, 400), obs(t2, -53, 400), obs(t3, -53, 400)), now)
        val candDrop = LinkComparison.summarizeLeg("cand", listOf(obs(t4, -70, 120), obs(t5, -70, 120), obs(t6, -70, 120)), now)
        val cmpDrop = LinkComparison.compareLegs(ref, candDrop)
        assertTrue(cmpDrop.trendEligible)
        assertEquals(-17.0, cmpDrop.rssiDeltaDb!!, 1e-9)
        assertTrue(cmpDrop.alternatives.contains("body_obstruction"))

        // Steady RSSI with rate drop -> contention/interference/adaptation.
        val candCont = LinkComparison.summarizeLeg("cand", listOf(obs(t4, -54, 150), obs(t5, -54, 150), obs(t6, -54, 150)), now)
        val cmpCont = LinkComparison.compareLegs(ref, candCont)
        assertTrue(cmpCont.trendEligible)
        assertTrue(cmpCont.alternatives.contains("contention"))

        // Band switch between legs withheld.
        val candBand = LinkComparison.summarizeLeg("cand", listOf(obs(t4, -55, 150, freq = 2412), obs(t5, -55, 150, freq = 2412), obs(t6, -55, 150, freq = 2412)), now)
        assertFalse(LinkComparison.compareLegs(ref, candBand).trendEligible)

        // Unverified association withheld.
        val candUnv = LinkComparison.summarizeLeg("cand", listOf(obs(t4, -55, 150, key = null), obs(t5, -55, 150, key = null), obs(t6, -55, 150, key = null)), now)
        assertFalse(LinkComparison.compareLegs(ref, candUnv).trendEligible)

        // App stall while rates steady -> unresolved.
        val candSame = LinkComparison.summarizeLeg("cand", listOf(obs(t4, -53, 400), obs(t5, -53, 400), obs(t6, -53, 400)), now)
        assertTrue(LinkComparison.compareLegs(ref, candSame, appStalledWhileRatesSteady = true).alternatives.contains("unresolved"))
    }

    @Test
    fun audioSilenceGuardAndCameraSelectionLedger() {
        val silence = AudioSummaryEngine.summarizePcm16(ShortArray(100), 48000, processingMatched = true)
        assertTrue(silence.isSilence)
        assertNull(silence.rmsDbfs)

        val tone = ShortArray(480) { (10000 * sin(2 * PI * it / 48.0)).toInt().toShort() }
        val s1 = AudioSummaryEngine.summarizePcm16(tone, 48000, processingMatched = true)
        assertNotNull(s1.rmsDbfs)
        assertTrue(s1.rmsDbfs!! < 0.0)
        // Unmatched processing/gain refuses comparison.
        val unmatched = AudioSummaryEngine.summarizePcm16(tone, 48000, processingMatched = false)
        assertNull(AudioSummaryEngine.compareRelativeDbfs(s1, unmatched).first)

        // Camera frame selection near 2, 5, 10 s within 33.3 ms frame period.
        val origin = 1_000_000_000L
        val ledgerOk = CameraInventory.selectTargetFrames(
            listOf(origin + 2_010_000_000L, origin + 5_005_000_000L, origin + 10_015_000_000L),
            origin, 33_333_333L, ClockDomain.CAMERA_REALTIME_NS, 0
        )
        assertTrue(ledgerOk.allAccepted)
        val ledgerGap = CameraInventory.selectTargetFrames(
            listOf(origin + 2_010_000_000L, origin + 5_500_000_000L, origin + 10_015_000_000L),
            origin, 33_333_333L, ClockDomain.CAMERA_UNKNOWN, 2
        )
        assertFalse(ledgerGap.allAccepted)
    }

    @Test
    fun rulesCounterexamplesAndDeterministicNextPoint() {
        // Moving reference suppresses M1 -> emits UNRESOLVED_DRIFT.
        val movedRef = Rules.evaluate(EvidenceContext(magneticDeltaUt = 3.4, imuStill = true, referenceStable = false))
        assertFalse(movedRef.any { it.ruleId == "M1" })
        assertTrue(movedRef.any { it.ruleId == "UNRESOLVED_DRIFT" })

        // Unknown camera clock suppresses O1 even with gyro excursion.
        val badClock = Rules.evaluate(
            EvidenceContext(opticalWholeFrameShiftPx = 2.0, imuGyroExcursion = true, opticalClockDomain = ClockDomain.CAMERA_UNKNOWN)
        )
        assertFalse(badClock.any { it.ruleId == "O1" })

        // Positive O1 with REALTIME clock.
        val goodO1 = Rules.evaluate(
            EvidenceContext(opticalWholeFrameShiftPx = 2.0, imuGyroExcursion = true, opticalClockDomain = ClockDomain.CAMERA_REALTIME_NS)
        )
        assertTrue(goodO1.any { it.ruleId == "O1" })

        // L1 optical bands never trigger W1 Wi-Fi.
        val l1 = Rules.evaluate(EvidenceContext(lumaBandsChanged = true, exposureChanged = true))
        assertTrue(l1.any { it.ruleId == "L1" })
        assertFalse(l1.any { it.ruleId == "W1" })

        // Quiet sensor never invalidates voluntary comfort C1.
        val c1 = Rules.evaluate(EvidenceContext(magneticDeltaUt = 0.0, comfortChanged = true))
        assertTrue(c1.any { it.ruleId == "C1" })

        // Deterministic NextPoint never picks inaccessible, handles priority & finish.
        val pts = listOf(
            PointSurveyStatus("p_inacc", "A1", accessible = false, isReference = false, hasRejectedAttempt = true),
            PointSurveyStatus("p_ref", "B2", accessible = true, isReference = true, measuredCount = 1),
            PointSurveyStatus("p_rej", "C1", accessible = true, isReference = false, hasRejectedAttempt = true),
            PointSurveyStatus("p_new", "B3", accessible = true, isReference = false, measuredCount = 0)
        )
        assertEquals("C1", NextPoint.recommend(pts, referenceDrifting = true).label)
        assertEquals("B2", NextPoint.recommend(pts.filter { it.label != "C1" }, referenceDrifting = true).label)
        assertEquals("B3", NextPoint.recommend(pts.filter { it.label != "C1" }, referenceDrifting = false).label)
        val done = listOf(PointSurveyStatus("p_ref", "B2", accessible = true, isReference = true, measuredCount = 2))
        assertTrue(NextPoint.recommend(done, referenceDrifting = false, explorationStepCounter = 0).finished)
    }
}
