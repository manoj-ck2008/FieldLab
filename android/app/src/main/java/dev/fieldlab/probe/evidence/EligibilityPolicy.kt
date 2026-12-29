package dev.fieldlab.probe.evidence

import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.nativecore.QualityBits
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.FailureCategory
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.MagGate

enum class QualificationLevel {
    QUALIFIED,
    DIAGNOSTIC_ONLY,
    REJECTED,
    UNAVAILABLE
}

data class StreamQualityFacts(
    val sampleCount: Int,
    val droppedMagCount: Int,
    val lateMagCount: Int,
    val overflowed: Boolean,
    val backwardReceiptCount: Int,
    val imuOverflowed: Boolean,
    val droppedImuCount: Int,
    val firstEventRelNs: Long?,
    val lastEventRelNs: Long?,
    val minReceiptLatencyNs: Long?,
    val maxReceiptLatencyNs: Long?,
    val optionalStreamFailures: Map<String, String>
) {
    companion object {
        fun fromFrozen(frozen: FrozenVisit): StreamQualityFacts {
            val lats = frozen.copyReceiptLatenciesNs()
            return StreamQualityFacts(
                sampleCount = frozen.sampleCount,
                droppedMagCount = frozen.droppedMagCount,
                lateMagCount = frozen.lateMagCount,
                overflowed = frozen.overflowed,
                backwardReceiptCount = frozen.backwardReceiptCount,
                imuOverflowed = frozen.imuOverflowed,
                droppedImuCount = frozen.droppedImuCount,
                firstEventRelNs = frozen.firstEventRelNs,
                lastEventRelNs = frozen.lastEventRelNs,
                minReceiptLatencyNs = lats.minOrNull(),
                maxReceiptLatencyNs = lats.maxOrNull(),
                optionalStreamFailures = frozen.optionalStreamFailures
            )
        }
    }
}

data class ChannelDecision(
    val quantity: String,
    val unit: String,
    val fieldState: FieldState,
    val origin: OriginKind,
    val value: Double?,
    val spreadQ10: Double? = null,
    val spreadQ90: Double? = null,
    val mad: Double? = null,
    val sampleCount: Int = 0,
    val usableSpanNs: Long = 0L,
    val qualityFlags: Int = 0,
    val qualification: QualificationLevel,
    val mapEligible: Boolean,
    val baselineEligible: Boolean,
    val referenceEligible: Boolean,
    val fitEligible: Boolean,
    val descriptiveContrastAllowed: Boolean,
    val reasons: List<String>,
    val coverageFraction: Double?,
    val motionStatus: StillnessStatus,
    val supportProvenance: String
) {
    init {
        if (fieldState == FieldState.UNAVAILABLE || fieldState == FieldState.REJECTED) {
            require(value == null) { "Unavailable or rejected channel $quantity must have null value" }
            require(reasons.isNotEmpty()) { "Unavailable or rejected channel $quantity requires at least one reason" }
        }
        if (mapEligible || baselineEligible || referenceEligible) {
            require(qualification == QualificationLevel.QUALIFIED && value != null && value.isFinite()) {
                "Positive inclusion flag requires QUALIFIED finite channel ($quantity)"
            }
        }
    }

    val primaryReason: String? get() = reasons.firstOrNull()
}

data class ReviewedVisitBundle(
    val policyRevision: String,
    val request: CaptureRequest,
    val analysis: AnalysisResult,
    val motion: MotionScreenResult,
    val streamFacts: StreamQualityFacts,
    val visitDecision: String, // "accepted", "rejected", "unavailable", "partial"
    val visitReason: String?,
    val channels: List<ChannelDecision>,
    val vibrationDecision: ChannelDecision?,
    val alertsEnabled: Boolean = false
) {
    val totalChannel: ChannelDecision? get() = channels.firstOrNull { it.quantity == "magnetic_total_median" }
    val fitChannel: ChannelDecision? get() = channels.firstOrNull { it.quantity == "magnetic_50hz_fit" }
}

/**
 * Pure deterministic per-channel eligibility policy (W03 / P04.01-P04.05).
 * Reads no clocks, global counters, or database state.
 * The exact decision produced here governs Review, storage, maps, comparisons, cards, and exports.
 */
object EligibilityPolicy {
    const val DEFAULT_POLICY_REV = "eligibility-v1"

    fun evaluate(
        request: CaptureRequest,
        native: AnalysisResult,
        motion: MotionScreenResult,
        streamFacts: StreamQualityFacts,
        profileVerified: Boolean,
        policyRevision: String = DEFAULT_POLICY_REV
    ): ReviewedVisitBundle {
        val reasons = mutableListOf<String>()
        val expectedSpan = request.recordNs.coerceAtLeast(1L).toDouble()
        val coverage = if (native.spanNs > 0L) (native.spanNs.toDouble() / expectedSpan).coerceIn(0.0, 1.0) else 0.0

        val structuralFailed = native.failure != FailureCategory.NONE ||
            native.gate == MagGate.INVALID ||
            streamFacts.overflowed ||
            native.totalMedianUt == null ||
            !native.totalMedianUt.isFinite()

        val flagsUnknown = (native.qualityFlags and QualityBits.FLAGS_UNAVAILABLE) != 0
        val unreliableAcc = native.unreliableCount > 0 || (native.qualityFlags and QualityBits.UNRELIABLE) != 0
        val handlingOrClip = motion.overallStatus == StillnessStatus.HANDLING_DETECTED ||
            motion.overallStatus == StillnessStatus.CLIPPED_OR_INVALID
        val stillnessUnverified = motion.overallStatus == StillnessStatus.STILLNESS_UNVERIFIED || !motion.policyValidated
        val unknownAccOnly = native.unknownAccuracyCount > 0 || (native.qualityFlags and QualityBits.UNKNOWN_ACCURACY) != 0
        val lowCoverage = coverage < 0.75

        if (structuralFailed) {
            reasons.add(
                when {
                    streamFacts.overflowed -> "buffer_overflow"
                    native.failure != FailureCategory.NONE -> native.failure.name.lowercase()
                    else -> "invalid_samples"
                }
            )
            val rejTotal = ChannelDecision(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.REJECTED,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = null,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = QualificationLevel.REJECTED,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = false,
                reasons = reasons.toList(),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision}"
            )
            val unavailFit = ChannelDecision(
                quantity = "magnetic_50hz_fit",
                unit = "uT_rms",
                fieldState = FieldState.UNAVAILABLE,
                origin = OriginKind.DERIVED_SUMMARY,
                value = null,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = QualificationLevel.UNAVAILABLE,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = false,
                reasons = listOf("structural_failure"),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision}"
            )
            return ReviewedVisitBundle(
                policyRevision = policyRevision,
                request = request,
                analysis = native,
                motion = motion,
                streamFacts = streamFacts,
                visitDecision = "rejected",
                visitReason = reasons.first(),
                channels = listOf(rejTotal, unavailFit),
                vibrationDecision = null
            )
        }

        if (handlingOrClip) {
            reasons.addAll(motion.reasons.ifEmpty { listOf(motion.overallStatus.name.lowercase()) })
        }
        if (unreliableAcc) reasons.add("unreliable_compass_accuracy_0")
        if (flagsUnknown) reasons.add("native_quality_flags_unavailable")
        if (lowCoverage) reasons.add("incomplete_window_coverage")
        if (streamFacts.imuOverflowed) reasons.add("imu_buffer_overflow")
        if (streamFacts.backwardReceiptCount > 0) reasons.add("backward_receipt_clock_diagnostic")
        if (unknownAccOnly) reasons.add("unknown_accuracy_metadata_unverified")

        val totalHardRejected = handlingOrClip || unreliableAcc || flagsUnknown || lowCoverage || streamFacts.imuOverflowed

        val totalChannel = if (totalHardRejected) {
            // Excluded from map, baseline, reference, and automated cards; null numeric state prevents accidental use.
            ChannelDecision(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.REJECTED,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = null,
                spreadQ10 = native.totalQ10Ut,
                spreadQ90 = native.totalQ90Ut,
                mad = native.totalMadUt,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = QualificationLevel.REJECTED,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = false,
                reasons = reasons.distinct(),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision};motion:${motion.policyRevision}"
            )
        } else if (stillnessUnverified || !profileVerified || unknownAccOnly) {
            val diagReasons = buildList {
                addAll(reasons)
                if (stillnessUnverified) addAll(motion.reasons.ifEmpty { listOf("stillness_unverified") })
                if (!profileVerified) add("device_profile_unverified")
            }.distinct()
            // Genuine value (including 0.0) preserved as diagnostic_only; excluded from qualified baselines/maps/alerts.
            ChannelDecision(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.DERIVED,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = native.totalMedianUt,
                spreadQ10 = native.totalQ10Ut,
                spreadQ90 = native.totalQ90Ut,
                mad = native.totalMadUt,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = QualificationLevel.DIAGNOSTIC_ONLY,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = true,
                reasons = diagReasons,
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision};motion:${motion.policyRevision}"
            )
        } else {
            // All independent total requirements passed (even if 50 Hz fit was withheld for slow rate!).
            ChannelDecision(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.DERIVED,
                origin = OriginKind.DERIVED_SUMMARY,
                value = native.totalMedianUt,
                spreadQ10 = native.totalQ10Ut,
                spreadQ90 = native.totalQ90Ut,
                mad = native.totalMadUt,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = QualificationLevel.QUALIFIED,
                mapEligible = true,
                baselineEligible = true,
                referenceEligible = true,
                fitEligible = false,
                descriptiveContrastAllowed = true,
                reasons = reasons.distinct(),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision};motion:${motion.policyRevision}"
            )
        }

        // Independent exploratory 50 Hz fit channel (slow sampling alone withholds fit without erasing total).
        val fitPass = !totalHardRejected && native.gate == MagGate.OK && native.fit50HzUt != null && native.fit50HzUt.isFinite()
        val fitChannel = if (fitPass) {
            val fitQual = if (totalChannel.qualification == QualificationLevel.QUALIFIED) {
                QualificationLevel.QUALIFIED
            } else {
                QualificationLevel.DIAGNOSTIC_ONLY
            }
            ChannelDecision(
                quantity = "magnetic_50hz_fit",
                unit = "uT_rms",
                fieldState = FieldState.DERIVED,
                origin = OriginKind.DERIVED_SUMMARY,
                value = native.fit50HzUt,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = fitQual,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = (fitQual == QualificationLevel.QUALIFIED),
                descriptiveContrastAllowed = true,
                reasons = listOf("exploratory_alias_possible"),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision}"
            )
        } else {
            val fitReasons = buildList {
                if (totalHardRejected) addAll(reasons)
                if (native.gate != MagGate.OK) add(native.gate.wireName)
                if (native.fit50HzUt == null) add("fit_withheld")
            }.distinct().ifEmpty { listOf("fit_withheld") }
            ChannelDecision(
                quantity = "magnetic_50hz_fit",
                unit = "uT_rms",
                fieldState = FieldState.UNAVAILABLE,
                origin = OriginKind.DERIVED_SUMMARY,
                value = null,
                sampleCount = native.eventCount,
                usableSpanNs = native.spanNs,
                qualityFlags = native.qualityFlags,
                qualification = QualificationLevel.UNAVAILABLE,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = false,
                reasons = fitReasons,
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "native:${native.algorithmRevision}"
            )
        }

        // Optional stationary vibration channel (W11 / P07.02): requires fixed mounting + no handling/clip.
        val mounted = request.pose.mounting.lowercase() != "handheld"
        val vibVal = motion.vibrationMedianRmsMs2
        val vibChannel = if (mounted && !handlingOrClip && vibVal != null && vibVal.isFinite() && motion.windows.isNotEmpty()) {
            val vibQual = if (motion.policyValidated && profileVerified) QualificationLevel.QUALIFIED else QualificationLevel.DIAGNOSTIC_ONLY
            ChannelDecision(
                quantity = "stationary_vibration_rms",
                unit = "m_s2",
                fieldState = FieldState.DERIVED,
                origin = if (vibQual == QualificationLevel.QUALIFIED) OriginKind.DERIVED_SUMMARY else OriginKind.DIAGNOSTIC_ONLY,
                value = vibVal,
                sampleCount = motion.windows.sumOf { it.accelCount },
                usableSpanNs = native.spanNs,
                qualityFlags = 0,
                qualification = vibQual,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = true,
                reasons = if (vibQual == QualificationLevel.QUALIFIED) emptyList() else listOf("mounting_and_policy_unvalidated"),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "motion:${motion.policyRevision}"
            )
        } else {
            val vibReason = when {
                !mounted -> "handheld_mounting_excluded"
                handlingOrClip -> "handling_or_clip_detected"
                motion.windows.isEmpty() -> "missing_imu_timing_or_coverage"
                else -> "vibration_unavailable"
            }
            ChannelDecision(
                quantity = "stationary_vibration_rms",
                unit = "m_s2",
                fieldState = FieldState.UNAVAILABLE,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = null,
                sampleCount = 0,
                usableSpanNs = 0L,
                qualityFlags = 0,
                qualification = QualificationLevel.UNAVAILABLE,
                mapEligible = false,
                baselineEligible = false,
                referenceEligible = false,
                fitEligible = false,
                descriptiveContrastAllowed = false,
                reasons = listOf(vibReason),
                coverageFraction = coverage,
                motionStatus = motion.overallStatus,
                supportProvenance = "motion:${motion.policyRevision}"
            )
        }

        val visitDecision = if (totalHardRejected) "rejected" else "accepted"
        val visitReason = if (totalHardRejected) reasons.firstOrNull() else totalChannel.reasons.firstOrNull()

        return ReviewedVisitBundle(
            policyRevision = policyRevision,
            request = request,
            analysis = native,
            motion = motion,
            streamFacts = streamFacts,
            visitDecision = visitDecision,
            visitReason = visitReason,
            channels = listOf(totalChannel, fitChannel),
            vibrationDecision = vibChannel,
            alertsEnabled = false
        )
    }
}
