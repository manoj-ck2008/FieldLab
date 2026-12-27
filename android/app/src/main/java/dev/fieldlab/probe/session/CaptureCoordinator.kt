package dev.fieldlab.probe.session

import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.CaptureScheduler
import dev.fieldlab.probe.capture.CaptureSource
import dev.fieldlab.probe.capture.CapabilitiesReader
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.CloseableLease
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.MagSampleEvent
import dev.fieldlab.probe.capture.MonotonicClock
import dev.fieldlab.probe.capture.SampleSink
import dev.fieldlab.probe.capture.StreamDescriptor
import dev.fieldlab.probe.nativecore.Analyzer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single active capture owner implementing the section 07 state machine:
 * Idle -> Checking -> Settling -> Recording -> Freezing -> Validating -> Analysing -> Review -> Saving / Discarded.
 *
 * Guarantees:
 * - Only one active capture generation at a time (second start rejected while busy).
 * - Cancel / pause invalidates generation token before closing leases.
 * - Late callbacks from attempt N can never mutate attempt N+1.
 * - Bounded queues with explicit overflow/loss counters (never overwrites silently).
 * - UI progress updates throttled to 5-10 Hz; final state posted immediately.
 */
class CaptureCoordinator(
    private val capabilities: CapabilitiesReader,
    private val source: CaptureSource,
    private val analyzer: Analyzer,
    private val clock: MonotonicClock,
    private val captureScheduler: CaptureScheduler,
    private val analysisExecutor: (Runnable) -> Unit,
    private val ioExecutor: (Runnable) -> Unit,
    private val uiDispatcher: (Runnable) -> Unit,
    private val visitSaveSink: VisitSaveSink? = null,
    private val maxMagSamples: Int = FrozenVisit.MAX_RECORDS,
    private val maxImuSamples: Int = 8192,
    private val uiThrottleMs: Long = 150L
) {
    private val stateLock = Any()
    private val nextGen = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<(CaptureSnapshot) -> Unit>()

    @Volatile
    private var currentSnapshot = CaptureSnapshot(
        phase = CapturePhase.IDLE,
        generation = 0L,
        message = "Ready. Export or save before starting another visit."
    )

    private var activeAttempt: ActiveAttempt? = null

    private class ActiveAttempt(
        val generation: Long,
        val request: CaptureRequest,
        val t0Ns: Long,
        val endNs: Long,
        val maxMag: Int,
        val maxImu: Int
    ) {
        val invalidated = AtomicBoolean(false)
        val frozen = AtomicBoolean(false)
        var lease: CloseableLease? = null
        var finishToken: CaptureScheduler.CancelToken? = null
        val magBytes: ByteBuffer = ByteBuffer.allocate(maxMag * FrozenVisit.RECORD_BYTES)
            .order(ByteOrder.nativeOrder())
        var magCount = 0
        var droppedMag = 0
        var lateMag = 0
        var overflowed = false
        val receiptLatencies = ArrayList<Long>(minOf(maxMag, 2048))
        val imuList = ArrayList<ImuSampleEvent>(minOf(maxImu, 2048))
        var imuOverflowed = false
        var droppedImu = 0
        var lastUiEmitMs = Long.MIN_VALUE
        var registrationFailedReason: String? = null
        var closeCount = 0
    }

    fun snapshot(): CaptureSnapshot = currentSnapshot

    fun addListener(listener: (CaptureSnapshot) -> Unit) {
        listeners.add(listener)
        listener(currentSnapshot)
    }

    fun removeListener(listener: (CaptureSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun start(request: CaptureRequest): Boolean {
        val attemptGen: Long
        synchronized(stateLock) {
            if (isBusyPhase(currentSnapshot.phase)) {
                return false
            }
            attemptGen = nextGen.incrementAndGet()
            emitLocked(
                CaptureSnapshot(
                    phase = CapturePhase.CHECKING,
                    generation = attemptGen,
                    attemptId = request.attemptId,
                    message = "Checking sensor availability..."
                )
            )
        }

        if (!capabilities.isMagneticAvailable()) {
            finishIfCurrent(attemptGen) {
                CaptureSnapshot(
                    phase = CapturePhase.FAILED,
                    generation = attemptGen,
                    attemptId = request.attemptId,
                    failure = FailureCategory.CAPABILITY_UNAVAILABLE,
                    message = "Magnetic sensor unavailable on this device."
                )
            }
            return false
        }

        if (!analyzer.isAvailable()) {
            finishIfCurrent(attemptGen) {
                CaptureSnapshot(
                    phase = CapturePhase.FAILED,
                    generation = attemptGen,
                    attemptId = request.attemptId,
                    failure = FailureCategory.LIBRARY_UNAVAILABLE,
                    message = "Native engine unavailable. Check ABI and packaging."
                )
            }
            return false
        }

        captureScheduler.post {
            val nowNs = clock.elapsedRealtimeNanos()
            val t0Ns = nowNs + request.settleNs
            val endNs = t0Ns + request.recordNs
            val attempt = ActiveAttempt(attemptGen, request, t0Ns, endNs, maxMagSamples, maxImuSamples)

            synchronized(stateLock) {
                if (currentSnapshot.generation != attemptGen || currentSnapshot.phase != CapturePhase.CHECKING) {
                    return@post
                }
                activeAttempt = attempt
                emitLocked(
                    CaptureSnapshot(
                        phase = CapturePhase.SETTLING,
                        generation = attemptGen,
                        attemptId = request.attemptId,
                        message = "Settle for ${request.settleNs / 1_000_000_000L} s, then keep still for ${request.recordNs / 1_000_000_000L} s..."
                    )
                )
            }

            val sink = object : SampleSink {
                override fun onMagSample(sample: MagSampleEvent) {
                    handleMagSample(attempt, sample)
                }

                override fun onImuSample(sample: ImuSampleEvent) {
                    handleImuSample(attempt, sample)
                }

                override fun onAccuracyChanged(streamType: String, accuracy: Int) {
                    // Recorded per-sample on Magnetometer events.
                }

                override fun onRegistrationFailed(streamType: String, reason: String) {
                    if (streamType.startsWith("magnetic")) {
                        synchronized(attempt) {
                            attempt.registrationFailedReason = reason
                        }
                    }
                }
            }

            val lease = source.start(request, sink)
            synchronized(attempt) {
                if (attempt.invalidated.get() || attempt.frozen.get()) {
                    closeLeaseOnce(attempt, lease)
                    return@post
                }
                if (attempt.registrationFailedReason != null) {
                    closeLeaseOnce(attempt, lease)
                    failAttempt(attempt, FailureCategory.REGISTRATION_FAILED, "Sensor registration failed: ${attempt.registrationFailedReason}.")
                    return@post
                }
                attempt.lease = lease
                val delayMs = (request.finishDelayNs / 1_000_000L).coerceAtLeast(1L)
                attempt.finishToken = captureScheduler.postDelayed(delayMs) {
                    freezeAndAnalyse(attempt)
                }
            }
        }
        return true
    }

    fun cancel(generation: Long, reason: String = "Visit cancelled."): Boolean {
        val toClose: ActiveAttempt
        synchronized(stateLock) {
            val active = activeAttempt
            if (active == null || active.generation != generation || active.invalidated.get()) {
                return false
            }
            active.invalidated.set(true)
            activeAttempt = null
            toClose = active
            emitLocked(
                CaptureSnapshot(
                    phase = CapturePhase.CANCELLED,
                    generation = generation,
                    attemptId = active.request.attemptId,
                    sampleCount = active.magCount,
                    imuCount = active.imuList.size,
                    droppedCount = active.droppedMag,
                    failure = FailureCategory.CANCELLED,
                    message = reason
                )
            )
        }
        captureScheduler.post {
            synchronized(toClose) {
                toClose.finishToken?.cancel()
                toClose.finishToken = null
                closeLeaseOnce(toClose, toClose.lease)
            }
        }
        return true
    }

    fun cancelActive(reason: String = "Visit cancelled."): Boolean {
        val gen = synchronized(stateLock) { activeAttempt?.generation ?: return false }
        return cancel(gen, reason)
    }

    /**
     * Explicit freeze trigger (used by tests or stop-early flows).
     */
    fun freeze(generation: Long): Boolean {
        val active = synchronized(stateLock) {
            val cur = activeAttempt ?: return false
            if (cur.generation != generation || cur.invalidated.get() || cur.frozen.get()) return false
            cur
        }
        captureScheduler.post { freezeAndAnalyse(active) }
        return true
    }

    fun discard(generation: Long): Boolean {
        synchronized(stateLock) {
            if (currentSnapshot.generation != generation) return false
            if (currentSnapshot.phase != CapturePhase.REVIEW &&
                currentSnapshot.phase != CapturePhase.FAILED &&
                currentSnapshot.phase != CapturePhase.CANCELLED
            ) {
                return false
            }
            emitLocked(
                CaptureSnapshot(
                    phase = CapturePhase.IDLE,
                    generation = generation,
                    message = "Visit discarded. Ready."
                )
            )
        }
        return true
    }

    fun save(generation: Long, sinkOverride: VisitSaveSink? = null): Boolean {
        val sink = sinkOverride ?: visitSaveSink ?: return false
        val frozen: FrozenVisit
        val analysis: AnalysisResult
        synchronized(stateLock) {
            if (currentSnapshot.generation != generation || currentSnapshot.phase != CapturePhase.REVIEW) {
                return false
            }
            frozen = currentSnapshot.frozenVisit ?: return false
            analysis = currentSnapshot.analysisResult ?: return false
            emitLocked(
                currentSnapshot.copy(
                    phase = CapturePhase.SAVING,
                    saveError = null,
                    message = "Saving visit..."
                )
            )
        }
        ioExecutor(Runnable {
            val result = try {
                sink.commit(frozen, analysis)
            } catch (t: Throwable) {
                SaveResult.Failed(t.message ?: "storage_error", retryable = true)
            }
            synchronized(stateLock) {
                if (currentSnapshot.generation != generation) return@Runnable
                when (result) {
                    is SaveResult.Committed -> emitLocked(
                        currentSnapshot.copy(
                            phase = CapturePhase.IDLE,
                            committedVisitId = result.visitId,
                            saveError = null,
                            message = if (result.deduplicated) "Already saved." else "Visit saved."
                        )
                    )
                    is SaveResult.Failed -> emitLocked(
                        currentSnapshot.copy(
                            phase = CapturePhase.REVIEW,
                            failure = FailureCategory.SAVE_FAILED,
                            saveError = result.reason,
                            message = "Save failed: ${result.reason}. Review data retained for retry."
                        )
                    )
                }
            }
        })
        return true
    }

    /** Diagnostics helper for verifying leases close exactly once. */
    fun lastLeaseCloseCountForTest(): Int = synchronized(stateLock) { activeAttempt?.closeCount ?: -1 }

    private fun handleMagSample(attempt: ActiveAttempt, sample: MagSampleEvent) {
        if (attempt.invalidated.get()) return
        synchronized(attempt) {
            if (attempt.invalidated.get()) return
            if (attempt.frozen.get()) {
                attempt.lateMag++
                return
            }
            // Ignore settling samples strictly before t0.
            if (sample.eventTimeNs < attempt.t0Ns) return
            // Reject samples at or after endNs (half-open interval [t0, end)).
            if (sample.eventTimeNs >= attempt.endNs) return

            if (attempt.magBytes.remaining() < FrozenVisit.RECORD_BYTES || attempt.magCount >= attempt.maxMag) {
                attempt.overflowed = true
                attempt.droppedMag++
                return
            }
            val relNs = sample.eventTimeNs - attempt.t0Ns
            attempt.magBytes.putLong(relNs)
            attempt.magBytes.putFloat(sample.x)
            attempt.magBytes.putFloat(sample.y)
            attempt.magBytes.putFloat(sample.z)
            attempt.magBytes.putInt(sample.accuracy)
            attempt.magCount++
            attempt.receiptLatencies.add(sample.receiptTimeNs - sample.eventTimeNs)

            val nowMs = sample.receiptTimeNs / 1_000_000L
            if (nowMs - attempt.lastUiEmitMs >= uiThrottleMs) {
                attempt.lastUiEmitMs = nowMs
                val elapsedMs = (relNs / 1_000_000L).coerceAtLeast(0L)
                val count = attempt.magCount
                val imuCount = attempt.imuList.size
                val dropped = attempt.droppedMag
                synchronized(stateLock) {
                    if (currentSnapshot.generation == attempt.generation &&
                        (currentSnapshot.phase == CapturePhase.SETTLING || currentSnapshot.phase == CapturePhase.RECORDING)
                    ) {
                        emitLocked(
                            CaptureSnapshot(
                                phase = CapturePhase.RECORDING,
                                generation = attempt.generation,
                                attemptId = attempt.request.attemptId,
                                elapsedInPhaseMs = elapsedMs,
                                sampleCount = count,
                                imuCount = imuCount,
                                droppedCount = dropped,
                                message = "Recording... $count samples"
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleImuSample(attempt: ActiveAttempt, sample: ImuSampleEvent) {
        if (attempt.invalidated.get()) return
        synchronized(attempt) {
            if (attempt.invalidated.get() || attempt.frozen.get()) return
            if (sample.eventTimeNs < attempt.t0Ns || sample.eventTimeNs >= attempt.endNs) return
            if (attempt.imuList.size >= attempt.maxImu) {
                attempt.imuOverflowed = true
                attempt.droppedImu++
                return
            }
            attempt.imuList.add(sample)
        }
    }

    private fun freezeAndAnalyse(attempt: ActiveAttempt) {
        val finishReceiptNs = clock.elapsedRealtimeNanos()
        val frozenVisit: FrozenVisit
        val overflowed: Boolean
        val sampleCount: Int
        synchronized(attempt) {
            if (attempt.invalidated.get() || !attempt.frozen.compareAndSet(false, true)) return
            attempt.finishToken?.cancel()
            attempt.finishToken = null
            closeLeaseOnce(attempt, attempt.lease)
            overflowed = attempt.overflowed
            sampleCount = attempt.magCount
            val payloadLen = sampleCount * FrozenVisit.RECORD_BYTES
            val bytes = ByteArray(payloadLen)
            val view = attempt.magBytes.duplicate().order(ByteOrder.nativeOrder())
            view.flip()
            view.get(bytes, 0, payloadLen)
            frozenVisit = FrozenVisit(
                request = attempt.request,
                generation = attempt.generation,
                stream = StreamDescriptor(
                    streamId = "${attempt.request.attemptId}-mag",
                    streamType = attempt.request.mode.name.lowercase(),
                    unit = "uT",
                    clockDomain = ClockDomain.ELAPSED_REALTIME_NS,
                    originNs = attempt.t0Ns,
                    requestedPeriodUs = attempt.request.samplePeriodUs,
                    byteStride = FrozenVisit.RECORD_BYTES
                ),
                recordStartNs = attempt.t0Ns,
                recordEndNs = attempt.endNs,
                finishReceiptNs = finishReceiptNs,
                sampleCount = sampleCount,
                droppedMagCount = attempt.droppedMag,
                lateMagCount = attempt.lateMag,
                overflowed = overflowed,
                receiptLatenciesNs = attempt.receiptLatencies.toLongArray(),
                imuSamples = attempt.imuList.toList(),
                imuOverflowed = attempt.imuOverflowed,
                droppedImuCount = attempt.droppedImu,
                sampleBytes = bytes
            )
        }

        synchronized(stateLock) {
            if (activeAttempt?.generation != attempt.generation || attempt.invalidated.get()) return
            activeAttempt = null
            emitLocked(
                CaptureSnapshot(
                    phase = CapturePhase.FREEZING,
                    generation = attempt.generation,
                    attemptId = attempt.request.attemptId,
                    sampleCount = sampleCount,
                    imuCount = frozenVisit.imuSamples.size,
                    droppedCount = frozenVisit.droppedMagCount,
                    message = "Freezing capture..."
                )
            )
        }

        if (overflowed || sampleCount < 5) {
            val failCat = if (overflowed) FailureCategory.BUFFER_OVERFLOW else FailureCategory.TOO_FEW_SAMPLES
            val msg = if (overflowed) "Capture failed. Buffer full (${frozenVisit.droppedMagCount} dropped)."
            else "Capture failed. Too few samples ($sampleCount)."
            synchronized(stateLock) {
                if (currentSnapshot.generation != attempt.generation) return
                emitLocked(
                    CaptureSnapshot(
                        phase = CapturePhase.FAILED,
                        generation = attempt.generation,
                        attemptId = attempt.request.attemptId,
                        sampleCount = sampleCount,
                        droppedCount = frozenVisit.droppedMagCount,
                        failure = failCat,
                        frozenVisit = frozenVisit,
                        message = msg
                    )
                )
            }
            return
        }

        synchronized(stateLock) {
            if (currentSnapshot.generation != attempt.generation) return
            emitLocked(
                currentSnapshot.copy(
                    phase = CapturePhase.VALIDATING,
                    frozenVisit = frozenVisit,
                    message = "Validating capture..."
                )
            )
        }

        analysisExecutor(Runnable {
            synchronized(stateLock) {
                if (currentSnapshot.generation != attempt.generation) return@Runnable
                emitLocked(
                    currentSnapshot.copy(
                        phase = CapturePhase.ANALYSING,
                        message = "Analysing samples..."
                    )
                )
            }
            val result = try {
                analyzer.run(frozenVisit)
            } catch (t: Throwable) {
                null
            }
            synchronized(stateLock) {
                if (currentSnapshot.generation != attempt.generation) return@Runnable
                if (result == null) {
                    emitLocked(
                        currentSnapshot.copy(
                            phase = CapturePhase.FAILED,
                            failure = FailureCategory.INTERNAL_ERROR,
                            message = "Analysis failed unexpectedly. Export for diagnosis."
                        )
                    )
                } else {
                    val phase = if (result.failure == FailureCategory.NONE) CapturePhase.REVIEW else CapturePhase.FAILED
                    emitLocked(
                        currentSnapshot.copy(
                            phase = phase,
                            failure = result.failure,
                            analysisResult = result,
                            message = result.diagnosticMessage
                        )
                    )
                }
            }
        })
    }

    private fun failAttempt(attempt: ActiveAttempt, category: FailureCategory, message: String) {
        synchronized(stateLock) {
            if (activeAttempt?.generation != attempt.generation || attempt.invalidated.get()) return
            activeAttempt = null
            emitLocked(
                CaptureSnapshot(
                    phase = CapturePhase.FAILED,
                    generation = attempt.generation,
                    attemptId = attempt.request.attemptId,
                    failure = category,
                    message = message
                )
            )
        }
    }

    private fun closeLeaseOnce(attempt: ActiveAttempt, lease: CloseableLease?) {
        if (lease != null && !lease.isClosed) {
            attempt.closeCount++
            lease.close()
        }
        attempt.lease = null
    }

    private fun finishIfCurrent(generation: Long, build: () -> CaptureSnapshot) {
        synchronized(stateLock) {
            if (currentSnapshot.generation == generation) {
                emitLocked(build())
            }
        }
    }

    private fun emitLocked(snapshot: CaptureSnapshot) {
        currentSnapshot = snapshot
        uiDispatcher(Runnable {
            for (listener in listeners) {
                listener(snapshot)
            }
        })
    }

    private fun isBusyPhase(phase: CapturePhase): Boolean = when (phase) {
        CapturePhase.CHECKING,
        CapturePhase.SETTLING,
        CapturePhase.RECORDING,
        CapturePhase.FREEZING,
        CapturePhase.VALIDATING,
        CapturePhase.ANALYSING,
        CapturePhase.SAVING -> true
        CapturePhase.IDLE,
        CapturePhase.REVIEW,
        CapturePhase.CANCELLED,
        CapturePhase.FAILED -> false
    }
}
