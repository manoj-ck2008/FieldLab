package dev.fieldlab.probe.evidence

import dev.fieldlab.probe.capture.ClockDomain
import kotlin.math.abs

/**
 * Pure, versioned evidence rule table and deterministic next-point selector (P10.01-P10.03, W14).
 * Never sums unrelated sensor channels into a single score.
 * Never produces health, radiation, safety, or unverified causal claims.
 */
data class EvidenceCard(
    val ruleId: String,
    val ruleVersion: String,
    val observationIds: List<String>,
    val unit: String,
    val reliability: String,
    val explanation: String,
    val alternatives: List<String>,
    val unresolvedFactors: List<String>,
    val nextAction: String,
    val spokenText: String
)

data class OpticalEvidenceSummary(
    val clockDomain: ClockDomain = ClockDomain.CAMERA_UNKNOWN,
    val wholeFrameShiftPx: Double? = null,
    val localDeltaP90Px: Double? = null,
    val edgesQuiet: Boolean = false,
    val lumaBandsChanged: Boolean = false,
    val exposureChanged: Boolean = false,
    val imuGyroExcursion: Boolean = false,
    val pairedCentralMatches: Int? = null
)

data class DiaryRatingEntry(
    val diaryId: String,
    val comfortRating: Int
)

data class AssembledEvidence(
    val context: EvidenceContext,
    val cards: List<EvidenceCard>,
    val cutoffSeq: Long? = null,
    val dependencyIds: List<String> = emptyList(),
    val ruleVersion: String = Rules.RULE_VERSION
)

data class EvidenceContext(
    val magneticDeltaUt: Double? = null,
    val magneticObservationIds: List<String> = emptyList(),
    val imuStill: Boolean = false,
    val referenceStable: Boolean? = null,
    val magneticFit50Ut: Double? = null,
    val magneticFitRateHz: Double? = null,
    val opticalWholeFrameShiftPx: Double? = null,
    val opticalLocalDeltaP90Px: Double? = null,
    val opticalEdgesQuiet: Boolean = false,
    val opticalClockDomain: ClockDomain = ClockDomain.CAMERA_UNKNOWN,
    val imuGyroExcursion: Boolean = false,
    val opticalObservationIds: List<String> = emptyList(),
    val lumaBandsChanged: Boolean = false,
    val exposureChanged: Boolean = false,
    val wifiComparison: WifiComparisonOutcome? = null,
    val wifiObservationIds: List<String> = emptyList(),
    val comfortChanged: Boolean = false,
    val comfortObservationIds: List<String> = emptyList(),
    val sourceHash: String = "",
    val magneticRepeatabilityMet: Boolean = true,
    val opticalPairedCentralMatches: Int? = null,
    val cutoffSeq: Long? = null
)

/**
 * Builds an immutable [EvidenceContext] and evaluates [Rules] strictly from saved facts (W14).
 * Never derives comfort changes from diary counts alone, never accepts unvalidated stillness,
 * and never accepts moved/inconsistent references for M1 attribution.
 */
object EvidenceAssembler {
    const val MIN_PAIRED_CENTRAL_MATCHES = 75

    /**
     * Filters explicit diary pairs to those where both distinct entries exist and ratings differ.
     * Equal ratings (e.g. 4 and 4), unpaired entries (e.g. 4 and 2), or deleted entries never pass.
     */
    fun filterChangedDiaryPairs(
        explicitPairs: List<Pair<String, String>>,
        entries: List<DiaryRatingEntry>
    ): List<Pair<String, String>> {
        val byId = entries.associateBy { it.diaryId }
        return explicitPairs.filter { (a, b) ->
            a.isNotBlank() && b.isNotBlank() && a != b &&
                byId[a] != null && byId[b] != null &&
                byId[a]!!.comfortRating != byId[b]!!.comfortRating
        }
    }

    fun assemble(
        comparison: ComparisonOutcome? = null,
        motion: MotionScreenResult? = null,
        reference: ReferenceTrajectory? = null,
        wifiComparison: WifiComparisonOutcome? = null,
        optical: OpticalEvidenceSummary? = null,
        changedDiaryPairs: List<Pair<String, String>> = emptyList(),
        magneticObservationIds: List<String> = emptyList(),
        opticalObservationIds: List<String> = emptyList(),
        wifiObservationIds: List<String> = emptyList(),
        cutoffSeq: Long? = null,
        magneticFit50Ut: Double? = null,
        magneticFitRateHz: Double? = null,
        minRepeatabilityIndex: Double = 1.0,
        sourceHash: String = ""
    ): AssembledEvidence {
        val effectiveRef = reference ?: comparison?.reference
        val refStable: Boolean? = when (effectiveRef?.status) {
            ReferenceStatus.STABLE -> true
            ReferenceStatus.MOVED, ReferenceStatus.INCONSISTENT -> false
            else -> effectiveRef?.stable
        }
        val validatedStill = motion != null &&
            motion.policyValidated &&
            motion.overallStatus == StillnessStatus.STATIONARY_CANDIDATE

        val rawDelta = comparison?.rawDelta?.takeIf { it.isFinite() }
        val repeatabilityMet = comparison != null &&
            comparison.matched &&
            !comparison.descriptiveOnly &&
            rawDelta != null &&
            abs(rawDelta) > 0.0 &&
            comparison.changeIndex != null &&
            comparison.changeIndex.isFinite() &&
            abs(comparison.changeIndex) >= minRepeatabilityIndex

        val validChangedPairs = changedDiaryPairs.filter { (a, b) ->
            a.isNotBlank() && b.isNotBlank() && a != b
        }
        val comfortIds = validChangedPairs.flatMap { listOf(it.first, it.second) }.distinct()

        val optSummary = optical ?: OpticalEvidenceSummary()
        val ctx = EvidenceContext(
            magneticDeltaUt = rawDelta,
            magneticObservationIds = magneticObservationIds.distinct(),
            imuStill = validatedStill,
            referenceStable = refStable,
            magneticFit50Ut = magneticFit50Ut?.takeIf { it.isFinite() },
            magneticFitRateHz = magneticFitRateHz?.takeIf { it.isFinite() && it > 0.0 },
            opticalWholeFrameShiftPx = optSummary.wholeFrameShiftPx?.takeIf { it.isFinite() },
            opticalLocalDeltaP90Px = optSummary.localDeltaP90Px?.takeIf { it.isFinite() },
            opticalEdgesQuiet = optSummary.edgesQuiet,
            opticalClockDomain = optSummary.clockDomain,
            imuGyroExcursion = optSummary.imuGyroExcursion,
            opticalObservationIds = opticalObservationIds.distinct(),
            lumaBandsChanged = optSummary.lumaBandsChanged,
            exposureChanged = optSummary.exposureChanged,
            wifiComparison = wifiComparison,
            wifiObservationIds = wifiObservationIds.distinct(),
            comfortChanged = validChangedPairs.isNotEmpty(),
            comfortObservationIds = comfortIds,
            sourceHash = sourceHash,
            magneticRepeatabilityMet = repeatabilityMet,
            opticalPairedCentralMatches = optSummary.pairedCentralMatches,
            cutoffSeq = cutoffSeq
        )
        val cards = Rules.evaluate(ctx)
        val depIds = buildList {
            addAll(ctx.magneticObservationIds)
            if (comparison != null) addAll(comparison.matchedBaselineIds)
            if (effectiveRef != null) addAll(effectiveRef.referenceReadingIds)
            addAll(ctx.opticalObservationIds)
            addAll(ctx.wifiObservationIds)
            addAll(ctx.comfortObservationIds)
        }.distinct()

        return AssembledEvidence(
            context = ctx,
            cards = cards,
            cutoffSeq = cutoffSeq,
            dependencyIds = depIds,
            ruleVersion = Rules.RULE_VERSION
        )
    }
}

object Rules {
    const val RULE_VERSION = "rules-v1"

    fun evaluate(ctx: EvidenceContext): List<EvidenceCard> {
        val cards = mutableListOf<EvidenceCard>()

        // M1: Repeated matched magnetic change meeting repeatability, validated stillness, AND stable reference.
        if (ctx.magneticDeltaUt != null && ctx.magneticDeltaUt.isFinite() && abs(ctx.magneticDeltaUt) > 0.0 &&
            ctx.magneticRepeatabilityMet && ctx.imuStill && ctx.referenceStable == true
        ) {
            cards.add(
                EvidenceCard(
                    ruleId = "M1", ruleVersion = RULE_VERSION,
                    observationIds = ctx.magneticObservationIds, unit = "uT",
                    reliability = "matched_with_stable_reference",
                    explanation = "Magnetic total changed by ${"%+.3f".format(java.util.Locale.US, ctx.magneticDeltaUt)} uT while motion was quiet and the reference stayed within band.",
                    alternatives = listOf("local_magnetic_material", "geometry_or_pose", "handset_bias"),
                    unresolvedFactors = listOf("specific_physical_source_not_identified"),
                    nextAction = "Rotate handset in place, restore pose, and repeat both this point and the reference.",
                    spokenText = "Rule M1. Magnetic reading changed with quiet motion and a stable reference. Rotate in place, restore pose, and repeat both points."
                )
            )
        } else if (ctx.magneticDeltaUt != null && ctx.magneticDeltaUt.isFinite() && ctx.referenceStable == false) {
            cards.add(
                EvidenceCard(
                    ruleId = "UNRESOLVED_DRIFT", ruleVersion = RULE_VERSION,
                    observationIds = ctx.magneticObservationIds, unit = "uT",
                    reliability = "reference_moved",
                    explanation = "Cause unresolved: reference point also moved or was inconsistent, so magnetic change cannot be attributed to this location.",
                    alternatives = listOf("room_or_device_drift", "thermal_or_charging_shift"),
                    unresolvedFactors = listOf("drift_cause_unknown"),
                    nextAction = "Recheck this point and the centre reference under unchanged conditions.",
                    spokenText = "Cause unresolved. The reference point also moved. Recheck both this point and the reference."
                )
            )
        }

        // M2: Exploratory narrow 50 Hz fit (never identifies source; aliases possible).
        if (ctx.magneticFit50Ut != null && ctx.magneticFit50Ut.isFinite() &&
            ctx.magneticFitRateHz != null && ctx.magneticFitRateHz.isFinite() && ctx.magneticFitRateHz > 0.0
        ) {
            cards.add(
                EvidenceCard(
                    ruleId = "M2", ruleVersion = RULE_VERSION,
                    observationIds = ctx.magneticObservationIds, unit = "uT_rms",
                    reliability = "exploratory_alias_possible",
                    explanation = "Exploratory 50 Hz fit is ${"%.4f".format(java.util.Locale.US, ctx.magneticFit50Ut)} uT RMS at ${"%.1f".format(java.util.Locale.US, ctx.magneticFitRateHz)} samples/s. An oscillation, alias (such as 150 Hz) or processing effect could fit.",
                    alternatives = listOf("50hz_oscillation", "aliased_higher_frequency", "device_processing"),
                    unresolvedFactors = listOf("hardware_antialias_filter_unknown", "no_source_identification"),
                    nextAction = "Repeat at a genuinely different supported sample rate. Stability alone cannot identify a source.",
                    spokenText = "Rule M2. Exploratory 50 hertz fit recorded. Aliases are possible. Repeat at a different supported sample rate."
                )
            )
        }

        // O1: Whole-frame motion with gyro excursion (requires REALTIME camera clock match!).
        if (ctx.opticalWholeFrameShiftPx != null && ctx.opticalWholeFrameShiftPx.isFinite() &&
            ctx.opticalWholeFrameShiftPx > 0.5 &&
            ctx.imuGyroExcursion && ctx.opticalClockDomain == ClockDomain.CAMERA_REALTIME_NS
        ) {
            cards.add(
                EvidenceCard(
                    ruleId = "O1", ruleVersion = RULE_VERSION,
                    observationIds = ctx.opticalObservationIds, unit = "px",
                    reliability = "clock_aligned_realtime",
                    explanation = "Whole-frame image shift coincided with gyroscope excursion during a clock-aligned capture.",
                    alternatives = listOf("device_movement", "optical_stabilisation"),
                    unresolvedFactors = listOf("local_optical_signal_masked"),
                    nextAction = "Repeat with the phone firmly supported and the scene unchanged.",
                    spokenText = "Rule O1. Whole frame motion coincided with gyroscope movement. Repeat with the phone steady."
                )
            )
        }

        // O2: Local shift while edges stay quiet (and paired support sufficient when provided).
        val pairedOk = ctx.opticalPairedCentralMatches == null ||
            ctx.opticalPairedCentralMatches >= EvidenceAssembler.MIN_PAIRED_CENTRAL_MATCHES
        if (ctx.opticalLocalDeltaP90Px != null && ctx.opticalLocalDeltaP90Px.isFinite() &&
            ctx.opticalLocalDeltaP90Px > 0.0 && ctx.opticalEdgesQuiet && pairedOk
        ) {
            cards.add(
                EvidenceCard(
                    ruleId = "O2", ruleVersion = RULE_VERSION,
                    observationIds = ctx.opticalObservationIds, unit = "px",
                    reliability = "edges_quiet_experimental",
                    explanation = "Local apparent image residual changed by ${"%+.3f".format(java.util.Locale.US, ctx.opticalLocalDeltaP90Px)} px while border patches remained quiet.",
                    alternatives = listOf("local_motion", "compression_artifact", "refraction_candidate"),
                    unresolvedFactors = listOf("single_view_path_integrated_no_3d_ray"),
                    nextAction = "Repeat paired intervention and off-axis sham trials with verified locked settings.",
                    spokenText = "Rule O2. Local apparent image shift observed with quiet borders. Repeat intervention and sham controls."
                )
            )
        }

        // L1: Bands and exposure changes (never triggers Wi-Fi card, never claims flicker Hz).
        if (ctx.lumaBandsChanged && ctx.exposureChanged) {
            cards.add(
                EvidenceCard(
                    ruleId = "L1", ruleVersion = RULE_VERSION,
                    observationIds = ctx.opticalObservationIds, unit = "luma",
                    reliability = "exposure_changed",
                    explanation = "Row/column luma variation shifted alongside automatic exposure metadata changes.",
                    alternatives = listOf("lighting_variation", "automatic_exposure_control", "rolling_shutter_interaction"),
                    unresolvedFactors = listOf("no_line_timing_calibration_no_frequency_claim"),
                    nextAction = "Compare another capture under verified fixed exposure.",
                    spokenText = "Rule L1. Brightness bands changed along with camera exposure. Repeat under fixed exposure."
                )
            )
        }

        // W1: Comparable Wi-Fi signal and repeated rate loss (suppressed on stale/ineligible links!).
        val wc = ctx.wifiComparison
        if (wc != null && wc.trendEligible && wc.alternatives.contains("contention")) {
            cards.add(
                EvidenceCard(
                    ruleId = "W1", ruleVersion = RULE_VERSION,
                    observationIds = ctx.wifiObservationIds, unit = "Mbps",
                    reliability = "fresh_matched_link",
                    explanation = wc.explanation,
                    alternatives = listOf("shared_airtime_contention", "interference", "rate_adaptation"),
                    unresolvedFactors = listOf("phy_link_rate_not_app_throughput", "no_interference_source_id"),
                    nextAction = "Match traffic, link and band, then revisit both points.",
                    spokenText = "Rule W1. Wi-Fi signal held steady while receive rate fell. Match traffic and band, then revisit."
                )
            )
        }

        // C1: Comfort self-report preserved independently without sensor causation.
        if (ctx.comfortChanged) {
            cards.add(
                EvidenceCard(
                    ruleId = "C1", ruleVersion = RULE_VERSION,
                    observationIds = ctx.comfortObservationIds, unit = "unitless",
                    reliability = "self_report_preserved",
                    explanation = "Voluntary comfort rating changed. Preserved as entered without inferring an environmental or medical cause.",
                    alternatives = listOf("unmeasured_factors", "activity_or_time", "mixed_factors"),
                    unresolvedFactors = listOf("no_causal_sensor_link"),
                    nextAction = "Offer an optional paired diary entry later before viewing sensor values.",
                    spokenText = "Rule C1. Comfort rating change preserved without sensor attribution. You may add another voluntary entry later."
                )
            )
        }

        if (cards.isEmpty()) {
            cards.add(
                EvidenceCard(
                    ruleId = "UNRESOLVED", ruleVersion = RULE_VERSION,
                    observationIds = emptyList(), unit = "unitless",
                    reliability = "insufficient_evidence",
                    explanation = "Cause unresolved from current eligible observations.",
                    alternatives = listOf("insufficient_controls", "no_matched_change"),
                    unresolvedFactors = listOf("repeat_needed"),
                    nextAction = "Repeat the point and reference under matched pose and operating conditions.",
                    spokenText = "Cause unresolved. Repeat the point and reference under matched conditions."
                )
            )
        }
        return cards
    }
}

data class PointSurveyStatus(
    val pointId: String,
    val label: String,
    val accessible: Boolean,
    val isReference: Boolean,
    val isBoundary: Boolean = false,
    val hasRejectedAttempt: Boolean = false,
    val measuredCount: Int = 0,
    val hasDisagreement: Boolean = false,
    val gradientMagnitude: Double = 0.0,
    val lastVisitedNs: Long = 0L,
    val lastVisitedSeq: Long? = null,
    val controlOverdue: Boolean = false,
    val routeRequiredRetake: Boolean = false,
    val stopId: String? = null
)

data class NextPointRecommendation(
    val pointId: String?,
    val label: String?,
    val reason: String,
    val finished: Boolean,
    val roomId: String? = null,
    val passId: String? = null,
    val passRevision: Int? = null,
    val stopId: String? = null,
    val stabilityValidated: Boolean = false
)

/**
 * Deterministic next-point ranker (P10.02, W14):
 * 1. Filter inaccessible points first
 * 2. Missing, rejected, or overdue required reference controls
 * 3. Rejected non-control attempts
 * 4. Drifting reference
 * 5. Route-required retakes
 * 6. Accessible unmeasured points
 * 7. Exploratory periodic revisit (every 4th step, never overriding controls or active routes)
 * 8. Boundary or method disagreement
 * 9. Steep gradient
 * Tie-break: durable local order (lastVisitedSeq ?: lastVisitedNs), then stable pointId.
 */
object NextPoint {
    private val tieOrder = compareBy<PointSurveyStatus>({ it.lastVisitedSeq ?: it.lastVisitedNs }, { it.pointId })

    fun recommend(
        points: List<PointSurveyStatus>,
        referenceDrifting: Boolean,
        explorationStepCounter: Int = 0,
        stabilityValidated: Boolean = false,
        roomId: String? = null,
        passId: String? = null,
        passRevision: Int? = null,
        activeRouteInProgress: Boolean = false
    ): NextPointRecommendation {
        val accessible = points.filter { it.accessible }
        if (accessible.isEmpty()) {
            return NextPointRecommendation(
                pointId = null,
                label = null,
                reason = "No accessible points remain; finish survey partial.",
                finished = true,
                roomId = roomId,
                passId = passId,
                passRevision = passRevision,
                stopId = null,
                stabilityValidated = false
            )
        }
        val controlIssues = accessible
            .filter { it.isReference && (it.measuredCount == 0 || it.hasRejectedAttempt || it.controlOverdue) }
            .sortedWith(tieOrder)
        if (controlIssues.isNotEmpty()) {
            val p = controlIssues.first()
            val reason = when {
                p.hasRejectedAttempt -> "Resolve rejected required reference at ${p.label}."
                p.measuredCount == 0 -> "Capture required reference at ${p.label}."
                else -> "Recheck overdue required reference at ${p.label}."
            }
            return NextPointRecommendation(p.pointId, p.label, reason, false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        val rejected = accessible.filter { it.hasRejectedAttempt }.sortedWith(tieOrder)
        if (rejected.isNotEmpty()) {
            val p = rejected.first()
            return NextPointRecommendation(p.pointId, p.label, "Resolve rejected attempt at ${p.label}.", false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        if (referenceDrifting) {
            val ref = accessible.filter { it.isReference }.sortedWith(tieOrder).firstOrNull()
            if (ref != null) {
                return NextPointRecommendation(ref.pointId, ref.label, "Recheck drifting reference at ${ref.label}.", false, roomId, passId, passRevision, ref.stopId, stabilityValidated)
            }
        }
        val routeRetakes = accessible.filter { it.routeRequiredRetake }.sortedWith(tieOrder)
        if (routeRetakes.isNotEmpty()) {
            val p = routeRetakes.first()
            return NextPointRecommendation(p.pointId, p.label, "Complete route-required retake at ${p.label}.", false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        val unmeasured = accessible.filter { it.measuredCount == 0 }.sortedWith(tieOrder)
        if (unmeasured.isNotEmpty()) {
            val p = unmeasured.first()
            return NextPointRecommendation(p.pointId, p.label, "Measure accessible unvisited point ${p.label}.", false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        // Periodic exploration of least-recently visited accessible point.
        // Never overrides required controls, rejected attempts, drift, route retakes, or active route stops.
        if (explorationStepCounter % 4 == 3 && !activeRouteInProgress) {
            val p = accessible.sortedWith(tieOrder).first()
            return NextPointRecommendation(p.pointId, p.label, "Periodic exploration revisit at ${p.label}.", false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        val conflict = accessible.filter { it.hasDisagreement || it.isBoundary }
            .sortedWith(
                compareByDescending<PointSurveyStatus> { it.hasDisagreement }
                    .thenByDescending { it.gradientMagnitude }
                    .thenBy { it.lastVisitedSeq ?: it.lastVisitedNs }
                    .thenBy { it.pointId }
            )
        if (conflict.isNotEmpty()) {
            val p = conflict.first()
            val why = if (p.hasDisagreement) "Recheck disagreement at ${p.label}." else "Verify boundary point ${p.label}."
            return NextPointRecommendation(p.pointId, p.label, why, false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        val steep = accessible.filter { it.gradientMagnitude > 0.0 }
            .sortedWith(
                compareByDescending<PointSurveyStatus> { it.gradientMagnitude }
                    .thenBy { it.lastVisitedSeq ?: it.lastVisitedNs }
                    .thenBy { it.pointId }
            )
        if (steep.isNotEmpty()) {
            val p = steep.first()
            return NextPointRecommendation(p.pointId, p.label, "Direct check of steep gradient at ${p.label}.", false, roomId, passId, passRevision, p.stopId, stabilityValidated)
        }
        val finishReason = if (stabilityValidated) {
            "All accessible points are covered and stable under the validated control policy."
        } else {
            "All accessible points are covered; stability unknown until controls are validated."
        }
        return NextPointRecommendation(
            pointId = null,
            label = null,
            reason = finishReason,
            finished = true,
            roomId = roomId,
            passId = passId,
            passRevision = passRevision,
            stopId = null,
            stabilityValidated = stabilityValidated
        )
    }
}
