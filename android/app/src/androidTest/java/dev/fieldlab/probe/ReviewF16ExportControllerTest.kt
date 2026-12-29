package dev.fieldlab.probe

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.StreamDescriptor
import dev.fieldlab.probe.data.DeviceProfileSpec
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.ExportSelection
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
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * F16 regression specification from FieldLab-Helium-Review-77acb18.md:
 * - Empty selection NEVER widens to all visits in UI, controller, or ExchangeService.
 * - Delayed preview result after Clear is discarded; selection remains empty & export stays disabled.
 * - Mutating source between Preview and picker return blocks writing & requires a fresh preview.
 * - Exporting one confirmed visit writes ONLY that visit and permitted dependencies with zero unrelated text.
 */
@RunWith(AndroidJUnit4::class)
class ReviewF16ExportControllerTest {
    private lateinit var ctx: Context
    private lateinit var chunkDir: File
    private val dbName = "fieldlab_review_f16.db"
    private var fakeNowMs = 1_765_100_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        chunkDir = File(ctx.filesDir, "review_f16_chunks").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
        chunkDir.deleteRecursively()
    }

    private fun makeFrozen(roomId: String, pointId: String, attemptId: String, baseUt: Double, retention: RetentionChoice): FrozenVisit {
        val fs = 200
        val count = fs * 10
        val bytes = ByteBuffer.allocate(count * 24).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until count) {
                val t = i.toDouble() / fs.toDouble()
                val ns = (t * 1e9).roundToLong()
                val a = 2.0 * PI * 50.0 * t
                putLong(ns)
                    .putFloat((baseUt + cos(a)).toFloat())
                    .putFloat(sin(a).toFloat())
                    .putFloat(0f)
                    .putInt(3)
            }
        }.array()
        val imu = List(500) { i ->
            val t = 1000L + i * 20_000_000L
            ImuSampleEvent("accel", t, t + 500L, 0f, 0f, 9.81f, 3)
        }
        val req = CaptureRequest(
            attemptId = attemptId,
            sessionId = "sess_$attemptId",
            roomId = roomId,
            geometryRevision = 1,
            pointId = pointId,
            pose = PoseSpec(
                orientationLabel = "flat-face-up-portrait",
                handsetMarker = "bottom-centre-usb-port",
                heightCm = 75,
                mounting = "resting-flat",
                surfaceLabel = "table-or-tripod"
            ),
            recordNs = 10_000_000_000L,
            retention = retention
        )
        return FrozenVisit(
            request = req,
            generation = 1L,
            stream = StreamDescriptor("$attemptId-mag", "magnetic_calibrated", "uT", ClockDomain.ELAPSED_REALTIME_NS, 1000L, 5000, 24),
            recordStartNs = 1000L,
            recordEndNs = 10_000_001_000L,
            finishReceiptNs = 10_050_001_000L,
            sampleCount = count,
            droppedMagCount = 0,
            lateMagCount = 0,
            overflowed = false,
            receiptLatenciesNs = LongArray(count) { 100_000L },
            imuSamples = imu,
            imuOverflowed = false,
            droppedImuCount = 0,
            sampleBytes = bytes
        )
    }

    @Test
    fun f16EmptySelectionDelayedPreviewMutationGuardAndSingleVisitExport() {
        val db = FieldLabDatabase(ctx, dbName)
        val store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        val passStore = PassStore(store) { fakeNowMs }
        val diaryStore = DiaryStore(db) { fakeNowMs }
        val exchange = ExchangeService(store, diaryStore, db, passStore) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)
        val prof = DeviceProfileSpec("prof_f16", 1, "lin_f16", "TestPhone", 37, "Android", "fp_f16", "{}", true)

        // Seed 30 visits across 6 rooms, 2 unrelated diaries, retained raw for 2 visits.
        val seededVisitIds = mutableListOf<String>()
        for (r in 1..6) {
            val room = store.createRoom("SECRET_ROOM_ALIAS_$r", isGrid = true)
            val pts = store.ensureDefault3x3Grid(room.roomId, 1)
            for (vIdx in 0 until 5) {
                val pt = pts[vIdx]
                val retain = if (r == 1 && vIdx < 2) RetentionChoice.RAW_OPT_IN_24H else RetentionChoice.SUMMARY_ONLY
                val fv = makeFrozen(room.roomId, pt.pointId, "r${r}_v${vIdx}", 35.0 + r + vIdx * 0.5, retain)
                val ar = analyzer.run(fv)
                val bundle = EligibilityPolicy.evaluate(
                    fv.request, ar,
                    MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs, MotionPolicy(validatedOnDevice = true)),
                    StreamQualityFacts.fromFrozen(fv), true
                )
                val sr = store.commitReviewedVisit(fv, bundle, prof, "0.3.0-local-rc")
                assertTrue(sr is SaveResult.Committed)
                seededVisitIds.add((sr as SaveResult.Committed).visitId)
            }
        }
        assertEquals(30, seededVisitIds.size)
        diaryStore.addEntry(4, "UNRELATED_DIARY_ACT_1", "NONE", true, "UNRELATED_SECRET_DIARY_NOTE_1", consentAcknowledged = true)
        diaryStore.addEntry(2, "UNRELATED_DIARY_ACT_2", "NOISE", false, "UNRELATED_SECRET_DIARY_NOTE_2", consentAcknowledged = true)

        // Manual queued executor so we can delay preview workers deterministically.
        val ioQueue = CopyOnWriteArrayList<Runnable>()
        fun drainIo() {
            while (ioQueue.isNotEmpty()) {
                val task = ioQueue.removeAt(0)
                task.run()
            }
        }

        val fakeCaps = object : dev.fieldlab.probe.capture.CapabilitiesReader {
            override fun read(): List<CapabilityInfo> = emptyList()
            override fun isMagneticAvailable(): Boolean = true
        }
        val fakeSrc = object : dev.fieldlab.probe.capture.CaptureSource {
            override fun start(request: CaptureRequest, sink: dev.fieldlab.probe.capture.SampleSink): dev.fieldlab.probe.capture.CloseableLease =
                object : dev.fieldlab.probe.capture.CloseableLease {
                    override val isClosed: Boolean = false
                    override fun close() {}
                }
        }
        val fakeClock = object : dev.fieldlab.probe.capture.MonotonicClock {
            override fun elapsedRealtimeNanos(): Long = 1_000_000_000L
        }
        val fakeSched = object : dev.fieldlab.probe.capture.CaptureScheduler {
            override fun post(action: () -> Unit) { action() }
            override fun postDelayed(delayMs: Long, action: () -> Unit): dev.fieldlab.probe.capture.CaptureScheduler.CancelToken =
                object : dev.fieldlab.probe.capture.CaptureScheduler.CancelToken { override fun cancel() {} }
        }
        val coordinator = CaptureCoordinator(
            capabilities = fakeCaps,
            source = fakeSrc,
            analyzer = analyzer,
            clock = fakeClock,
            captureScheduler = fakeSched,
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
            coordinator = coordinator,
            ioExecutor = { ioQueue.add(it) },
            uiDispatcher = { it.run() },
            buildVersion = "0.3.0-local-rc",
            apiLevel = 37,
            buildFamily = "TestPhone",
            profileVerified = true
        )
        controller.reloadWorkspace()
        drainIo()
        assertEquals(30, controller.state.value.allVisits.size)

        // 1. Select all -> Clear -> selected count = 0; preview & export MUST stay rejected!
        controller.setAllExportVisitsSelected(true)
        assertEquals(30, controller.state.value.selectedExportVisitIds.size)
        controller.setAllExportVisitsSelected(false)
        assertEquals(0, controller.state.value.selectedExportVisitIds.size)

        // Invoking preview or export directly with empty selection MUST NOT widen to all visits or launch picker!
        controller.previewExport(includeRaw = false, includeDiary = false, deIdentify = true)
        drainIo()
        assertEquals("Empty selection must stay empty after preview attempt", 0, controller.state.value.selectedExportVisitIds.size)
        assertNull("Preview must not be populated for empty selection", controller.state.value.exportPreview)

        var pickerLaunches = 0
        controller.requestExportLaunch(includeRaw = false, includeDiary = false, deIdentify = true)
        if (controller.effect.value is UiEffect.LaunchExportPicker) {
            pickerLaunches++
            controller.consumeEffect(controller.effect.value!!.id)
        }
        assertEquals("Picker must NOT launch on empty selection", 0, pickerLaunches)

        val emptyOut = ByteArrayOutputStream()
        controller.completeExportToStream(emptyOut)
        drainIo()
        assertEquals("Zero bytes must be written on rejected empty export", 0, emptyOut.size())

        // Service layer must also reject empty export selection directly.
        var serviceRejected = false
        try {
            exchange.exportToStream(ExportSelection(visitIds = emptySet()), ByteArrayOutputStream())
        } catch (_: IllegalArgumentException) {
            serviceRejected = true
        }
        assertTrue("ExchangeService must reject empty visitIds directly", serviceRejected)

        // 2. Select one visit -> start delayed preview -> Clear -> deliver old preview result!
        val targetVisitId = seededVisitIds.first()
        controller.toggleExportVisitSelection(targetVisitId)
        assertEquals(setOf(targetVisitId), controller.state.value.selectedExportVisitIds)
        controller.previewExport(includeRaw = true, includeDiary = false, deIdentify = true)
        assertTrue("Expected queued preview worker", ioQueue.isNotEmpty())
        // User clears selection BEFORE delayed preview finishes.
        controller.setAllExportVisitsSelected(false)
        assertEquals(0, controller.state.value.selectedExportVisitIds.size)
        // Now deliver delayed preview worker!
        drainIo()
        assertEquals("Delayed preview must NOT restore cleared selection", 0, controller.state.value.selectedExportVisitIds.size)
        assertNull("Delayed preview must be discarded after Clear", controller.state.value.exportPreview)

        // 3. Select one visit -> preview -> mutate source -> return from picker -> MUST write 0 bytes!
        controller.toggleExportVisitSelection(targetVisitId)
        controller.previewExport(includeRaw = true, includeDiary = false, deIdentify = true)
        drainIo()
        assertNotNull(controller.state.value.exportPreview)
        controller.requestExportLaunch(includeRaw = true, includeDiary = false, deIdentify = true)
        assertTrue(controller.effect.value is UiEffect.LaunchExportPicker)
        controller.consumeEffect(controller.effect.value!!.id)

        // Mutate source data (delete an unrelated visit) before picker returns.
        controller.deleteVisit(seededVisitIds.last())
        drainIo()
        val staleOut = ByteArrayOutputStream()
        controller.completeExportToStream(staleOut)
        drainIo()
        assertEquals("Stale export after source mutation must write 0 bytes", 0, staleOut.size())
        assertNull("Preview must be invalidated after source mutation", controller.state.value.exportPreview)

        // 4. Select one visit cleanly -> confirm unchanged preview -> export -> decode ZIP independently!
        controller.setAllExportVisitsSelected(false)
        controller.toggleExportVisitSelection(targetVisitId)
        assertEquals(setOf(targetVisitId), controller.state.value.selectedExportVisitIds)
        controller.previewExport(includeRaw = true, includeDiary = false, deIdentify = true)
        drainIo()
        assertNotNull(controller.state.value.exportPreview)
        controller.requestExportLaunch(includeRaw = true, includeDiary = false, deIdentify = true)
        assertTrue(controller.effect.value is UiEffect.LaunchExportPicker)
        controller.consumeEffect(controller.effect.value!!.id)

        val validOut = ByteArrayOutputStream()
        controller.completeExportToStream(validOut)
        drainIo()
        assertTrue("Confirmed export must write non-empty ZIP", validOut.size() > 0)

        // Independent ZIP decode (not using ExchangeCodec).
        val decoded = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(validOut.toByteArray())).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                decoded[e.name] = zis.readBytes().toString(StandardCharsets.UTF_8)
                zis.closeEntry()
            }
        }
        assertTrue(decoded.containsKey("manifest.json"))
        assertTrue(decoded.containsKey("survey.json"))
        assertFalse("Unselected diary must not appear", decoded.containsKey("diary.json"))
        assertEquals("Only one raw CSV entry for the one selected visit", 1, decoded.keys.count { it.startsWith("raw/") })

        val allDecodedText = decoded.values.joinToString("\n")
        assertFalse("Unrelated room alias leaked", allDecodedText.contains("SECRET_ROOM_ALIAS_"))
        assertFalse("Unrelated diary note leaked", allDecodedText.contains("UNRELATED_SECRET_DIARY_NOTE_"))
        assertFalse("Second visit leaked", allDecodedText.contains("\"v2\""))
        assertTrue("Selected visit present", allDecodedText.contains("\"v1\""))

        db.close()
    }
}
