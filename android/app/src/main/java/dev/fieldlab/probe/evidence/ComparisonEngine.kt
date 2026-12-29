package dev.fieldlab.probe.evidence

import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.data.StrictJson
import kotlin.math.abs
import kotlin.math.max

enum class ReferenceStatus {
    UNKNOWN,
    INSUFFICIENT,
    STABLE,
    MOVED,
    INCONSISTENT
}

enum class ReferenceScope {
    AS_OF_CUTOFF,
    RETROSPECTIVE_COMPLETE_PASS
}

/**
 * Comparable observation metadata enforced before subtracting (P04.09 / W05).
 * Order across visits uses durable sequence (`sourceSeq` / `timestampNs`), never wall clock alone.
 * Unknown context is strictly distinct from equal context.
 */
data class ComparableVisitReading(
    val readingId: String,
    val visitId: String,
    val roomId: String,
    val geometryRev: Int,
    val pointId: String,
    val profileId: String,
    val mode: String,
    val quantity: String,
    val unit: String,
    val pose: String,
    val heightConvention: String,
    val conditionsSignature: String,
    val processingRev: String,
    val fieldState: FieldState,
    val value: Double?,
    val timestampNs: Long,
    val isDuplicate: Boolean = false,
    val isReference: Boolean = false,
    val referenceRole: String? = null, // "reference_start", "reference_mid", "reference_end"
    val profileVerified: Boolean = true,
    val handsetMarker: String = "bottom-centre-usb-port",
    val heightMm: Int? = null,
    val mounting: String = "resting-flat",
    val surfaceLabel: String = "table-or-tripod",
    val sourceSeq: Long? = null,
    val lineageId: String = "local_default",
    val passId: String? = null,
    val stopId: String? = null,
    val stopOrdinal: Int = 0,
    val epoch: Int = 1,
    val passDirection: String = "single",
    val contextKnown: Boolean = true,
    val settingsRev: Int = 1,
    val qualification: QualificationLevel = QualificationLevel.QUALIFIED,
    val baselineEligible: Boolean = true,
    val referenceEligible: Boolean = true,
    val createdWallMs: Long = 0L
) {
    /** Effective monotonic sequence within lineage: sourceSeq when present, else timestampNs. */
    val effectiveOrder: Long get() = sourceSeq ?: timestampNs
}

data class ComparisonRequest(
    val currentReadingId: String,
    val sourceScope: String = "local",
    val cutoffOrder: Long? = null,
    val explicitBaselineReadingIds: Set<String>? = null, // null = all eligible earlier visits
    val referenceScope: ReferenceScope = ReferenceScope.AS_OF_CUTOFF,
    val allowDescriptiveUnvalidated: Boolean = false,
    val policyRev: String = EligibilityPolicy.DEFAULT_POLICY_REV
)

data class ReferenceTrajectory(
    val startValue: Double?,
    val midValue: Double?,
    val endValue: Double?,
    val returnDelta: Double?, // end - start (never auto-subtracted!)
    val midExcursion: Double?, // mid - start (visible even if end == start!)
    val spread: Double?,
    val count: Int,
    val stable: Boolean?, // null if insufficient controls or unvalidated threshold
    val status: ReferenceStatus = ReferenceStatus.UNKNOWN,
    val scopeUsed: ReferenceScope = ReferenceScope.AS_OF_CUTOFF,
    val referenceReadingIds: List<String> = emptyList(),
    val note: String
)

data class AbaContrastSummary(
    val stopA1VisitId: String,
    val stopBVisitId: String,
    val stopA2VisitId: String,
    val labelA: String,
    val labelB: String,
    val unit: String,
    val valueA1: Double,
    val valueB: Double,
    val valueA2: Double,
    val bMinusFirstA: Double,
    val lastAMinusFirstA: Double
)

data class ComparisonOutcome(
    val matched: Boolean,
    val mismatchReasons: List<String>,
    val unit: String,
    val currentValue: Double?,
    val baselineMedian: Double?,
    val matchedBaselineIds: List<String>,
    val matchedBaselineCount: Int,
    val rawDelta: Double?,
    val mad: Double?,
    val robustScale: Double?,
    val changeIndex: Double?, // null unless >=3 independent baselines AND positive validated floor!
    val scaleRevision: String,
    val indexWithheldReason: String?,
    val alertsEnabled: Boolean, // P04.12: false until held-out unchanged surveys calibrate false-alert rate
    val reference: ReferenceTrajectory,
    val attributionNote: String,
    val descriptiveOnly: Boolean = false,
    val pairedDirectionsPresent: Boolean = false,
    val autoDriftSubtracted: Boolean = false
)

/**
 * Implements P04.09-P04.12 & W05 strictly:
 * - Match before subtract across room, geometry, point, verified profile, lineage, mode, channel,
 *   unit, pose, handset marker, height, mounting, surface, structured conditions (excluding pass direction),
 *   settings revision, and processing revision.
 * - Unknown context is never treated as equal.
 * - Pass direction is a separate field so forward/reverse pairs match when physical conditions match.
 * - References are scoped to the selected pass and epoch (as-of cutoff or labelled retrospective view),
 *   using explicit roles and ordinal positions rather than pulling all room visits.
 * - Index = delta / max(1.4826 * MAD, validatedFloor), ONLY with >= 3 independent baselines and known positive floor.
 * - Never auto-subtracts drift (`autoDriftSubtracted = false`, `alertsEnabled = false`).
 */
object ComparisonEngine {
    const val MIN_BASELINES_FOR_INDEX = 3
    const val MAD_TO_SIGMA = 1.4826

    fun compare(
        current: ComparableVisitReading,
        candidates: List<ComparableVisitReading>,
        referenceVisits: List<ComparableVisitReading> = emptyList(),
        validatedRepeatabilityFloor: Double? = null,
        referenceStabilityBand: Double? = null,
        scaleRevision: String = "descriptive-only-v1",
        request: ComparisonRequest = ComparisonRequest(current.readingId)
    ): ComparisonOutcome {
        val cutoff = request.cutoffOrder ?: current.effectiveOrder
        val scopedRefs = filterScopedReferences(current, referenceVisits, cutoff, request.referenceScope, request.allowDescriptiveUnvalidated)
        val refTraj = summarizeReference(scopedRefs, current.unit, referenceStabilityBand, request.referenceScope)

        val curVal = current.value
        val currentDisallowed = curVal == null || !curVal.isFinite() ||
            current.fieldState == FieldState.UNAVAILABLE ||
            current.fieldState == FieldState.REJECTED ||
            current.fieldState == FieldState.ESTIMATED ||
            current.qualification == QualificationLevel.REJECTED ||
            current.qualification == QualificationLevel.UNAVAILABLE ||
            (!request.allowDescriptiveUnvalidated && !current.baselineEligible && current.qualification != QualificationLevel.QUALIFIED)

        if (currentDisallowed) {
            val why = if (current.qualification == QualificationLevel.DIAGNOSTIC_ONLY && !request.allowDescriptiveUnvalidated) {
                "current_diagnostic_only"
            } else {
                "current_not_eligible:${current.fieldState.name.lowercase()}"
            }
            return ComparisonOutcome(
                matched = false, mismatchReasons = listOf(why),
                unit = current.unit, currentValue = curVal, baselineMedian = null,
                matchedBaselineIds = emptyList(), matchedBaselineCount = 0,
                rawDelta = null, mad = null, robustScale = null, changeIndex = null,
                scaleRevision = scaleRevision, indexWithheldReason = why,
                alertsEnabled = false, reference = refTraj,
                attributionNote = "Current visit is unavailable, rejected, estimated, or diagnostic-only."
            )
        }

        val mismatchReasons = mutableSetOf<String>()
        val matched = mutableListOf<ComparableVisitReading>()
        val seenVisits = mutableSetOf<String>()
        val seenPassStopIndependence = mutableSetOf<String>()

        for (c in candidates) {
            if (c.visitId == current.visitId || c.readingId == current.readingId) continue
            if (request.explicitBaselineReadingIds != null && c.readingId !in request.explicitBaselineReadingIds) continue
            if (c.isDuplicate || !seenVisits.add(c.visitId)) continue
            if (c.effectiveOrder >= cutoff) {
                mismatchReasons.add("excluded_future_visit")
                continue
            }
            if (c.fieldState == FieldState.REJECTED || c.fieldState == FieldState.UNAVAILABLE || c.fieldState == FieldState.ESTIMATED ||
                c.qualification == QualificationLevel.REJECTED || c.qualification == QualificationLevel.UNAVAILABLE
            ) {
                continue
            }
            if (!request.allowDescriptiveUnvalidated && !c.baselineEligible && c.qualification != QualificationLevel.QUALIFIED) {
                mismatchReasons.add("excluded_diagnostic_only")
                continue
            }
            val cv = c.value
            if (cv == null || !cv.isFinite()) continue

            val reasons = checkCompatibility(current, c, allowUnverifiedProfile = request.allowDescriptiveUnvalidated)
            if (reasons.isNotEmpty()) {
                mismatchReasons.addAll(reasons)
                continue
            }
            // Do not inflate independence by counting multiple retakes of the exact same stop.
            if (c.stopId != null && !seenPassStopIndependence.add(c.stopId)) {
                mismatchReasons.add("excluded_duplicate_stop_retake")
                continue
            }
            matched.add(c)
        }

        if (matched.isEmpty()) {
            return ComparisonOutcome(
                matched = false,
                mismatchReasons = if (mismatchReasons.isEmpty()) listOf("no_prior_baseline") else mismatchReasons.sorted(),
                unit = current.unit, currentValue = curVal, baselineMedian = null,
                matchedBaselineIds = emptyList(), matchedBaselineCount = 0,
                rawDelta = null, mad = null, robustScale = null, changeIndex = null,
                scaleRevision = scaleRevision, indexWithheldReason = "no_matched_baseline",
                alertsEnabled = false, reference = refTraj,
                attributionNote = "No matched prior visit available. Repeat this point under matched conditions to establish a baseline."
            )
        }

        val values = matched.map { it.value!! }
        val baseMed = MagneticQuality.median(values)
        val rawDelta = curVal!! - baseMed
        val mad = MagneticQuality.mad(values, baseMed)
        val isDescriptiveOnly = current.qualification != QualificationLevel.QUALIFIED ||
            !current.profileVerified ||
            matched.any { it.qualification != QualificationLevel.QUALIFIED || !it.profileVerified }

        val floor = validatedRepeatabilityFloor?.takeIf { it.isFinite() && it > 0.0 }
        var robustScale: Double? = null
        var changeIndex: Double? = null
        var indexReason: String? = null
        when {
            isDescriptiveOnly -> {
                indexReason = "unvalidated_diagnostic_only"
            }
            matched.size < MIN_BASELINES_FOR_INDEX -> {
                indexReason = "fewer_than_3_baselines"
            }
            floor == null -> {
                indexReason = "repeatability_floor_unknown"
            }
            else -> {
                val scale = max(MAD_TO_SIGMA * mad, floor)
                robustScale = scale
                changeIndex = rawDelta / scale
            }
        }

        val directions = (matched.map { it.passDirection } + current.passDirection).filter { it == "forward" || it == "reverse" }.distinct()
        val pairedDirections = directions.size == 2

        val attrNote = buildString {
            if (isDescriptiveOnly) append("Descriptive contrast only (unvalidated policy): ")
            append("Raw delta ${signedFmt(rawDelta)} ${current.unit} vs median of ${matched.size} matched visit(s).")
            when (refTraj.status) {
                ReferenceStatus.UNKNOWN, ReferenceStatus.INSUFFICIENT ->
                    append(" Reference movement unavailable; local attribution withheld.")
                ReferenceStatus.MOVED, ReferenceStatus.INCONSISTENT ->
                    append(" Reference moved ${signedFmt(refTraj.returnDelta ?: 0.0)} ${current.unit}; recheck both points before attributing change.")
                ReferenceStatus.STABLE ->
                    append(" Reference return ${signedFmt(refTraj.returnDelta ?: 0.0)} ${current.unit} stayed within control band.")
            }
            if (refTraj.midExcursion != null && abs(refTraj.midExcursion) > (referenceStabilityBand ?: Double.POSITIVE_INFINITY)) {
                append(" Mid-pass reference excursion ${signedFmt(refTraj.midExcursion)} ${current.unit} recorded.")
            }
            if (indexReason != null) append(" Index withheld ($indexReason).")
        }

        return ComparisonOutcome(
            matched = true,
            mismatchReasons = mismatchReasons.sorted(),
            unit = current.unit,
            currentValue = curVal,
            baselineMedian = baseMed,
            matchedBaselineIds = matched.map { it.readingId },
            matchedBaselineCount = matched.size,
            rawDelta = rawDelta,
            mad = mad,
            robustScale = robustScale,
            changeIndex = changeIndex,
            scaleRevision = scaleRevision,
            indexWithheldReason = indexReason,
            alertsEnabled = false,
            reference = refTraj,
            attributionNote = attrNote,
            descriptiveOnly = isDescriptiveOnly,
            pairedDirectionsPresent = pairedDirections,
            autoDriftSubtracted = false
        )
    }

    fun checkCompatibility(
        a: ComparableVisitReading,
        b: ComparableVisitReading,
        allowUnverifiedProfile: Boolean = false
    ): List<String> = buildList {
        if (!a.contextKnown || !b.contextKnown) add("context_unknown")
        if (a.roomId != b.roomId) add("room_mismatch")
        if (a.geometryRev != b.geometryRev) add("geometry_rev_mismatch")
        if (a.pointId != b.pointId) add("point_mismatch")
        if (a.lineageId != b.lineageId) add("acquisition_lineage_mismatch")
        if (a.profileId != b.profileId) add("device_profile_mismatch")
        if (!allowUnverifiedProfile && (!a.profileVerified || !b.profileVerified)) add("unverified_device_profile")
        if (a.mode != b.mode) add("mode_mismatch")
        if (a.quantity != b.quantity) add("quantity_mismatch")
        if (a.unit != b.unit) add("unit_mismatch")
        if (a.pose == "unknown" || b.pose == "unknown" || a.pose != b.pose) add("pose_mismatch")
        if (a.handsetMarker == "unknown" || b.handsetMarker == "unknown" || a.handsetMarker != b.handsetMarker) add("marker_mismatch")
        if (a.heightMm != b.heightMm || a.heightConvention == "unknown" || b.heightConvention == "unknown" || a.heightConvention != b.heightConvention) {
            add("height_mismatch")
        }
        if (a.mounting != b.mounting || a.surfaceLabel != b.surfaceLabel) add("surface_or_mounting_mismatch")
        if (a.settingsRev != b.settingsRev) add("settings_rev_mismatch")
        if (a.processingRev != b.processingRev) add("processing_rev_mismatch")
        if (!conditionsCompatible(a.conditionsSignature, b.conditionsSignature)) add("conditions_mismatch")
    }

    /**
     * Compares operating conditions structurally while ignoring route/pass direction keys,
     * so forward and reverse passes with matched physical conditions remain comparable (W05.3).
     */
    fun conditionsCompatible(sigA: String, sigB: String): Boolean {
        if (sigA == sigB) return true
        val mapA = parseConditionsIgnoringPass(sigA)
        val mapB = parseConditionsIgnoringPass(sigB)
        return if (mapA != null && mapB != null) mapA == mapB else false
    }

    private fun parseConditionsIgnoringPass(raw: String): Map<String, Any?>? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val parsed = StrictJson.parseObject(trimmed)
            parsed.filterKeys { it != "pass" && it != "route" && it != "direction" && it != "pass_direction" }
        } catch (_: Throwable) {
            null
        }
    }

    private fun filterScopedReferences(
        current: ComparableVisitReading,
        refs: List<ComparableVisitReading>,
        cutoff: Long,
        scope: ReferenceScope,
        allowDescriptive: Boolean
    ): List<ComparableVisitReading> {
        return refs.filter { r ->
            if (!r.isReference) return@filter false
            if (r.roomId != current.roomId || r.geometryRev != current.geometryRev) return@filter false
            if (r.unit != current.unit) return@filter false
            if (r.epoch != current.epoch) return@filter false
            if (current.passId != null && r.passId != current.passId) return@filter false
            if (r.fieldState == FieldState.UNAVAILABLE || r.fieldState == FieldState.REJECTED || r.fieldState == FieldState.ESTIMATED) return@filter false
            if (!allowDescriptive && !r.referenceEligible && r.qualification != QualificationLevel.QUALIFIED) return@filter false
            when (scope) {
                ReferenceScope.AS_OF_CUTOFF -> r.effectiveOrder <= cutoff
                ReferenceScope.RETROSPECTIVE_COMPLETE_PASS -> current.passId != null && r.passId == current.passId
            }
        }
    }

    fun summarizeReference(
        refs: List<ComparableVisitReading>,
        unit: String,
        stabilityBand: Double?,
        scope: ReferenceScope = ReferenceScope.AS_OF_CUTOFF
    ): ReferenceTrajectory {
        val valid = refs.filter {
            it.unit == unit && it.value != null && it.value.isFinite() &&
                it.fieldState != FieldState.UNAVAILABLE && it.fieldState != FieldState.REJECTED && it.fieldState != FieldState.ESTIMATED
        }.sortedWith(compareBy({ it.stopOrdinal }, { it.effectiveOrder }))
        if (valid.isEmpty()) {
            return ReferenceTrajectory(
                null, null, null, null, null, null, 0, null,
                ReferenceStatus.UNKNOWN, scope, emptyList(), "Reference unavailable"
            )
        }
        val startRec = valid.firstOrNull { it.referenceRole == "reference_start" } ?: valid.first()
        val midRec = valid.firstOrNull { it.referenceRole == "reference_mid" }
        val endRec = valid.firstOrNull { it.referenceRole == "reference_end" }
            ?: if (valid.size >= 2 && valid.last().readingId != startRec.readingId) valid.last() else null

        val startVal = startRec.value
        val midVal = midRec?.value
        val endVal = endRec?.value
        val vals = valid.map { it.value!! }
        val spread = vals.max() - vals.min()
        val ids = valid.map { it.readingId }

        if (valid.size == 1 || endVal == null) {
            return ReferenceTrajectory(
                startVal, midVal, endVal, null,
                if (startVal != null && midVal != null) midVal - startVal else null,
                spread, valid.size, null, ReferenceStatus.INSUFFICIENT, scope, ids,
                if (valid.size == 1) "Single reference visit only; return unavailable" else "Reference end return missing"
            )
        }

        val retDelta = endVal - startVal!!
        val midExcursion = midVal?.let { it - startVal }
        val band = stabilityBand?.takeIf { it.isFinite() && it > 0.0 }
        val status: ReferenceStatus
        val stable: Boolean?
        if (band == null) {
            status = ReferenceStatus.UNKNOWN
            stable = null
        } else {
            val endMoved = abs(retDelta) > band
            val midMoved = midExcursion != null && abs(midExcursion) > band
            when {
                endMoved -> {
                    status = ReferenceStatus.MOVED
                    stable = false
                }
                midMoved -> {
                    status = ReferenceStatus.INCONSISTENT
                    stable = false
                }
                else -> {
                    status = ReferenceStatus.STABLE
                    stable = true
                }
            }
        }
        val scopePrefix = if (scope == ReferenceScope.RETROSPECTIVE_COMPLETE_PASS) "[Retrospective pass] " else ""
        val note = scopePrefix + when (status) {
            ReferenceStatus.STABLE -> "Reference stayed within +/-${"%.2f".format(java.util.Locale.US, band)} $unit"
            ReferenceStatus.MOVED -> "Reference moved ${signedFmt(retDelta)} $unit (exceeds band)"
            ReferenceStatus.INCONSISTENT -> "Mid-pass excursion ${signedFmt(midExcursion ?: 0.0)} $unit exceeded band even though return was ${signedFmt(retDelta)} $unit"
            ReferenceStatus.INSUFFICIENT -> "Insufficient reference controls"
            ReferenceStatus.UNKNOWN -> "Reference delta ${signedFmt(retDelta)} $unit (uncalibrated)"
        }
        return ReferenceTrajectory(startVal, midVal, endVal, retDelta, midExcursion, spread, valid.size, stable, status, scope, ids, note)
    }

    /** Computes distinct Quick A-B-A contrasts (F08): B - first A and last A - first A separately. */
    fun computeAbaContrast(
        stopA1: ComparableVisitReading,
        stopB: ComparableVisitReading,
        stopA2: ComparableVisitReading,
        labelA: String,
        labelB: String
    ): AbaContrastSummary? {
        if (stopA1.unit != stopB.unit || stopA1.unit != stopA2.unit) return null
        val a1 = stopA1.value?.takeIf { it.isFinite() } ?: return null
        val b = stopB.value?.takeIf { it.isFinite() } ?: return null
        val a2 = stopA2.value?.takeIf { it.isFinite() } ?: return null
        return AbaContrastSummary(
            stopA1VisitId = stopA1.visitId,
            stopBVisitId = stopB.visitId,
            stopA2VisitId = stopA2.visitId,
            labelA = labelA,
            labelB = labelB,
            unit = stopA1.unit,
            valueA1 = a1,
            valueB = b,
            valueA2 = a2,
            bMinusFirstA = b - a1,
            lastAMinusFirstA = a2 - a1
        )
    }

    private fun signedFmt(v: Double): String =
        "%+.3f".format(java.util.Locale.US, v)
}
