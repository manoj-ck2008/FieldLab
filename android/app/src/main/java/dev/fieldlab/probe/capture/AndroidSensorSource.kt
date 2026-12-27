package dev.fieldlab.probe.capture

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

class AndroidMonotonicClock : MonotonicClock {
    override fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

class HandlerScheduler(private val handler: Handler) : CaptureScheduler {
    override fun post(action: () -> Unit) {
        handler.post(action)
    }

    override fun postDelayed(delayMs: Long, action: () -> Unit): CaptureScheduler.CancelToken {
        val runnable = Runnable(action)
        handler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return object : CaptureScheduler.CancelToken {
            override fun cancel() {
                handler.removeCallbacks(runnable)
            }
        }
    }
}

class AndroidCapabilitiesReader(
    private val sensors: SensorManager
) : CapabilitiesReader {
    private val specList = listOf(
        Triple("mag_calibrated", "Compass", Sensor.TYPE_MAGNETIC_FIELD),
        Triple("mag_uncalibrated", "Uncalibrated compass", Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED),
        Triple("accelerometer", "Accel", Sensor.TYPE_ACCELEROMETER),
        Triple("gyroscope", "Gyro", Sensor.TYPE_GYROSCOPE),
        Triple("light", "Light", Sensor.TYPE_LIGHT)
    )

    override fun read(): List<CapabilityInfo> = specList.map { (id, label, type) ->
        val s = sensors.getDefaultSensor(type)
        if (s == null) {
            CapabilityInfo(
                id = id,
                label = label,
                status = CapabilityStatus.UNAVAILABLE,
                reason = "sensor_absent"
            )
        } else {
            CapabilityInfo(
                id = id,
                label = label,
                status = CapabilityStatus.AVAILABLE,
                vendor = s.vendor,
                name = s.name,
                version = s.version,
                minDelayUs = s.minDelay,
                maxDelayUs = s.maxDelay,
                resolution = s.resolution,
                maximumRange = s.maximumRange,
                reportingMode = s.reportingMode
            )
        }
    }

    override fun isMagneticAvailable(): Boolean =
        sensors.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null
}

/**
 * Owns SensorManager listener registrations on a dedicated worker Handler.
 * Copies SensorEvent arrays immediately so no mutable Android object escapes.
 */
class AndroidSensorSource(
    private val sensors: SensorManager,
    private val handler: Handler,
    private val clock: MonotonicClock = AndroidMonotonicClock()
) : CaptureSource {

    override fun start(request: CaptureRequest, sink: SampleSink): CloseableLease {
        val closed = AtomicBoolean(false)
        val registeredListeners = mutableListOf<SensorEventListener>()

        fun registerOne(streamType: String, sensorType: Int, periodUs: Int): Boolean {
            val sensor = sensors.getDefaultSensor(sensorType) ?: run {
                sink.onRegistrationFailed(streamType, "sensor_absent")
                return false
            }
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {
                    if (closed.get()) return
                    sink.onAccuracyChanged(streamType, accuracy)
                }

                override fun onSensorChanged(event: SensorEvent) {
                    if (closed.get()) return
                    val receiptNs = clock.elapsedRealtimeNanos()
                    val v = event.values
                    if (v.size < 3) return
                    when (sensorType) {
                        Sensor.TYPE_MAGNETIC_FIELD,
                        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> {
                            sink.onMagSample(
                                MagSampleEvent(
                                    eventTimeNs = event.timestamp,
                                    receiptTimeNs = receiptNs,
                                    x = v[0],
                                    y = v[1],
                                    z = v[2],
                                    accuracy = event.accuracy
                                )
                            )
                        }
                        Sensor.TYPE_ACCELEROMETER -> {
                            sink.onImuSample(
                                ImuSampleEvent(
                                    sensorType = "accel",
                                    eventTimeNs = event.timestamp,
                                    receiptTimeNs = receiptNs,
                                    x = v[0],
                                    y = v[1],
                                    z = v[2],
                                    accuracy = event.accuracy
                                )
                            )
                        }
                        Sensor.TYPE_GYROSCOPE -> {
                            sink.onImuSample(
                                ImuSampleEvent(
                                    sensorType = "gyro",
                                    eventTimeNs = event.timestamp,
                                    receiptTimeNs = receiptNs,
                                    x = v[0],
                                    y = v[1],
                                    z = v[2],
                                    accuracy = event.accuracy
                                )
                            )
                        }
                    }
                }
            }
            val ok = try {
                sensors.registerListener(listener, sensor, periodUs, 0, handler)
            } catch (_: SecurityException) {
                false
            } catch (_: RuntimeException) {
                false
            }
            if (!ok) {
                sink.onRegistrationFailed(streamType, "registration_failed")
                return false
            }
            registeredListeners.add(listener)
            return true
        }

        val primaryType = when (request.mode) {
            CaptureMode.MAGNETIC_UNCALIBRATED -> Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED
            else -> Sensor.TYPE_MAGNETIC_FIELD
        }
        val primaryOk = registerOne(
            streamType = request.mode.name.lowercase(),
            sensorType = primaryType,
            periodUs = request.samplePeriodUs
        )
        if (primaryOk && request.includeImu) {
            // Optional IMU streams: absence does not abort magnetic capture.
            registerOne("accel", Sensor.TYPE_ACCELEROMETER, 10_000)
            registerOne("gyro", Sensor.TYPE_GYROSCOPE, 10_000)
        }
        if (!primaryOk) {
            registeredListeners.forEach { runCatching { sensors.unregisterListener(it) } }
            registeredListeners.clear()
            closed.set(true)
        }

        return object : CloseableLease {
            override val isClosed: Boolean get() = closed.get()
            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    for (listener in registeredListeners) {
                        runCatching { sensors.unregisterListener(listener) }
                    }
                    registeredListeners.clear()
                }
            }
        }
    }
}
