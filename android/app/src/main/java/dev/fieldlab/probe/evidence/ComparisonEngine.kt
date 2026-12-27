package dev.fieldlab.probe.evidence

import dev.fieldlab.probe.capture.FieldState
import kotlin.math.abs
import kotlin.math.max

/**
 * Comparable observation metadata enforced before subtracting (P04.09).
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
    val referenceRole: String? = null // "reference_start", "reference_mid", "reference_end"
)

data class ReferenceTrajectory(
    val startValue: Double?,
    val midValue: Double?,
    val endValue: Double?,
    val returnDelta: Double?, // end - start (never auto-subtracted without validated controls!)
    val spread: Double?,
    val count: Int,
    val stable: Boolean?, // null if insufficient controls or unvalidated threshold
    val note: String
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
    val attributionNote: String
)

/**
 * Implements P04.09-P04.12 strictly:
 * - Match before subtract across geometry, point, profile, mode, channel, unit, pose, height, conditions, revision.
 * - Exclude current, rejected, estimated, unavailable, duplicate, and future visits.
 * - Index = delta / max(1.4826 * MAD, validatedFloor), ONLY with >= 3 independent baselines and known positive floor.
 * - Show reference movement separately; never silently subtract drift!
 * - Descriptive only (alertsEnabled = false) until held-out false-alert policy passes.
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
        scaleRevision: String = "descriptive-only-v1"
    ): ComparisonOutcome {
        val refTraj = summarizeReference(referenceVisits, current.unit, referenceStabilityBand)
        val curVal = current.value
        if (curVal == null || !curVal.isFinite() ||
            current.fieldState == FieldState.UNAVAILABLE ||
            current.fieldState == FieldState.REJECTED ||
            current.fieldState == FieldState.ESTIMATED
        ) {
            return ComparisonOutcome(
                matched = false, mismatchReasons = listOf("current_not_eligible:${current.fieldState.name.lowercase()}"),
                unit = current.unit, currentValue = curVal, baselineMedian = null,
                matchedBaselineIds = emptyList(), matchedBaselineCount = 0,
                rawDelta = null, mad = null, robustScale = null, changeIndex = null,
                scaleRevision = scaleRevision, indexWithheldReason = "current_not_eligible",
                alertsEnabled = false, reference = refTraj,
                attributionNote = "Current visit is unavailable, rejected, or estimated."
            )
        }

        val mismatchReasons = mutableSetOf<String>()
        val matched = mutableListOf<ComparableVisitReading>()
        val seenVisits = mutableSetOf<String>()

        for (c in candidates) {
            if (c.visitId == current.visitId || c.readingId == current.readingId) continue
            if (c.isDuplicate || !seenVisits.add(c.visitId)) continue
            if (c.timestampNs >= current.timestampNs) {
                mismatchReasons.add("excluded_future_visit")
                continue
            }
            if (c.fieldState == FieldState.REJECTED || c.fieldState == FieldState.UNAVAILABLE || c.fieldState == FieldState.ESTIMATED) {
                continue
            }
            val cv = c.value
            if (cv == null || !cv.isFinite()) continue

            val reasons = checkCompatibility(current, c)
            if (reasons.isNotEmpty()) {
                mismatchReasons.addAll(reasons)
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
                attributionNote = "No matched prior visit available. Repeat this point to establish a baseline."
            )
        }

        val values = matched.map { it.value!! }
        val baseMed = MagneticQuality.median(values)
        val rawDelta = curVal - baseMed
        val mad = MagneticQuality.mad(values, baseMed)

        val floor = validatedRepeatabilityFloor?.takeIf { it.isFinite() && it > 0.0 }
        var robustScale: Double? = null
        var changeIndex: Double? = null
        var indexReason: String? = null
        when {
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

        val attrNote = buildString {
            append("Raw delta ${signedFmt(rawDelta)} ${current.unit} vs median of ${matched.size} matched visit(s).")
            when {
                refTraj.count < 2 -> append(" Reference movement unavailable; attribution withheld.")
                refTraj.stable == false -> append(" Reference moved ${signedFmt(refTraj.returnDelta ?: 0.0)} ${current.unit}; recheck both points before attributing change.")
                refTraj.stable == true -> append(" Reference return ${signedFmt(refTraj.returnDelta ?: 0.0)} ${current.unit} stayed within control band.")
                else -> append(" Reference delta ${signedFmt(refTraj.returnDelta ?: 0.0)} ${current.unit} shown separately (stability band not yet validated).")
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
            attributionNote = attrNote
        )
    }

    fun checkCompatibility(a: ComparableVisitReading, b: ComparableVisitReading): List<String> = buildList {
        if (a.roomId != b.roomId) add("room_mismatch")
        if (a.geometryRev != b.geometryRev) add("geometry_rev_mismatch")
        if (a.pointId != b.pointId) add("point_mismatch")
        if (a.profileId != b.profileId) add("device_profile_mismatch")
        if (a.mode != b.mode) add("mode_mismatch")
        if (a.quantity != b.quantity) add("quantity_mismatch")
        if (a.unit != b.unit) add("unit_mismatch")
        if (a.pose != b.pose) add("pose_mismatch")
        if (a.heightConvention != b.heightConvention) add("height_mismatch")
        if (a.conditionsSignature != b.conditionsSignature) add("conditions_mismatch")
        if (a.processingRev != b.processingRev) add("processing_rev_mismatch")
    }

    fun summarizeReference(
        refs: List<ComparableVisitReading>,
        unit: String,
        stabilityBand: Double?
    ): ReferenceTrajectory {
        val valid = refs.filter {
            it.unit == unit && it.value != null && it.value.isFinite() &&
                it.fieldState != FieldState.UNAVAILABLE && it.fieldState != FieldState.REJECTED && it.fieldState != FieldState.ESTIMATED
        }.sortedBy { it.timestampNs }
        if (valid.isEmpty()) {
            return ReferenceTrajectory(null, null, null, null, null, 0, null, "Reference unavailable")
        }
        if (valid.size == 1) {
            return ReferenceTrajectory(valid.first().value, null, null, null, 0.0, 1, null, "Single reference visit only; return unavailable")
        }
        val startVal = valid.firstOrNull { it.referenceRole == "reference_start" }?.value ?: valid.first().value
        val midVal = valid.firstOrNull { it.referenceRole == "reference_mid" }?.value
            ?: if (valid.size >= 3) valid[valid.size / 2].value else null
        val endVal = valid.firstOrNull { it.referenceRole == "reference_end" }?.value ?: valid.last().value
        val retDelta = if (startVal != null && endVal != null) endVal - startVal else null
        val vals = valid.map { it.value!! }
        val spread = vals.max() - vals.min()
        val stable = if (retDelta != null && stabilityBand != null && stabilityBand > 0.0) {
            abs(retDelta) <= stabilityBand && spread <= stabilityBand * 1.5
        } else null
        val note = when (stable) {
            true -> "Reference stayed within +/-${"%.2f".format(java.util.Locale.US, stabilityBand)} $unit"
            false -> "Reference moved ${signedFmt(retDelta ?: 0.0)} $unit (exceeds band)"
            null -> "Reference delta ${signedFmt(retDelta ?: 0.0)} $unit (uncalibrated)"
        }
        return ReferenceTrajectory(startVal, midVal, endVal, retDelta, spread, valid.size, stable, note)
    }

    private fun signedFmt(v: Double): String =
        "%+.3f".format(java.util.Locale.US, v)
}
