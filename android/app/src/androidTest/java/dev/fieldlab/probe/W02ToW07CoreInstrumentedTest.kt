package dev.fieldlab.probe

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.ImuSampleEvent
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.StreamDescriptor
import dev.fieldlab.probe.data.DeviceProfileSpec
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeCodec
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.ExportSelection
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.ImportOptions
import dev.fieldlab.probe.data.ImportResult
import dev.fieldlab.probe.data.PassStore
import dev.fieldlab.probe.data.RawChunkStatus
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.ReadingRecord
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.ComparisonEngine
import dev.fieldlab.probe.evidence.ComparisonRequest
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.QualificationLevel
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.StreamQualityFacts
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.survey.PassReducer
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.survey.StopState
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

/**
 * End-to-end SQLite v3, PassStore, EligibilityPolicy, ComparisonEngine, and Exchange v2
 * instrumented regression suite covering F03, F04, F05, F06, F07, F08, F09, F10, F15, F16.
 */
@RunWith(AndroidJUnit4::class)
class W02ToW07CoreInstrumentedTest {
    private lateinit var ctx: Context
    private lateinit var srcChunkDir: File
    private lateinit var dstChunkDir: File
    private val srcDbName = "fieldlab_w02_src.db"
    private val dstDbName = "fieldlab_w02_dst.db"
    private val migDbName = "fieldlab_w02_mig.db"
    private var fakeNowMs = 1_765_000_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        listOf(srcDbName, dstDbName, migDbName).forEach { ctx.deleteDatabase(it) }
        srcChunkDir = File(ctx.filesDir, "test_chunks_w02_src").apply { deleteRecursively(); mkdirs() }
        dstChunkDir = File(ctx.filesDir, "test_chunks_w02_dst").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        listOf(srcDbName, dstDbName, migDbName).forEach { ctx.deleteDatabase(it) }
        srcChunkDir.deleteRecursively()
        dstChunkDir.deleteRecursively()
    }

    private fun quietImu(startNs: Long, seconds: Int = 10): List<ImuSampleEvent> {
        val out = mutableListOf<ImuSampleEvent>()
        val n = seconds * 50
        for (i in 0 until n) {
            val t = startNs + i * 20_000_000L
            out.add(ImuSampleEvent("accel", t, t + 1_000L, 0f, 0f, 9.81f, 3))
            out.add(ImuSampleEvent("gyro", t, t + 1_000L, 0.001f, 0f, 0f, 3))
        }
        return out
    }

    private fun makeVisit(
        roomId: String,
        pointId: String,
        attemptId: String,
        baseUt: Double = 35.0,
        pose: PoseSpec = PoseSpec(),
        retention: RetentionChoice = RetentionChoice.SUMMARY_ONLY,
        passId: String? = null,
        stopId: String? = null,
        passRole: String = "point",
        passDir: String = "single",
        expectedPassRev: Int? = null,
        withImu: Boolean = true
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
        val req = CaptureRequest(
            attemptId = attemptId,
            sessionId = "sess_ignored_by_unique_allocator",
            roomId = roomId,
            geometryRevision = 1,
            pointId = pointId,
            pose = pose,
            recordNs = 10_000_000_000L,
            retention = retention,
            passId = passId,
            stopId = stopId,
            passRole = passRole,
            passDirection = passDir,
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
            imuSamples = if (withImu) quietImu(1000L) else emptyList(),
            imuOverflowed = false,
            droppedImuCount = 0,
            sampleBytes = bytes
        )
    }

    private fun testProfile(id: String = "ce4_unit_a", lineage: String = "lin_ce4_a", verified: Boolean = true) =
        DeviceProfileSpec(id, 1, lineage, "OnePlus-CPH2613", 35, "Android", "fp_$id", "{}", verified)

    @Test
    fun f15MigrationV1ToV2ToV3FaultRollbackIntegrityAndDowngradeRefusal() {
        // Populate a realistic v1 DB with genuine 0.0, unavailable fit, and diary entry.
        val v1 = FieldLabDatabase(ctx, migDbName, version = 1)
        val w = v1.writableDatabase
        w.execSQL("INSERT INTO rooms VALUES('r1','Lab',1,'table',1,100)")
        w.execSQL("INSERT INTO geometry_revisions VALUES('r1',1,'init',100)")
        w.execSQL("INSERT INTO points VALUES('p1','r1',1,'B3',1,2,0,1,'measured',NULL)")
        w.execSQL("INSERT INTO device_profiles VALUES('dp1','legacy-phone',34,'Android','{}',1)")
        w.execSQL("INSERT INTO sessions VALUES('s1','r1',1,'dp1','0.1',1,'core-1','mag',0,10,'ELAPSED_REALTIME_NS','flat','{}','single',100)")
        w.execSQL("INSERT INTO visits VALUES('v1','s1','r1',1,'p1',1,'point',0,10,'ELAPSED_REALTIME_NS','accepted',NULL,'abc','summary_only',NULL,100)")
        w.execSQL("INSERT INTO readings VALUES('rd1','v1',NULL,'magnetic_total_median','uT',0.0,'derived','derived_summary',0,NULL,NULL,NULL,10,2000,NULL,'core-1')")
        w.execSQL("INSERT INTO readings VALUES('rd2','v1',NULL,'magnetic_50hz_fit','uT_rms',NULL,'unavailable','derived_summary',0,NULL,NULL,NULL,10,2000,'slow','core-1')")
        w.execSQL("INSERT INTO diary_entries VALUES('dy1','Lab','B3',4,'work','none',1,'private',1,100)")
        v1.close()

        // Inject failures at all 3 v2->v3 boundaries: each must roll back cleanly leaving v1 intact!
        for (fault in listOf(
            FieldLabDatabase.MigrationFault.AFTER_SCHEMA,
            FieldLabDatabase.MigrationFault.DURING_BACKFILL,
            FieldLabDatabase.MigrationFault.BEFORE_SUCCESS
        )) {
            val failing = FieldLabDatabase(ctx, migDbName, version = 3, migrationFault = fault)
            try {
                failing.writableDatabase
                fail("Expected migration fault $fault to throw")
            } catch (_: IllegalStateException) {
            } finally {
                failing.close()
            }
            // Reopen at v1 and confirm original rows intact.
            val checkV1 = FieldLabDatabase(ctx, migDbName, version = 1)
            checkV1.readableDatabase.rawQuery("SELECT value FROM readings WHERE reading_id='rd1'", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0.0, c.getDouble(0), 0.0)
            }
            checkV1.close()
        }

        // Now upgrade cleanly v1 -> v3 and verify preservation + legacy_ambiguous + integrity!
        val v3 = FieldLabDatabase(ctx, migDbName, version = FieldLabDatabase.CURRENT_VERSION)
        val (ok, issues) = v3.verifyIntegrity()
        assertTrue("Integrity issues: $issues", ok)
        val r = v3.readableDatabase
        r.rawQuery("SELECT value, unit FROM readings WHERE reading_id='rd1'", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0.0, c.getDouble(0), 0.0)
            assertEquals("uT", c.getString(1))
        }
        r.rawQuery("SELECT context_known, legacy_ambiguous, source_seq FROM visit_context WHERE visit_id='v1'", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
            assertEquals(1, c.getInt(1))
            assertTrue(c.isNull(2))
        }
        r.rawQuery("SELECT willing_answered, consent_confirmed FROM diary_meta WHERE diary_id='dy1'", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
            assertEquals(0, c.getInt(1))
        }
        try {
            v3.onDowngrade(v3.writableDatabase, 3, 2)
            fail("Expected downgrade refusal")
        } catch (_: IllegalStateException) {}
        v3.close()
    }

    @Test
    fun f04F05F06F08PoseMismatchBlockedFirstStopTwoPassesAndAbaPersistAcrossReopen() {
        val analyzer = NativeAnalyzer(NativeBridge)
        val valPolicy = MotionPolicy(validatedOnDevice = true)
        val prof = testProfile()

        var db = FieldLabDatabase(ctx, srcDbName)
        var store = VisitStore(db, RawChunkStore(srcChunkDir)) { fakeNowMs }
        var passStore = PassStore(store) { fakeNowMs }

        val room = store.createRoom("Study", isGrid = true)
        val grid = store.ensureDefault3x3Grid(room.roomId, 1)
        val b3 = grid.first { it.label == "B3" }
        val b2 = grid.first { it.label == "B2" }
        val a1 = grid.first { it.label == "A1" }

        // F05: Block first stop in an empty room -> NO FK failure, NO partial edit to points.accessible, reference role preserved!
        val passBlocked = passStore.createPass(room.roomId, 1, RouteKind.FORWARD, PassReducer.plan3x3(grid, reverse = false))
        val firstStop = passBlocked.stops.first()
        val blockedVisitId = store.recordInaccessiblePointVisit(
            sessionId = "ignored",
            roomId = room.roomId,
            geometryRev = 1,
            pointId = firstStop.pointId,
            reason = "furniture_blocks_b2",
            nowNs = 5_000L,
            passId = passBlocked.pass.passId,
            stopId = firstStop.stopId,
            expectedPassRevision = passBlocked.pass.revision
        )
        assertNotNull(blockedVisitId)
        assertTrue(store.listPoints(room.roomId, 1).first { it.pointId == b2.pointId }.accessible)
        assertEquals("reference", store.listPoints(room.roomId, 1).first { it.pointId == b2.pointId }.role)
        assertEquals(StopState.BLOCKED, passStore.listStops(passBlocked.pass.passId).first().state)

        // F04: Two B3 visits in same room, flat then upright -> both poses survive reopen and match is rejected!
        val flatFv = makeVisit(room.roomId, b3.pointId, "f04_flat", 41.0, PoseSpec(orientationLabel = "flat", handsetMarker = "usb", heightCm = 75))
        val flatAr = analyzer.run(flatFv)
        val flatBundle = EligibilityPolicy.evaluate(flatFv.request, flatAr, MagneticQuality.screenMotion(flatFv.imuSamples, flatFv.recordStartNs, flatFv.recordEndNs, valPolicy), StreamQualityFacts.fromFrozen(flatFv), true)
        assertTrue(store.commitReviewedVisit(flatFv, flatBundle, prof, "0.3-local") is SaveResult.Committed)

        val upFv = makeVisit(room.roomId, b3.pointId, "f04_upright", 44.0, PoseSpec(orientationLabel = "upright", handsetMarker = "usb", heightCm = 75))
        val upAr = analyzer.run(upFv)
        val upBundle = EligibilityPolicy.evaluate(upFv.request, upAr, MagneticQuality.screenMotion(upFv.imuSamples, upFv.recordStartNs, upFv.recordEndNs, valPolicy), StreamQualityFacts.fromFrozen(upFv), true)
        assertTrue(store.commitReviewedVisit(upFv, upBundle, prof, "0.3-local") is SaveResult.Committed)

        // Close & reopen DB to verify joined persisted context survives restart!
        db.close()
        db = FieldLabDatabase(ctx, srcDbName)
        store = VisitStore(db, RawChunkStore(srcChunkDir)) { fakeNowMs }
        passStore = PassStore(store) { fakeNowMs }

        val comps = passStore.loadComparableReadingsForRoom(room.roomId)
        val flatComp = comps.first { it.visitId == "vt_f04_flat" }
        val upComp = comps.first { it.visitId == "vt_f04_upright" }
        assertEquals("flat", flatComp.pose)
        assertEquals("upright", upComp.pose)
        val cmpRes = ComparisonEngine.compare(upComp, listOf(flatComp))
        assertFalse(cmpRes.matched)
        assertTrue(cmpRes.mismatchReasons.contains("pose_mismatch"))

        // F06: Forward 11 + Reverse 11 independent passes preserve 22 selected acquisitions and 6 reference stops after restart.
        val fwdPass = passStore.createPass(room.roomId, 1, RouteKind.FORWARD, PassReducer.plan3x3(grid, reverse = false))
        val revPass = passStore.createPass(room.roomId, 1, RouteKind.REVERSE, PassReducer.plan3x3(grid, reverse = true))
        for ((pIdx, summary) in listOf(fwdPass, revPass).withIndex()) {
            var rev = summary.pass.revision
            for (st in summary.stops) {
                val fv = makeVisit(
                    room.roomId, st.pointId, "p${pIdx}_s${st.ordinal}", 40.0 + st.ordinal * 0.2,
                    passId = summary.pass.passId, stopId = st.stopId, passRole = st.role,
                    passDir = summary.pass.direction, expectedPassRev = rev
                )
                val ar = analyzer.run(fv)
                val b = EligibilityPolicy.evaluate(fv.request, ar, MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs, valPolicy), StreamQualityFacts.fromFrozen(fv), true)
                val sr = store.commitReviewedVisit(fv, b, prof, "0.3-local", role = st.role)
                assertTrue(sr is SaveResult.Committed)
                rev = (sr as SaveResult.Committed).passRevision!!
            }
        }

        // Reopen and verify both passes independently.
        db.close()
        db = FieldLabDatabase(ctx, srcDbName)
        store = VisitStore(db, RawChunkStore(srcChunkDir)) { fakeNowMs }
        passStore = PassStore(store) { fakeNowMs }
        val fwdProj = passStore.loadPassMapProjection(fwdPass.pass.passId)!!
        val revProj = passStore.loadPassMapProjection(revPass.pass.passId)!!
        assertTrue(fwdProj.summary.fullyQualifiedComplete)
        assertTrue(revProj.summary.fullyQualifiedComplete)
        assertEquals(11, fwdProj.summary.completedStops)
        assertEquals(11, revProj.summary.completedStops)
        assertEquals(3, fwdProj.referenceStops.size)
        assertEquals(3, revProj.referenceStops.size)
        assertTrue(fwdPass.pass.passId != revPass.pass.passId)

        // F08: Quick A-B-A persisted stops give B - first A and last A - first A separately.
        val abaPass = passStore.createPass(room.roomId, 1, RouteKind.QUICK_ABA, PassReducer.planQuickAba(a1, b3))
        var abaRev = abaPass.pass.revision
        val abaVals = listOf(40.0, 48.0, 42.0)
        abaPass.stops.forEachIndexed { idx, st ->
            val fv = makeVisit(
                room.roomId, st.pointId, "aba_$idx", abaVals[idx],
                passId = abaPass.pass.passId, stopId = st.stopId, passRole = st.role, expectedPassRev = abaRev
            )
            val ar = analyzer.run(fv)
            val b = EligibilityPolicy.evaluate(fv.request, ar, MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs, valPolicy), StreamQualityFacts.fromFrozen(fv), true)
            val sr = store.commitReviewedVisit(fv, b, prof, "0.3-local", role = st.role) as SaveResult.Committed
            abaRev = sr.passRevision!!
        }
        val abaComps = passStore.loadComparableReadingsForRoom(room.roomId).filter { it.passId == abaPass.pass.passId }.sortedBy { it.stopOrdinal }
        assertEquals(3, abaComps.size)
        val contrast = ComparisonEngine.computeAbaContrast(abaComps[0], abaComps[1], abaComps[2], "A1", "B3")!!
        assertEquals(8.0, contrast.bMinusFirstA, 0.05)
        assertEquals(2.0, contrast.lastAMinusFirstA, 0.05)

        val (ok, issues) = db.verifyIntegrity()
        assertTrue("Integrity issues: $issues", ok)
        db.close()
    }

    @Test
    fun f10AndF16ExchangeV2DestinationOnlyReplayAndZeroPrivateLeakage() {
        val analyzer = NativeAnalyzer(NativeBridge)
        val valPolicy = MotionPolicy(validatedOnDevice = true)
        val prof = testProfile()

        val srcDb = FieldLabDatabase(ctx, srcDbName)
        val srcStore = VisitStore(srcDb, RawChunkStore(srcChunkDir)) { fakeNowMs }
        val srcPassStore = PassStore(srcStore) { fakeNowMs }
        val srcDiary = DiaryStore(srcDb) { fakeNowMs }
        val srcExchange = ExchangeService(srcStore, srcDiary, srcDb, srcPassStore) { fakeNowMs }

        // F16 setup: 6 rooms, private notes in diary & room aliases, 30 visits; export ONLY 2 selected visits from Room 1!
        val rooms = (1..6).map { i ->
            val r = srcStore.createRoom("SECRET_ROOM_ALIAS_$i", isGrid = true)
            srcStore.ensureDefault3x3Grid(r.roomId, 1)
            r
        }
        srcDiary.addEntry(4, "SECRET_ACTIVITY_TEXT", "SECRET_INTERRUPTION", true, "SECRET_DIARY_NOTE", true, "SECRET_ROOM_ALIAS_1", "B3")
        val targetRoom = rooms[0]
        val targetPts = srcStore.listPoints(targetRoom.roomId, 1)
        val b3 = targetPts.first { it.label == "B3" }
        val b2 = targetPts.first { it.label == "B2" }

        val selectedIds = mutableSetOf<String>()
        for (i in 0 until 2) {
            val fv = makeVisit(targetRoom.roomId, b3.pointId, "sel_$i", 41.0 + i * 3.0, retention = RetentionChoice.RAW_OPT_IN_24H)
            val ar = analyzer.run(fv)
            val b = EligibilityPolicy.evaluate(fv.request, ar, MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs, valPolicy), StreamQualityFacts.fromFrozen(fv), true)
            val sr = srcStore.commitReviewedVisit(fv, b, prof, "0.3-local") as SaveResult.Committed
            selectedIds.add(sr.visitId)
        }
        // Populate 28 other visits across all 6 rooms that must NOT leak into the 2-visit export!
        for (i in 0 until 28) {
            val rm = rooms[i % 6]
            val pt = srcStore.listPoints(rm.roomId, 1).first { it.label == "A1" }
            val fv = makeVisit(rm.roomId, pt.pointId, "other_$i", 38.0 + i * 0.1)
            val ar = analyzer.run(fv)
            val b = EligibilityPolicy.evaluate(fv.request, ar, MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs, valPolicy), StreamQualityFacts.fromFrozen(fv), true)
            srcStore.commitReviewedVisit(fv, b, prof, "0.3-local")
        }
        assertEquals(30, srcStore.listVisits().size)

        // Export ONLY the 2 selected visits with raw CSV, de-identified, diary OFF.
        val out = ByteArrayOutputStream()
        val expRes = srcExchange.exportToStream(
            ExportSelection(visitIds = selectedIds, includeRawCsv = true, includeDiary = false, deIdentify = true),
            out
        )
        assertEquals(ExchangeCodec.SCHEMA_VERSION_V2, expRes.schemaVersion)
        val zipBytes = out.toByteArray()

        // F16 leakage check: verify decoded payloads contain ZERO secret aliases, diary text, or unselected visits.
        val (parsed, parseErr) = ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes))
        assertNull(parseErr)
        val surveyText = parsed!!.survey.toString()
        assertFalse(surveyText.contains("SECRET_ROOM_ALIAS"))
        assertFalse(surveyText.contains("SECRET_DIARY_NOTE"))
        assertFalse(surveyText.contains("SECRET_ACTIVITY_TEXT"))
        assertFalse(surveyText.contains("other_"))
        assertEquals(2, (parsed.survey["visits"] as List<*>).size)
        assertNull(parsed.diary)

        // F10: Import into isolated destination DB with retainRawOptIn=true, then CLOSE source DB,
        // DISCARD zipBytes, RESTART destination DB, and replay ONLY from destination storage!
        var dstDb = FieldLabDatabase(ctx, dstDbName)
        var dstStore = VisitStore(dstDb, RawChunkStore(dstChunkDir)) { fakeNowMs }
        var dstPassStore = PassStore(dstStore) { fakeNowMs }
        var dstDiary = DiaryStore(dstDb) { fakeNowMs }
        var dstExchange = ExchangeService(dstStore, dstDiary, dstDb, dstPassStore) { fakeNowMs }

        val impRes = dstExchange.importFromStream(ByteArrayInputStream(zipBytes), ImportOptions(retainRawOptIn = true))
        assertTrue(impRes is ImportResult.Imported)
        val imported = impRes as ImportResult.Imported
        assertEquals(1, imported.roomsImported)
        assertEquals(2, imported.visitsImported)
        assertEquals(2, imported.rawFilesRetained)
        assertEquals(0, imported.diaryImported)

        // Close source DB and delete source chunks to guarantee total isolation!
        srcDb.close()
        ctx.deleteDatabase(srcDbName)
        srcChunkDir.deleteRecursively()

        // Close and reopen destination DB cleanly (simulating cold restart after import).
        dstDb.close()
        dstDb = FieldLabDatabase(ctx, dstDbName)
        dstStore = VisitStore(dstDb, RawChunkStore(dstChunkDir)) { fakeNowMs }
        dstPassStore = PassStore(dstStore) { fakeNowMs }
        dstDiary = DiaryStore(dstDb) { fakeNowMs }
        dstExchange = ExchangeService(dstStore, dstDiary, dstDb, dstPassStore) { fakeNowMs }

        val dstVisits = dstStore.listVisits()
        assertEquals(2, dstVisits.size)
        // Verify source order & geometry coordinates survived de-identification!
        val dstPts = dstStore.listAllPoints()
        assertTrue(dstPts.any { it.x == 1 && it.y == 2 }) // B3 coordinate preserved!

        // Destination-only replay via dstExchange.replayImportedVisit (zero access to ZIP or source!).
        for (v in dstVisits) {
            val replay = dstExchange.replayImportedVisit(v.visitId, analyzer, saveRecalculationRev = "replay-check-1")
            assertTrue("Replay failed: ${replay.error}", replay.ok)
            assertEquals(0.0, replay.totalDiffUt!!, 1e-10)
            assertEquals(0.0, replay.fitDiffUt!!, 1e-10)
            assertEquals(2000, replay.replayedEventCount)
            // Original reading kept alongside recalculated revision.
            assertEquals(2, dstStore.listReadingsForVisit(v.visitId).count { it.quantity == "magnetic_total_median" })
        }
        val (ok, issues) = dstDb.verifyIntegrity()
        assertTrue("Destination DB integrity issues: $issues", ok)
        dstDb.close()
    }
}
