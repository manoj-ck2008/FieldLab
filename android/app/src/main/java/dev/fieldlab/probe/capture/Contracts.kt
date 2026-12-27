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

data class CaptureRequest(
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
    val operatingConditions: Map<String, String> = emptyMap()
) {
    val totalWindowNs: Long get() = settleNs + recordNs
    val finishDelayNs: Long get() = totalWindowNs + finishGraceNs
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
