package dev.fieldlab.probe

import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.data.PointRecord
import dev.fieldlab.probe.evidence.ComparableVisitReading
import dev.fieldlab.probe.evidence.ComparisonEngine
import dev.fieldlab.probe.evidence.ComparisonRequest
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.QualificationLevel
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.ReferenceStatus
import dev.fieldlab.probe.evidence.StreamQualityFacts
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeTransport
import dev.fieldlab.probe.nativecore.QualityBits
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.FailureCategory
import dev.fieldlab.probe.session.MagGate
import dev.fieldlab.probe.survey.PassRecord
import dev.fieldlab.probe.survey.PassReducer
import dev.fieldlab.probe.survey.PassStatus
import dev.fieldlab.probe.survey.PassStopRecord
import dev.fieldlab.probe.survey.ReferenceControlStatus
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.survey.StopState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class W03ToW05PolicyPassComparisonTest {

    private fun quietImu(startNs: Long = 0L): List<ImuSampleEvent> {
        val out = mutableListOf<ImuSampleEvent>()
        for (i in 0 until 1200) {
            val t = startNs + i * 10_000_000L
            out.add(ImuSampleEvent("accel", t, t + 1_000L, 0f, 0f, 9.81f, 3))
            out.add(ImuSampleEvent("gyro", t, t + 1_000L, 0.001f, 0f, 0f, 3))
        }
        return out
    }

    private fun baseAnalysis(
        gate: MagGate = MagGate.OK,
        total: Double? = 42.0,
        fit: Double? = 0.25,
        unreliableCount: Int = 0,
        qualityFlags: Int = 0,
        failure: FailureCategory = FailureCategory.NONE
    ) = AnalysisResult(
        algorithmRevision = "fieldlab-core-2",
        abiVersion = 2,
        failure = failure,
        gate = gate,
        presenceMask = 0xF,
        qualityFlags = qualityFlags,
        eventCount = 2400,
        spanNs = 11_995_000_000L,
        rateHz = if (gate == MagGate.SLOW) 100.0 else 200.0,
        totalMedianUt = total,
        totalQ10Ut = total?.minus(0.2),
        totalQ90Ut = total?.plus(0.2),
        totalMadUt = 0.1,
        axisMedXUt = 20.0,
        axisMedYUt = 10.0,
        axisMedZUt = 30.0,
        jitterP99 = 0.01,
        maxGapRatio = 1.05,
        repeatFraction = 0.0,
        blockCount = 6,
        plansBuilt = 1,
        fit50HzUt = if (gate == MagGate.OK) fit else null,
        unreliableCount = unreliableCount,
        unknownAccuracyCount = 0,
        minAccuracy = if (unreliableCount > 0) 0 else 3,
        maxAccuracy = 3,
        channels = emptyList(),
        diagnosticMessage = "ok"
    )

    private fun baseStreamFacts(overflowed: Boolean = false) = StreamQualityFacts(
        sampleCount = 2400, droppedMagCount = 0, lateMagCount = 0,
        overflowed = overflowed, backwardReceiptCount = 0,
        imuOverflowed = false, droppedImuCount = 0,
        firstEventRelNs = 0L, lastEventRelNs = 11_995_000_000L,
        minReceiptLatencyNs = 100_000L, maxReceiptLatencyNs = 200_000L,
        optionalStreamFailures = emptyMap()
    )

    private fun req(mounting: String = "resting-flat") = CaptureRequest(
        attemptId = "att-1", sessionId = "s1", roomId = "r1",
        geometryRevision = 1, pointId = "pB3",
        pose = PoseSpec(mounting = mounting)
    )

    @Test
    fun f09EligibilityPolicyMatrixCoversHandlingClipAcc0MissingImuSlowValidZeroAndFlagsError() {
        val validatedPolicy = MotionPolicy(validatedOnDevice = true)
        val quiet = MagneticQuality.screenMotion(quietImu(), 0L, 12_000_000_000L, validatedPolicy)

        // 1. Eligible slow capture keeps total QUALIFIED while withholding 50 Hz fit as UNAVAILABLE.
        val slowBundle = EligibilityPolicy.evaluate(
            req(), baseAnalysis(gate = MagGate.SLOW, total = 41.2, fit = null),
            quiet, baseStreamFacts(), profileVerified = true
        )
        assertEquals("accepted", slowBundle.visitDecision)
        assertEquals(QualificationLevel.QUALIFIED, slowBundle.totalChannel!!.qualification)
        assertTrue(slowBundle.totalChannel!!.mapEligible)
        assertTrue(slowBundle.totalChannel!!.baselineEligible)
        assertEquals(FieldState.UNAVAILABLE, slowBundle.fitChannel!!.fieldState)
        assertNull(slowBundle.fitChannel!!.value)

        // 2. Valid genuine 0.0 uT stays numeric through policy.
        val zeroBundle = EligibilityPolicy.evaluate(
            req(), baseAnalysis(gate = MagGate.OK, total = 0.0, fit = 0.0),
            quiet, baseStreamFacts(), profileVerified = true
        )
        assertEquals(0.0, zeroBundle.totalChannel!!.value!!, 0.0)
        assertEquals(0.0, zeroBundle.fitChannel!!.value!!, 0.0)
        assertTrue(zeroBundle.totalChannel!!.mapEligible)

        // 3. Handling detected rejects visit and excludes from map/baseline/reference/vibration.
        val handledImu = quietImu().toMutableList().apply {
            add(ImuSampleEvent("gyro", 5_000_000_000L, 5_000_010_000L, 0.9f, 0f, 0f, 3))
        }
        val handled = MagneticQuality.screenMotion(handledImu, 0L, 12_000_000_000L, validatedPolicy)
        val handBundle = EligibilityPolicy.evaluate(req(), baseAnalysis(), handled, baseStreamFacts(), profileVerified = true)
        assertEquals("rejected", handBundle.visitDecision)
        assertEquals(QualificationLevel.REJECTED, handBundle.totalChannel!!.qualification)
        assertFalse(handBundle.totalChannel!!.mapEligible)
        assertNull(handBundle.totalChannel!!.value)
        assertNull(handBundle.vibrationDecision!!.value)

        // 4. Clipped IMU rejects visit.
        val clippedImu = quietImu().toMutableList().apply {
            add(ImuSampleEvent("accel", 3_000_000_000L, 3_000_010_000L, 45f, 0f, 0f, 3))
        }
        val clipped = MagneticQuality.screenMotion(clippedImu, 0L, 12_000_000_000L, validatedPolicy)
        val clipBundle = EligibilityPolicy.evaluate(req(), baseAnalysis(), clipped, baseStreamFacts(), profileVerified = true)
        assertEquals("rejected", clipBundle.visitDecision)
        assertFalse(clipBundle.totalChannel!!.baselineEligible)

        // 5. Accuracy 0 rejects visit.
        val acc0Bundle = EligibilityPolicy.evaluate(
            req(), baseAnalysis(gate = MagGate.UNRELIABLE, unreliableCount = 4, qualityFlags = QualityBits.UNRELIABLE),
            quiet, baseStreamFacts(), profileVerified = true
        )
        assertEquals("rejected", acc0Bundle.visitDecision)
        assertFalse(acc0Bundle.totalChannel!!.mapEligible)

        // 6. Missing IMU -> diagnostic_only (visible in history, excluded from qualified baselines/maps).
        val noImu = MagneticQuality.screenMotion(emptyList(), 0L, 12_000_000_000L, validatedPolicy)
        val noImuBundle = EligibilityPolicy.evaluate(req(), baseAnalysis(), noImu, baseStreamFacts(), profileVerified = true)
        assertEquals("accepted", noImuBundle.visitDecision)
        assertEquals(QualificationLevel.DIAGNOSTIC_ONLY, noImuBundle.totalChannel!!.qualification)
        assertFalse(noImuBundle.totalChannel!!.baselineEligible)
        assertTrue(noImuBundle.totalChannel!!.descriptiveContrastAllowed)
        assertEquals(OriginKind.DIAGNOSTIC_ONLY, noImuBundle.totalChannel!!.origin)

        // 7. Negative JNI flags error produces FLAGS_UNAVAILABLE and withholds eligibility (W03).
        val fakeNegFlags = object : NativeTransport {
            override val isAvailable: Boolean = true
            override fun abiInfo(): IntArray? = intArrayOf(2, 24, 0, 8, 12, 16, 20, 8192, 24)
            override fun analyseV1(buffer: ByteBuffer, count: Int): DoubleArray? = null
            override fun analyseMagV2(expectedVersion: Int, buffer: ByteBuffer, count: Int, reuse: Boolean): DoubleArray =
                doubleArrayOf(2.0, 0.0, 0xF.toDouble(), 0.0, 10.0, 11_995_000_000.0, 200.0, 40.0, 39.5, 40.5, 0.1, 20.0, 10.0, 30.0, 0.0, 1.0, 0.0, 5.0, 1.0, 0.1, 0.0, 0.0, 3.0, 3.0)
            override fun analyseMagV2Flags(expectedVersion: Int, buffer: ByteBuffer, count: Int): Int = -1
            override fun analyseOptics(width: Int, height: Int, ref: FloatArray, quiet: FloatArray, test: FloatArray): DoubleArray? = null
        }
        val buf = ByteBuffer.allocateDirect(10 * 24).order(ByteOrder.nativeOrder())
        val resNeg = NativeAnalyzer(fakeNegFlags).analyseBufferV2(buf, 10)
        assertTrue((resNeg.qualityFlags and QualityBits.FLAGS_UNAVAILABLE) != 0)
        val negBundle = EligibilityPolicy.evaluate(req(), resNeg, quiet, baseStreamFacts(), profileVerified = true)
        assertEquals("rejected", negBundle.visitDecision)
        assertFalse(negBundle.totalChannel!!.mapEligible)

        // 8. Handheld mounting excludes vibration summary (W11).
        val handheldBundle = EligibilityPolicy.evaluate(req(mounting = "handheld"), baseAnalysis(), quiet, baseStreamFacts(), profileVerified = true)
        assertNull(handheldBundle.vibrationDecision!!.value)
        assertEquals("handheld_mounting_excluded", handheldBundle.vibrationDecision!!.primaryReason)
    }

    @Test
    fun f06PassReducerPlansForwardReverseAbaLandmarksDenseAndTracksIndependentControls() {
        val cols = listOf("A", "B", "C")
        val pts = (0..2).flatMap { y ->
            (0..2).map { x ->
                val lbl = "${cols[x]}${y + 1}"
                PointRecord("pt_$lbl", "r1", 1, lbl, x, y, 0, true, if (lbl == "B2") "reference" else "measured", null)
            }
        }
        val fwd = PassReducer.plan3x3(pts, reverse = false)
        val rev = PassReducer.plan3x3(pts, reverse = true)
        assertEquals(11, fwd.size)
        assertEquals(11, rev.size)
        assertEquals(listOf("B2", "B2", "B2"), listOf(fwd[0].label, fwd[5].label, fwd[10].label))
        assertEquals(listOf("reference_start", "reference_mid", "reference_end"), listOf(fwd[0].role, fwd[5].role, fwd[10].role))
        assertEquals(listOf("B2", "B2", "B2"), listOf(rev[0].label, rev[5].label, rev[10].label))
        assertEquals(listOf("reference_start", "reference_mid", "reference_end"), listOf(rev[0].role, rev[5].role, rev[10].role))

        // Blocked reference stop marks reference control incomplete (cannot pretend complete!).
        val pass = PassRecord("ps1", "r1", 1, RouteKind.FORWARD, 1, "forward", "pt_B2", 1, PassStatus.ACTIVE, 1L, null, 1, 0, 100L)
        val stops = fwd.map {
            PassStopRecord(
                "st_${it.ordinal}", "ps1", it.ordinal, it.pointId, it.role,
                state = if (it.ordinal == 1) StopState.BLOCKED else StopState.COMPLETED,
                selectedVisitId = if (it.ordinal == 1) null else "v_${it.ordinal}",
                reason = if (it.ordinal == 1) "blocked_ref" else null
            )
        }
        val summary = PassReducer.summarize(pass, stops, stops.mapNotNull { it.selectedVisitId }.toSet(), emptySet(), 10)
        assertTrue(summary.operationalComplete)
        assertFalse(summary.coverageComplete)
        assertFalse(summary.fullyQualifiedComplete)
        assertEquals(ReferenceControlStatus.INCOMPLETE_BLOCKED_REFERENCE, summary.referenceControlStatus)

        // Quick A-B-A requires two distinct accessible points.
        val aba = PassReducer.planQuickAba(pts.first { it.label == "A1" }, pts.first { it.label == "B3" })
        assertEquals(listOf("aba_a1", "aba_b", "aba_a2"), aba.map { it.role })
        assertEquals(listOf("A1", "B3", "A1"), aba.map { it.label })
    }

    @Test
    fun f04F07F08ComparisonMatchesForwardReverseRejectsPoseMarkerHeightAndScopesReferencesByCutoff() {
        fun reading(
            id: String,
            valUt: Double,
            seq: Long,
            passId: String = "ps1",
            direction: String = "forward",
            pose: String = "flat",
            marker: String = "usb-bottom",
            heightMm: Int? = 750,
            profileId: String = "ce4_a",
            isRef: Boolean = false,
            refRole: String? = null,
            stopOrd: Int = 1,
            contextKnown: Boolean = true,
            condJson: String = "{\"pass\":\"$direction\",\"screen\":\"low\"}"
        ) = ComparableVisitReading(
            readingId = id, visitId = "v_$id", roomId = "r1", geometryRev = 1,
            pointId = if (isRef) "pt_B2" else "pt_B3",
            profileId = profileId, mode = "magnetic_calibrated",
            quantity = "magnetic_total_median", unit = "uT",
            pose = pose, handsetMarker = marker, heightMm = heightMm,
            heightConvention = "table", conditionsSignature = condJson,
            processingRev = "core-2", fieldState = FieldState.DERIVED,
            value = valUt, timestampNs = seq, sourceSeq = seq,
            passId = passId, stopOrdinal = stopOrd, passDirection = direction,
            isReference = isRef, referenceRole = refRole, contextKnown = contextKnown
        )

        // Forward and reverse match when physical conditions match (pass direction ignored in conditions).
        val baseFwd = reading("b1", 41.0, 1L, passId = "ps_fwd", direction = "forward")
        val curRev = reading("c1", 43.0, 2L, passId = "ps_rev", direction = "reverse")
        val cmpDir = ComparisonEngine.compare(curRev, listOf(baseFwd))
        assertTrue(cmpDir.matched)
        assertTrue(cmpDir.pairedDirectionsPresent)
        assertEquals(2.0, cmpDir.rawDelta!!, 1e-12)

        // F04: Pose, marker, height, profile, unknown context each reject match independently.
        assertTrue(ComparisonEngine.checkCompatibility(curRev, baseFwd.copy(pose = "upright")).contains("pose_mismatch"))
        assertTrue(ComparisonEngine.checkCompatibility(curRev, baseFwd.copy(handsetMarker = "top-earpiece")).contains("marker_mismatch"))
        assertTrue(ComparisonEngine.checkCompatibility(curRev, baseFwd.copy(heightMm = 900)).contains("height_mismatch"))
        assertTrue(ComparisonEngine.checkCompatibility(curRev, baseFwd.copy(profileId = "ce4_b")).contains("device_profile_mismatch"))
        assertTrue(ComparisonEngine.checkCompatibility(curRev, baseFwd.copy(contextKnown = false)).contains("context_unknown"))

        // F07: As-of cutoff at order 3 excludes order 4 in another pass; retrospective on same pass includes its own end return.
        val ref1 = reading("r_start", 40.0, 1L, passId = "ps1", isRef = true, refRole = "reference_start", stopOrd = 1)
        val curAt3 = reading("cur3", 44.0, 3L, passId = "ps1", stopOrd = 3)
        val refOtherPassAt4 = reading("r_other", 99.0, 4L, passId = "ps_other", isRef = true, refRole = "reference_end", stopOrd = 11)
        val refSamePassMid = reading("r_mid", 45.0, 6L, passId = "ps1", isRef = true, refRole = "reference_mid", stopOrd = 6)
        val refSamePassEnd = reading("r_end", 40.2, 11L, passId = "ps1", isRef = true, refRole = "reference_end", stopOrd = 11)

        val asOf = ComparisonEngine.compare(
            curAt3, listOf(baseFwd), listOf(ref1, refOtherPassAt4, refSamePassMid, refSamePassEnd),
            referenceStabilityBand = 1.0,
            request = ComparisonRequest(curAt3.readingId, cutoffOrder = 3L, referenceScope = ReferenceScope.AS_OF_CUTOFF)
        )
        assertEquals(1, asOf.reference.count) // ONLY ref1 at seq 1!
        assertEquals(ReferenceStatus.INSUFFICIENT, asOf.reference.status)

        val retro = ComparisonEngine.compare(
            curAt3, listOf(baseFwd), listOf(ref1, refOtherPassAt4, refSamePassMid, refSamePassEnd),
            referenceStabilityBand = 1.0,
            request = ComparisonRequest(curAt3.readingId, cutoffOrder = 3L, referenceScope = ReferenceScope.RETROSPECTIVE_COMPLETE_PASS)
        )
        assertEquals(3, retro.reference.count) // ref1, refSamePassMid, refSamePassEnd (NOT refOtherPassAt4!)
        assertEquals(0.2, retro.reference.returnDelta!!, 1e-12)
        assertEquals(5.0, retro.reference.midExcursion!!, 1e-12)
        // Large mid excursion makes status INCONSISTENT even though end ~ start!
        assertEquals(ReferenceStatus.INCONSISTENT, retro.reference.status)
        assertEquals(false, retro.reference.stable)

        // F08: Quick A-B-A 40, 48, 42 -> B - first A = +8, last A - first A = +2.
        val aba = ComparisonEngine.computeAbaContrast(
            reading("a1", 40.0, 1L, stopOrd = 1),
            reading("b1", 48.0, 2L, stopOrd = 2),
            reading("a2", 42.0, 3L, stopOrd = 3),
            labelA = "A1", labelB = "B3"
        )
        assertNotNull(aba)
        assertEquals(8.0, aba!!.bMinusFirstA, 1e-12)
        assertEquals(2.0, aba.lastAMinusFirstA, 1e-12)
    }
}
