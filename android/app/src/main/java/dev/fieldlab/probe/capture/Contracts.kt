package dev.fieldlab.probe.capture

enum class ClockDomain {
    ELAPSED_REALTIME_NS,
    CAMERA_REALTIME_NS,
    CAMERA_UNKNOWN,
    AUDIO_BOOTTIME_NS,
    WALL_DISPLAY_ONLY,
    UNKNOWN
}

enum class FieldState {
    OBSERVED,
    DERIVED,
    ESTIMATED,
    UNAVAILABLE,
    REJECTED
}

enum class OriginKind {
    DIRECT_SENSOR,
    DERIVED_SUMMARY,
    SPATIAL_ESTIMATE,
    USER_REPORT,
    DIAGNOSTIC_ONLY,
    SYNTHETIC_FIXTURE
}

enum class CaptureMode {
    MAGNETIC_CALIBRATED,
    MAGNETIC_UNCALIBRATED,
    WIFI_PASSIVE,
    OPTICAL_CONTROL,
    CONTEXT_LUX,
    CONTEXT_VIBRATION,
    CONTEXT_AUDIO_OPT_IN
}

enum class RetentionChoice {
    SUMMARY_ONLY,
    RAW_OPT_IN_24H
}

enum class CapabilityStatus {
    AVAILABLE,
    UNAVAILABLE,
    PERMISSION_REQUIRED,
    DISABLED_BY_POLICY,
    UNVERIFIED
}

data class PoseSpec(
    val orientationLabel: String = "flat-face-up-portrait",
    val handsetMarker: String = "bottom-centre-usb-port",
    val heightCm: Int? = null,
    val heightMm: Int? = heightCm?.times(10),
    val heightConvention: String = "table-height",
    val mounting: String = "resting-flat",
    val surfaceLabel: String = "table-or-tripod"
)

data class CapabilityInfo(
    val id: String,
    val label: String,
    val status: CapabilityStatus,
    val vendor: String? = null,
    val name: String? = null,
    val version: Int? = null,
    val minDelayUs: Int? = null,
    val maxDelayUs: Int? = null,
    val resolution: Float? = null,
    val maximumRange: Float? = null,
    val reportingMode: Int? = null,
    val reason: String? = null
)

data class StreamDescriptor(
    val streamId: String,
    val streamType: String,
    val unit: String,
    val clockDomain: ClockDomain,
    val originNs: Long,
    val requestedPeriodUs: Int,
    val byteStride: Int = 24
)

class CaptureRequest(
    val attemptId: String,
    val sessionId: String,
    val roomId: String,
    val geometryRevision: Int,
    val pointId: String,
    val mode: CaptureMode = CaptureMode.MAGNETIC_CALIBRATED,
    val pose: PoseSpec = PoseSpec(),
    val settleNs: Long = 2_000_000_000L,
    val recordNs: Long = 12_000_000_000L,
    val finishGraceNs: Long = 250_000_000L,
    val samplePeriodUs: Int = 5_000,
    val settingsRevision: Int = 1,
    val retention: RetentionChoice = RetentionChoice.SUMMARY_ONLY,
    val includeImu: Boolean = true,
    operatingConditions: Map<String, String> = emptyMap(),
    val passId: String? = null,
    val stopId: String? = null,
    val passRole: String = "point",
    val passDirection: String = "single",
    val expectedPassRevision: Int? = null
) {
    /** Defensively copied immutable snapshot so mutating caller maps cannot alter a live request. */
    val operatingConditions: Map<String, String> =
        java.util.Collections.unmodifiableMap(LinkedHashMap(operatingConditions))

    val totalWindowNs: Long get() = settleNs + recordNs
    val finishDelayNs: Long get() = totalWindowNs + finishGraceNs

    init {
        require(settleNs >= 0L) { "settleNs must be nonnegative" }
        require(recordNs > 0L) { "recordNs must be positive" }
        require(finishGraceNs >= 0L) { "finishGraceNs must be nonnegative" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CaptureRequest) return false
        return attemptId == other.attemptId &&
            sessionId == other.sessionId &&
            roomId == other.roomId &&
            geometryRevision == other.geometryRevision &&
            pointId == other.pointId &&
            mode == other.mode &&
            pose == other.pose &&
            settleNs == other.settleNs &&
            recordNs == other.recordNs &&
            finishGraceNs == other.finishGraceNs &&
            samplePeriodUs == other.samplePeriodUs &&
            settingsRevision == other.settingsRevision &&
            retention == other.retention &&
            includeImu == other.includeImu &&
            operatingConditions == other.operatingConditions &&
            passId == other.passId &&
            stopId == other.stopId &&
            passRole == other.passRole &&
            passDirection == other.passDirection &&
            expectedPassRevision == other.expectedPassRevision
    }

    override fun hashCode(): Int {
        var result = attemptId.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + roomId.hashCode()
        result = 31 * result + geometryRevision
        result = 31 * result + pointId.hashCode()
        result = 31 * result + mode.hashCode()
        result = 31 * result + pose.hashCode()
        result = 31 * result + settleNs.hashCode()
        result = 31 * result + recordNs.hashCode()
        result = 31 * result + finishGraceNs.hashCode()
        result = 31 * result + samplePeriodUs
        result = 31 * result + settingsRevision
        result = 31 * result + retention.hashCode()
        result = 31 * result + includeImu.hashCode()
        result = 31 * result + operatingConditions.hashCode()
        result = 31 * result + (passId?.hashCode() ?: 0)
        result = 31 * result + (stopId?.hashCode() ?: 0)
        result = 31 * result + passRole.hashCode()
        result = 31 * result + passDirection.hashCode()
        result = 31 * result + (expectedPassRevision ?: 0)
        return result
    }
}

data class MagSampleEvent(
    val eventTimeNs: Long,
    val receiptTimeNs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
    val accuracy: Int
)

data class ImuSampleEvent(
    val sensorType: String, // "accel" or "gyro"
    val eventTimeNs: Long,
    val receiptTimeNs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
    val accuracy: Int
)

interface CloseableLease : AutoCloseable {
    val isClosed: Boolean
    override fun close()
}

interface SampleSink {
    fun onMagSample(sample: MagSampleEvent)
    fun onImuSample(sample: ImuSampleEvent)
    fun onAccuracyChanged(streamType: String, accuracy: Int)
    fun onRegistrationFailed(streamType: String, reason: String)
}

interface MonotonicClock {
    fun elapsedRealtimeNanos(): Long
}

interface CaptureScheduler {
    fun post(action: () -> Unit)
    fun postDelayed(delayMs: Long, action: () -> Unit): CancelToken
    interface CancelToken {
        fun cancel()
    }
}

interface CapabilitiesReader {
    fun read(): List<CapabilityInfo>
    fun isMagneticAvailable(): Boolean
}

interface CaptureSource {
    fun start(request: CaptureRequest, sink: SampleSink): CloseableLease
}
