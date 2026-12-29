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
 * Single active capture owner implementing the section 07 / W01 state machine:
 * Idle -> Checking -> Settling -> Recording -> Freezing -> Validating -> Analysing -> Review -> Saving -> Idle.
 *
 * Guarantees (W01):
 * - Only one active capture generation at a time; Review blocks a silent new start until discarded or saved.
 * - CHECKING is cancellable before the capture worker creates an attempt or opens a sensor lease.
 * - Foreground and generation checks run before and after registration; stale or partial leases close exactly once.
 * - Never holds stateLock while notifying listeners, running native work, or closing a lease.
 * - Nullable lastUiEmitMs avoids Long.MIN_VALUE subtraction overflow; first event at t=0 is valid; backward receipts are diagnosed.
 * - Retained sample buffers are cleared on discard, retake, cancellation, and completed save.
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
    private val uiThrottleMs: Long = 150L,
    private val isForeground: () -> Boolean = { true }
) {
    private val stateLock = Any()
    private val nextGen = AtomicLong(0L)
    private val nextEffectId = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<(CaptureSnapshot) -> Unit>()

    @Volatile
    private var currentSnapshot = CaptureSnapshot(
        phase = CapturePhase.IDLE,
        generation = 0L,
        message = "Ready. Export or save before starting another visit."
    )

    private var activeAttempt: ActiveAttempt? = null
    private val cancelledGenerations = HashSet<Long>()
    private var lastClosedCount = -1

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
        var backwardReceiptCount = 0
        var firstEventRelNs: Long? = null
        var lastEventRelNs: Long? = null
        val receiptLatencies = ArrayList<Long>(minOf(maxMag, 2048))
        val imuList = ArrayList<ImuSampleEvent>(minOf(maxImu, 2048))
        var imuOverflowed = false
        var droppedImu = 0
        var lastUiEmitMs: Long? = null
        var registrationFailedReason: String? = null
        val optionalRegistrationFailures = LinkedHashMap<String, String>()
        var closeCount = 0

        fun clearMutableBuffers() {
            magBytes.clear()
            receiptLatencies.clear()
            imuList.clear()
        }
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
        if (!isForeground()) {
            val failSnap = synchronized(stateLock) {
                if (blocksNewStart(currentSnapshot.phase)) return false
                val gen = nextGen.incrementAndGet()
                val snap = CaptureSnapshot(
                    phase = CapturePhase.FAILED,
                    generation = gen,
                    attemptId = request.attemptId,
                    failure = FailureCategory.CANCELLED,
                    message = "Capture requires the app in the foreground."
                )
                currentSnapshot = snap
                snap
            }
            dispatchSnapshot(failSnap)
            return false
        }

        val attemptGen: Long
        val checkingSnap: CaptureSnapshot
        synchronized(stateLock) {
            if (blocksNewStart(currentSnapshot.phase)) {
                return false
            }
            attemptGen = nextGen.incrementAndGet()
            checkingSnap = CaptureSnapshot(
                phase = CapturePhase.CHECKING,
                generation = attemptGen,
                attemptId = request.attemptId,
                message = "Checking sensor availability..."
            )
            currentSnapshot = checkingSnap
        }
        dispatchSnapshot(checkingSnap)

        if (!capabilities.isMagneticAvailable()) {
            transitionIfCurrent(attemptGen, CapturePhase.CHECKING) {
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
            transitionIfCurrent(attemptGen, CapturePhase.CHECKING) {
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

            val settlingSnap: CaptureSnapshot? = synchronized(stateLock) {
                if (!isForeground() ||
                    attemptGen in cancelledGenerations ||
                    currentSnapshot.generation != attemptGen ||
                    currentSnapshot.phase != CapturePhase.CHECKING
                ) {
                    if (!isForeground() && currentSnapshot.generation == attemptGen && currentSnapshot.phase == CapturePhase.CHECKING) {
                        cancelledGenerations.add(attemptGen)
                        val cancelled = CaptureSnapshot(
                            phase = CapturePhase.CANCELLED,
                            generation = attemptGen,
                            attemptId = request.attemptId,
                            failure = FailureCategory.CANCELLED,
                            message = "Capture cancelled because screen is not in foreground."
                        )
                        currentSnapshot = cancelled
                        cancelled
                    } else {
                        null
                    }
                } else {
                    activeAttempt = attempt
                    val snap = CaptureSnapshot(
                        phase = CapturePhase.SETTLING,
                        generation = attemptGen,
                        attemptId = request.attemptId,
                        message = "Settle for ${request.settleNs / 1_000_000_000L} s, then keep still for ${request.recordNs / 1_000_000_000L} s..."
                    )
                    currentSnapshot = snap
                    snap
                }
            }
            if (settlingSnap == null) return@post
            dispatchSnapshot(settlingSnap)
            if (settlingSnap.phase != CapturePhase.SETTLING) return@post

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
                    synchronized(attempt) {
                        if (streamType.startsWith("magnetic")) {
                            attempt.registrationFailedReason = reason
                        } else {
                            attempt.optionalRegistrationFailures[streamType] = reason
                        }
                    }
                }
            }

            val lease = source.start(request, sink)

            // Recheck generation and foreground AFTER registration; close immediately if invalidated.
            val staleAfterStart = synchronized(stateLock) {
                !isForeground() ||
                    attemptGen in cancelledGenerations ||
                    activeAttempt?.generation != attemptGen
            }
            var leaseToClose: CloseableLease? = null
            var failReason: String? = null
            synchronized(attempt) {
                if (staleAfterStart || attempt.invalidated.get() || attempt.frozen.get()) {
                    attempt.invalidated.set(true)
                    attempt.lease = null
                    leaseToClose = lease
                    attempt.clearMutableBuffers()
                } else if (attempt.registrationFailedReason != null) {
                    failReason = attempt.registrationFailedReason
                    attempt.invalidated.set(true)
                    attempt.lease = null
                    leaseToClose = lease
                    attempt.clearMutableBuffers()
                } else {
                    attempt.lease = lease
                    val delayMs = (request.finishDelayNs / 1_000_000L).coerceAtLeast(1L)
                    attempt.finishToken = captureScheduler.postDelayed(delayMs) {
                        freezeAndAnalyse(attempt)
                    }
                }
            }

            if (leaseToClose != null) {
                closeLeaseOutsideLock(attempt, leaseToClose)
                if (failReason != null) {
                    failAttempt(attempt, FailureCategory.REGISTRATION_FAILED, "Sensor registration failed: $failReason.")
                } else if (!isForeground()) {
                    cancel(attemptGen, "Capture cancelled when foreground was lost.")
                }
            }
        }
        return true
    }

    fun cancel(generation: Long, reason: String = "Visit cancelled."): Boolean {
        val toClose: ActiveAttempt?
        val cancelSnap: CaptureSnapshot
        synchronized(stateLock) {
            if (currentSnapshot.generation != generation) return false
            if (!isCancellablePhase(currentSnapshot.phase)) return false
            if (!cancelledGenerations.add(generation)) return false

            val active = activeAttempt?.takeIf { it.generation == generation }
            active?.invalidated?.set(true)
            if (active != null) activeAttempt = null
            toClose = active

            cancelSnap = CaptureSnapshot(
                phase = CapturePhase.CANCELLED,
                generation = generation,
                attemptId = currentSnapshot.attemptId,
                sampleCount = currentSnapshot.sampleCount,
                imuCount = currentSnapshot.imuCount,
                droppedCount = currentSnapshot.droppedCount,
                backwardReceiptCount = currentSnapshot.backwardReceiptCount,
                failure = FailureCategory.CANCELLED,
                message = reason
            )
            currentSnapshot = cancelSnap
        }
        dispatchSnapshot(cancelSnap)

        if (toClose != null) {
            captureScheduler.post {
                val lease: CloseableLease?
                val token: CaptureScheduler.CancelToken?
                synchronized(toClose) {
                    token = toClose.finishToken
                    toClose.finishToken = null
                    lease = toClose.lease
                    toClose.lease = null
                    toClose.clearMutableBuffers()
                }
                token?.cancel()
                closeLeaseOutsideLock(toClose, lease)
            }
        }
        return true
    }

    fun cancelActive(reason: String = "Visit cancelled."): Boolean {
        val gen = synchronized(stateLock) {
            if (isCancellablePhase(currentSnapshot.phase)) currentSnapshot.generation else return false
        }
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
        val idleSnap = synchronized(stateLock) {
            if (currentSnapshot.generation != generation) return false
            if (currentSnapshot.phase != CapturePhase.REVIEW &&
                currentSnapshot.phase != CapturePhase.FAILED &&
                currentSnapshot.phase != CapturePhase.CANCELLED
            ) {
                return false
            }
            val snap = CaptureSnapshot(
                phase = CapturePhase.IDLE,
                generation = generation,
                message = "Visit discarded. Ready."
            )
            currentSnapshot = snap
            snap
        }
        dispatchSnapshot(idleSnap)
        return true
    }

    fun save(generation: Long, sinkOverride: VisitSaveSink? = null): Boolean {
        val sink = sinkOverride ?: visitSaveSink ?: return false
        val frozen: FrozenVisit
        val analysis: AnalysisResult
        val savingSnap: CaptureSnapshot
        synchronized(stateLock) {
            if (currentSnapshot.generation != generation || currentSnapshot.phase != CapturePhase.REVIEW) {
                return false
            }
            frozen = currentSnapshot.frozenVisit ?: return false
            analysis = currentSnapshot.analysisResult ?: return false
            savingSnap = currentSnapshot.copy(
                phase = CapturePhase.SAVING,
                saveError = null,
                message = "Saving visit..."
            )
            currentSnapshot = savingSnap
        }
        dispatchSnapshot(savingSnap)

        ioExecutor(Runnable {
            val result = try {
                sink.commit(frozen, analysis)
            } catch (t: Throwable) {
                SaveResult.Failed(t.message ?: "storage_error", retryable = true)
            }
            val nextSnap: CaptureSnapshot? = synchronized(stateLock) {
                if (currentSnapshot.generation != generation || currentSnapshot.phase != CapturePhase.SAVING) {
                    null
                } else {
                    val snap = when (result) {
                        is SaveResult.Committed -> CaptureSnapshot(
                            phase = CapturePhase.IDLE,
                            generation = generation,
                            attemptId = frozen.request.attemptId,
                            sampleCount = frozen.sampleCount,
                            imuCount = frozen.imuSamples.size,
                            droppedCount = frozen.droppedMagCount,
                            backwardReceiptCount = frozen.backwardReceiptCount,
                            committedVisitId = result.visitId,
                            committedPassRevision = result.passRevision,
                            committedEffectId = nextEffectId.incrementAndGet(),
                            saveError = null,
                            message = if (result.deduplicated) "Already saved." else "Visit saved."
                        )
                        is SaveResult.Failed -> currentSnapshot.copy(
                            phase = CapturePhase.REVIEW,
                            failure = FailureCategory.SAVE_FAILED,
                            saveError = result.reason,
                            message = "Save failed: ${result.reason}. Review data retained for retry."
                        )
                    }
                    currentSnapshot = snap
                    snap
                }
            }
            if (nextSnap != null) dispatchSnapshot(nextSnap)
        })
        return true
    }

    /** Diagnostics helper for verifying leases close exactly once. */
    fun lastLeaseCloseCountForTest(): Int = synchronized(stateLock) {
        activeAttempt?.closeCount ?: lastClosedCount
    }

    private fun handleMagSample(attempt: ActiveAttempt, sample: MagSampleEvent) {
        if (attempt.invalidated.get()) return
        var emitProgress: CaptureSnapshot? = null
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
            if (attempt.firstEventRelNs == null) attempt.firstEventRelNs = relNs
            attempt.lastEventRelNs = relNs
            attempt.receiptLatencies.add(sample.receiptTimeNs - sample.eventTimeNs)

            val nowMs = sample.receiptTimeNs / 1_000_000L
            val previous = attempt.lastUiEmitMs
            if (previous != null && nowMs < previous) {
                // Backward receipt clock: record diagnostic and do not throttle-emit.
                attempt.backwardReceiptCount++
            } else if (previous == null || (nowMs - previous >= uiThrottleMs)) {
                attempt.lastUiEmitMs = nowMs
                val elapsedMs = (relNs / 1_000_000L).coerceAtLeast(0L)
                emitProgress = CaptureSnapshot(
                    phase = CapturePhase.RECORDING,
                    generation = attempt.generation,
                    attemptId = attempt.request.attemptId,
                    elapsedInPhaseMs = elapsedMs,
                    sampleCount = attempt.magCount,
                    imuCount = attempt.imuList.size,
                    droppedCount = attempt.droppedMag,
                    backwardReceiptCount = attempt.backwardReceiptCount,
                    message = "Recording... ${attempt.magCount} samples"
                )
            }
        }

        val progress = emitProgress ?: return
        val accepted: CaptureSnapshot? = synchronized(stateLock) {
            if (currentSnapshot.generation == attempt.generation &&
                attempt.generation !in cancelledGenerations &&
                (currentSnapshot.phase == CapturePhase.SETTLING || currentSnapshot.phase == CapturePhase.RECORDING)
            ) {
                currentSnapshot = progress
                progress
            } else {
                null
            }
        }
        if (accepted != null) dispatchSnapshot(accepted)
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
        val leaseToClose: CloseableLease?
        val tokenToCancel: CaptureScheduler.CancelToken?
        synchronized(attempt) {
            if (attempt.invalidated.get() || !attempt.frozen.compareAndSet(false, true)) return
            tokenToCancel = attempt.finishToken
            attempt.finishToken = null
            leaseToClose = attempt.lease
            attempt.lease = null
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
                sampleBytes = bytes,
                backwardReceiptCount = attempt.backwardReceiptCount,
                firstEventRelNs = attempt.firstEventRelNs,
                lastEventRelNs = attempt.lastEventRelNs,
                imuRegistrationFailures = attempt.optionalRegistrationFailures
            )
            attempt.clearMutableBuffers()
        }
        tokenToCancel?.cancel()
        closeLeaseOutsideLock(attempt, leaseToClose)

        val freezingSnap: CaptureSnapshot = synchronized(stateLock) {
            if (activeAttempt?.generation != attempt.generation ||
                attempt.invalidated.get() ||
                attempt.generation in cancelledGenerations
            ) {
                return
            }
            activeAttempt = null
            val snap = CaptureSnapshot(
                phase = CapturePhase.FREEZING,
                generation = attempt.generation,
                attemptId = attempt.request.attemptId,
                sampleCount = sampleCount,
                imuCount = frozenVisit.imuSamples.size,
                droppedCount = frozenVisit.droppedMagCount,
                backwardReceiptCount = frozenVisit.backwardReceiptCount,
                message = "Freezing capture..."
            )
            currentSnapshot = snap
            snap
        }
        dispatchSnapshot(freezingSnap)

        if (overflowed || sampleCount < 5) {
            val failCat = if (overflowed) FailureCategory.BUFFER_OVERFLOW else FailureCategory.TOO_FEW_SAMPLES
            val msg = if (overflowed) {
                "Capture failed. Buffer full (${frozenVisit.droppedMagCount} dropped). Retry with phone still."
            } else {
                "Capture failed. Too few samples ($sampleCount). Keep phone steady and retry."
            }
            val failedSnap = synchronized(stateLock) {
                if (currentSnapshot.generation != attempt.generation || attempt.generation in cancelledGenerations) return
                val snap = CaptureSnapshot(
                    phase = CapturePhase.FAILED,
                    generation = attempt.generation,
                    attemptId = attempt.request.attemptId,
                    sampleCount = sampleCount,
                    imuCount = frozenVisit.imuSamples.size,
                    droppedCount = frozenVisit.droppedMagCount,
                    backwardReceiptCount = frozenVisit.backwardReceiptCount,
                    failure = failCat,
                    frozenVisit = frozenVisit,
                    message = msg
                )
                currentSnapshot = snap
                snap
            }
            dispatchSnapshot(failedSnap)
            return
        }

        val validatingSnap = synchronized(stateLock) {
            if (currentSnapshot.generation != attempt.generation || attempt.generation in cancelledGenerations) return
            val snap = currentSnapshot.copy(
                phase = CapturePhase.VALIDATING,
                frozenVisit = frozenVisit,
                message = "Validating capture..."
            )
            currentSnapshot = snap
            snap
        }
        dispatchSnapshot(validatingSnap)

        analysisExecutor(Runnable {
            val analysingSnap = synchronized(stateLock) {
                if (currentSnapshot.generation != attempt.generation || attempt.generation in cancelledGenerations) return@Runnable
                val snap = currentSnapshot.copy(
                    phase = CapturePhase.ANALYSING,
                    message = "Analysing samples..."
                )
                currentSnapshot = snap
                snap
            }
            dispatchSnapshot(analysingSnap)

            val result = try {
                analyzer.run(frozenVisit)
            } catch (_: Throwable) {
                null
            }

            val doneSnap = synchronized(stateLock) {
                if (currentSnapshot.generation != attempt.generation || attempt.generation in cancelledGenerations) return@Runnable
                val snap = if (result == null) {
                    currentSnapshot.copy(
                        phase = CapturePhase.FAILED,
                        failure = FailureCategory.INTERNAL_ERROR,
                        message = "Analysis failed unexpectedly. Export for diagnosis."
                    )
                } else {
                    val phase = if (result.failure == FailureCategory.NONE) CapturePhase.REVIEW else CapturePhase.FAILED
                    currentSnapshot.copy(
                        phase = phase,
                        failure = result.failure,
                        analysisResult = result,
                        message = result.diagnosticMessage
                    )
                }
                currentSnapshot = snap
                snap
            }
            dispatchSnapshot(doneSnap)
        })
    }

    private fun failAttempt(attempt: ActiveAttempt, category: FailureCategory, message: String) {
        val failedSnap = synchronized(stateLock) {
            if (activeAttempt?.generation != attempt.generation ||
                attempt.generation in cancelledGenerations
            ) {
                return
            }
            activeAttempt = null
            val snap = CaptureSnapshot(
                phase = CapturePhase.FAILED,
                generation = attempt.generation,
                attemptId = attempt.request.attemptId,
                failure = category,
                message = message
            )
            currentSnapshot = snap
            snap
        }
        dispatchSnapshot(failedSnap)
    }

    private fun closeLeaseOutsideLock(attempt: ActiveAttempt, lease: CloseableLease?) {
        if (lease != null && !lease.isClosed) {
            lease.close()
            synchronized(attempt) {
                attempt.closeCount++
                synchronized(stateLock) { lastClosedCount = attempt.closeCount }
            }
        }
    }

    private fun transitionIfCurrent(generation: Long, expectedPhase: CapturePhase, build: () -> CaptureSnapshot) {
        val next = synchronized(stateLock) {
            if (currentSnapshot.generation == generation && currentSnapshot.phase == expectedPhase) {
                val snap = build()
                currentSnapshot = snap
                snap
            } else {
                null
            }
        }
        if (next != null) dispatchSnapshot(next)
    }

    private fun dispatchSnapshot(snapshot: CaptureSnapshot) {
        uiDispatcher(Runnable {
            for (listener in listeners) {
                listener(snapshot)
            }
        })
    }

    private fun blocksNewStart(phase: CapturePhase): Boolean = when (phase) {
        CapturePhase.CHECKING,
        CapturePhase.SETTLING,
        CapturePhase.RECORDING,
        CapturePhase.FREEZING,
        CapturePhase.VALIDATING,
        CapturePhase.ANALYSING,
        CapturePhase.REVIEW,
        CapturePhase.SAVING -> true
        CapturePhase.IDLE,
        CapturePhase.CANCELLED,
        CapturePhase.FAILED -> false
    }

    private fun isCancellablePhase(phase: CapturePhase): Boolean = when (phase) {
        CapturePhase.CHECKING,
        CapturePhase.SETTLING,
        CapturePhase.RECORDING,
        CapturePhase.FREEZING,
        CapturePhase.VALIDATING,
        CapturePhase.ANALYSING -> true
        CapturePhase.IDLE,
        CapturePhase.REVIEW,
        CapturePhase.SAVING,
        CapturePhase.CANCELLED,
        CapturePhase.FAILED -> false
    }
}
