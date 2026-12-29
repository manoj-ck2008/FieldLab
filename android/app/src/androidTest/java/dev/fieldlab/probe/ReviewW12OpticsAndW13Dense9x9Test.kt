package dev.fieldlab.probe

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CapabilitiesReader
import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.CaptureResultMetadata
import dev.fieldlab.probe.capture.CaptureScheduler
import dev.fieldlab.probe.capture.CaptureSource
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.CloseableLease
import dev.fieldlab.probe.capture.MonotonicClock
import dev.fieldlab.probe.capture.OpticalBackend
import dev.fieldlab.probe.capture.OpticalBackendCallbacks
import dev.fieldlab.probe.capture.OpticalBackendCapabilities
import dev.fieldlab.probe.capture.OpticalBackendHandle
import dev.fieldlab.probe.capture.OpticalSessionConfig
import dev.fieldlab.probe.capture.OpticalSessionController
import dev.fieldlab.probe.capture.OpticalSessionState
import dev.fieldlab.probe.capture.SampleSink
import dev.fieldlab.probe.capture.YCropExtraction
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.PassStore
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.ui.CaptureIntent
import dev.fieldlab.probe.ui.FieldLabController
import dev.fieldlab.probe.ui.UiEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Verifies Review Section 4:
 * - W12 Live Camera2 OpticalSessionController wired through FieldLabController (core disabled vs
 *   optics on-demand permission, denial, missing lens, late/out-of-order frames, pause/background
 *   teardown, and live matched frames -> real libfieldlab.so native kernel strictly separated from synthetic check).
 * - W13 Dense 9x9 survey (81 validated distinct coordinates + 3 center reference repeats = 84 stops,
 *   incompatible geometry revision isolation from 3x3 & landmark rejection, restart persistence).
 */
@RunWith(AndroidJUnit4::class)
class ReviewW12OpticsAndW13Dense9x9Test {
    private lateinit var ctx: Context
    private lateinit var chunkDir: File
    private val dbName = "fieldlab_review_w12_w13.db"
    private var fakeNowMs = 1_765_400_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        chunkDir = File(ctx.filesDir, "review_w12_w13_chunks").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
        chunkDir.deleteRecursively()
    }

    private fun makeTestCrop(w: Int = 320, h: Int = 320, warpAmp: Double = 0.0): YCropExtraction {
        val luma = FloatArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val dx = x - w / 2.0
            val dy = y - h / 2.0
            val g = if (warpAmp > 0.0) exp(-(dx * dx + dy * dy) / (2.0 * 35.0 * 35.0)) else 0.0
            val sx = x + warpAmp * g
            val sy = y + warpAmp * 0.6 * g
            (128.0 + 28.0 * sin(0.57 * sx + 0.19 * sy) + 24.0 * cos(0.41 * sy - 0.31 * sx) +
                18.0 * sin(0.93 * sx - 0.77 * sy) + 15.0 * cos(1.13 * sx + 0.89 * sy)).coerceIn(5.0, 250.0).toFloat()
        }
        return YCropExtraction(
            width = w,
            height = h,
            luma = luma,
            fullRange = true,
            rotationDeg = 0,
            sourceCropLeft = 0,
            sourceCropTop = 0,
            sourceCropWidth = w,
            sourceCropHeight = h
        )
    }

    private class FakeOpticalBackend(
        var permissionGranted: Boolean = true,
        var cameraAvailable: Boolean = true
    ) : OpticalBackend {
        var lastGen: Long = 0L
        var lastCallbacks: OpticalBackendCallbacks? = null
        var closedCount: Int = 0

        override fun hasPermission(): Boolean = permissionGranted
        override fun isCameraAvailable(): Boolean = cameraAvailable
        override fun openAndConfigure(
            generation: Long,
            config: OpticalSessionConfig,
            callbacks: OpticalBackendCallbacks
        ): OpticalBackendHandle? {
            lastGen = generation
            lastCallbacks = callbacks
            return object : OpticalBackendHandle {
                override var isClosed: Boolean = false
                override fun stopRepeating() {}
                override fun close() {
                    if (!isClosed) {
                        isClosed = true
                        closedCount++
                    }
                }
            }
        }
    }

    private fun makeCoordinator(analyzer: NativeAnalyzer): CaptureCoordinator {
        val caps = object : CapabilitiesReader {
            override fun read(): List<CapabilityInfo> = emptyList()
            override fun isMagneticAvailable(): Boolean = true
        }
        val src = object : CaptureSource {
            override fun start(request: CaptureRequest, sink: SampleSink): CloseableLease =
                object : CloseableLease { override val isClosed = false; override fun close() {} }
        }
        val clock = object : MonotonicClock { override fun elapsedRealtimeNanos() = 1_000_000_000L }
        val sched = object : CaptureScheduler {
            override fun post(action: () -> Unit) { action() }
            override fun postDelayed(delayMs: Long, action: () -> Unit) =
                object : CaptureScheduler.CancelToken { override fun cancel() {} }
        }
        return CaptureCoordinator(caps, src, analyzer, clock, sched, { it.run() }, { it.run() }, { it.run() }, isForeground = { true })
    }

    @Test
    fun w12LiveCamera2WiringDenialMissingLensLateFramesBackgroundingAndNativeKernelSeparation() {
        val db = FieldLabDatabase(ctx, dbName)
        val store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        val passStore = PassStore(store) { fakeNowMs }
        val diaryStore = DiaryStore(db) { fakeNowMs }
        val exchange = ExchangeService(store, diaryStore, db, passStore) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)
        val coord = makeCoordinator(analyzer)

        // 1. Core permission-minimal build refuses live camera acquisition cleanly.
        val coreController = FieldLabController(
            store, passStore, diaryStore, exchange, analyzer, coord,
            ioExecutor = { it.run() }, uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc", apiLevel = 37, buildFamily = "Test",
            cameraCaptureVariantEnabled = false, opticalController = null
        )
        coreController.requestStartLiveOptics("0", hasCameraPermission = false)
        assertNull("Core build must never request CAMERA permission", coreController.effect.value)
        assertTrue(coreController.state.value.lastStatusMessage!!.contains("permission-minimal core build"))

        // 2. Optics build: on-demand permission request + denial handling.
        val fakeBackend = FakeOpticalBackend(permissionGranted = true, cameraAvailable = true)
        lateinit var opticsController: FieldLabController
        val sessionCtrl = OpticalSessionController(
            backend = fakeBackend,
            canAcquireOptical = { true },
            analyzer = FieldLabController::nativeOpticalAnalyzer,
            onStateChanged = { snap -> opticsController.updateOpticalSnapshot(snap) }
        )
        opticsController = FieldLabController(
            store, passStore, diaryStore, exchange, analyzer, coord,
            ioExecutor = { it.run() }, uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc-optics", apiLevel = 37, buildFamily = "Test",
            cameraCaptureVariantEnabled = true, opticalController = sessionCtrl
        )

        opticsController.requestStartLiveOptics("0", hasCameraPermission = false)
        val permEff = opticsController.effect.value
        assertTrue("Optics variant must request CAMERA permission on-demand", permEff is UiEffect.RequestCameraPermission)
        opticsController.consumeEffect(permEff!!.id)
        opticsController.onCameraPermissionResult(granted = false, cameraId = "0")
        assertEquals(OpticalSessionState.CANCELLED, opticsController.state.value.opticalSnapshot?.state)
        assertEquals("camera_permission_revoked", opticsController.state.value.opticalSnapshot?.cancelReason)

        // 3. Missing lens handled cleanly.
        fakeBackend.cameraAvailable = false
        opticsController.requestStartLiveOptics("0", hasCameraPermission = true)
        assertEquals(OpticalSessionState.FAILED, opticsController.state.value.opticalSnapshot?.state)
        assertEquals("camera_unavailable", opticsController.state.value.opticalSnapshot?.failureReason)
        fakeBackend.cameraAvailable = true

        // 4. Backgrounding / onOpticalPause immediately releases handle and purges buffers.
        opticsController.requestStartLiveOptics("0", hasCameraPermission = true)
        val genBg = fakeBackend.lastGen
        val cbBg = fakeBackend.lastCallbacks!!
        cbBg.onOpened(genBg, OpticalBackendCapabilities(true, "0", 320, 320, null, ClockDomain.CAMERA_REALTIME_NS, 33_333_333L))
        cbBg.onConfigured(genBg)
        val baseMeta = CaptureResultMetadata(1_000_000_000L, 10_000_000L, 100, 0.5f, 33_333_333L, true, true, 0, 0, 0)
        cbBg.onLocked(genBg, baseMeta)
        opticsController.onOpticalPause()
        assertEquals(OpticalSessionState.CANCELLED, opticsController.state.value.opticalSnapshot?.state)
        assertEquals("paused_backgrounded", opticsController.state.value.opticalSnapshot?.cancelReason)
        assertEquals(1, fakeBackend.closedCount)
        assertTrue(opticsController.state.value.opticalSnapshot!!.framesPurged)

        // 5. Full live capture with reversed arrival order (late frame / metadata first) -> real libfieldlab.so native kernel!
        opticsController.requestStartLiveOptics("0", hasCameraPermission = true)
        val gen = fakeBackend.lastGen
        val cb = fakeBackend.lastCallbacks!!
        cb.onOpened(gen, OpticalBackendCapabilities(true, "0", 320, 320, null, ClockDomain.CAMERA_REALTIME_NS, 33_333_333L))
        cb.onConfigured(gen)
        val t0 = 10_000_000_000L
        cb.onLocked(gen, baseMeta.copy(timestampNs = t0))
        // Default targetOffsetsSec in OpticalSessionConfig are ("ref" to 2s, "quiet" to 5s, "test" to 10s).
        // Feed origin + target frames (at exact 2s, 5s, 10s offsets) with normal 33.333 ms spacing around each!
        val framePeriod = 33_333_333L
        val streamSchedule = listOf(
            (t0) to 0.0,
            (t0 + framePeriod) to 0.0,
            (t0 + 2_000_000_000L) to 0.0, // ref target (2s)
            (t0 + 2_000_000_000L + framePeriod) to 0.0,
            (t0 + 5_000_000_000L) to 0.0, // quiet target (5s) - reversed metadata/image order!
            (t0 + 5_000_000_000L + framePeriod) to 0.0,
            (t0 + 10_000_000_000L) to 0.9, // test target (10s) - local warp
            (t0 + 10_000_000_000L + framePeriod) to 0.9
        )
        for ((idx, entry) in streamSchedule.withIndex()) {
            val (ts, amp) = entry
            val meta = baseMeta.copy(timestampNs = ts)
            val crop = makeTestCrop(320, 320, amp)
            if (idx == 4) {
                // Deliver metadata BEFORE image (reversed arrival order)!
                cb.onCaptureResult(gen, meta)
                cb.onImageAvailable(gen, ts, crop)
            } else {
                cb.onImageAvailable(gen, ts, crop)
                cb.onCaptureResult(gen, meta)
            }
        }
        // Also deliver a late non-monotonic image -> must be rejected cleanly by matcher without crashing!
        cb.onImageAvailable(gen, t0 + 1_000_000_000L, makeTestCrop(320, 320, 0.0))

        opticsController.completeLiveOpticsAcquisition()
        val finalSnap = opticsController.state.value.opticalSnapshot!!
        assertEquals(OpticalSessionState.REVIEW, finalSnap.state)
        assertTrue("Frames must be purged after analysis", finalSnap.framesPurged)
        assertEquals(1, finalSnap.matcherDiagnostics?.nonMonotonicCount)
        assertNotNull("Live native kernel result must be populated", finalSnap.analysis)
        assertTrue("Live native kernel result should succeed (analysis=${finalSnap.analysis})", finalSnap.analysis!!.ok)
        assertTrue("Warped test frame should produce measurable deltaP90 > 0.1 px", (finalSnap.analysis!!.deltaP90Px ?: 0.0) > 0.1)
        assertNull("Synthetic self-test output must remain strictly null (separate from live result)", opticsController.state.value.opticsSelfTestOutput)
        db.close()
    }

    @Test
    fun w13Dense9x9ValidationGeometryIsolationRestartPersistenceAndMeasuredOnlyExport() {
        var db = FieldLabDatabase(ctx, dbName)
        var store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        var passStore = PassStore(store) { fakeNowMs }
        var diaryStore = DiaryStore(db) { fakeNowMs }
        var exchange = ExchangeService(store, diaryStore, db, passStore) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)
        val coord = makeCoordinator(analyzer)
        val ioQueue = CopyOnWriteArrayList<Runnable>()
        fun drain() { while (ioQueue.isNotEmpty()) ioQueue.removeAt(0).run() }

        val controller = FieldLabController(
            store, passStore, diaryStore, exchange, analyzer, coord,
            ioExecutor = { ioQueue.add(it) }, uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc", apiLevel = 37, buildFamily = "Test"
        )

        // 1. Landmark room must REJECT dense 9x9 pass.
        controller.createRoom("LandmarkRoom", isGrid = false, gridSize = 0)
        drain()
        controller.startNewPass(RouteKind.DENSE_9X9)
        drain()
        assertTrue(controller.state.value.lastStatusMessage!!.contains("requires a grid room"))

        // 2. Starting DENSE_9X9 on an existing 3x3 room bumps geometry rev (rev 1 -> rev 2) to prevent incompatible reuse!
        controller.createRoom("MixedRoom", isGrid = true, gridSize = 3)
        drain()
        val mixedRoomId = controller.state.value.selectedRoomId!!
        assertEquals(9, store.listPoints(mixedRoomId, 1).size)
        controller.startNewPass(RouteKind.DENSE_9X9)
        drain()
        val densePassId = controller.state.value.activePassId!!
        val rev1Points = store.listPoints(mixedRoomId, 1)
        val rev2Points = store.listPoints(mixedRoomId, 2)
        assertEquals("Original 3x3 rev 1 must remain intact with 9 points", 9, rev1Points.size)
        assertEquals("Dense 9x9 rev 2 must have exactly 81 distinct points", 81, rev2Points.size)
        val coords = rev2Points.map { it.x!! to it.y!! }.toSet()
        assertEquals(81, coords.size)
        for (y in 0 until 9) for (x in 0 until 9) assertTrue("Missing ($x,$y)", (x to y) in coords)

        val proj = passStore.loadPassMapProjection(densePassId)!!
        assertEquals("81 cells + 3 reference stops (start/mid/end) = 84 stops", 84, proj.summary.totalStops)
        assertEquals(81, proj.summary.uniquePoints)
        val refStops = proj.summary.stops.filter { it.role.startsWith("reference_") }
        assertEquals(3, refStops.size)
        val guidedIntent = controller.state.value.captureIntent as? CaptureIntent.GuidedStop
        assertNotNull(guidedIntent)
        assertEquals(2, guidedIntent!!.geometryRev)
        assertEquals("E5", guidedIntent.pointLabel) // Center (4,4) of 9x9 grid

        // 3. Reopen DB from disk and confirm 9x9 pass & all 84 stops persist cleanly!
        db.close()
        db = FieldLabDatabase(ctx, dbName)
        store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        passStore = PassStore(store) { fakeNowMs }
        val reopenedProj = passStore.loadPassMapProjection(densePassId)!!
        assertEquals(84, reopenedProj.summary.totalStops)
        assertEquals(81, reopenedProj.summary.uniquePoints)
        val estCount = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM estimates", null).use { c ->
            c.moveToFirst(); c.getInt(0)
        }
        assertEquals("Measured-only: zero interpolated overlays", 0, estCount)
        db.close()
    }
}
