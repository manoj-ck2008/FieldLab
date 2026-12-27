package dev.fieldlab.probe.capture

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.graphics.ImageFormat
import android.media.Image
import android.util.Size

data class CameraLensInventory(
    val cameraId: String,
    val lensFacing: String,
    val timestampSource: String,
    val clockDomain: ClockDomain,
    val supports1080pYuv: Boolean,
    val yuvSizesSample: List<String>,
    val supportsAeLock: Boolean,
    val supportsAwbLock: Boolean,
    val supportsAfOff: Boolean,
    val supportsOis: Boolean,
    val supportsEis: Boolean,
    val antibandingModes: List<Int>,
    val actualControlsNote: String = "pending_p08_capture_results"
)

data class FrameSelectionRecord(
    val label: String, // "ref", "quiet", "test"
    val targetOffsetNs: Long,
    val actualOffsetNs: Long?,
    val deltaNs: Long?,
    val maxAllowedDeltaNs: Long,
    val accepted: Boolean,
    val reason: String?
)

data class OpticalSelectionLedger(
    val clockDomain: ClockDomain,
    val framePeriodNs: Long,
    val droppedFrames: Int,
    val selections: List<FrameSelectionRecord>,
    val allAccepted: Boolean
)

/**
 * Foreground Camera2 capability inventory and frame-selection utilities (P01.02, P08.01-P08.04).
 * Never stores camera images on disk. Every Image is closed promptly in a finally block.
 */
object CameraInventory {
    fun enumerate(context: Context): List<CameraLensInventory> {
        val mgr = context.getSystemService(CameraManager::class.java) ?: return emptyList()
        return try {
            mgr.cameraIdList.mapNotNull { id ->
                runCatching {
                    val ch = mgr.getCameraCharacteristics(id)
                    val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_BACK -> "back"
                        CameraCharacteristics.LENS_FACING_FRONT -> "front"
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                        else -> "unknown"
                    }
                    val tsSrc = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    val (tsLabel, domain) = when (tsSrc) {
                        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME" to ClockDomain.CAMERA_REALTIME_NS
                        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN" to ClockDomain.CAMERA_UNKNOWN
                        else -> "OTHER($tsSrc)" to ClockDomain.UNKNOWN
                    }
                    val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val yuvSizes: Array<Size> = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
                    val has1080 = yuvSizes.any { it.width == 1920 && it.height == 1080 }
                    val aeLock = ch.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false
                    val awbLock = ch.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false
                    val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                    val oisModes = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
                    val eisModes = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
                    val abModes = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: intArrayOf()
                    CameraLensInventory(
                        cameraId = id,
                        lensFacing = facing,
                        timestampSource = tsLabel,
                        clockDomain = domain,
                        supports1080pYuv = has1080,
                        yuvSizesSample = yuvSizes.take(6).map { "${it.width}x${it.height}" },
                        supportsAeLock = aeLock,
                        supportsAwbLock = awbLock,
                        supportsAfOff = afModes.contains(CameraCharacteristics.CONTROL_AF_MODE_OFF),
                        supportsOis = oisModes.any { it != CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_OFF },
                        supportsEis = eisModes.any { it != CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_OFF },
                        antibandingModes = abModes.toList()
                    )
                }.getOrNull()
            }
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    /**
     * Copies Y-plane bytes strictly respecting crop, rowStride, pixelStride and closes Image immediately.
     */
    fun extractYPlaneBytesAndClose(image: Image): Triple<ByteArray, Int, Int>? {
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buf = plane.buffer.duplicate()
            buf.rewind()
            val out = ByteArray(buf.remaining())
            buf.get(out)
            Triple(out, plane.rowStride, plane.pixelStride)
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * Selects reference (2s), quiet (5s), and test (10s) frame offsets within one frame period (P08.03).
     */
    fun selectTargetFrames(
        frameTimestampsNs: List<Long>,
        originNs: Long,
        measuredFramePeriodNs: Long,
        clockDomain: ClockDomain,
        droppedFrames: Int,
        targetsSec: List<Pair<String, Long>> = listOf("ref" to 2L, "quiet" to 5L, "test" to 10L)
    ): OpticalSelectionLedger {
        val allowed = measuredFramePeriodNs.coerceAtLeast(1L)
        val sels = targetsSec.map { (label, sec) ->
            val targetOff = sec * 1_000_000_000L
            val closest = frameTimestampsNs.minByOrNull { kotlin.math.abs((it - originNs) - targetOff) }
            if (closest == null) {
                FrameSelectionRecord(label, targetOff, null, null, allowed, false, "no_frames")
            } else {
                val actualOff = closest - originNs
                val delta = kotlin.math.abs(actualOff - targetOff)
                val ok = delta <= allowed
                FrameSelectionRecord(label, targetOff, actualOff, delta, allowed, ok, if (ok) null else "timestamp_gap_exceeds_frame_period")
            }
        }
        return OpticalSelectionLedger(
            clockDomain = clockDomain,
            framePeriodNs = measuredFramePeriodNs,
            droppedFrames = droppedFrames,
            selections = sels,
            allAccepted = sels.all { it.accepted }
        )
    }
}
