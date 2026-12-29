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
    val reason: String?,
    val receiptTimeNs: Long? = null,
    val resolution: Float? = null,
    val eventCount: Long = 0L
)

/**
 * Pure generation-guarded ambient light state tracker (W11).
 * Keeps eventTimeNs, receiptTimeNs, resolution, maxRange, saturation, and eventCount.
 * Quiet intervals advance displayed receiptAgeMs without incrementing eventCount.
 */
class LuxTracker(
    private val clock: MonotonicClock,
    private val sensorAvailable: Boolean = true,
    private val reportingMode: Int? = null,
    private val maxRange: Float? = null,
    private val resolution: Float? = null
) {
    var generation: Long = 0L
        private set
    var active: Boolean = false
        private set
    var eventCount: Long = 0L
        private set
    var latest: LuxReading = if (sensorAvailable) {
        LuxReading(true, null, null, null, reportingMode, maxRange, false, "awaiting_event", resolution = resolution)
    } else {
        LuxReading(false, null, null, null, null, null, false, "light_sensor_absent")
    }
        private set

    fun start(): Long? {
        if (active) return null
        active = true
        return ++generation
    }

    fun stop(): Long {
        active = false
        return ++generation
    }

    fun onSensorEvent(lux: Float, eventTimeNs: Long, eventGeneration: Long = generation): Boolean {
        if (!active || eventGeneration != generation) return false
        val receiptNs = clock.elapsedRealtimeNanos()
        eventCount++
        val initialAgeMs = if (receiptNs >= eventTimeNs) {
            (receiptNs - eventTimeNs) / 1_000_000L
        } else {
            null
        }
        latest = if (!lux.isFinite() || lux < 0f) {
            LuxReading(
                available = true,
                lux = null,
                eventTimeNs = eventTimeNs,
                receiptAgeMs = initialAgeMs,
                reportingMode = reportingMode,
                maxRange = maxRange,
                saturated = false,
                reason = "invalid_lux_value",
                receiptTimeNs = receiptNs,
                resolution = resolution,
                eventCount = eventCount
            )
        } else {
            val maxR = maxRange ?: 0f
            val sat = maxR > 0f && lux >= maxR * 0.99f
            val reason = when {
                sat -> "sensor_saturated"
                initialAgeMs == null -> "event_time_ahead_of_receipt"
                else -> null
            }
            LuxReading(
                available = true,
                lux = lux, // genuine 0.0f preserved!
                eventTimeNs = eventTimeNs,
                receiptAgeMs = initialAgeMs,
                reportingMode = reportingMode,
                maxRange = maxRange,
                saturated = sat,
                reason = reason,
                receiptTimeNs = receiptNs,
                resolution = resolution,
                eventCount = eventCount
            )
        }
        return true
    }

    fun state(nowElapsedNs: Long = clock.elapsedRealtimeNanos()): LuxReading {
        val cur = latest
        val anchorNs = cur.receiptTimeNs ?: cur.eventTimeNs ?: return cur
        val ageMs = if (nowElapsedNs >= anchorNs) (nowElapsedNs - anchorNs) / 1_000_000L else null
        val reason = if (ageMs == null) "clock_backwards" else cur.reason
        return cur.copy(receiptAgeMs = ageMs, reason = reason)
    }

    fun refreshAge(nowElapsedNs: Long = clock.elapsedRealtimeNanos()): LuxReading {
        val updated = state(nowElapsedNs)
        if (active) {
            latest = updated
        }
        return updated
    }

    fun markUnavailable(reason: String) {
        latest = LuxReading(
            available = false,
            lux = null,
            eventTimeNs = null,
            receiptAgeMs = null,
            reportingMode = reportingMode,
            maxRange = maxRange,
            saturated = false,
            reason = reason,
            resolution = resolution,
            eventCount = eventCount
        )
    }
}

/**
 * Foreground ambient light observer (P07.01, W11).
 * On-change sensors emit only on change: displays last event + age, never fabricates repeated values.
 * Kept strictly distinct from camera luma.
 */
class LuxSource(
    private val sensors: SensorManager,
    private val handler: Handler,
    private val clock: MonotonicClock = AndroidMonotonicClock()
) {
    private var listener: SensorEventListener? = null
    private var tracker: LuxTracker = createTracker()
    private val observers = CopyOnWriteArrayList<(LuxReading) -> Unit>()

    private fun createTracker(): LuxTracker {
        val s = sensors.getDefaultSensor(Sensor.TYPE_LIGHT)
        return if (s == null) {
            LuxTracker(clock, sensorAvailable = false)
        } else {
            LuxTracker(clock, sensorAvailable = true, reportingMode = s.reportingMode, maxRange = s.maximumRange, resolution = s.resolution)
        }
    }

    fun eventCount(): Long = tracker.eventCount

    fun state(nowElapsedNs: Long = clock.elapsedRealtimeNanos()): LuxReading = tracker.state(nowElapsedNs)

    /**
     * Recomputes displayed receiptAgeMs from the last receipt/event time without incrementing eventCount.
     * When stopped/paused, does not publish to observers.
     */
    fun refreshAge(nowElapsedNs: Long = clock.elapsedRealtimeNanos()): LuxReading {
        val updated = tracker.refreshAge(nowElapsedNs)
        if (listener != null && tracker.active) {
            observers.forEach { it(updated) }
        }
        return updated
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
            tracker.markUnavailable("light_sensor_absent")
            observers.forEach { it(tracker.latest) }
            return false
        }
        val activeTracker = LuxTracker(
            clock = clock,
            sensorAvailable = true,
            reportingMode = s.reportingMode,
            maxRange = s.maximumRange,
            resolution = s.resolution
        )
        tracker = activeTracker
        val myGen = activeTracker.start() ?: return true
        val l = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                if (listener !== this || tracker !== activeTracker || event.values.isEmpty()) return
                if (activeTracker.onSensorEvent(event.values[0], event.timestamp, myGen)) {
                    if (listener === this && tracker === activeTracker && activeTracker.active) {
                        observers.forEach { it(activeTracker.latest) }
                    }
                }
            }
        }
        listener = l
        val ok = try {
            sensors.registerListener(l, s, SensorManager.SENSOR_DELAY_NORMAL, 0, handler)
        } catch (_: RuntimeException) {
            false
        }
        if (!ok && listener === l && tracker === activeTracker) {
            activeTracker.stop()
            listener = null
            activeTracker.markUnavailable("registration_failed")
            observers.forEach { it(activeTracker.latest) }
        }
        return ok
    }

    fun stop() {
        tracker.stop()
        val l = listener
        listener = null
        l?.let { runCatching { sensors.unregisterListener(it) } }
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
