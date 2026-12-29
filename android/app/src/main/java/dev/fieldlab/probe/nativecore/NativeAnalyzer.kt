package dev.fieldlab.probe.nativecore

import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.ChannelOutcome
import dev.fieldlab.probe.session.FailureCategory
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.MagGate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.floor

interface Analyzer {
    fun isAvailable(): Boolean
    fun run(visit: FrozenVisit): AnalysisResult
}

data class BufferValidation(
    val ok: Boolean,
    val failure: FailureCategory = FailureCategory.NONE,
    val safeBuffer: ByteBuffer? = null
)

object PresenceBits {
    const val CORE_SUMMARY = 1 shl 0
    const val SLOW_QUANTILES = 1 shl 1
    const val FIT_50HZ = 1 shl 2
    const val ACCURACY_SUMMARY = 1 shl 3
}

object QualityBits {
    const val UNRELIABLE = 1 shl 0
    const val SLOW = 1 shl 1
    const val GAP = 1 shl 2
    const val IRREGULAR = 1 shl 3
    const val REPEATS = 1 shl 4
    const val TOO_SHORT = 1 shl 5
    const val ILL_CONDITIONED = 1 shl 6
    const val UNKNOWN_ACCURACY = 1 shl 7
    const val FLAGS_UNAVAILABLE = 1 shl 8
}

class NativeAnalyzer(
    private val transport: NativeTransport = NativeBridge,
    private val requestedAbiVersion: Int = EXPECTED_ABI_V2
) : Analyzer {

    override fun isAvailable(): Boolean = transport.isAvailable

    override fun run(visit: FrozenVisit): AnalysisResult {
        val direct = visit.toDirectNativeBuffer()
        return analyseBufferV2(direct, visit.sampleCount, reuse = true)
    }

    fun validateDirectBuffer(buffer: ByteBuffer?, count: Int): BufferValidation {
        if (buffer == null) return BufferValidation(false, FailureCategory.NULL_BUFFER)
        if (!buffer.isDirect) return BufferValidation(false, FailureCategory.NON_DIRECT_BUFFER)
        if (count < MIN_RECORDS || count > MAX_RECORDS) {
            return BufferValidation(false, FailureCategory.BAD_COUNT)
        }
        if (buffer.order() != ByteOrder.nativeOrder()) {
            return BufferValidation(false, FailureCategory.BAD_BYTE_ORDER)
        }
        val expectedBytes = count.toLong() * RECORD_BYTES.toLong()
        if (buffer.position() != 0 || buffer.remaining().toLong() != expectedBytes) {
            // Allow bounded slice only if exact readable range matches; otherwise reject.
            return BufferValidation(false, FailureCategory.BAD_CAPACITY)
        }
        return BufferValidation(true, FailureCategory.NONE, buffer.asReadOnlyBuffer().order(ByteOrder.nativeOrder()))
    }

    fun sliceDirectIfBounded(buffer: ByteBuffer?, count: Int): BufferValidation {
        if (buffer == null) return BufferValidation(false, FailureCategory.NULL_BUFFER)
        if (!buffer.isDirect) return BufferValidation(false, FailureCategory.NON_DIRECT_BUFFER)
        if (count < MIN_RECORDS || count > MAX_RECORDS) {
            return BufferValidation(false, FailureCategory.BAD_COUNT)
        }
        if (buffer.order() != ByteOrder.nativeOrder()) {
            return BufferValidation(false, FailureCategory.BAD_BYTE_ORDER)
        }
        val expectedBytes = count.toLong() * RECORD_BYTES.toLong()
        if (buffer.remaining().toLong() < expectedBytes) {
            return BufferValidation(false, FailureCategory.BAD_CAPACITY)
        }
        val sliced = buffer.duplicate().order(ByteOrder.nativeOrder())
        sliced.limit(sliced.position() + expectedBytes.toInt())
        val bounded = sliced.slice().order(ByteOrder.nativeOrder())
        return BufferValidation(true, FailureCategory.NONE, bounded)
    }

    fun analyseBufferV1(buffer: ByteBuffer?, count: Int): AnalysisResult {
        if (!transport.isAvailable) return errorResult(FailureCategory.LIBRARY_UNAVAILABLE, "Native engine unavailable.")
        val valid = validateDirectBuffer(buffer, count)
        if (!valid.ok || valid.safeBuffer == null) {
            return errorResult(valid.failure, "Invalid capture buffer (${valid.failure.name.lowercase()}).")
        }
        val raw = transport.analyseV1(valid.safeBuffer, count)
            ?: return errorResult(FailureCategory.INVALID_SAMPLES, "Invalid samples or unavailable JNI. Export for diagnosis.")
        return decodeV1(raw, count)
    }

    fun decodeV1(raw: DoubleArray, count: Int): AnalysisResult {
        if (raw.size != 8) {
            return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Unexpected v1 ABI length: ${raw.size}")
        }
        // First 7 slots must always be finite; slot 7 must be finite when gate == 0.
        for (i in 0 until 8) {
            if (!raw[i].isFinite()) {
                return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Nonfinite v1 ABI slot $i")
            }
        }
        val gateCode = exactInt(raw[0]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer gate code")
        val gate = MagGate.fromCode(gateCode) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Unknown gate code $gateCode")
        val blocks = exactInt(raw[6]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer block count")
        if (gate == MagGate.INVALID) {
            return errorResult(FailureCategory.INVALID_SAMPLES, "Invalid samples reported by native core.")
        }
        val fitValue: Double? = if (gate == MagGate.OK) raw[7] else null
        val total = raw[2]
        val rate = raw[1]
        val jitter = raw[3]
        val gap = raw[4]
        val repeats = raw[5]
        val message = formatSummaryMessage(count, rate, total, jitter, gap, gate, fitValue)
        val channels = listOf(
            ChannelOutcome(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.DERIVED,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = total,
                sampleCount = count
            ),
            if (gate == MagGate.OK && fitValue != null) {
                ChannelOutcome(
                    quantity = "magnetic_50hz_fit",
                    unit = "uT_rms",
                    fieldState = FieldState.DERIVED,
                    origin = OriginKind.DERIVED_SUMMARY,
                    value = fitValue,
                    reason = "exploratory_alias_possible",
                    sampleCount = count
                )
            } else {
                ChannelOutcome(
                    quantity = "magnetic_50hz_fit",
                    unit = "uT_rms",
                    fieldState = FieldState.UNAVAILABLE,
                    origin = OriginKind.DERIVED_SUMMARY,
                    value = null,
                    reason = gate.wireName,
                    sampleCount = count
                )
            }
        )
        return AnalysisResult(
            algorithmRevision = "fieldlab-core-1",
            abiVersion = 1,
            failure = FailureCategory.NONE,
            gate = gate,
            presenceMask = PresenceBits.CORE_SUMMARY or (if (fitValue != null) PresenceBits.FIT_50HZ else 0),
            qualityFlags = gateToFlag(gate),
            eventCount = count,
            spanNs = 0L,
            rateHz = rate,
            totalMedianUt = total,
            totalQ10Ut = null,
            totalQ90Ut = null,
            totalMadUt = null,
            axisMedXUt = null,
            axisMedYUt = null,
            axisMedZUt = null,
            jitterP99 = jitter,
            maxGapRatio = gap,
            repeatFraction = repeats,
            blockCount = blocks,
            plansBuilt = -1,
            fit50HzUt = fitValue,
            unreliableCount = -1,
            unknownAccuracyCount = -1,
            minAccuracy = -1,
            maxAccuracy = -1,
            channels = channels,
            diagnosticMessage = message
        )
    }

    fun analyseBufferV2(buffer: ByteBuffer?, count: Int, reuse: Boolean = true): AnalysisResult {
        if (!transport.isAvailable) {
            return errorResult(FailureCategory.LIBRARY_UNAVAILABLE, "Native engine unavailable. Check ABI and packaging.")
        }
        val valid = validateDirectBuffer(buffer, count)
        if (!valid.ok || valid.safeBuffer == null) {
            return errorResult(valid.failure, "Invalid capture buffer (${valid.failure.name.lowercase()}).")
        }
        val raw = transport.analyseMagV2(requestedAbiVersion, valid.safeBuffer, count, reuse)
            ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Native v2 bridge returned null.")
        val rawFlags = transport.analyseMagV2Flags(requestedAbiVersion, valid.safeBuffer, count)
        val flags = if (rawFlags < 0) QualityBits.FLAGS_UNAVAILABLE else rawFlags
        return decodeV2(raw, flags)
    }

    fun decodeV2(raw: DoubleArray, qualityFlags: Int = 0): AnalysisResult {
        if (raw.size != V2_SLOTS) {
            return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Unexpected v2 ABI length: ${raw.size}")
        }
        val version = exactInt(raw[0]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer ABI version")
        if (version != EXPECTED_ABI_V2) {
            return errorResult(FailureCategory.BAD_VERSION, "Unsupported ABI version $version (expected $EXPECTED_ABI_V2)")
        }
        val statusCode = exactInt(raw[1]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer status code")
        if (statusCode != 0) {
            val failure = when (statusCode) {
                1 -> FailureCategory.NULL_BUFFER
                2 -> FailureCategory.BAD_COUNT
                3 -> FailureCategory.BAD_CAPACITY
                4 -> FailureCategory.NON_DIRECT_BUFFER
                5 -> FailureCategory.ALLOC_FAILED
                6 -> FailureCategory.INVALID_SAMPLES
                7 -> FailureCategory.BAD_VERSION
                else -> FailureCategory.UNEXPECTED_ABI_OUTPUT
            }
            return errorResult(failure, "Native analysis rejected input (${failure.name.lowercase()}).")
        }

        val presenceMask = exactInt(raw[2]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer presence mask")
        val gateCode = exactInt(raw[3]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer gate code")
        val gate = MagGate.fromCode(gateCode) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Unknown gate code $gateCode")
        if (gate == MagGate.INVALID) {
            return errorResult(FailureCategory.INVALID_SAMPLES, "Invalid samples.")
        }

        // Validate finite values for all present slots (slot 19 may be NaN when fit bit absent).
        val requiredFinite = intArrayOf(4, 5, 6, 7, 14, 15, 16, 17, 18)
        for (idx in requiredFinite) {
            if (!raw[idx].isFinite()) {
                return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Nonfinite v2 slot $idx")
            }
        }
        val count = exactInt(raw[4]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer event count")
        val spanNs = exactLong(raw[5]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer span")
        val blocks = exactInt(raw[17]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer blocks")
        val plansBuilt = exactInt(raw[18]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Non-integer plans_built")

        val hasQuantiles = (presenceMask and PresenceBits.SLOW_QUANTILES) != 0
        if (hasQuantiles) {
            for (idx in 8..13) {
                if (!raw[idx].isFinite()) {
                    return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Nonfinite quantile slot $idx")
                }
            }
        }

        val hasFitBit = (presenceMask and PresenceBits.FIT_50HZ) != 0
        val fitValue: Double? = if (gate == MagGate.OK && hasFitBit) {
            if (!raw[19].isFinite()) {
                return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Fit bit set but fit value nonfinite")
            }
            raw[19]
        } else {
            null
        }

        val hasAcc = (presenceMask and PresenceBits.ACCURACY_SUMMARY) != 0
        val unreliableCount = if (hasAcc) exactInt(raw[20]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Bad unreliable count") else -1
        val unknownAccCount = if (hasAcc) exactInt(raw[21]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Bad unknown accuracy count") else -1
        val minAcc = if (hasAcc) exactInt(raw[22]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Bad min accuracy") else -1
        val maxAcc = if (hasAcc) exactInt(raw[23]) ?: return errorResult(FailureCategory.UNEXPECTED_ABI_OUTPUT, "Bad max accuracy") else -1

        val total = raw[7]
        val rate = raw[6]
        val jitter = raw[14]
        val gap = raw[15]
        val repeats = raw[16]
        val q10 = if (hasQuantiles) raw[8] else null
        val q90 = if (hasQuantiles) raw[9] else null
        val mad = if (hasQuantiles) raw[10] else null

        val channels = listOf(
            ChannelOutcome(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.DERIVED,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = total,
                spreadQ10 = q10,
                spreadQ90 = q90,
                mad = mad,
                sampleCount = count,
                usableSpanNs = spanNs,
                qualityFlags = qualityFlags
            ),
            if (fitValue != null && gate == MagGate.OK) {
                ChannelOutcome(
                    quantity = "magnetic_50hz_fit",
                    unit = "uT_rms",
                    fieldState = FieldState.DERIVED,
                    origin = OriginKind.DERIVED_SUMMARY,
                    value = fitValue,
                    reason = "exploratory_alias_possible",
                    sampleCount = count,
                    usableSpanNs = spanNs,
                    qualityFlags = qualityFlags
                )
            } else {
                ChannelOutcome(
                    quantity = "magnetic_50hz_fit",
                    unit = "uT_rms",
                    fieldState = FieldState.UNAVAILABLE,
                    origin = OriginKind.DERIVED_SUMMARY,
                    value = null,
                    reason = gate.wireName,
                    sampleCount = count,
                    usableSpanNs = spanNs,
                    qualityFlags = qualityFlags
                )
            }
        )

        return AnalysisResult(
            algorithmRevision = "fieldlab-core-2",
            abiVersion = version,
            failure = FailureCategory.NONE,
            gate = gate,
            presenceMask = presenceMask,
            qualityFlags = qualityFlags,
            eventCount = count,
            spanNs = spanNs,
            rateHz = rate,
            totalMedianUt = total,
            totalQ10Ut = q10,
            totalQ90Ut = q90,
            totalMadUt = mad,
            axisMedXUt = if (hasQuantiles) raw[11] else null,
            axisMedYUt = if (hasQuantiles) raw[12] else null,
            axisMedZUt = if (hasQuantiles) raw[13] else null,
            jitterP99 = jitter,
            maxGapRatio = gap,
            repeatFraction = repeats,
            blockCount = blocks,
            plansBuilt = plansBuilt,
            fit50HzUt = fitValue,
            unreliableCount = unreliableCount,
            unknownAccuracyCount = unknownAccCount,
            minAccuracy = minAcc,
            maxAccuracy = maxAcc,
            channels = channels,
            diagnosticMessage = formatSummaryMessage(count, rate, total, jitter, gap, gate, fitValue)
        )
    }

    private fun formatSummaryMessage(
        count: Int,
        rate: Double,
        total: Double,
        jitter: Double,
        gap: Double,
        gate: MagGate,
        fit: Double?
    ): String {
        val fitLine = if (gate == MagGate.OK && fit != null) {
            "50 Hz fit %.4f uT RMS (unverified, aliases possible)".format(Locale.US, fit)
        } else {
            "50 Hz withheld: ${gate.displayReason}"
        }
        return "%d samples · %.1f/s\nTotal median %.3f uT\nP99 jitter %.1f%% · worst gap %.2fx\n%s"
            .format(Locale.US, count, rate, total, jitter * 100.0, gap, fitLine)
    }

    private fun gateToFlag(gate: MagGate): Int = when (gate) {
        MagGate.UNRELIABLE -> QualityBits.UNRELIABLE
        MagGate.SLOW -> QualityBits.SLOW
        MagGate.GAP -> QualityBits.GAP
        MagGate.IRREGULAR -> QualityBits.IRREGULAR
        MagGate.REPEATS -> QualityBits.REPEATS
        MagGate.TOO_SHORT -> QualityBits.TOO_SHORT
        MagGate.ILL_CONDITIONED -> QualityBits.ILL_CONDITIONED
        else -> 0
    }

    private fun exactInt(d: Double): Int? {
        if (!d.isFinite() || floor(d) != d) return null
        if (d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble()) return null
        return d.toInt()
    }

    private fun exactLong(d: Double): Long? {
        if (!d.isFinite() || floor(d) != d) return null
        if (d < -9007199254740992.0 || d > 9007199254740992.0) return null
        return d.toLong()
    }

    private fun errorResult(failure: FailureCategory, message: String): AnalysisResult = AnalysisResult(
        algorithmRevision = "fieldlab-core-2",
        abiVersion = requestedAbiVersion,
        failure = failure,
        gate = MagGate.INVALID,
        presenceMask = 0,
        qualityFlags = 0,
        eventCount = 0,
        spanNs = 0L,
        rateHz = 0.0,
        totalMedianUt = null,
        totalQ10Ut = null,
        totalQ90Ut = null,
        totalMadUt = null,
        axisMedXUt = null,
        axisMedYUt = null,
        axisMedZUt = null,
        jitterP99 = 0.0,
        maxGapRatio = 0.0,
        repeatFraction = 0.0,
        blockCount = 0,
        plansBuilt = 0,
        fit50HzUt = null,
        unreliableCount = 0,
        unknownAccuracyCount = 0,
        minAccuracy = -1,
        maxAccuracy = -1,
        channels = listOf(
            ChannelOutcome(
                quantity = "magnetic_total_median",
                unit = "uT",
                fieldState = FieldState.REJECTED,
                origin = OriginKind.DIAGNOSTIC_ONLY,
                value = null,
                reason = failure.name.lowercase()
            ),
            ChannelOutcome(
                quantity = "magnetic_50hz_fit",
                unit = "uT_rms",
                fieldState = FieldState.UNAVAILABLE,
                origin = OriginKind.DERIVED_SUMMARY,
                value = null,
                reason = failure.name.lowercase()
            )
        ),
        diagnosticMessage = message
    )

    companion object {
        const val EXPECTED_ABI_V2 = 2
        const val V2_SLOTS = 24
        const val RECORD_BYTES = 24
        const val MIN_RECORDS = 5
        const val MAX_RECORDS = 8192
    }
}
