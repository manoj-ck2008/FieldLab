package dev.fieldlab.probe.evidence

import dev.fieldlab.probe.capture.ImuSampleEvent
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Policy parameters remain UNVALIDATED until CE4 still vs handling control sets lock them (P04.06-P04.08).
 */
data class MotionPolicy(
    val revision: String = "motion-proposal-unvalidated-1",
    val validatedOnDevice: Boolean = false,
    val windowNs: Long = 2_000_000_000L,
    val minAccelSamplesPerWindow: Int = 20,
    val minGyroSamplesPerWindow: Int = 20,
    val maxAccelNormSpreadMs2: Double = 0.25,
    val maxGravityAngleDeg: Double = 2.0,
    val maxGyroRmsRadS: Double = 0.05,
    val maxGyroPeakRadS: Double = 0.15,
    val maxAccelRangeClipMs2: Double = 38.0
)

enum class StillnessStatus {
    STATIONARY_CANDIDATE, // Passed numerical windows (still provisional if policy not device-validated)
    HANDLING_DETECTED,
    CLIPPED_OR_INVALID,
    STILLNESS_UNVERIFIED  // Missing IMU or insufficient coverage
}

data class MotionWindowSummary(
    val windowIndex: Int,
    val startNs: Long,
    val endNs: Long,
    val accelCount: Int,
    val gyroCount: Int,
    val accelNormSpreadMs2: Double?,
    val gravityShiftDeg: Double?,
    val gyroRmsRadS: Double?,
    val gyroPeakRadS: Double?,
    val accelResidualRmsMs2: Double?, // P07.02 vibration summary (axis mean removed)
    val status: StillnessStatus,
    val reasons: List<String>
)

data class MotionScreenResult(
    val policyRevision: String,
    val policyValidated: Boolean,
    val overallStatus: StillnessStatus,
    val windows: List<MotionWindowSummary>,
    val rejectedWindowCount: Int,
    val vibrationMedianRmsMs2: Double?, // Only when mounted/stationary and valid
    val reasons: List<String>
)

/**
 * Aligns accelerometer (m/s^2) and gyroscope (rad/s) into nonoverlapping 2-second windows
 * anchored to the recording origin [recordStartNs, recordEndNs).
 * Never silently trims to "best seconds": any handling window marks the visit for retake.
 */
object MagneticQuality {
    fun screenMotion(
        imuSamples: List<ImuSampleEvent>,
        recordStartNs: Long,
        recordEndNs: Long,
        policy: MotionPolicy = MotionPolicy()
    ): MotionScreenResult {
        if (recordEndNs <= recordStartNs || policy.windowNs <= 0L) {
            return MotionScreenResult(
                policy.revision, policy.validatedOnDevice,
                StillnessStatus.CLIPPED_OR_INVALID, emptyList(), 0, null,
                listOf("invalid_time_range")
            )
        }
        val accel = imuSamples.filter { it.sensorType == "accel" && it.eventTimeNs >= recordStartNs && it.eventTimeNs < recordEndNs }
        val gyro = imuSamples.filter { it.sensorType == "gyro" && it.eventTimeNs >= recordStartNs && it.eventTimeNs < recordEndNs }
        if (accel.isEmpty() || gyro.isEmpty()) {
            val missing = buildList {
                if (accel.isEmpty()) add("missing_accelerometer")
                if (gyro.isEmpty()) add("missing_gyroscope")
            }
            return MotionScreenResult(
                policy.revision, policy.validatedOnDevice,
                StillnessStatus.STILLNESS_UNVERIFIED, emptyList(), 0, null, missing
            )
        }

        val spanNs = recordEndNs - recordStartNs
        val windowCount = (spanNs / policy.windowNs).toInt().coerceAtLeast(1)
        val summaries = mutableListOf<MotionWindowSummary>()
        var prevGravity: Triple<Double, Double, Double>? = null
        var anyHandling = false
        var anyClip = false
        var anyUnverified = false
        val vibValues = mutableListOf<Double>()

        for (idx in 0 until windowCount) {
            val ws = recordStartNs + idx * policy.windowNs
            val we = minOf(recordEndNs, ws + policy.windowNs)
            val wa = accel.filter { it.eventTimeNs in ws until we }
            val wg = gyro.filter { it.eventTimeNs in ws until we }
            val reasons = mutableListOf<String>()

            if (wa.any { !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() || abs(it.x) > policy.maxAccelRangeClipMs2 || abs(it.y) > policy.maxAccelRangeClipMs2 || abs(it.z) > policy.maxAccelRangeClipMs2 } ||
                wg.any { !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() }) {
                anyClip = true
                summaries.add(MotionWindowSummary(idx, ws, we, wa.size, wg.size, null, null, null, null, null, StillnessStatus.CLIPPED_OR_INVALID, listOf("imu_clip_or_nonfinite")))
                continue
            }

            if (wa.size < policy.minAccelSamplesPerWindow || wg.size < policy.minGyroSamplesPerWindow) {
                anyUnverified = true
                if (wa.size < policy.minAccelSamplesPerWindow) reasons.add("low_accel_coverage")
                if (wg.size < policy.minGyroSamplesPerWindow) reasons.add("low_gyro_coverage")
                summaries.add(MotionWindowSummary(idx, ws, we, wa.size, wg.size, null, null, null, null, null, StillnessStatus.STILLNESS_UNVERIFIED, reasons))
                continue
            }

            val norms = wa.map { sqrt(it.x.toDouble() * it.x + it.y.toDouble() * it.y + it.z.toDouble() * it.z) }.sorted()
            val normSpread = norms.last() - norms.first()
            val mx = median(wa.map { it.x.toDouble() })
            val my = median(wa.map { it.y.toDouble() })
            val mz = median(wa.map { it.z.toDouble() })
            val gravNorm = sqrt(mx * mx + my * my + mz * mz)
            var gravShiftDeg: Double? = null
            if (gravNorm > 1e-3) {
                val cur = Triple(mx / gravNorm, my / gravNorm, mz / gravNorm)
                prevGravity?.let { prev ->
                    val dot = (prev.first * cur.first + prev.second * cur.second + prev.third * cur.third).coerceIn(-1.0, 1.0)
                    gravShiftDeg = Math.toDegrees(acos(dot))
                }
                prevGravity = cur
            }

            // Vibration residual (P07.02): subtract per-axis mean inside stationary window, compute RMS vector residual.
            val axMean = wa.sumOf { it.x.toDouble() } / wa.size
            val ayMean = wa.sumOf { it.y.toDouble() } / wa.size
            val azMean = wa.sumOf { it.z.toDouble() } / wa.size
            val vibRms = sqrt(
                wa.sumOf {
                    val dx = it.x - axMean
                    val dy = it.y - ayMean
                    val dz = it.z - azMean
                    dx * dx + dy * dy + dz * dz
                } / wa.size
            )

            val gRms = sqrt(wg.sumOf { it.x.toDouble() * it.x + it.y.toDouble() * it.y + it.z.toDouble() * it.z } / wg.size)
            val gPeak = wg.maxOf { sqrt(it.x.toDouble() * it.x + it.y.toDouble() * it.y + it.z.toDouble() * it.z) }

            if (normSpread > policy.maxAccelNormSpreadMs2) reasons.add("accel_spread_high")
            if (gravShiftDeg != null && gravShiftDeg!! > policy.maxGravityAngleDeg) reasons.add("gravity_direction_shift")
            if (gRms > policy.maxGyroRmsRadS) reasons.add("gyro_rms_high")
            if (gPeak > policy.maxGyroPeakRadS) reasons.add("gyro_peak_high")

            val wStatus = if (reasons.isNotEmpty()) {
                anyHandling = true
                StillnessStatus.HANDLING_DETECTED
            } else {
                vibValues.add(vibRms)
                StillnessStatus.STATIONARY_CANDIDATE
            }
            summaries.add(
                MotionWindowSummary(idx, ws, we, wa.size, wg.size, normSpread, gravShiftDeg, gRms, gPeak, vibRms, wStatus, reasons)
            )
        }

        val overall = when {
            anyClip -> StillnessStatus.CLIPPED_OR_INVALID
            anyHandling -> StillnessStatus.HANDLING_DETECTED
            anyUnverified -> StillnessStatus.STILLNESS_UNVERIFIED
            !policy.validatedOnDevice -> StillnessStatus.STILLNESS_UNVERIFIED
            else -> StillnessStatus.STATIONARY_CANDIDATE
        }
        val overallReasons = buildList {
            if (anyClip) add("imu_clip_or_nonfinite")
            if (anyHandling) add("handling_in_one_or_more_windows")
            if (anyUnverified) add("insufficient_imu_coverage")
            if (!policy.validatedOnDevice) add("policy_unvalidated_on_device")
        }
        val vibMed = if (!anyHandling && !anyClip && vibValues.isNotEmpty()) median(vibValues) else null
        val rejectedCount = summaries.count { it.status == StillnessStatus.HANDLING_DETECTED || it.status == StillnessStatus.CLIPPED_OR_INVALID }
        return MotionScreenResult(policy.revision, policy.validatedOnDevice, overall, summaries, rejectedCount, vibMed, overallReasons)
    }

    /** Uncalibrated magnetometer hard-iron bias separation (never subtract twice!). */
    fun calibratedMagnitudeFromUncalibrated(rawX: Double, rawY: Double, rawZ: Double, biasX: Double, biasY: Double, biasZ: Double): Double {
        val cx = rawX - biasX
        val cy = rawY - biasY
        val cz = rawZ - biasZ
        return sqrt(cx * cx + cy * cy + cz * cz)
    }

    fun median(values: List<Double>): Double {
        require(values.isNotEmpty()) { "Cannot compute median of empty list" }
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else 0.5 * (s[m - 1] + s[m])
    }

    fun mad(values: List<Double>, med: Double = median(values)): Double =
        median(values.map { abs(it - med) })
}
