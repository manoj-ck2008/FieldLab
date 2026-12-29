package dev.fieldlab.probe.session

import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.StreamDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class CapturePhase {
    IDLE,
    CHECKING,
    SETTLING,
    RECORDING,
    FREEZING,
    VALIDATING,
    ANALYSING,
    REVIEW,
    SAVING,
    CANCELLED,
    FAILED
}

enum class FailureCategory {
    NONE,
    BUSY,
    CAPABILITY_UNAVAILABLE,
    REGISTRATION_FAILED,
    BUFFER_OVERFLOW,
    TOO_FEW_SAMPLES,
    LIBRARY_UNAVAILABLE,
    NULL_BUFFER,
    NON_DIRECT_BUFFER,
    BAD_CAPACITY,
    BAD_BYTE_ORDER,
    BAD_COUNT,
    BAD_VERSION,
    ALLOC_FAILED,
    INVALID_SAMPLES,
    UNEXPECTED_ABI_OUTPUT,
    CANCELLED,
    SAVE_FAILED,
    INTERNAL_ERROR
}

enum class MagGate(val code: Int, val wireName: String, val displayReason: String) {
    OK(0, "exploratory", "exploratory"),
    INVALID(1, "invalid", "invalid input"),
    UNRELIABLE(2, "unreliable", "unreliable sensor flag"),
    SLOW(3, "slow", "rate too low"),
    IRREGULAR(4, "irregular", "irregular timing"),
    GAP(5, "gap", "sample gap"),
    REPEATS(6, "repeats", "repeated samples"),
    TOO_SHORT(7, "too_short", "short window"),
    ILL_CONDITIONED(8, "ill_conditioned", "unstable fit");

    companion object {
        fun fromCode(code: Int): MagGate? = entries.firstOrNull { it.code == code }
    }
}

data class ChannelOutcome(
    val quantity: String,
    val unit: String,
    val fieldState: FieldState,
    val origin: OriginKind,
    val value: Double?,
    val reason: String? = null,
    val spreadQ10: Double? = null,
    val spreadQ90: Double? = null,
    val mad: Double? = null,
    val sampleCount: Int = 0,
    val usableSpanNs: Long = 0L,
    val qualityFlags: Int = 0
) {
    init {
        if (fieldState == FieldState.UNAVAILABLE || fieldState == FieldState.REJECTED) {
            require(value == null) { "Unavailable or rejected reading for $quantity must have null value" }
            require(!reason.isNullOrBlank()) { "Unavailable or rejected reading for $quantity requires a reason" }
        }
    }
}

data class AnalysisResult(
    val algorithmRevision: String,
    val abiVersion: Int,
    val failure: FailureCategory,
    val gate: MagGate,
    val presenceMask: Int,
    val qualityFlags: Int,
    val eventCount: Int,
    val spanNs: Long,
    val rateHz: Double,
    val totalMedianUt: Double?,
    val totalQ10Ut: Double?,
    val totalQ90Ut: Double?,
    val totalMadUt: Double?,
    val axisMedXUt: Double?,
    val axisMedYUt: Double?,
    val axisMedZUt: Double?,
    val jitterP99: Double,
    val maxGapRatio: Double,
    val repeatFraction: Double,
    val blockCount: Int,
    val plansBuilt: Int,
    val fit50HzUt: Double?, // Null whenever gate != OK or bit 2 absent. Real 0.0 preserved when gate == OK.
    val unreliableCount: Int,
    val unknownAccuracyCount: Int,
    val minAccuracy: Int,
    val maxAccuracy: Int,
    val channels: List<ChannelOutcome>,
    val diagnosticMessage: String
)

/**
 * Immutable frozen copy of a completed capture attempt.
 * All mutable backing arrays and lists are defensively copied on construction and on access.
 */
class FrozenVisit(
    val request: CaptureRequest,
    val generation: Long,
    val stream: StreamDescriptor,
    val recordStartNs: Long,
    val recordEndNs: Long,
    val finishReceiptNs: Long,
    val sampleCount: Int,
    val droppedMagCount: Int,
    val lateMagCount: Int,
    val overflowed: Boolean,
    receiptLatenciesNs: LongArray,
    imuSamples: List<ImuSampleEvent>,
    val imuOverflowed: Boolean,
    val droppedImuCount: Int,
    sampleBytes: ByteArray,
    val algorithmRevision: String = "fieldlab-core-2",
    val backwardReceiptCount: Int = 0,
    val firstEventRelNs: Long? = null,
    val lastEventRelNs: Long? = null,
    val imuRegistrationFailures: Map<String, String> = emptyMap()
) {
    private val bytes: ByteArray = sampleBytes.copyOf()
    private val latencies: LongArray = receiptLatenciesNs.copyOf()

    /** Immutable snapshot of IMU samples captured within the recording window. */
    val imuSamples: List<ImuSampleEvent> = java.util.Collections.unmodifiableList(ArrayList(imuSamples))

    /** Immutable snapshot of optional stream registration failures. */
    val optionalStreamFailures: Map<String, String> =
        java.util.Collections.unmodifiableMap(LinkedHashMap(imuRegistrationFailures))

    /** Always returns a fresh defensive copy so callers cannot mutate the frozen record. */
    val receiptLatenciesNs: LongArray get() = latencies.copyOf()

    fun copyReceiptLatenciesNs(): LongArray = latencies.copyOf()

    fun copySampleBytes(): ByteArray = bytes.copyOf()

    fun toDirectNativeBuffer(): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buf.put(bytes)
        buf.flip()
        return buf
    }

    fun hasClockDomainMatch(other: ClockDomain): Boolean = stream.clockDomain == other

    companion object {
        const val RECORD_BYTES = 24
        const val MAX_RECORDS = 8192
    }
}

sealed interface SaveResult {
    data class Committed(
        val visitId: String,
        val deduplicated: Boolean = false,
        val passRevision: Int? = null
    ) : SaveResult
    data class Failed(val reason: String, val retryable: Boolean = true) : SaveResult
}

data class CaptureSnapshot(
    val phase: CapturePhase,
    val generation: Long,
    val attemptId: String? = null,
    val elapsedInPhaseMs: Long = 0L,
    val sampleCount: Int = 0,
    val imuCount: Int = 0,
    val droppedCount: Int = 0,
    val backwardReceiptCount: Int = 0,
    val message: String = "",
    val failure: FailureCategory = FailureCategory.NONE,
    val frozenVisit: FrozenVisit? = null,
    val analysisResult: AnalysisResult? = null,
    val committedVisitId: String? = null,
    val committedPassRevision: Int? = null,
    val committedEffectId: Long? = null,
    val saveError: String? = null
)

interface VisitSaveSink {
    fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult
}
