package dev.fieldlab.probe

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.StreamDescriptor
import dev.fieldlab.probe.data.ComparisonRecord
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeCodec
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.ExportSelection
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.ImportResult
import dev.fieldlab.probe.data.RawChunkStatus
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.ReadingRecord
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class StorageAndExchangeInstrumentedTest {
    private lateinit var ctx: Context
    private lateinit var chunkDir: File
    private lateinit var importChunkDir: File
    private val dbName = "fieldlab_p03_test.db"
    private val importDbName = "fieldlab_p03_import.db"
    private val migDbName = "fieldlab_p03_mig.db"
    private var fakeNowMs = 1_760_000_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        ctx.deleteDatabase(importDbName)
        ctx.deleteDatabase(migDbName)
        chunkDir = File(ctx.filesDir, "test_chunks_p03").apply { deleteRecursively(); mkdirs() }
        importChunkDir = File(ctx.filesDir, "test_chunks_p03_imp").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
        ctx.deleteDatabase(importDbName)
        ctx.deleteDatabase(migDbName)
        chunkDir.deleteRecursively()
        importChunkDir.deleteRecursively()
    }

    private fun makeToneVisit(roomId: String, geomRev: Int, pointId: String, attemptId: String, retention: RetentionChoice): FrozenVisit {
        val fs = 200
        val count = fs * 10
        val bytes = ByteBuffer.allocate(count * 24).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until count) {
                val t = i.toDouble() / fs.toDouble()
                val ns = (t * 1e9).roundToLong()
                val a = 2.0 * PI * 50.0 * t
                putLong(ns)
                    .putFloat((33.0 + cos(a)).toFloat())
                    .putFloat((12.0 + sin(a)).toFloat())
                    .putFloat((5.0 + t * 0.002).toFloat())
                    .putInt(3)
            }
        }.array()
        val req = CaptureRequest(
            attemptId = attemptId,
            sessionId = "sess_${roomId}_$geomRev",
            roomId = roomId,
            geometryRevision = geomRev,
            pointId = pointId,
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
            receiptLatenciesNs = LongArray(0),
            imuSamples = emptyList(),
            imuOverflowed = false,
            droppedImuCount = 0,
            sampleBytes = bytes
        )
    }

    @Test
    fun schemaConstraintsTriggersMigrationAndGeometryRevisions() {
        // 1. Create a v1 database, populate one room/point/visit/reading, then upgrade to v2!
        val v1Db = FieldLabDatabase(ctx, migDbName, version = 1)
        val w1 = v1Db.writableDatabase
        w1.execSQL("INSERT INTO rooms VALUES('r1','Kitchen',1,'table',1,100)")
        w1.execSQL("INSERT INTO geometry_revisions VALUES('r1',1,'init',100)")
        w1.execSQL("INSERT INTO points VALUES('p1','r1',1,'B3',1,2,0,1,'measured',NULL)")
        w1.execSQL("INSERT INTO device_profiles VALUES('dp1','ce4',37,'Android','{}',1)")
        w1.execSQL("INSERT INTO sessions VALUES('s1','r1',1,'dp1','0.1',1,'core-1','mag',0,10,'ELAPSED_REALTIME_NS','flat','{}','single',100)")
        w1.execSQL("INSERT INTO visits VALUES('v1','s1','r1',1,'p1',1,'point',0,10,'ELAPSED_REALTIME_NS','accepted',NULL,'abc','summary_only',NULL,100)")
        w1.execSQL("INSERT INTO readings VALUES('rd1','v1',NULL,'magnetic_total_median','uT',0.0,'derived','derived_summary',0,NULL,NULL,NULL,10,2000,NULL,'core-1')")
        v1Db.close()

        // Upgrade to v2 and confirm preservation + new tables.
        val v2Db = FieldLabDatabase(ctx, migDbName, version = FieldLabDatabase.CURRENT_VERSION)
        val r2 = v2Db.readableDatabase
        r2.rawQuery("SELECT reading_id, value, field_state, unit FROM readings WHERE visit_id='v1'", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("rd1", c.getString(0))
            assertEquals(0.0, c.getDouble(1), 0.0) // real zero preserved across migration!
            assertEquals("derived", c.getString(2))
            assertEquals("uT", c.getString(3))
        }
        r2.rawQuery("SELECT meta_value FROM schema_meta WHERE meta_key='bin_version'", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("coarse-1s-v1", c.getString(0))
        }
        // Downgrade refused!
        try {
            v2Db.onDowngrade(v2Db.writableDatabase, 2, 1)
            fail("Expected downgrade refusal")
        } catch (_: IllegalStateException) {}
        v2Db.close()

        // 2. Constraints check on fresh v2 database.
        val db = FieldLabDatabase(ctx, dbName)
        val store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        val rA = store.createRoom("RoomA", isGrid = true)
        val rB = store.createRoom("RoomB", isGrid = true)
        val pA = store.upsertPoint(rA.roomId, 1, "B3", 1, 2)
        val pB = store.upsertPoint(rB.roomId, 1, "B3", 1, 2)

        // Rename keeps opaque ID.
        store.renameRoomAlias(rA.roomId, "LivingArea")
        assertEquals(rA.roomId, store.listRooms().first { it.alias == "LivingArea" }.roomId)

        // New geometry revision preserves old point history.
        val rev2 = store.createGeometryRevision(rA.roomId, "moved marker")
        assertEquals(2, rev2)
        val pA2 = store.upsertPoint(rA.roomId, 2, "B3", 2, 2)
        assertTrue(pA.pointId != pA2.pointId)

        // Cross-room point trigger rejects mismatched visit!
        store.ensureDeviceProfile("dp1", "test", 37, "Android", "{}", true)
        val wd = db.writableDatabase
        wd.insertOrThrow("sessions", null, ContentValues().apply {
            put("session_id", "sx"); put("room_id", rA.roomId); put("geometry_rev", 1); put("profile_id", "dp1")
            put("build_version", "0.2"); put("settings_rev", 1); put("algorithm_rev", "core-2"); put("mode", "mag")
            put("start_ns", 0); put("end_ns", 10); put("clock_domain", "ELAPSED_REALTIME_NS"); put("orientation", "flat")
            put("conditions_json", "{}"); put("pass_direction", "single"); put("created_wall_ms", fakeNowMs)
        })
        try {
            wd.insertOrThrow("visits", null, ContentValues().apply {
                put("visit_id", "vx"); put("session_id", "sx"); put("room_id", rA.roomId); put("geometry_rev", 1)
                put("point_id", pB.pointId); put("attempt_num", 1); put("role", "point"); put("start_ns", 0); put("end_ns", 10)
                put("clock_domain", "ELAPSED_REALTIME_NS"); put("decision", "accepted"); put("content_hash", "h")
                put("retention_policy", "summary_only"); put("created_wall_ms", fakeNowMs)
            })
            fail("Expected cross-room trigger rejection")
        } catch (_: SQLiteConstraintException) {}

        // Unavailable reading with non-null value rejected by CHECK!
        val fv = makeToneVisit(rA.roomId, 1, pA.pointId, "a1", RetentionChoice.SUMMARY_ONLY)
        val ar = NativeAnalyzer(NativeBridge).run(fv)
        assertTrue(store.commitVisit(fv, ar, "v_chk", "dp1", "0.2", "point", "accepted") is SaveResult.Committed)
        try {
            store.addRecalculatedReading(
                ReadingRecord("rd_bad", "v_chk", null, "magnetic_50hz_fit", "uT_rms", 1.2, FieldState.UNAVAILABLE, OriginKind.DERIVED_SUMMARY, 0, null, null, null, 0, 0, "slow", "rev-2")
            )
            fail("Expected CHECK failure for non-null unavailable reading")
        } catch (_: SQLiteConstraintException) {}

        // Estimate with empty support list rejected by CHECK!
        try {
            store.saveEstimate("est_bad", rA.roomId, 1, pA.pointId, "magnetic_total_median", "uT", 1, emptyList(), "kriging", "{}", 10.0, 0.5, null)
            fail("Expected CHECK failure for estimate without support")
        } catch (_: SQLiteConstraintException) {}

        // Recalculation preserves original reading under distinct processing_rev!
        store.addRecalculatedReading(
            ReadingRecord("rd_recalc", "v_chk", null, "magnetic_total_median", "uT", 99.0, FieldState.DERIVED, OriginKind.DERIVED_SUMMARY, 0, null, null, null, 0, 2000, null, "rev-recalc-2")
        )
        assertEquals(2, store.listReadingsForVisit("v_chk").count { it.quantity == "magnetic_total_median" })
        db.close()
    }

    @Test
    fun faultInjectionExpiryDeletionAndExchangeReplayRoundTrip() {
        val db = FieldLabDatabase(ctx, dbName)
        val chunks = RawChunkStore(chunkDir)
        val store = VisitStore(db, chunks) { fakeNowMs }
        val diary = DiaryStore(db) { fakeNowMs }
        val exchange = ExchangeService(store, diary, db)

        val room = store.createRoom("SurveyRoom", isGrid = true)
        val grid = store.ensureDefault3x3Grid(room.roomId, 1)
        val b3 = grid.first { it.label == "B3" }
        val b2 = grid.first { it.label == "B2" }

        val fv = makeToneVisit(room.roomId, 1, b3.pointId, "att_raw", RetentionChoice.RAW_OPT_IN_24H)
        val analyzer = NativeAnalyzer(NativeBridge)
        val ar = analyzer.run(fv)

        // Fault 1: Before rename -> no partial visit, orphan staging file cleaned on reconcile.
        assertTrue(store.commitVisit(fv, ar, "v_f1", "ce4", "0.2", "point", "accepted", fault = VisitStore.CommitFault.BEFORE_CHUNK_RENAME) is SaveResult.Failed)
        assertEquals(0, store.listVisits().size)
        assertTrue(store.reconcileOnStartup().orphansRemoved >= 1)

        // Fault 2: After rename before DB commit -> no partial visit, orphan chunk reclaimed.
        assertTrue(store.commitVisit(fv, ar, "v_f2", "ce4", "0.2", "point", "accepted", fault = VisitStore.CommitFault.AFTER_RENAME_BEFORE_DB_COMMIT) is SaveResult.Failed)
        assertEquals(0, store.listVisits().size)
        assertEquals(1, store.reconcileOnStartup().orphansRemoved)

        // Fault 3: Simulated retry after commit -> exactly one visit (deduplicated!).
        val res = store.commitVisit(fv, ar, "v_good", "ce4", "0.2", "point", "accepted", fault = VisitStore.CommitFault.AFTER_DB_COMMIT_SIMULATED_RETRY)
        assertTrue(res is SaveResult.Committed && res.deduplicated)
        assertEquals(1, store.listVisits().size)

        // Add separate diary entry (kept out of default export!).
        diary.addEntry(3, "reading", "none", true, "private note", true, "SurveyRoom", "B3")

        // Export with raw CSV (no diary, de-identified).
        val rawOut = ByteArrayOutputStream()
        val exp = exchange.exportToStream(ExportSelection(setOf("v_good"), includeRawCsv = true, includeDiary = false, deIdentify = true), rawOut)
        assertTrue(exp.entryNames.contains("raw/v1.csv"))
        assertFalse(exp.entryNames.contains("diary.json"))
        val zipBytes = rawOut.toByteArray()

        // Import into isolated DB and replay raw CSV through real NativeBridge!
        val impDb = FieldLabDatabase(ctx, importDbName)
        val impStore = VisitStore(impDb, RawChunkStore(importChunkDir)) { fakeNowMs }
        val impDiary = DiaryStore(impDb) { fakeNowMs }
        val impSvc = ExchangeService(impStore, impDiary, impDb)

        val impRes = impSvc.importFromStream(ByteArrayInputStream(zipBytes))
        assertTrue(impRes is ImportResult.Imported && impRes.visitsImported == 1 && impRes.rawFilesImported == 1 && impRes.diaryImported == 0)
        // Duplicate import detected!
        assertTrue(impSvc.importFromStream(ByteArrayInputStream(zipBytes)) is ImportResult.Duplicate)

        // Verify imported CSV replays identically via NativeBridge.
        val (parsedPkg, pErr) = ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes))
        assertNull(pErr)
        val (rc, replayBytes) = ExchangeCodec.parseAndValidateRawCsv(parsedPkg!!.rawCsvByEntry["raw/v1.csv"]!!)
        val buf = ByteBuffer.allocateDirect(replayBytes.size).order(ByteOrder.nativeOrder()).apply { put(replayBytes); flip() }
        val replayed = analyzer.analyseBufferV2(buf, rc)
        assertEquals(ar.totalMedianUt!!, replayed.totalMedianUt!!, 1e-12)
        assertEquals(ar.fit50HzUt!!, replayed.fit50HzUt!!, 1e-12)

        // Summary-only export includes explicit omission note.
        val sumOut = ByteArrayOutputStream()
        val sumExp = exchange.exportToStream(ExportSelection(setOf("v_good"), includeRawCsv = false, includeDiary = false), sumOut)
        assertNotNull(sumExp.omittedDependenciesNote)
        assertFalse(sumExp.entryNames.any { it.startsWith("raw/") })
        impDb.close()

        // Dependent comparison & estimate invalidated on visit deletion; interrupted delete cleans up on restart.
        val fv2 = makeToneVisit(room.roomId, 1, b2.pointId, "att_other", RetentionChoice.SUMMARY_ONLY)
        val ar2 = analyzer.run(fv2)
        assertTrue(store.commitVisit(fv2, ar2, "v_other", "ce4", "0.2", "reference_start", "accepted") is SaveResult.Committed)
        val rdId = store.listReadingsForVisit("v_good").first().readingId
        val rdOther = store.listReadingsForVisit("v_other").first().readingId
        // cmp_self belongs to v_good (cascade-deleted); cmp_dep belongs to surviving v_other using v_good as baseline (invalidated=1).
        store.saveComparison(ComparisonRecord("cmp_self", rdId, listOf(rdId), emptyList(), 0.0, null, null, "s1", "uT", false, fakeNowMs))
        store.saveComparison(ComparisonRecord("cmp_dep", rdOther, listOf(rdId), emptyList(), 0.0, null, null, "s1", "uT", false, fakeNowMs))
        store.saveEstimate("est1", room.roomId, 1, b2.pointId, "magnetic_total_median", "uT", 1, listOf(b3.pointId), "kriging", "{}", 35.0, 0.5, null)

        // Raw expiry (advance clock +25h) preserves summary, deletes file.
        fakeNowMs += 25L * 60L * 60L * 1000L
        assertEquals(RawChunkStatus.EXPIRED, store.loadRawForReplay("v_good").first)
        assertTrue(store.listReadingsForVisit("v_good").isNotEmpty())
        assertEquals(0, chunks.listOwnedFiles().size)

        // Erase v_good: cmp_self cascades away, cmp_dep (on v_other) & est1 become invalidated=1.
        assertTrue(store.eraseVisit("v_good", fault = VisitStore.CommitFault.INTERRUPTED_DELETE_AFTER_QUEUE))
        val remainingComps = store.listComparisons(includeInvalidated = true)
        assertFalse(remainingComps.any { it.comparisonId == "cmp_self" })
        assertTrue(remainingComps.first { it.comparisonId == "cmp_dep" }.invalidated)
        db.readableDatabase.rawQuery("SELECT invalidated FROM estimates WHERE estimate_id='est1'", null).use { c ->
            assertTrue(c.moveToFirst() && c.getInt(0) == 1)
        }
        assertEquals(1, store.listVisits().size) // v_other survives!
        // Diary unaffected by room deletion.
        store.eraseRoom(room.roomId)
        assertEquals(0, store.listVisits().size)
        assertEquals(1, diary.listEntries().size)
        store.eraseAll(diary)
        assertEquals(0, diary.listEntries().size)
        db.close()
    }
}
