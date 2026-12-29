package dev.fieldlab.probe

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CapabilitiesReader
import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.CaptureScheduler
import dev.fieldlab.probe.capture.CaptureSource
import dev.fieldlab.probe.capture.CloseableLease
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.MagSampleEvent
import dev.fieldlab.probe.capture.MonotonicClock
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.SampleSink
import dev.fieldlab.probe.data.DeviceProfileSpec
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.PassStore
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.StreamQualityFacts
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.session.CapturePhase
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.survey.PassReducer
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.survey.StopState
import dev.fieldlab.probe.ui.FieldLabController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * F12 + F06 controller regression test from FieldLab-Helium-Review-77acb18.md:
 * 1. F12: Leave an unfinished pass at B2 in Room 1. From Room 2 open a historical B3 visit in Room 1.
 *    Tap Repeat, wait for reload, deliver delayed prior Room 2 query, then capture & save.
 *    Assert the new visit targets original B3, pending B2 stop stays untouched, and survives recreation!
 * 2. F06: Drive a complete Forward 11 + Reverse 11 (22-stop) survey through FieldLabController,
 *    reopen from disk, and verify 22 committed stops and 6 independent B2 controls.
 */
@RunWith(AndroidJUnit4::class)
class ReviewF12RepeatAndF06ControllerTest {
    private lateinit var ctx: Context
    private lateinit var chunkDir: File
    private val dbName = "fieldlab_review_f12.db"
    private var fakeNowMs = 1_765_300_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        chunkDir = File(ctx.filesDir, "review_f12_chunks").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
        chunkDir.deleteRecursively()
    }

    private class DeterministicHarness {
        var nowNs = 10_000_000_000L
        val scheduled = CopyOnWriteArrayList<Pair<Long, () -> Unit>>()
        var currentSink: SampleSink? = null
        var lastRequest: CaptureRequest? = null

        val caps = object : CapabilitiesReader {
            override fun read(): List<CapabilityInfo> = emptyList()
            override fun isMagneticAvailable(): Boolean = true
        }
        val clock = object : MonotonicClock {
            override fun elapsedRealtimeNanos(): Long = nowNs
        }
        val sched = object : CaptureScheduler {
            override fun post(action: () -> Unit) { action() }
            override fun postDelayed(delayMs: Long, action: () -> Unit): CaptureScheduler.CancelToken {
                val entry = (nowNs + delayMs * 1_000_000L) to action
                scheduled.add(entry)
                return object : CaptureScheduler.CancelToken {
                    override fun cancel() { scheduled.remove(entry) }
                }
            }
        }
        val source = object : CaptureSource {
            override fun start(request: CaptureRequest, sink: SampleSink): CloseableLease {
                lastRequest = request
                currentSink = sink
                return object : CloseableLease {
                    override var isClosed: Boolean = false
                    override fun close() { isClosed = true; currentSink = null }
                }
            }
        }

        private fun fireDueTimers() {
            val due = scheduled.filter { it.first <= nowNs }.sortedBy { it.first }
            for (e in due) {
                if (scheduled.remove(e)) e.second()
            }
        }

        fun runFullCaptureToReview(coordinator: CaptureCoordinator, baseUt: Double = 41.0) {
            val sink = currentSink ?: error("No active capture sink")
            val req = lastRequest ?: error("No active capture request")
            // Advance past settle ONLY (not past finish!).
            nowNs += req.settleNs + 10_000_000L
            fireDueTimers()
            // Feed 12 seconds @ 200 Hz = 2400 mag samples + 50 Hz IMU samples.
            val startRec = nowNs
            val count = 2400
            for (i in 0 until count) {
                val t = i.toDouble() / 200.0
                val evNs = startRec + (t * 1e9).roundToLong()
                nowNs = evNs + 200_000L
                val a = 2.0 * PI * 50.0 * t
                sink.onMagSample(MagSampleEvent(evNs, nowNs, (baseUt + cos(a)).toFloat(), sin(a).toFloat(), 0f, 3))
                if (i % 4 == 0) {
                    sink.onImuSample(ImuSampleEvent("accel", evNs, nowNs, 0f, 0f, 9.81f, 3))
                    sink.onImuSample(ImuSampleEvent("gyro", evNs, nowNs, 0.001f, 0f, 0f, 3))
                }
            }
            // Trigger finish deadline.
            nowNs = startRec + req.recordNs + req.finishGraceNs + 10_000_000L
            fireDueTimers()
            assertEquals("Expected coordinator in REVIEW (msg=${coordinator.snapshot().message})", CapturePhase.REVIEW, coordinator.snapshot().phase)
        }
    }

    @Test
    fun f12RepeatPointIgnoresPendingPassAndStaleReloadAndSurvivesRecreation() {
        val db = FieldLabDatabase(ctx, dbName)
        val store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        val passStore = PassStore(store) { fakeNowMs }
        val diaryStore = DiaryStore(db) { fakeNowMs }
        val exchange = ExchangeService(store, diaryStore, db, passStore) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)
        val prof = DeviceProfileSpec("prof_f12", 1, "lin_f12", "TestPhone", 37, "Android", "fp_f12", "{}", true)

        // Room 1 with 3x3 grid: first record a historical B3 visit, THEN leave a newer unfinished Forward pass at B2 (#1).
        val room1 = store.createRoom("RoomOne", isGrid = true)
        val grid1 = store.ensureDefault3x3Grid(room1.roomId, 1)
        val b2 = grid1.first { it.label == "B2" }
        val b3 = grid1.first { it.label == "B3" }

        // Seed a historical B3 visit in Room 1 FIRST.
        val harness = DeterministicHarness()
        val ioQueue = CopyOnWriteArrayList<Runnable>()
        fun drainIo() {
            while (ioQueue.isNotEmpty()) ioQueue.removeAt(0).run()
        }

        val coord = CaptureCoordinator(
            capabilities = harness.caps,
            source = harness.source,
            analyzer = analyzer,
            clock = harness.clock,
            captureScheduler = harness.sched,
            analysisExecutor = { it.run() },
            ioExecutor = { it.run() },
            uiDispatcher = { it.run() },
            isForeground = { true }
        )
        val histSingle = passStore.createPass(room1.roomId, 1, RouteKind.SINGLE, PassReducer.planSingle(b3))
        val histReq = CaptureRequest(
            attemptId = "hist_b3",
            sessionId = "sess_hist_b3",
            roomId = room1.roomId,
            geometryRevision = 1,
            pointId = b3.pointId,
            settleNs = 2_000_000_000L,
            recordNs = 12_000_000_000L,
            passId = histSingle.pass.passId,
            stopId = histSingle.stops.first().stopId,
            passRole = "point",
            passDirection = "single",
            expectedPassRevision = histSingle.pass.revision
        )
        assertTrue(coord.start(histReq))
        harness.runFullCaptureToReview(coord, 41.0)
        val histFrozen = coord.snapshot().frozenVisit!!
        val histAr = coord.snapshot().analysisResult!!
        val histBundle = EligibilityPolicy.evaluate(
            histFrozen.request, histAr,
            MagneticQuality.screenMotion(histFrozen.imuSamples, histFrozen.recordStartNs, histFrozen.recordEndNs, MotionPolicy(validatedOnDevice = true)),
            StreamQualityFacts.fromFrozen(histFrozen), true
        )
        val histCommit = store.commitReviewedVisit(histFrozen, histBundle, prof, "0.3.0-local-rc") as SaveResult.Committed
        coord.discard(coord.snapshot().generation)

        // NOW start a newer unfinished Forward pass stopped at B2 (#1) in Room 1!
        val pendingPass = passStore.createPass(room1.roomId, 1, RouteKind.FORWARD, PassReducer.plan3x3(grid1, reverse = false))
        assertEquals(b2.pointId, pendingPass.nextStop?.pointId)

        // Room 2 (different room).
        val room2 = store.createRoom("RoomTwo", isGrid = true)
        store.ensureDefault3x3Grid(room2.roomId, 1)

        val controller = FieldLabController(
            visitStore = store,
            passStore = passStore,
            diaryStore = diaryStore,
            exchangeService = exchange,
            analyzer = analyzer,
            coordinator = coord,
            ioExecutor = { ioQueue.add(it) },
            uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc",
            apiLevel = 37,
            buildFamily = "TestPhone",
            motionPolicy = MotionPolicy(validatedOnDevice = true),
            profileVerified = true
        )
        controller.reloadWorkspace()
        drainIo()

        // Navigate to Room 2, queue a delayed Room 2 reload, then open historical B3 visit in Room 1 and tap Repeat!
        controller.selectRoom(room2.roomId)
        val delayedRoom2Read = ioQueue.removeAt(ioQueue.lastIndex) // Hold back!
        controller.selectCompareVisit(histCommit.visitId)
        drainIo()
        assertEquals(histCommit.visitId, controller.state.value.compareVisit?.visitId)

        // Tap Repeat on B3 -> reload runs -> delayed Room 2 query runs AFTER -> beginCapture & save!
        controller.repeatComparedPoint()
        drainIo()
        // Deliver delayed Room 2 read; monotonic readSeq MUST discard it!
        delayedRoom2Read.run()

        controller.beginCapture("flat-face-up-portrait", "bottom-centre-usb-port", "75", "resting-flat", "table", RetentionChoice.SUMMARY_ONLY, null, null, "")
        drainIo()
        harness.runFullCaptureToReview(coord, 41.5)
        controller.saveReviewedVisit()
        drainIo()

        // Assert the new visit targeted B3 (NOT pending pass stop B2!) and pending pass B2 is untouched!
        val visitsAfter = store.listVisits()
        assertEquals(2, visitsAfter.size)
        val newVisit = visitsAfter.first { it.visitId != histCommit.visitId }
        assertEquals("Repeat capture MUST target original B3, NOT pending pass B2!", b3.pointId, newVisit.pointId)
        val pendingStopsAfter = passStore.listStops(pendingPass.pass.passId)
        assertEquals("Pending pass stop #1 (B2) MUST remain PENDING untouched!", StopState.PENDING, pendingStopsAfter.first().state)

        // Repeat AFTER simulated activity recreation restoring CaptureIntent.SinglePoint(room1, 1, b3)!
        val recreatedController = FieldLabController(
            visitStore = store,
            passStore = passStore,
            diaryStore = diaryStore,
            exchangeService = exchange,
            analyzer = analyzer,
            coordinator = coord,
            ioExecutor = { ioQueue.add(it) },
            uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc",
            apiLevel = 37,
            buildFamily = "TestPhone",
            motionPolicy = MotionPolicy(validatedOnDevice = true),
            profileVerified = true
        )
        val savedIntent = dev.fieldlab.probe.ui.CaptureIntent.SinglePoint(room1.roomId, 1, b3.pointId, "B3")
        recreatedController.restoreSavedSelection(
            screenKey = "setup",
            roomId = room1.roomId,
            passId = pendingPass.pass.passId,
            compareVisitId = histCommit.visitId,
            restoredIntent = savedIntent
        )
        drainIo()
        assertEquals(savedIntent, recreatedController.state.value.captureIntent)
        recreatedController.beginCapture("flat-face-up-portrait", "bottom-centre-usb-port", "75", "resting-flat", "table", RetentionChoice.SUMMARY_ONLY, null, null, "")
        drainIo()
        harness.runFullCaptureToReview(coord, 42.0)
        recreatedController.saveReviewedVisit()
        drainIo()

        val visitsAfterRec = store.listVisits()
        assertEquals(3, visitsAfterRec.size)
        val thirdVisit = visitsAfterRec.first { it.visitId != histCommit.visitId && it.visitId != newVisit.visitId }
        assertEquals("Recreated Repeat MUST still target B3!", b3.pointId, thirdVisit.pointId)
        assertEquals("Pending pass stop #1 (B2) MUST STILL remain PENDING after recreation!", StopState.PENDING, passStore.listStops(pendingPass.pass.passId).first().state)

        // Verify stale/mismatched SinglePoint ID is rejected without inventing a replacement point!
        val staleIntent = dev.fieldlab.probe.ui.CaptureIntent.SinglePoint(room1.roomId, 99, "pt_does_not_exist", "GHOST")
        recreatedController.restoreSavedSelection("setup", room1.roomId, null, null, restoredIntent = staleIntent)
        drainIo()
        assertEquals("Deleted/stale point intent must clear on reload", null, recreatedController.state.value.captureIntent)

        db.close()
    }

    @Test
    fun f06Full22StopForwardAndReverseSurveyThroughControllerConfirmsSixB2ControlsAfterRestart() {
        var db = FieldLabDatabase(ctx, dbName)
        var store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        var passStore = PassStore(store) { fakeNowMs }
        var diaryStore = DiaryStore(db) { fakeNowMs }
        var exchange = ExchangeService(store, diaryStore, db, passStore) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)

        val room = store.createRoom("FullSurveyRoom", isGrid = true)
        val grid = store.ensureDefault3x3Grid(room.roomId, 1)
        val b2 = grid.first { it.label == "B2" }

        val harness = DeterministicHarness()
        val ioQueue = CopyOnWriteArrayList<Runnable>()
        fun drainIo() {
            while (ioQueue.isNotEmpty()) ioQueue.removeAt(0).run()
        }
        val coord = CaptureCoordinator(
            capabilities = harness.caps,
            source = harness.source,
            analyzer = analyzer,
            clock = harness.clock,
            captureScheduler = harness.sched,
            analysisExecutor = { it.run() },
            ioExecutor = { it.run() },
            uiDispatcher = { it.run() },
            isForeground = { true }
        )
        val controller = FieldLabController(
            visitStore = store,
            passStore = passStore,
            diaryStore = diaryStore,
            exchangeService = exchange,
            analyzer = analyzer,
            coordinator = coord,
            ioExecutor = { ioQueue.add(it) },
            uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc",
            apiLevel = 37,
            buildFamily = "TestPhone",
            motionPolicy = MotionPolicy(validatedOnDevice = true),
            profileVerified = true
        )
        controller.selectRoom(room.roomId)
        drainIo()

        val passIds = mutableListOf<String>()
        for (routeKind in listOf(RouteKind.FORWARD, RouteKind.REVERSE)) {
            controller.startNewPass(routeKind)
            drainIo()
            val pid = controller.state.value.activePassId!!
            passIds.add(pid)
            for (step in 1..11) {
                val intent = controller.state.value.captureIntent as? dev.fieldlab.probe.ui.CaptureIntent.GuidedStop
                assertNotNull("Expected GuidedStop intent at step $step of $routeKind", intent)
                assertEquals(step, intent!!.stopOrdinal)
                assertEquals(pid, intent.passId)
                controller.beginCapture("flat-face-up-portrait", "bottom-centre-usb-port", "75", "resting-flat", "table", RetentionChoice.SUMMARY_ONLY, null, null, "")
                drainIo()
                harness.runFullCaptureToReview(coord, 40.0 + step * 0.1)
                controller.saveReviewedVisit()
                drainIo()
            }
        }

        // Simulate full cold restart from disk.
        db.close()
        db = FieldLabDatabase(ctx, dbName)
        store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        passStore = PassStore(store) { fakeNowMs }

        val fwdProj = passStore.loadPassMapProjection(passIds[0])!!
        val revProj = passStore.loadPassMapProjection(passIds[1])!!
        assertEquals(11, fwdProj.summary.completedStops)
        assertEquals(11, revProj.summary.completedStops)
        assertEquals(22, store.listVisits().size)

        val fwdB2 = fwdProj.summary.stops.filter { it.pointId == b2.pointId && it.selectedVisitId != null }
        val revB2 = revProj.summary.stops.filter { it.pointId == b2.pointId && it.selectedVisitId != null }
        assertEquals("Forward pass must have 3 independent B2 controls", 3, fwdB2.size)
        assertEquals("Reverse pass must have 3 independent B2 controls", 3, revB2.size)
        val distinctB2Visits = (fwdB2 + revB2).mapNotNull { it.selectedVisitId }.toSet()
        assertEquals("All 6 B2 reference controls must be distinct committed visits", 6, distinctB2Visits.size)
        db.close()
    }
}
