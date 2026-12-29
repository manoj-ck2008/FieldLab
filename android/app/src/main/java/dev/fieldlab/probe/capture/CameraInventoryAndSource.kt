package dev.fieldlab.probe.capture

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.Image
import android.util.Size
import java.nio.ByteBuffer
import kotlin.math.abs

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
 * In-memory canonical grayscale Y-plane crop. Never persisted to disk.
 * Call clear() on exit, cancel, eviction, or teardown to purge pixel buffers.
 */
data class YCropExtraction(
    val width: Int,
    val height: Int,
    val luma: FloatArray,
    val fullRange: Boolean,
    val rotationDeg: Int,
    val sourceCropLeft: Int,
    val sourceCropTop: Int,
    val sourceCropWidth: Int,
    val sourceCropHeight: Int
) {
    fun clear() {
        luma.fill(0f)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is YCropExtraction) return false
        return width == other.width &&
            height == other.height &&
            fullRange == other.fullRange &&
            rotationDeg == other.rotationDeg &&
            sourceCropLeft == other.sourceCropLeft &&
            sourceCropTop == other.sourceCropTop &&
            sourceCropWidth == other.sourceCropWidth &&
            sourceCropHeight == other.sourceCropHeight &&
            luma.contentEquals(other.luma)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + luma.contentHashCode()
        result = 31 * result + fullRange.hashCode()
        result = 31 * result + rotationDeg
        result = 31 * result + sourceCropLeft
        result = 31 * result + sourceCropTop
        result = 31 * result + sourceCropWidth
        result = 31 * result + sourceCropHeight
        return result
    }
}

sealed class YPlaneExtractResult {
    data class Ok(val crop: YCropExtraction) : YPlaneExtractResult()
    data class Error(val reason: String) : YPlaneExtractResult()
}

/**
 * Foreground Camera2 capability inventory, pure Y-plane extraction, and frame-selection utilities.
 * Never stores camera images on disk. Every Image is closed promptly in a finally block.
 */
object CameraInventory {
    const val MAX_CROP_PIXELS: Long = 16_777_216L // 4096x4096 safety cap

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
     * Pure JVM-testable Y-plane extractor honoring buffer position/limit, crop rectangle,
     * rowStride, pixelStride, limited-vs-full luma range, and 0/90/180/270 clockwise rotation.
     * Uses Long wide arithmetic for bounds checks and never throws uncaught index exceptions.
     */
    fun extractYCropFromPlaneBytes(
        bufferBytes: ByteArray,
        bufferPosition: Int,
        bufferLimit: Int,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropLeft: Int = 0,
        cropTop: Int = 0,
        cropRight: Int = imageWidth,
        cropBottom: Int = imageHeight,
        rotationDeg: Int = 0,
        fullRange: Boolean = true
    ): YPlaneExtractResult {
        if (bufferPosition < 0 || bufferLimit < bufferPosition || bufferLimit > bufferBytes.size) {
            return YPlaneExtractResult.Error("invalid_buffer_bounds")
        }
        if (imageWidth <= 0 || imageHeight <= 0) {
            return YPlaneExtractResult.Error("invalid_image_dimensions")
        }
        if (rowStride <= 0 || pixelStride <= 0) {
            return YPlaneExtractResult.Error("invalid_stride")
        }
        if (rotationDeg != 0 && rotationDeg != 90 && rotationDeg != 180 && rotationDeg != 270) {
            return YPlaneExtractResult.Error("invalid_rotation")
        }
        if (cropLeft < 0 || cropTop < 0 ||
            cropRight <= cropLeft || cropBottom <= cropTop ||
            cropRight > imageWidth || cropBottom > imageHeight
        ) {
            return YPlaneExtractResult.Error("invalid_crop_rect")
        }

        val cropW = cropRight - cropLeft
        val cropH = cropBottom - cropTop
        val pixelCount = cropW.toLong() * cropH.toLong()
        if (pixelCount <= 0L || pixelCount > MAX_CROP_PIXELS) {
            return YPlaneExtractResult.Error("crop_pixel_limit_exceeded")
        }

        val lastRow = (cropBottom - 1).toLong()
        val lastCol = (cropRight - 1).toLong()
        val rowStrideL = rowStride.toLong()
        val pixelStrideL = pixelStride.toLong()

        // Overflow-safe wide arithmetic for last addressed byte relative to bufferPosition.
        if (lastRow > 0L && rowStrideL > Long.MAX_VALUE / lastRow) {
            return YPlaneExtractResult.Error("stride_overflow")
        }
        val rowOffset = lastRow * rowStrideL
        if (lastCol > 0L && pixelStrideL > Long.MAX_VALUE / lastCol) {
            return YPlaneExtractResult.Error("stride_overflow")
        }
        val colOffset = lastCol * pixelStrideL
        if (rowOffset > Long.MAX_VALUE - colOffset) {
            return YPlaneExtractResult.Error("stride_overflow")
        }
        val lastRelativeByte = rowOffset + colOffset
        val availableBytes = (bufferLimit - bufferPosition).toLong()
        if (lastRelativeByte >= availableBytes) {
            return YPlaneExtractResult.Error("plane_buffer_out_of_bounds")
        }

        val swap = rotationDeg == 90 || rotationDeg == 270
        val outW = if (swap) cropH else cropW
        val outH = if (swap) cropW else cropH
        val luma = FloatArray(pixelCount.toInt())

        val baseOffset = bufferPosition.toLong()
        for (sy in 0 until cropH) {
            val srcRow = (cropTop + sy).toLong() * rowStrideL
            for (sx in 0 until cropW) {
                val srcCol = (cropLeft + sx).toLong() * pixelStrideL
                val idxL = baseOffset + srcRow + srcCol
                if (idxL < bufferPosition.toLong() || idxL >= bufferLimit.toLong()) {
                    luma.fill(0f)
                    return YPlaneExtractResult.Error("plane_buffer_out_of_bounds")
                }
                val raw = bufferBytes[idxL.toInt()].toInt() and 0xFF
                val scaled = if (fullRange) {
                    raw.toFloat()
                } else {
                    ((raw.toDouble() - 16.0) * (255.0 / 219.0)).coerceIn(0.0, 255.0).toFloat()
                }
                val dx: Int
                val dy: Int
                when (rotationDeg) {
                    90 -> {
                        dx = cropH - 1 - sy
                        dy = sx
                    }
                    180 -> {
                        dx = cropW - 1 - sx
                        dy = cropH - 1 - sy
                    }
                    270 -> {
                        dx = sy
                        dy = cropW - 1 - sx
                    }
                    else -> {
                        dx = sx
                        dy = sy
                    }
                }
                luma[dy * outW + dx] = scaled
            }
        }

        return YPlaneExtractResult.Ok(
            YCropExtraction(
                width = outW,
                height = outH,
                luma = luma,
                fullRange = fullRange,
                rotationDeg = rotationDeg,
                sourceCropLeft = cropLeft,
                sourceCropTop = cropTop,
                sourceCropWidth = cropW,
                sourceCropHeight = cropH
            )
        )
    }

    /**
     * Reads from a ByteBuffer without mutating its position or limit, delegating to extractYCropFromPlaneBytes.
     */
    fun extractYCropFromPlaneBuffer(
        buffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropLeft: Int = 0,
        cropTop: Int = 0,
        cropRight: Int = imageWidth,
        cropBottom: Int = imageHeight,
        rotationDeg: Int = 0,
        fullRange: Boolean = true
    ): YPlaneExtractResult {
        return try {
            val dup = buffer.duplicate()
            val remaining = dup.remaining()
            if (remaining <= 0) {
                return YPlaneExtractResult.Error("empty_plane_buffer")
            }
            val bytes = ByteArray(remaining)
            dup.get(bytes)
            extractYCropFromPlaneBytes(
                bufferBytes = bytes,
                bufferPosition = 0,
                bufferLimit = bytes.size,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                rowStride = rowStride,
                pixelStride = pixelStride,
                cropLeft = cropLeft,
                cropTop = cropTop,
                cropRight = cropRight,
                cropBottom = cropBottom,
                rotationDeg = rotationDeg,
                fullRange = fullRange
            )
        } catch (e: RuntimeException) {
            YPlaneExtractResult.Error("buffer_read_failed:${e.javaClass.simpleName}")
        }
    }

    /**
     * Copies a bounded canonical Y-plane crop honoring crop rect, rowStride, pixelStride,
     * limited-vs-full range, and rotation, and ALWAYS closes the Image in a finally block.
     * Never writes camera frames to disk.
     */
    fun extractYPlaneCropAndClose(
        image: Image,
        cropRect: Rect? = null,
        rotationDeg: Int = 0,
        fullRange: Boolean = true
    ): YPlaneExtractResult {
        return try {
            if (image.format != ImageFormat.YUV_420_888) {
                return YPlaneExtractResult.Error("unsupported_image_format:${image.format}")
            }
            val plane = image.planes.firstOrNull()
                ?: return YPlaneExtractResult.Error("missing_y_plane")
            val width = image.width
            val height = image.height
            val rect = cropRect ?: runCatching { image.cropRect }.getOrNull()
            val left = rect?.left ?: 0
            val top = rect?.top ?: 0
            val right = rect?.right ?: width
            val bottom = rect?.bottom ?: height
            extractYCropFromPlaneBuffer(
                buffer = plane.buffer,
                imageWidth = width,
                imageHeight = height,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                cropLeft = left,
                cropTop = top,
                cropRight = right,
                cropBottom = bottom,
                rotationDeg = rotationDeg,
                fullRange = fullRange
            )
        } catch (e: RuntimeException) {
            YPlaneExtractResult.Error("image_extract_failed:${e.javaClass.simpleName}")
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * Legacy compatibility helper: copies active Y-plane bytes respecting buffer position/limit
     * and closes Image immediately. Prefer extractYPlaneCropAndClose for new code.
     */
    fun extractYPlaneBytesAndClose(image: Image): Triple<ByteArray, Int, Int>? {
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            if (plane.rowStride <= 0 || plane.pixelStride <= 0) return null
            val buf = plane.buffer.duplicate()
            val remaining = buf.remaining()
            if (remaining <= 0) return null
            val out = ByteArray(remaining)
            buf.get(out)
            Triple(out, plane.rowStride, plane.pixelStride)
        } catch (_: RuntimeException) {
            null
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * Selects reference (2s), quiet (5s), and test (10s) frame offsets within one frame period (P08.03).
     * Rejects gaps beyond one measured frame period and rejects duplicate selections.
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
        val usedTimestamps = mutableSetOf<Long>()
        val sels = targetsSec.map { (label, sec) ->
            val targetOff = sec * 1_000_000_000L
            val closest = frameTimestampsNs.minByOrNull { abs((it - originNs) - targetOff) }
            if (closest == null) {
                FrameSelectionRecord(label, targetOff, null, null, allowed, false, "no_frames")
            } else {
                val actualOff = closest - originNs
                val delta = abs(actualOff - targetOff)
                when {
                    delta > allowed ->
                        FrameSelectionRecord(label, targetOff, actualOff, delta, allowed, false, "timestamp_gap_exceeds_frame_period")
                    !usedTimestamps.add(closest) ->
                        FrameSelectionRecord(label, targetOff, actualOff, delta, allowed, false, "duplicate_frame_selection")
                    else ->
                        FrameSelectionRecord(label, targetOff, actualOff, delta, allowed, true, null)
                }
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
