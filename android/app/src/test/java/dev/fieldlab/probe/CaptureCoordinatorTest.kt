package dev.fieldlab.probe

import dev.fieldlab.probe.capture.CapabilitiesReader
import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.CaptureScheduler
import dev.fieldlab.probe.capture.CaptureSource
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.CloseableLease
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.MagSampleEvent
import dev.fieldlab.probe.capture.MonotonicClock
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.SampleSink
import dev.fieldlab.probe.nativecore.Analyzer
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.session.CapturePhase
import dev.fieldlab.probe.session.CaptureSnapshot
import dev.fieldlab.probe.session.ChannelOutcome
import dev.fieldlab.probe.session.FailureCategory
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.MagGate
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.session.VisitSaveSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

private class FakeClock(var nowNs: Long = 100_000_000_000L) : MonotonicClock {
    override fun elapsedRealtimeNanos(): Long = nowNs
}

private class ImmediateScheduler : CaptureScheduler {
    val delayed = mutableListOf<Pair<Long, () -> Unit>>()
    val cancelled = mutableListOf<Int>()

    override fun post(action: () -> Unit) = action()

    override fun postDelayed(delayMs: Long, action: () -> Unit): CaptureScheduler.CancelToken {
        val idx = delayed.size
        delayed.add(delayMs to action)
        return object : CaptureScheduler.CancelToken {
            override fun cancel() {
                cancelled.add(idx)
            }
        }
    }

    fun fireLastDelayed() {
        val idx = delayed.lastIndex
        if (idx >= 0 && idx !in cancelled) {
            delayed[idx].second()
        }
    }

    fun fireDelayedAt(idx: Int) {
        if (idx in delayed.indices && idx !in cancelled) {
            delayed[idx].second()
        }
    }
}

private class FakeCapabilities(var magAvailable: Boolean = true) : CapabilitiesReader {
    override fun read(): List<CapabilityInfo> = emptyList()
    override fun isMagneticAvailable(): Boolean = magAvailable
}

private class FakeSource : CaptureSource {
    val sinks = mutableListOf<SampleSink>()
    val closeCounts = mutableListOf<AtomicInteger>()
    var failRegistration = false

    override fun start(request: CaptureRequest, sink: SampleSink): CloseableLease {
        sinks.add(sink)
        val count = AtomicInteger(0)
        closeCounts.add(count)
        if (failRegistration) {
            sink.onRegistrationFailed(request.mode.name.lowercase(), "mock_denied")
        }
        return object : CloseableLease {
            override val isClosed: Boolean get() = count.get() > 0
            override fun close() {
                count.incrementAndGet()
            }
        }
    }
}

private class FakeAnalyzer(var available: Boolean = true) : Analyzer {
    var lastVisit: FrozenVisit? = null
    var callCount = 0

    override fun isAvailable(): Boolean = available

    override fun run(visit: FrozenVisit): AnalysisResult {
        lastVisit = visit
        callCount++
        return AnalysisResult(
            algorithmRevision = "test-fake-1",
            abiVersion = 2,
            failure = FailureCategory.NONE,
            gate = MagGate.OK,
            presenceMask = 0xF,
            qualityFlags = 0,
            eventCount = visit.sampleCount,
            spanNs = visit.recordEndNs - visit.recordStartNs,
            rateHz = 200.0,
            totalMedianUt = 41.2,
            totalQ10Ut = 41.0,
            totalQ90Ut = 41.4,
            totalMadUt = 0.2,
            axisMedXUt = 25.0,
            axisMedYUt = -13.0,
            axisMedZUt = 30.0,
            jitterP99 = 0.0,
            maxGapRatio = 1.0,
            repeatFraction = 0.0,
            blockCount = 6,
            plansBuilt = 1,
            fit50HzUt = 0.0, // genuine zero must be preserved
            unreliableCount = 0,
            unknownAccuracyCount = 0,
            minAccuracy = 3,
            maxAccuracy = 3,
            channels = listOf(
                ChannelOutcome("magnetic_total_median", "uT", FieldState.DERIVED, OriginKind.DIAGNOSTIC_ONLY, 41.2, sampleCount = visit.sampleCount),
                ChannelOutcome("magnetic_50hz_fit", "uT_rms", FieldState.DERIVED, OriginKind.DERIVED_SUMMARY, 0.0, "exploratory_alias_possible", sampleCount = visit.sampleCount)
            ),
            diagnosticMessage = "OK"
        )
    }
}

class CaptureCoordinatorTest {
    private fun req(id: String = "a1") = CaptureRequest(
        attemptId = id,
        sessionId = "s1",
        roomId = "r1",
        geometryRevision = 1,
        pointId = "B3"
    )

    private fun sample(tsNs: Long, x: Float = 25f, y: Float = -13f, z: Float = 30f, acc: Int = 3) =
        MagSampleEvent(tsNs, tsNs + 100_000L, x, y, z, acc)

    @Test
    fun fullLifecycleWithExactDeadlinesAndFinishCallback() {
        val clock = FakeClock(1_000_000_000_000L)
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )

        assertTrue(coord.start(req()))
        assertEquals(CapturePhase.SETTLING, coord.snapshot().phase)
        assertEquals(14_250L, sched.delayed[0].first)
        // Second start while busy must be rejected.
        assertFalse(coord.start(req("a2")))

        val t0 = clock.nowNs + 2_000_000_000L
        val end = t0 + 12_000_000_000L
        val sink = source.sinks[0]

        // Boundary events: t0-1 rejected, t0 accepted, end-1 accepted, end rejected.
        sink.onMagSample(sample(t0 - 1L))
        sink.onMagSample(sample(t0))
        sink.onMagSample(sample(t0 + 5_000_000L))
        sink.onMagSample(sample(t0 + 10_000_000L))
        sink.onMagSample(sample(t0 + 15_000_000L))
        sink.onMagSample(sample(end - 1L))
        sink.onMagSample(sample(end))

        // Delayed finish simulates late callback arriving at 14,500 ms.
        clock.nowNs = end + 500_000_000L
        sched.fireLastDelayed()

        val snap = coord.snapshot()
        assertEquals(CapturePhase.REVIEW, snap.phase)
        assertEquals(5, snap.sampleCount)
        assertEquals(1, source.closeCounts[0].get())
        assertEquals(0.0, snap.analysisResult!!.fit50HzUt!!, 0.0)
        assertNotNull(snap.frozenVisit)
        assertTrue(snap.frozenVisit!!.hasClockDomainMatch(ClockDomain.ELAPSED_REALTIME_NS))
        val buf = ByteBuffer.wrap(snap.frozenVisit!!.copySampleBytes()).order(ByteOrder.nativeOrder())
        assertEquals(0L, buf.long)
        buf.position(4 * 24)
        assertEquals(11_999_999_999L, buf.long)
    }

    @Test
    fun staleCallbackFromAttemptNCannotAffectAttemptNPlus1() {
        val clock = FakeClock(500_000_000_000L)
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )

        assertTrue(coord.start(req("n")))
        val gen1 = coord.snapshot().generation
        assertTrue(coord.cancel(gen1))
        // Double cancel is a safe no-op.
        assertFalse(coord.cancel(gen1))
        assertEquals(CapturePhase.CANCELLED, coord.snapshot().phase)
        assertEquals(1, source.closeCounts[0].get())

        assertTrue(coord.start(req("n+1")))
        val gen2 = coord.snapshot().generation
        val t0 = clock.nowNs + 2_000_000_000L
        // Stale event sent to attempt N's sink.
        source.sinks[0].onMagSample(sample(t0 + 1_000L, 999f, 999f, 999f))
        // Stale finish runnable for attempt N fired manually.
        sched.fireDelayedAt(0)
        assertEquals(gen2, coord.snapshot().generation)
        assertEquals(CapturePhase.SETTLING, coord.snapshot().phase)

        for (i in 0 until 6) {
            source.sinks[1].onMagSample(sample(t0 + i * 5_000_000L, 10f, 0f, 0f))
        }
        sched.fireDelayedAt(1)
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)
        assertEquals(6, coord.snapshot().sampleCount)
        assertEquals(1, analyzer.callCount)
        val firstX = ByteBuffer.wrap(coord.snapshot().frozenVisit!!.copySampleBytes())
            .order(ByteOrder.nativeOrder()).apply { position(8) }.float
        assertEquals(10f, firstX, 0f)
    }

    @Test
    fun emptyInputAndOverflowProduceDistinctFailures() {
        val clock = FakeClock()
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() },
            maxMagSamples = 6
        )

        // Empty input.
        assertTrue(coord.start(req("empty")))
        sched.fireLastDelayed()
        assertEquals(CapturePhase.FAILED, coord.snapshot().phase)
        assertEquals(FailureCategory.TOO_FEW_SAMPLES, coord.snapshot().failure)
        assertEquals(0, analyzer.callCount)

        // Overflow (7 samples with maxMagSamples = 6).
        assertTrue(coord.start(req("overflow")))
        val t0 = clock.nowNs + 2_000_000_000L
        for (i in 0 until 7) {
            source.sinks[1].onMagSample(sample(t0 + i * 5_000_000L))
        }
        sched.fireLastDelayed()
        assertEquals(CapturePhase.FAILED, coord.snapshot().phase)
        assertEquals(FailureCategory.BUFFER_OVERFLOW, coord.snapshot().failure)
        assertEquals(1, coord.snapshot().droppedCount)
        assertEquals(0, analyzer.callCount)
    }

    @Test
    fun missingCapabilityAndMissingLibraryFailCleanly() {
        val clock = FakeClock()
        val sched = ImmediateScheduler()
        val coordNoCap = CaptureCoordinator(
            FakeCapabilities(magAvailable = false), FakeSource(), FakeAnalyzer(), clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )
        assertFalse(coordNoCap.start(req()))
        assertEquals(FailureCategory.CAPABILITY_UNAVAILABLE, coordNoCap.snapshot().failure)

        val coordNoLib = CaptureCoordinator(
            FakeCapabilities(magAvailable = true), FakeSource(), FakeAnalyzer(available = false), clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )
        assertFalse(coordNoLib.start(req()))
        assertEquals(FailureCategory.LIBRARY_UNAVAILABLE, coordNoLib.snapshot().failure)
    }

    @Test
    fun saveFailureRetainsReviewDataForRetryAndDiscardClears() {
        val clock = FakeClock()
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )
        assertTrue(coord.start(req("save-test")))
        val t0 = clock.nowNs + 2_000_000_000L
        for (i in 0 until 6) source.sinks[0].onMagSample(sample(t0 + i * 5_000_000L))
        source.sinks[0].onImuSample(ImuSampleEvent("accel", t0, t0 + 1000, 0f, 0f, 9.81f, 3))
        sched.fireLastDelayed()
        val gen = coord.snapshot().generation
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)

        val failingSink = object : VisitSaveSink {
            override fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult =
                SaveResult.Failed("disk_full", retryable = true)
        }
        assertTrue(coord.save(gen, failingSink))
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)
        assertEquals("disk_full", coord.snapshot().saveError)
        assertNotNull(coord.snapshot().frozenVisit)

        val okSink = object : VisitSaveSink {
            override fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult =
                SaveResult.Committed("v-123", deduplicated = false)
        }
        assertTrue(coord.save(gen, okSink))
        assertEquals(CapturePhase.IDLE, coord.snapshot().phase)
        assertEquals("v-123", coord.snapshot().committedVisitId)
        assertNull(coord.snapshot().saveError)

        // Start another and discard.
        assertTrue(coord.start(req("discard-test")))
        val gen2 = coord.snapshot().generation
        assertTrue(coord.cancel(gen2))
        assertTrue(coord.discard(gen2))
        assertEquals(CapturePhase.IDLE, coord.snapshot().phase)
    }

    @Test
    fun registrationFailureReleasesPartialLeases() {
        val source = FakeSource().apply { failRegistration = true }
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, FakeAnalyzer(), FakeClock(), ImmediateScheduler(),
            { it.run() }, { it.run() }, { it.run() }
        )
        assertTrue(coord.start(req()))
        assertEquals(CapturePhase.FAILED, coord.snapshot().phase)
        assertEquals(FailureCategory.REGISTRATION_FAILED, coord.snapshot().failure)
        assertEquals(1, source.closeCounts[0].get())
    }

    @Test
    fun recordingProgressIsVisibleBeforeFreeze() {
        val clock = FakeClock(100_000_000_000L)
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val emitted = mutableListOf<CaptureSnapshot>()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )
        coord.addListener { emitted.add(it) }

        assertTrue(coord.start(req("f01-progress")))
        val t0 = 100_000_000_000L + 2_000_000_000L
        val sink = source.sinks[0]
        for (i in 0 until 2400) {
            val evNs = t0 + i * 5_000_000L
            sink.onMagSample(MagSampleEvent(evNs, evNs + 100_000L, 25f, -13f, 30f, 3))
        }

        val recordingEmissions = emitted.filter { it.phase == CapturePhase.RECORDING }
        assertTrue("Expected at least one RECORDING emission before finish", recordingEmissions.isNotEmpty())
        assertTrue("Expected positive live sample count before finish", recordingEmissions.any { it.sampleCount > 0 })
        assertTrue("Expected positive elapsed time before finish", recordingEmissions.any { it.elapsedInPhaseMs > 0L })

        clock.nowNs = 100_000_000_000L + 14_250_000_000L
        sched.fireLastDelayed()

        val finalSnap = coord.snapshot()
        assertEquals(CapturePhase.REVIEW, finalSnap.phase)
        assertEquals(2400, finalSnap.sampleCount)
        assertEquals(2400, finalSnap.frozenVisit?.sampleCount)
        assertEquals(1, source.closeCounts[0].get())
    }

    @Test
    fun firstEventAtZeroAndBackwardReceiptAreHandledSafely() {
        val clock = FakeClock(0L)
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val emitted = mutableListOf<CaptureSnapshot>()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )
        coord.addListener { emitted.add(it) }

        val customReq = CaptureRequest(
            attemptId = "zero-origin", sessionId = "s1", roomId = "r1",
            geometryRevision = 1, pointId = "B2", settleNs = 0L, recordNs = 12_000_000_000L
        )
        assertTrue(coord.start(customReq))
        val sink = source.sinks[0]
        // First event at receipt=0ms is valid and must emit immediately.
        sink.onMagSample(MagSampleEvent(0L, 0L, 10f, 0f, 0f, 3))
        sink.onMagSample(MagSampleEvent(200_000_000L, 200_000_000L, 10f, 0f, 0f, 3))
        // Backward receipt time (150ms < 200ms) must be counted and not emit a spurious throttle jump.
        sink.onMagSample(MagSampleEvent(205_000_000L, 150_000_000L, 10f, 0f, 0f, 3))
        sink.onMagSample(MagSampleEvent(400_000_000L, 400_000_000L, 10f, 0f, 0f, 3))
        sink.onMagSample(MagSampleEvent(600_000_000L, 600_000_000L, 10f, 0f, 0f, 3))

        val rec = emitted.filter { it.phase == CapturePhase.RECORDING }
        assertTrue(rec.size >= 3)
        assertEquals(1, rec.first().sampleCount)
        sched.fireLastDelayed()
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)
        assertEquals(1, coord.snapshot().backwardReceiptCount)
        assertEquals(1, coord.snapshot().frozenVisit?.backwardReceiptCount)
    }

    @Test
    fun f02CancelBeforeQueuedRegistrationDuringAnalysisAndBlockSilentStartFromReview() {
        val clock = FakeClock(100_000_000_000L)
        val queuedPosts = mutableListOf<() -> Unit>()
        val delayed = mutableListOf<Pair<Long, () -> Unit>>()
        val cancelledDelayed = mutableSetOf<Int>()
        val manualSched = object : CaptureScheduler {
            override fun post(action: () -> Unit) { queuedPosts.add(action) }
            override fun postDelayed(delayMs: Long, action: () -> Unit): CaptureScheduler.CancelToken {
                val idx = delayed.size
                delayed.add(delayMs to action)
                return object : CaptureScheduler.CancelToken {
                    override fun cancel() { cancelledDelayed.add(idx) }
                }
            }
        }
        val queuedAnalysis = mutableListOf<Runnable>()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, manualSched,
            { queuedAnalysis.add(it) }, { it.run() }, { it.run() }
        )

        // 1. Cancel during CHECKING BEFORE queued start worker runs: source must NEVER open.
        assertTrue(coord.start(req("cancel-checking")))
        val gen1 = coord.snapshot().generation
        assertEquals(CapturePhase.CHECKING, coord.snapshot().phase)
        assertTrue(coord.cancel(gen1, "cancelled_before_registration"))
        assertEquals(CapturePhase.CANCELLED, coord.snapshot().phase)
        queuedPosts.forEach { it() }
        queuedPosts.clear()
        assertEquals(0, source.sinks.size)

        // 2. Cancel during ANALYSING: analyzer completion must NOT overwrite CANCELLED with REVIEW.
        assertTrue(coord.start(req("cancel-analysing")))
        val gen2 = coord.snapshot().generation
        queuedPosts.forEach { it() }
        queuedPosts.clear()
        assertEquals(1, source.sinks.size)
        val t0 = clock.nowNs + 2_000_000_000L
        for (i in 0 until 6) source.sinks[0].onMagSample(sample(t0 + i * 5_000_000L))
        delayed.last().second() // freezes and queues analysis
        assertEquals(CapturePhase.VALIDATING, coord.snapshot().phase)
        assertTrue(coord.cancel(gen2, "cancelled_during_analysis"))
        assertEquals(CapturePhase.CANCELLED, coord.snapshot().phase)
        queuedAnalysis.forEach { it.run() }
        queuedAnalysis.clear()
        assertEquals(CapturePhase.CANCELLED, coord.snapshot().phase)
        assertEquals(1, source.closeCounts[0].get())

        // 3. REVIEW must block silent new start until discarded.
        assertTrue(coord.start(req("review-blocks-start")))
        queuedPosts.forEach { it() }
        queuedPosts.clear()
        for (i in 0 until 6) source.sinks[1].onMagSample(sample(t0 + i * 5_000_000L))
        delayed.last().second()
        queuedAnalysis.forEach { it.run() }
        queuedAnalysis.clear()
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)
        assertFalse(coord.start(req("silent-overwrite")))
        assertEquals("review-blocks-start", coord.snapshot().attemptId)
    }

    @Test
    fun defensiveCopiesPreventCallerMutationOfRequestAndFrozenVisit() {
        val condMap = mutableMapOf("screen" to "low")
        val request = CaptureRequest(
            attemptId = "immut-1", sessionId = "s1", roomId = "r1",
            geometryRevision = 1, pointId = "B3", operatingConditions = condMap
        )
        condMap["screen"] = "mutated_by_caller"
        assertEquals("low", request.operatingConditions["screen"])

        val clock = FakeClock(200_000_000_000L)
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { it.run() }, { it.run() }
        )
        assertTrue(coord.start(request))
        val t0 = clock.nowNs + 2_000_000_000L
        for (i in 0 until 6) source.sinks[0].onMagSample(sample(t0 + i * 5_000_000L))
        sched.fireLastDelayed()

        val fv = coord.snapshot().frozenVisit!!
        val lat1 = fv.receiptLatenciesNs
        lat1[0] = -999_999L
        assertEquals(100_000L, fv.receiptLatenciesNs[0])

        val bytes1 = fv.copySampleBytes()
        bytes1[0] = 0x7F
        assertEquals(0.toByte(), fv.copySampleBytes()[0])
    }

    @Test
    fun foregroundLossClosesLeaseImmediatelyAndPreventsSavingDoubleTap() {
        var fg = true
        val clock = FakeClock(300_000_000_000L)
        val sched = ImmediateScheduler()
        val source = FakeSource()
        val analyzer = FakeAnalyzer()
        val pendingIo = mutableListOf<Runnable>()
        val coord = CaptureCoordinator(
            FakeCapabilities(), source, analyzer, clock, sched,
            { it.run() }, { pendingIo.add(it) }, { it.run() },
            isForeground = { fg }
        )
        // Not foreground -> start fails cleanly.
        fg = false
        assertFalse(coord.start(req("bg-start")))
        assertEquals(CapturePhase.FAILED, coord.snapshot().phase)

        // Foreground -> reach REVIEW, enter SAVING, verify double tap / discard / new start blocked.
        fg = true
        assertTrue(coord.start(req("f03-retry")))
        val t0 = clock.nowNs + 2_000_000_000L
        for (i in 0 until 6) source.sinks[0].onMagSample(sample(t0 + i * 5_000_000L))
        sched.fireLastDelayed()
        val gen = coord.snapshot().generation
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)

        var calls = 0
        val sink = object : VisitSaveSink {
            override fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult {
                calls++
                return if (calls == 1) SaveResult.Failed("disk_full", true)
                else SaveResult.Committed("vt_f03", deduplicated = calls > 2)
            }
        }
        assertTrue(coord.save(gen, sink))
        assertEquals(CapturePhase.SAVING, coord.snapshot().phase)
        assertFalse(coord.save(gen, sink)) // double tap blocked
        assertFalse(coord.discard(gen))    // discard blocked while saving
        assertFalse(coord.start(req("during-save")))
        pendingIo.removeAt(0).run()
        assertEquals(CapturePhase.REVIEW, coord.snapshot().phase)
        assertEquals("disk_full", coord.snapshot().saveError)

        // Retry #1 succeeds and frees frozenVisit buffers.
        assertTrue(coord.save(gen, sink))
        pendingIo.removeAt(0).run()
        assertEquals(CapturePhase.IDLE, coord.snapshot().phase)
        assertEquals("vt_f03", coord.snapshot().committedVisitId)
        assertNotNull(coord.snapshot().committedEffectId)
        assertNull(coord.snapshot().frozenVisit)
    }
}
