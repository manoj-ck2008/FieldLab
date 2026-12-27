package dev.fieldlab.probe.capture

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class LuxReading(
    val available: Boolean,
    val lux: Float?,             // Genuine 0.0f preserved! Null only when unavailable/unseen.
    val eventTimeNs: Long?,
    val receiptAgeMs: Long?,
    val reportingMode: Int?,
    val maxRange: Float?,
    val saturated: Boolean,
    val reason: String?
)

/**
 * Foreground ambient light observer (P07.01).
 * On-change sensors emit only on change: displays last event + age, never fabricates repeated values.
 * Kept strictly distinct from camera luma.
 */
class LuxSource(
    private val sensors: SensorManager,
    private val handler: Handler,
    private val clock: MonotonicClock = AndroidMonotonicClock()
) {
    private var listener: SensorEventListener? = null
    private val observers = CopyOnWriteArrayList<(LuxReading) -> Unit>()

    @Volatile
    private var latest: LuxReading = initialUnavailable()

    private fun initialUnavailable(): LuxReading {
        val s = sensors.getDefaultSensor(Sensor.TYPE_LIGHT)
        return if (s == null) {
            LuxReading(false, null, null, null, null, null, false, "light_sensor_absent")
        } else {
            LuxReading(true, null, null, null, s.reportingMode, s.maximumRange, false, "awaiting_event")
        }
    }

    fun state(nowElapsedNs: Long = clock.elapsedRealtimeNanos()): LuxReading {
        val cur = latest
        val evNs = cur.eventTimeNs ?: return cur
        return cur.copy(receiptAgeMs = ((nowElapsedNs - evNs) / 1_000_000L).coerceAtLeast(0L))
    }

    fun addObserver(obs: (LuxReading) -> Unit) {
        observers.add(obs)
        obs(state())
    }

    fun removeObserver(obs: (LuxReading) -> Unit) {
        observers.remove(obs)
    }

    fun start(): Boolean {
        if (listener != null) return true
        val s = sensors.getDefaultSensor(Sensor.TYPE_LIGHT) ?: run {
            latest = LuxReading(false, null, null, null, null, null, false, "light_sensor_absent")
            observers.forEach { it(latest) }
            return false
        }
        val maxR = s.maximumRange
        val mode = s.reportingMode
        val l = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                if (listener !== this || event.values.isEmpty()) return
                val lux = event.values[0]
                if (!lux.isFinite() || lux < 0f) {
                    latest = LuxReading(true, null, event.timestamp, 0L, mode, maxR, false, "invalid_lux_value")
                } else {
                    val sat = maxR > 0f && lux >= maxR * 0.99f
                    latest = LuxReading(
                        available = true,
                        lux = lux, // genuine 0.0f preserved!
                        eventTimeNs = event.timestamp,
                        receiptAgeMs = ((clock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L).coerceAtLeast(0L),
                        reportingMode = mode,
                        maxRange = maxR,
                        saturated = sat,
                        reason = if (sat) "sensor_saturated" else null
                    )
                }
                observers.forEach { it(latest) }
            }
        }
        listener = l
        val ok = try {
            sensors.registerListener(l, s, SensorManager.SENSOR_DELAY_NORMAL, 0, handler)
        } catch (_: RuntimeException) {
            false
        }
        if (!ok) {
            listener = null
            latest = LuxReading(false, null, null, null, mode, maxR, false, "registration_failed")
            observers.forEach { it(latest) }
        }
        return ok
    }

    fun stop() {
        listener?.let { runCatching { sensors.unregisterListener(it) } }
        listener = null
    }
}

data class AudioSummary(
    val supported: Boolean,
    val rmsDbfs: Double?, // Relative dBFS only (never certified dBA). Null on silence or unsupported.
    val isSilence: Boolean,
    val clippedFraction: Double,
    val sampleCount: Int,
    val sampleRateHz: Int,
    val processingMatched: Boolean,
    val reason: String?
)

/**
 * Pure in-memory relative audio summary engine (P07.04).
 * Never persists conversations or audio media. Requires explicit permission, user action,
 * and matched gain/processing/sampleRate before any comparison.
 * Audio capture in production remains DISABLED until explicitly opted in & validated on handset.
 */
object AudioSummaryEngine {
    const val AUDIO_FEATURE_ENABLED_BY_DEFAULT = false

    fun summarizePcm16(
        samples: ShortArray,
        sampleRateHz: Int,
        processingMatched: Boolean
    ): AudioSummary {
        if (!processingMatched) {
            return AudioSummary(false, null, false, 0.0, 0, sampleRateHz, false, "processing_or_gain_unmatched")
        }
        if (samples.isEmpty() || sampleRateHz <= 0) {
            return AudioSummary(true, null, false, 0.0, 0, sampleRateHz, true, "empty_buffer")
        }
        var sumSq = 0.0
        var clipped = 0
        for (s in samples) {
            val v = s.toInt()
            if (v <= -32767 || v >= 32767) clipped++
            val norm = v.toDouble() / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / samples.size.toDouble())
        val clipFrac = clipped.toDouble() / samples.size.toDouble()
        if (rms <= 1e-12) {
            return AudioSummary(true, null, true, clipFrac, samples.size, sampleRateHz, true, "digital_silence")
        }
        val dbfs = 20.0 * log10(rms)
        val reason = if (clipFrac > 0.01) "clipping_detected" else null
        return AudioSummary(true, dbfs, false, clipFrac, samples.size, sampleRateHz, true, reason)
    }

    fun compareRelativeDbfs(baseline: AudioSummary, current: AudioSummary): Pair<Double?, String?> {
        if (!baseline.processingMatched || !current.processingMatched) {
            return null to "processing_or_gain_unmatched"
        }
        if (baseline.sampleRateHz != current.sampleRateHz) {
            return null to "sample_rate_mismatch"
        }
        val b = baseline.rmsDbfs ?: return null to (baseline.reason ?: "baseline_unavailable")
        val c = current.rmsDbfs ?: return null to (current.reason ?: "current_unavailable")
        if (baseline.clippedFraction > 0.01 || current.clippedFraction > 0.01) {
            return null to "clipping_detected"
        }
        if (abs(c - b).isNaN()) return null to "invalid_delta"
        return (c - b) to null
    }
}
