package dev.fieldlab.probe

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import dev.fieldlab.probe.data.StrictJson
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.StreamQualityFacts
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.survey.PassReducer
import dev.fieldlab.probe.survey.RouteKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Exhaustive privacy matrix test covering Section 2 of FieldLab-Helium-Review-77acb18.md:
 * - Separate explicit diary selection and pair authorization (both endpoints required).
 * - Strict allowlist of structured fields & per-package opaque group IDs for free-text matching
 *   attributes under deIdentify=true (pose, marker, surface, mounting, height_convention,
 *   nested operatingConditions, stop reasons, visit reasons, room/point aliases, diary free text).
 * - Independent ZIP decoding across all 12 combinations of raw x diary x deIdentify.
 */
@RunWith(AndroidJUnit4::class)
class ReviewPrivacyMatrixInstrumentedTest {
    private lateinit var ctx: Context
    private lateinit var chunkDir: File
    private val dbName = "fieldlab_review_privacy.db"
    private var fakeNowMs = 1_765_200_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        chunkDir = File(ctx.filesDir, "review_privacy_chunks").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
        chunkDir.deleteRecursively()
    }

    private fun makeFrozen(
        roomId: String,
        pointId: String,
        attemptId: String,
        baseUt: Double,
        pose: PoseSpec,
        conditions: Map<String, String>,
        passId: String? = null,
        stopId: String? = null,
        expectedPassRev: Int? = null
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
            pose = pose,
            recordNs = 10_000_000_000L,
            retention = RetentionChoice.RAW_OPT_IN_24H,
            operatingConditions = conditions,
            passId = passId,
            stopId = stopId,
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
    fun privacyMatrixExhaustiveRawDiaryAndDeIdentifyCombinations() {
        val db = FieldLabDatabase(ctx, dbName)
        val store = VisitStore(db, RawChunkStore(chunkDir)) { fakeNowMs }
        val passStore = PassStore(store) { fakeNowMs }
        val diaryStore = DiaryStore(db) { fakeNowMs }
        val exchange = ExchangeService(store, diaryStore, db, passStore) { fakeNowMs }
        val analyzer = NativeAnalyzer(NativeBridge)
        val prof = DeviceProfileSpec("prof_priv", 1, "lin_priv", "TestPhone", 37, "Android", "fp_priv", "{}", true)

        val room = store.createRoom("CANARY_ROOM_ALIAS_ALPHA", isGrid = false)
        val pt1 = store.upsertPoint(room.roomId, 1, "CANARY_POINT_LANDMARK_ZETA", role = "landmark")
        val pt2 = store.upsertPoint(room.roomId, 1, "CANARY_POINT_BLOCKED_OMEGA", role = "landmark")
        val passSummary = passStore.createPass(room.roomId, 1, RouteKind.LANDMARKS, PassReducer.planLandmarks(listOf(pt1, pt2), null))
        val s1 = passSummary.stops[0]
        val s2 = passSummary.stops[1]

        val poseA = PoseSpec(
            orientationLabel = "CANARY_POSE_CUSTOM_45DEG",
            handsetMarker = "CANARY_MARKER_STICKER_BLUE",
            heightCm = 80,
            heightConvention = "CANARY_HEIGHT_CONV_SHELF",
            mounting = "CANARY_MOUNT_CLAMP_99",
            surfaceLabel = "CANARY_SURFACE_OAK_DESK"
        )
        val poseB = poseA.copy(surfaceLabel = "CANARY_SURFACE_GLASS_TABLE")
        val conds = linkedMapOf(
            "surface" to "CANARY_COND_SURFACE_OAK",
            "custom_note" to "CANARY_COND_NESTED_SECRET",
            "display_brightness" to "low"
        )

        val fv1 = makeFrozen(room.roomId, pt1.pointId, "priv_v1", 40.0, poseA, conds, passSummary.pass.passId, s1.stopId, passSummary.pass.revision)
        val ar1 = analyzer.run(fv1)
        val b1 = EligibilityPolicy.evaluate(fv1.request, ar1, MagneticQuality.screenMotion(fv1.imuSamples, fv1.recordStartNs, fv1.recordEndNs, MotionPolicy(validatedOnDevice = true)), StreamQualityFacts.fromFrozen(fv1), true)
        val sr1 = store.commitReviewedVisit(fv1, b1, prof, "0.3.0-local-rc") as SaveResult.Committed

        // Second visit with same marker/pose but different custom surface to verify per-package group IDs preserve equivalence/difference.
        val fv2 = makeFrozen(room.roomId, pt1.pointId, "priv_v2", 42.0, poseB, conds)
        val ar2 = analyzer.run(fv2)
        val b2 = EligibilityPolicy.evaluate(fv2.request, ar2, MagneticQuality.screenMotion(fv2.imuSamples, fv2.recordStartNs, fv2.recordEndNs, MotionPolicy(validatedOnDevice = true)), StreamQualityFacts.fromFrozen(fv2), true)
        val sr2 = store.commitReviewedVisit(fv2, b2, prof, "0.3.0-local-rc") as SaveResult.Committed

        // Blocked stop with custom free-text reason.
        val blockedVisitId = store.recordInaccessiblePointVisit(
            sessionId = "ignored",
            roomId = room.roomId,
            geometryRev = 1,
            pointId = pt2.pointId,
            reason = "CANARY_STOP_REASON_BOOKSHELF",
            nowNs = 5000L,
            passId = passSummary.pass.passId,
            stopId = s2.stopId,
            expectedPassRevision = sr1.passRevision
        )

        // Two paired diary entries with distinctive canaries.
        val d1 = diaryStore.addEntry(4, "CANARY_DIARY1_ACT", "CANARY_DIARY1_INT", true, "CANARY_DIARY1_NOTE", consentAcknowledged = true, roomAliasOptional = "CANARY_ROOM_ALIAS_ALPHA", pointLabelOptional = "CANARY_POINT_LANDMARK_ZETA")
        val d2 = diaryStore.addEntry(2, "CANARY_DIARY2_ACT", "CANARY_DIARY2_INT", false, "CANARY_DIARY2_NOTE", consentAcknowledged = true, roomAliasOptional = "CANARY_ROOM_ALIAS_ALPHA", pointLabelOptional = "CANARY_POINT_LANDMARK_ZETA")
        diaryStore.createPair(d1.diaryId, d2.diaryId)

        val visitSet = setOf(sr1.visitId, sr2.visitId, blockedVisitId)
        val diaryModes = listOf(
            Triple(false, emptySet<String>(), "none"),
            Triple(true, setOf(d1.diaryId), "one_only"),
            Triple(true, setOf(d1.diaryId, d2.diaryId), "both_paired")
        )

        for (includeRaw in listOf(false, true)) {
            for ((includeDiary, diaryIds, diaryLabel) in diaryModes) {
                for (deIdentify in listOf(true, false)) {
                    val sel = ExportSelection(
                        visitIds = visitSet,
                        diaryIds = diaryIds,
                        includeRawCsv = includeRaw,
                        includeDiary = includeDiary,
                        deIdentify = deIdentify,
                        appVersion = "0.3.0-local-rc"
                    )
                    val preview = exchange.planExport(sel)
                    assertEquals("Preview diary count mismatch ($diaryLabel)", diaryIds.size, preview.diaryEntryCount)
                    val baos = ByteArrayOutputStream()
                    exchange.exportToStream(sel, baos)

                    // Independent ZIP decode.
                    val entries = LinkedHashMap<String, String>()
                    ZipInputStream(ByteArrayInputStream(baos.toByteArray())).use { zis ->
                        while (true) {
                            val ze = zis.nextEntry ?: break
                            entries[ze.name] = zis.readBytes().toString(StandardCharsets.UTF_8)
                            zis.closeEntry()
                        }
                    }
                    val allText = entries.values.joinToString("\n")
                    val rawCount = entries.keys.count { it.startsWith("raw/") }
                    assertEquals("Raw CSV count ($includeRaw)", if (includeRaw) 2 else 0, rawCount)

                    // Check diary isolation across all modes.
                    if (!includeDiary || diaryIds.isEmpty()) {
                        assertFalse("diary.json must be absent ($diaryLabel)", entries.containsKey("diary.json"))
                        assertFalse("No diary canary allowed when diary excluded", allText.contains("CANARY_DIARY"))
                    } else {
                        assertTrue("diary.json must exist ($diaryLabel)", entries.containsKey("diary.json"))
                        val diaryObj = StrictJson.parseObject(entries["diary.json"]!!)
                        @Suppress("UNCHECKED_CAST")
                        val dEntries = diaryObj["entries"] as List<LinkedHashMap<String, Any?>>
                        @Suppress("UNCHECKED_CAST")
                        val dPairs = diaryObj["pairs"] as List<LinkedHashMap<String, Any?>>
                        assertEquals("Exported diary count ($diaryLabel)", diaryIds.size, dEntries.size)
                        if (diaryLabel == "one_only") {
                            assertEquals("Pair must NOT export when only one endpoint consented", 0, dPairs.size)
                            assertFalse("Unconsented diary 2 leaked even with deIdentify=$deIdentify", allText.contains("CANARY_DIARY2_"))
                        } else {
                            assertEquals("Pair must export when both endpoints consented", 1, dPairs.size)
                        }
                    }

                    // Check de-identified allowlist & per-package group IDs.
                    if (deIdentify) {
                        assertFalse(
                            "Free-text CANARY leaked in de-identified export (raw=$includeRaw, diary=$diaryLabel): $allText",
                            allText.contains("CANARY_")
                        )
                        val surveyObj = StrictJson.parseObject(entries["survey.json"]!!)
                        @Suppress("UNCHECKED_CAST")
                        val visits = surveyObj["visits"] as List<LinkedHashMap<String, Any?>>
                        val v1 = visits[0]
                        val v2 = visits[1]
                        assertEquals("Same custom marker must share per-package group ID", v1["handset_marker"], v2["handset_marker"])
                        assertTrue((v1["handset_marker"] as String).startsWith("marker_grp_"))
                        assertNotEquals("Different custom surfaces must have distinct per-package group IDs", v1["surface_label"], v2["surface_label"])
                        assertTrue((v1["surface_label"] as String).startsWith("surface_grp_"))
                        assertTrue((v2["surface_label"] as String).startsWith("surface_grp_"))
                    }
                }
            }
        }
        db.close()
    }
}
