package dev.fieldlab.probe

import android.content.ContentValues
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CapabilitiesReader
import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.CaptureScheduler
import dev.fieldlab.probe.capture.CaptureSource
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.CloseableLease
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.MonotonicClock
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.SampleSink
import dev.fieldlab.probe.capture.StreamDescriptor
import dev.fieldlab.probe.data.DeviceProfileSpec
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.ExportSelection
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.ImportOptions
import dev.fieldlab.probe.data.ImportResult
import dev.fieldlab.probe.data.PassStore
import dev.fieldlab.probe.data.RawChunkStatus
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.ComparisonEngine
import dev.fieldlab.probe.evidence.ComparisonRequest
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.StreamQualityFacts
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.survey.PlannedStop
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.ui.FieldLabController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Review Section 4 (W07 replay + W02/W03 populated recovery & disk/boundary faults):
 * 1. W07 destination-only replay with 3 B2 controls + B3 baseline (41 uT) + B3 candidate (44 uT):
 *    verifies source order, mapped pass/stop relationships, eligibility, unchanged raw payloads,
 *    exact +3 uT B3 delta after TWO cold restarts, picker cancellation, partial/corrupt import
 *    rejection, duplicate rejection, and 24 h expiry cleanup.
 * 2. W02/W03 populated v2 -> v3 upgrade with pre/post inventory of row counts, relationships,
 *    retained .flch file SHA-256 digests, and true-zero 0.0 uT values, plus disk exhaustion and
 *    persistence-boundary interruption + idempotent retry recovery.
 */
@RunWith(AndroidJUnit4::class)
class ReviewW07ReplayAndRecoveryInstrumentedTest {
    private lateinit var ctx: Context
    private lateinit var srcChunkDir: File
    private lateinit var dstChunkDir: File
    private lateinit var migChunkDir: File
    private val srcDbName = "fieldlab_review_w07_src.db"
    private val dstDbName = "fieldlab_review_w07_dst.db"
    private val migDbName = "fieldlab_review_w02_v2_v3.db"
    private var fakeNowMs = 1_765_500_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        listOf(srcDbName, dstDbName, migDbName).forEach { ctx.deleteDatabase(it) }
        srcChunkDir = File(ctx.filesDir, "review_w07_src_chunks").apply { deleteRecursively(); mkdirs() }
        dstChunkDir = File(ctx.filesDir, "review_w07_dst_chunks").apply { deleteRecursively(); mkdirs() }
        migChunkDir = File(ctx.filesDir, "review_w02_mig_chunks").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        listOf(srcDbName, dstDbName, migDbName).forEach { ctx.deleteDatabase(it) }
        srcChunkDir.deleteRecursively()
        dstChunkDir.deleteRecursively()
        migChunkDir.deleteRecursively()
    }

    private fun makeQuietFrozen(
        roomId: String,
        pointId: String,
        attemptId: String,
        baseUt: Double,
        passId: String,
        stopId: String,
        passRole: String,
        expectedPassRev: Int
    ): FrozenVisit {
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
        val imu = mutableListOf<ImuSampleEvent>()
        for (i in 0 until 500) {
            val t = 1000L + i * 20_000_000L
            imu.add(ImuSampleEvent("accel", t, t + 500L, 0f, 0f, 9.81f, 3))
            imu.add(ImuSampleEvent("gyro", t, t + 500L, 0.001f, 0f, 0f, 3))
        }
        val req = CaptureRequest(
            attemptId = attemptId,
            sessionId = "sess_$attemptId",
            roomId = roomId,
            geometryRevision = 1,
            pointId = pointId,
            pose = PoseSpec("flat-face-up-portrait", "bottom-centre-usb-port", 75, 750, "table-height", "resting-flat", "table"),
            recordNs = 10_000_000_000L,
            retention = RetentionChoice.RAW_OPT_IN_24H,
            passId = passId,
            stopId = stopId,
            passRole = passRole,
            passDirection = "forward",
            expectedPassRevision = expectedPassRev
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
    fun w07DestinationReplayWithB2ControlsPlus3UtDeltaAfterTwoRestartsAndAdverseImports() {
        val analyzer = NativeAnalyzer(NativeBridge)
        val valPolicy = MotionPolicy(validatedOnDevice = true)
        val prof = DeviceProfileSpec("prof_w07", 1, "lin_w07", "OnePlus-CPH2613", 35, "Android", "fp_w07", "{}", true)

        // 1. Seed source with 3 B2 reference controls (40 uT) + B3 baseline (41 uT) + B3 candidate (44 uT, +3 uT delta).
        val srcDb = FieldLabDatabase(ctx, srcDbName)
        val srcStore = VisitStore(srcDb, RawChunkStore(srcChunkDir)) { fakeNowMs }
        val srcPassStore = PassStore(srcStore) { fakeNowMs }
        val srcDiary = DiaryStore(srcDb) { fakeNowMs }
        val srcExchange = ExchangeService(srcStore, srcDiary, srcDb, srcPassStore) { fakeNowMs }

        val room = srcStore.createRoom("ReplayRoom", isGrid = true)
        val grid = srcStore.ensureDefault3x3Grid(room.roomId, 1)
        val b2 = grid.first { it.label == "B2" }
        val b3 = grid.first { it.label == "B3" }
        val planned = listOf(
            PlannedStop(1, b2.pointId, "B2", "reference_start"),
            PlannedStop(2, b3.pointId, "B3", "point"),
            PlannedStop(3, b2.pointId, "B2", "reference_mid"),
            PlannedStop(4, b3.pointId, "B3", "point"),
            PlannedStop(5, b2.pointId, "B2", "reference_end")
        )
        val passSummary = srcPassStore.createPass(room.roomId, 1, RouteKind.FORWARD, planned)
        val baseValues = listOf(40.0, 41.0, 40.0, 44.0, 40.0)
        val committedIds = mutableListOf<String>()
        val sourcePayloadHashes = mutableListOf<String>()
        var passRev = passSummary.pass.revision
        for (i in planned.indices) {
            val st = passSummary.stops[i]
            val fv = makeQuietFrozen(room.roomId, st.pointId, "w07_s${i + 1}", baseValues[i], passSummary.pass.passId, st.stopId, st.role, passRev)
            val ar = analyzer.run(fv)
            val bundle = EligibilityPolicy.evaluate(
                fv.request, ar,
                MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs, valPolicy),
                StreamQualityFacts.fromFrozen(fv), true
            )
            val sr = srcStore.commitReviewedVisit(fv, bundle, prof, "0.3.0-local-rc", role = st.role) as SaveResult.Committed
            committedIds.add(sr.visitId)
            passRev = sr.passRevision!!
            val (rawStatus, rawLoaded) = srcStore.loadRawForReplay(sr.visitId)
            assertEquals(RawChunkStatus.AVAILABLE, rawStatus)
            sourcePayloadHashes.add(rawLoaded!!.meta.payloadSha256)
        }

        // Export all 5 visits with raw CSVs.
        val zipOut = ByteArrayOutputStream()
        srcExchange.exportToStream(
            ExportSelection(visitIds = committedIds.toSet(), includeRawCsv = true, includeDiary = false, deIdentify = false),
            zipOut
        )
        val zipBytes = zipOut.toByteArray()

        // Completely delete source DB and source chunks before touching destination!
        srcDb.close()
        ctx.deleteDatabase(srcDbName)
        srcChunkDir.deleteRecursively()

        // 2. Destination store: test picker cancellation, partial/corrupt ZIP rejection, valid import, duplicate rejection.
        var dstDb = FieldLabDatabase(ctx, dstDbName)
        var dstStore = VisitStore(dstDb, RawChunkStore(dstChunkDir)) { fakeNowMs }
        var dstPassStore = PassStore(dstStore) { fakeNowMs }
        var dstDiary = DiaryStore(dstDb) { fakeNowMs }
        var dstExchange = ExchangeService(dstStore, dstDiary, dstDb, dstPassStore) { fakeNowMs }

        // Controller picker cancellation (null InputStream) -> clean cancellation, 0 rows imported!
        val fakeCoord = CaptureCoordinator(
            capabilities = object : CapabilitiesReader { override fun read() = emptyList<CapabilityInfo>(); override fun isMagneticAvailable() = true },
            source = object : CaptureSource { override fun start(r: CaptureRequest, s: SampleSink) = object : CloseableLease { override val isClosed = false; override fun close() {} } },
            analyzer = analyzer,
            clock = object : MonotonicClock { override fun elapsedRealtimeNanos() = 1L },
            captureScheduler = object : CaptureScheduler { override fun post(a: () -> Unit) { a() }; override fun postDelayed(d: Long, a: () -> Unit) = object : CaptureScheduler.CancelToken { override fun cancel() {} } },
            analysisExecutor = { it.run() }, ioExecutor = { it.run() }, uiDispatcher = { it.run() }, isForeground = { true }
        )
        val ctrl = FieldLabController(dstStore, dstPassStore, dstDiary, dstExchange, analyzer, fakeCoord, { it.run() }, { it.run() }, "0.3.0-local-rc", 37, "Test")
        ctrl.completeImportFromStream(null, retainRawOptIn = true)
        assertEquals("Import cancelled.", ctrl.state.value.lastStatusMessage)
        assertEquals(0, dstStore.listVisits().size)

        // Partial / truncated ZIP must be rejected atomically with 0 rows and 0 orphan chunks.
        val truncated = zipBytes.copyOf(zipBytes.size / 2)
        val partialRes = dstExchange.importFromStream(ByteArrayInputStream(truncated), ImportOptions(retainRawOptIn = true))
        assertTrue("Truncated ZIP must be rejected", partialRes is ImportResult.Rejected)
        assertEquals(0, dstStore.listVisits().size)
        assertEquals(0, dstChunkDir.listFiles()?.size ?: 0)

        // Valid import with retainRawOptIn = true.
        val impRes = dstExchange.importFromStream(ByteArrayInputStream(zipBytes), ImportOptions(retainRawOptIn = true))
        assertTrue("Expected Imported, got $impRes", impRes is ImportResult.Imported)
        val imp = impRes as ImportResult.Imported
        assertEquals(5, imp.visitsImported)
        assertEquals(5, imp.rawFilesRetained)
        assertEquals(1, imp.passesImported)

        // Duplicate import rejected cleanly.
        val dupRes = dstExchange.importFromStream(ByteArrayInputStream(zipBytes), ImportOptions(retainRawOptIn = true))
        assertTrue("Duplicate ZIP must return Duplicate", dupRes is ImportResult.Duplicate)
        assertEquals(5, dstStore.listVisits().size)

        // Simulate TWO cold restarts (close & reopen DB twice)!
        for (restart in 1..2) {
            dstDb.close()
            dstDb = FieldLabDatabase(ctx, dstDbName)
            dstStore = VisitStore(dstDb, RawChunkStore(dstChunkDir)) { fakeNowMs }
            dstPassStore = PassStore(dstStore) { fakeNowMs }
            dstDiary = DiaryStore(dstDb) { fakeNowMs }
            dstExchange = ExchangeService(dstStore, dstDiary, dstDb, dstPassStore) { fakeNowMs }
            val (ok, issues) = dstDb.verifyIntegrity()
            assertTrue("Integrity after restart #$restart: $issues", ok)
        }

        // Verify source order (source_seq 1..5), mapped pass/stop relationships, eligibility, unchanged raw payloads, and +3 uT B3 delta!
        val importedVisits = dstStore.listVisits().sortedBy { dstStore.getVisitContext(it.visitId)?.sourceSeq ?: Long.MAX_VALUE }
        assertEquals(5, importedVisits.size)
        val sourceSeqs = importedVisits.map { dstStore.getVisitContext(it.visitId)?.sourceSeq }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), sourceSeqs)

        val dstRoom = dstStore.listRooms().single()
        val dstPass = dstPassStore.listPasses(dstRoom.roomId).single()
        val dstStops = dstPassStore.listStops(dstPass.passId)
        assertEquals(5, dstStops.size)
        assertEquals(listOf("reference_start", "point", "reference_mid", "point", "reference_end"), dstStops.map { it.role })
        assertEquals(importedVisits.map { it.visitId }, dstStops.map { it.selectedVisitId })

        for (i in importedVisits.indices) {
            val v = importedVisits[i]
            val decisions = dstStore.listChannelDecisionsForVisit(v.visitId)
            assertTrue("Eligibility decisions preserved for visit $i", decisions.isNotEmpty())
            val (st, loaded) = dstStore.loadRawForReplay(v.visitId)
            assertEquals(RawChunkStatus.AVAILABLE, st)
            assertEquals("Raw bytes unchanged vs source for visit $i", sourcePayloadHashes[i], loaded!!.meta.payloadSha256)

            val replay = dstExchange.replayImportedVisit(v.visitId, analyzer)
            assertTrue("Destination replay failed for visit $i: ${replay.error}", replay.ok)
            assertEquals(2000, replay.replayedEventCount)
            assertTrue("Replay diff too large: ${replay.totalDiffUt}", abs(replay.totalDiffUt ?: 99.0) < 1e-6)
        }

        // Verify B3 candidate (44 uT) vs B3 baseline (41 uT) with 3 imported B2 controls (40 uT) produces +3.0 uT delta!
        val comps = dstPassStore.loadComparableReadingsForRoom(dstRoom.roomId)
        val b3Readings = comps.filter { dstStore.listPoints(dstRoom.roomId, 1).first { p -> p.pointId == it.pointId }.label == "B3" }
            .sortedBy { it.stopOrdinal }
        val b2Refs = comps.filter { it.isReference }
        assertEquals(2, b3Readings.size)
        assertEquals(3, b2Refs.size)
        val outcome = ComparisonEngine.compare(
            current = b3Readings[1],
            candidates = comps,
            referenceVisits = b2Refs,
            referenceStabilityBand = 0.5,
            request = ComparisonRequest(
                currentReadingId = b3Readings[1].readingId,
                referenceScope = ReferenceScope.RETROSPECTIVE_COMPLETE_PASS,
                allowDescriptiveUnvalidated = true
            )
        )
        assertTrue("B3 comparison must match descriptively within imported lineage (${outcome.mismatchReasons})", outcome.matched)
        assertTrue("Imported unverified lineage must stay descriptiveOnly with index withheld", outcome.descriptiveOnly && outcome.changeIndex == null)
        assertEquals("B2 controls must confirm stable reference", true, outcome.reference.stable)
        assertEquals("Expected +3.0 uT B3 delta after 2 restarts", 3.0, outcome.rawDelta!!, 0.05)

        // Advance clock by 25 hours and verify expiry deletes retained raw files while keeping summaries!
        fakeNowMs += 25L * 60L * 60L * 1000L
        val expReport = dstStore.reconcileOnStartup()
        assertEquals(5, expReport.expiredMarked)
        assertEquals(5, dstStore.listVisits().size)
        for (v in importedVisits) {
            assertEquals(RawChunkStatus.EXPIRED, dstStore.loadRawForReplay(v.visitId).first)
        }
        dstDb.close()
    }

    @Test
    fun w02W03PopulatedV2ToV3UpgradeInventoryDiskExhaustionAndPersistenceBoundaryRetry() {
        // 1. Seed populated v2 database with known rows, true zero 0.0 uT, relationships, diary, and retained .flch file!
        val v2 = FieldLabDatabase(ctx, migDbName, version = 2)
        val migChunks = RawChunkStore(migChunkDir)
        val rawPayload = ByteBuffer.allocate(24 * 10).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until 10) putLong(i * 5_000_000L).putFloat(0.0f).putFloat(0.0f).putFloat(0.0f).putInt(3)
        }.array()
        val seededChunk = migChunks.stageWriteAndRename("ch_v2_seed", "magnetic_calibrated", "uT", "ELAPSED_REALTIME_NS", 0L, 10, 24, rawPayload)
        val chunkFileOnDisk = File(migChunkDir, seededChunk.filename)
        val preUpgradeFileSha = RawChunkStore.sha256Hex(chunkFileOnDisk.readBytes())

        val w = v2.writableDatabase
        w.execSQL("INSERT INTO rooms VALUES('rm_v2_1','AlphaLab',1,'table-height',1,1000)")
        w.execSQL("INSERT INTO rooms VALUES('rm_v2_2','BetaLab',0,'table-height',1,1001)")
        w.execSQL("INSERT INTO geometry_revisions VALUES('rm_v2_1',1,'init',1000)")
        w.execSQL("INSERT INTO geometry_revisions VALUES('rm_v2_2',1,'init',1001)")
        w.execSQL("INSERT INTO points VALUES('pt_v2_b2','rm_v2_1',1,'B2',1,1,0,1,'reference',NULL)")
        w.execSQL("INSERT INTO points VALUES('pt_v2_b3','rm_v2_1',1,'B3',1,2,0,1,'measured',NULL)")
        w.execSQL("INSERT INTO points VALUES('pt_v2_l1','rm_v2_2',1,'Desk',NULL,NULL,0,1,'landmark',NULL)")
        w.execSQL("INSERT INTO device_profiles VALUES('dp_v2','OnePlus-CPH2613',35,'Android','{}',1)")
        w.execSQL("INSERT INTO sessions VALUES('s_v2_1','rm_v2_1',1,'dp_v2','0.2.0-local-rc',1,'fieldlab-core-2','magnetic_calibrated',0,10000,'ELAPSED_REALTIME_NS','flat','{}','single',1000)")
        w.execSQL("INSERT INTO sessions VALUES('s_v2_2','rm_v2_2',1,'dp_v2','0.2.0-local-rc',1,'fieldlab-core-2','magnetic_calibrated',10000,20000,'ELAPSED_REALTIME_NS','flat','{}','single',1001)")
        w.execSQL("INSERT INTO visits VALUES('v_v2_zero','s_v2_1','rm_v2_1',1,'pt_v2_b3',1,'point',0,10000,'ELAPSED_REALTIME_NS','accepted',NULL,'${seededChunk.payloadSha256}','raw_opt_in_24h',${fakeNowMs + 86_400_000L},1000)")
        w.execSQL("INSERT INTO visits VALUES('v_v2_ref','s_v2_1','rm_v2_1',1,'pt_v2_b2',1,'reference_start',0,10000,'ELAPSED_REALTIME_NS','accepted',NULL,'hash_ref','summary_only',NULL,1000)")
        w.execSQL("INSERT INTO visits VALUES('v_v2_lm','s_v2_2','rm_v2_2',1,'pt_v2_l1',1,'point',10000,20000,'ELAPSED_REALTIME_NS','accepted',NULL,'hash_lm','summary_only',NULL,1001)")
        w.execSQL("INSERT INTO streams VALUES('st_v2_zero','v_v2_zero','magnetic_calibrated','uT','ELAPSED_REALTIME_NS','int64_ns,f32_xyz,i32_acc',10,0,'{}','${seededChunk.filename}',${seededChunk.totalFileBytes},'${seededChunk.payloadSha256}','available')")
        w.execSQL("INSERT INTO readings VALUES('rd_v2_zero','v_v2_zero','st_v2_zero','magnetic_total_median','uT',0.0,'derived','derived_summary',0,0.0,0.0,0.0,10,10000,NULL,'fieldlab-core-2')")
        w.execSQL("INSERT INTO readings VALUES('rd_v2_unavail','v_v2_zero','st_v2_zero','magnetic_50hz_fit','uT_rms',NULL,'unavailable','derived_summary',0,NULL,NULL,NULL,10,10000,'low_rate','fieldlab-core-2')")
        w.execSQL("INSERT INTO readings VALUES('rd_v2_ref','v_v2_ref',NULL,'magnetic_total_median','uT',40.0,'derived','derived_summary',0,39.9,40.1,0.05,10,10000,NULL,'fieldlab-core-2')")
        w.execSQL("INSERT INTO comparisons VALUES('cmp_v2_1','rd_v2_zero','[\"rd_v2_ref\"]','[]',-40.0,NULL,NULL,'scale-1','uT',0,1000)")
        w.execSQL("INSERT INTO diary_entries VALUES('dy_v2_1','AlphaLab','B3',4,'study','none',1,'v2 note',1,1000)")

        fun countTable(db: android.database.sqlite.SQLiteDatabase, table: String): Int =
            db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c -> c.moveToFirst(); c.getInt(0) }

        val preCounts = mapOf(
            "rooms" to countTable(w, "rooms"),
            "points" to countTable(w, "points"),
            "sessions" to countTable(w, "sessions"),
            "visits" to countTable(w, "visits"),
            "streams" to countTable(w, "streams"),
            "readings" to countTable(w, "readings"),
            "comparisons" to countTable(w, "comparisons"),
            "diary_entries" to countTable(w, "diary_entries")
        )
        assertEquals(mapOf("rooms" to 2, "points" to 3, "sessions" to 2, "visits" to 3, "streams" to 1, "readings" to 3, "comparisons" to 1, "diary_entries" to 1), preCounts)
        v2.close()

        // 2. Upgrade populated v2 -> v3 and verify EXACT inventory, joins, file SHA-256, and true-zero preservation!
        val v3 = FieldLabDatabase(ctx, migDbName, version = FieldLabDatabase.CURRENT_VERSION)
        val (migOk, migIssues) = v3.verifyIntegrity()
        assertTrue("v2->v3 integrity issues: $migIssues", migOk)
        val r3 = v3.readableDatabase
        for ((tbl, expected) in preCounts) {
            assertEquals("Post-upgrade count mismatch for $tbl", expected, countTable(r3, tbl))
        }
        // Verify true zero 0.0 uT exact value & unit!
        r3.rawQuery("SELECT value, field_state, unit FROM readings WHERE reading_id='rd_v2_zero'", null).use { c ->
            assertTrue(c.moveToFirst())
            assertFalse("True zero must not become NULL", c.isNull(0))
            assertEquals(0.0, c.getDouble(0), 0.0)
            assertEquals("derived", c.getString(1))
            assertEquals("uT", c.getString(2))
        }
        // Verify relationship joins preserved across upgrade.
        r3.rawQuery(
            "SELECT v.visit_id, r.alias, p.label, s.chunk_sha256 FROM visits v JOIN rooms r ON v.room_id=r.room_id JOIN points p ON v.point_id=p.point_id JOIN streams s ON s.visit_id=v.visit_id WHERE v.visit_id='v_v2_zero'",
            null
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("AlphaLab", c.getString(1))
            assertEquals("B3", c.getString(2))
            assertEquals(seededChunk.payloadSha256, c.getString(3))
        }
        // Verify retained .flch chunk file on disk has IDENTICAL SHA-256!
        assertEquals(preUpgradeFileSha, RawChunkStore.sha256Hex(chunkFileOnDisk.readBytes()))

        // 3. Persistence boundary faults & disk exhaustion on disposable storage + idempotent retry after reopen!
        val store3 = VisitStore(v3, migChunks) { fakeNowMs }
        val passStore3 = PassStore(store3) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)
        val prof = DeviceProfileSpec("dp_v2", 1, "lin_v2", "OnePlus-CPH2613", 35, "Android", "fp_v2", "{}", true)
        val ptB3 = store3.listPoints("rm_v2_1", 1).first { it.label == "B3" }
        val singlePass = passStore3.createPass("rm_v2_1", 1, RouteKind.SINGLE, listOf(PlannedStop(1, ptB3.pointId, "B3", "point")))

        // Simulate disk exhaustion / unwritable chunk directory by pointing RawChunkStore at an existing regular file (blocks directory creation/writes cleanly like ENOSPC/EIO).
        val blockedDirAsFile = File(ctx.filesDir, "review_disk_full_blocker").apply {
            deleteRecursively()
            writeText("not_a_directory")
        }
        try {
            val fullStore = VisitStore(v3, RawChunkStore(blockedDirAsFile)) { fakeNowMs }
            val fvFull = makeQuietFrozen("rm_v2_1", ptB3.pointId, "disk_full_att", 41.0, singlePass.pass.passId, singlePass.stops.first().stopId, "point", singlePass.pass.revision)
            val arFull = analyzer.run(fvFull)
            val bFull = EligibilityPolicy.evaluate(fvFull.request, arFull, MagneticQuality.screenMotion(fvFull.imuSamples, fvFull.recordStartNs, fvFull.recordEndNs, MotionPolicy(validatedOnDevice = true)), StreamQualityFacts.fromFrozen(fvFull), true)
            val resFull = fullStore.commitReviewedVisit(fvFull, bFull, prof, "0.3.0-local-rc")
            assertTrue("Disk exhaustion / unwritable storage must return SaveResult.Failed", resFull is SaveResult.Failed)
            assertEquals("Prior 3 visits must stay intact after disk failure", 3, store3.listVisits().size)
        } finally {
            blockedDirAsFile.delete()
        }

        // Test every persistence boundary fault followed by reconcileOnStartup + idempotent retry!
        for (fault in listOf(
            VisitStore.CommitFault.BEFORE_CHUNK_RENAME,
            VisitStore.CommitFault.AFTER_RENAME_BEFORE_DB_COMMIT,
            VisitStore.CommitFault.DURING_DB_TRANSACTION
        )) {
            val fvFault = makeQuietFrozen("rm_v2_1", ptB3.pointId, "fault_${fault.name}", 41.0, singlePass.pass.passId, singlePass.stops.first().stopId, "point", singlePass.pass.revision)
            val arFault = analyzer.run(fvFault)
            val bFault = EligibilityPolicy.evaluate(fvFault.request, arFault, MagneticQuality.screenMotion(fvFault.imuSamples, fvFault.recordStartNs, fvFault.recordEndNs, MotionPolicy(validatedOnDevice = true)), StreamQualityFacts.fromFrozen(fvFault), true)
            val resFault = store3.commitReviewedVisit(fvFault, bFault, prof, "0.3.0-local-rc", fault = fault)
            assertTrue("Expected failure for boundary fault $fault", resFault is SaveResult.Failed)
            store3.reconcileOnStartup()
            assertEquals("No partial visit after $fault", 3, store3.listVisits().size)
        }

        // Now retry idempotently with AFTER_DB_COMMIT_SIMULATED_RETRY -> commits ONCE and deduplicates!
        val fvOk = makeQuietFrozen("rm_v2_1", ptB3.pointId, "retry_ok_att", 41.0, singlePass.pass.passId, singlePass.stops.first().stopId, "point", singlePass.pass.revision)
        val arOk = analyzer.run(fvOk)
        val bOk = EligibilityPolicy.evaluate(fvOk.request, arOk, MagneticQuality.screenMotion(fvOk.imuSamples, fvOk.recordStartNs, fvOk.recordEndNs, MotionPolicy(validatedOnDevice = true)), StreamQualityFacts.fromFrozen(fvOk), true)
        val retryRes = store3.commitReviewedVisit(fvOk, bOk, prof, "0.3.0-local-rc", fault = VisitStore.CommitFault.AFTER_DB_COMMIT_SIMULATED_RETRY)
        assertTrue("Idempotent retry must succeed and deduplicate", retryRes is SaveResult.Committed && retryRes.deduplicated)
        assertEquals(4, store3.listVisits().size)

        // Verify zero orphan files and full DB integrity after reopening!
        v3.close()
        val v3Reopen = FieldLabDatabase(ctx, migDbName, version = FieldLabDatabase.CURRENT_VERSION)
        val (finalOk, finalIssues) = v3Reopen.verifyIntegrity()
        assertTrue("Final integrity issues: $finalIssues", finalOk)
        assertEquals(4, VisitStore(v3Reopen, migChunks) { fakeNowMs }.listVisits().size)
        v3Reopen.close()
    }
}
