package dev.fieldlab.probe.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.session.VisitSaveSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.sqrt

data class RoomRecord(
    val roomId: String,
    val alias: String,
    val isGrid: Boolean,
    val heightConvention: String,
    val currentGeometryRev: Int,
    val createdWallMs: Long
)

data class PointRecord(
    val pointId: String,
    val roomId: String,
    val geometryRev: Int,
    val label: String,
    val x: Int?,
    val y: Int?,
    val zone: Int,
    val accessible: Boolean,
    val role: String,
    val inaccessibleReason: String?
)

data class SessionRecord(
    val sessionId: String,
    val roomId: String,
    val geometryRev: Int,
    val profileId: String,
    val buildVersion: String,
    val settingsRev: Int,
    val algorithmRev: String,
    val mode: String,
    val startNs: Long,
    val endNs: Long,
    val clockDomain: String,
    val orientation: String,
    val conditionsJson: String,
    val passDirection: String,
    val createdWallMs: Long
)

data class VisitRecord(
    val visitId: String,
    val sessionId: String,
    val roomId: String,
    val geometryRev: Int,
    val pointId: String,
    val attemptNum: Int,
    val role: String,
    val startNs: Long,
    val endNs: Long,
    val clockDomain: String,
    val decision: String,
    val reason: String?,
    val contentHash: String,
    val retentionPolicy: String,
    val rawExpiresWallMs: Long?,
    val createdWallMs: Long
)

data class ReadingRecord(
    val readingId: String,
    val visitId: String,
    val streamId: String?,
    val quantity: String,
    val unit: String,
    val value: Double?,
    val fieldState: FieldState,
    val origin: OriginKind,
    val qualityFlags: Int,
    val spreadQ10: Double?,
    val spreadQ90: Double?,
    val mad: Double?,
    val usableDurationNs: Long,
    val sampleCount: Int,
    val reason: String?,
    val processingRev: String
)

data class StreamRecord(
    val streamId: String,
    val visitId: String,
    val streamType: String,
    val unit: String,
    val clockDomain: String,
    val byteLayout: String,
    val eventCount: Int,
    val droppedCount: Int,
    val accuracySummaryJson: String,
    val chunkFilename: String?,
    val chunkBytes: Long?,
    val chunkSha256: String?,
    val rawState: String
)

data class RawBinRecord(
    val streamId: String,
    val binIdx: Int,
    val startNs: Long,
    val endNs: Long,
    val sampleCount: Int,
    val minVal: Double,
    val medianVal: Double,
    val maxVal: Double
)

data class ComparisonRecord(
    val comparisonId: String,
    val currentReadingId: String,
    val baselineReadingIds: List<String>,
    val referenceReadingIds: List<String>,
    val rawDelta: Double?,
    val robustScale: Double?,
    val changeIndex: Double?,
    val scaleRev: String,
    val unit: String,
    val invalidated: Boolean,
    val createdWallMs: Long
)

data class ReconcileReport(
    val pendingDeletesCleared: Int,
    val orphansRemoved: Int,
    val expiredMarked: Int,
    val missingMarked: Int,
    val corruptMarked: Int
)

/**
 * Transactional SQLite repository enforcing identity, retention, atomic chunk commit,
 * crash recovery, cascade invalidation and reliable deletion (P03.01-P03.07).
 */
class VisitStore(
    private val dbHelper: FieldLabDatabase,
    private val chunks: RawChunkStore,
    private val clockWallMs: () -> Long = { System.currentTimeMillis() }
) : VisitSaveSink {

    enum class CommitFault {
        NONE,
        BEFORE_CHUNK_RENAME,
        AFTER_RENAME_BEFORE_DB_COMMIT,
        AFTER_DB_COMMIT_SIMULATED_RETRY,
        INTERRUPTED_DELETE_AFTER_QUEUE
    }

    private fun dbWrite(): SQLiteDatabase = dbHelper.writableDatabase
    private fun dbRead(): SQLiteDatabase = dbHelper.readableDatabase

    fun ensureDeviceProfile(
        profileId: String,
        buildFamily: String,
        apiLevel: Int,
        osFamily: String,
        sensorsJson: String,
        verified: Boolean
    ) {
        val cv = ContentValues().apply {
            put("profile_id", profileId)
            put("build_family", buildFamily)
            put("api_level", apiLevel)
            put("os_family", osFamily)
            put("sensors_json", sensorsJson)
            put("verified", if (verified) 1 else 0)
        }
        dbWrite().insertWithOnConflict("device_profiles", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun createRoom(
        alias: String,
        isGrid: Boolean,
        heightConvention: String = "table-height",
        roomId: String = "rm_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): RoomRecord {
        val now = clockWallMs()
        val db = dbWrite()
        db.beginTransaction()
        try {
            db.insertOrThrow("rooms", null, ContentValues().apply {
                put("room_id", roomId)
                put("alias", alias)
                put("is_grid", if (isGrid) 1 else 0)
                put("height_convention", heightConvention)
                put("current_geometry_rev", 1)
                put("created_wall_ms", now)
            })
            db.insertOrThrow("geometry_revisions", null, ContentValues().apply {
                put("room_id", roomId)
                put("rev", 1)
                put("note", "initial")
                put("created_wall_ms", now)
            })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return RoomRecord(roomId, alias, isGrid, heightConvention, 1, now)
    }

    fun renameRoomAlias(roomId: String, newAlias: String) {
        val updated = dbWrite().update(
            "rooms",
            ContentValues().apply { put("alias", newAlias) },
            "room_id = ?",
            arrayOf(roomId)
        )
        require(updated == 1) { "Room not found: $roomId" }
    }

    fun createGeometryRevision(roomId: String, note: String): Int {
        val db = dbWrite()
        db.beginTransaction()
        try {
            val cur = db.rawQuery("SELECT current_geometry_rev FROM rooms WHERE room_id = ?", arrayOf(roomId)).use { c ->
                require(c.moveToFirst()) { "Room not found: $roomId" }
                c.getInt(0)
            }
            val next = cur + 1
            db.insertOrThrow("geometry_revisions", null, ContentValues().apply {
                put("room_id", roomId)
                put("rev", next)
                put("note", note)
                put("created_wall_ms", clockWallMs())
            })
            db.update("rooms", ContentValues().apply { put("current_geometry_rev", next) }, "room_id = ?", arrayOf(roomId))
            db.setTransactionSuccessful()
            return next
        } finally {
            db.endTransaction()
        }
    }

    fun upsertPoint(
        roomId: String,
        geometryRev: Int,
        label: String,
        x: Int? = null,
        y: Int? = null,
        zone: Int = 0,
        accessible: Boolean = true,
        role: String = "measured",
        inaccessibleReason: String? = null,
        pointId: String = "pt_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): PointRecord {
        val db = dbWrite()
        db.rawQuery(
            "SELECT point_id FROM points WHERE room_id = ? AND geometry_rev = ? AND label = ?",
            arrayOf(roomId, geometryRev.toString(), label)
        ).use { c ->
            if (c.moveToFirst()) {
                val existingId = c.getString(0)
                db.update(
                    "points",
                    ContentValues().apply {
                        put("accessible", if (accessible) 1 else 0)
                        put("inaccessible_reason", inaccessibleReason)
                        put("role", role)
                        put("zone", zone)
                    },
                    "point_id = ?",
                    arrayOf(existingId)
                )
                return PointRecord(existingId, roomId, geometryRev, label, x, y, zone, accessible, role, inaccessibleReason)
            }
        }
        db.insertOrThrow("points", null, ContentValues().apply {
            put("point_id", pointId)
            put("room_id", roomId)
            put("geometry_rev", geometryRev)
            put("label", label)
            if (x != null && y != null) {
                put("x", x); put("y", y)
            } else {
                putNull("x"); putNull("y")
            }
            put("zone", zone)
            put("accessible", if (accessible) 1 else 0)
            put("role", role)
            put("inaccessible_reason", inaccessibleReason)
        })
        return PointRecord(pointId, roomId, geometryRev, label, x, y, zone, accessible, role, inaccessibleReason)
    }

    fun ensureDefault3x3Grid(roomId: String, geometryRev: Int, refLabel: String = "B2"): List<PointRecord> {
        val cols = listOf("A", "B", "C")
        val out = mutableListOf<PointRecord>()
        for (y in 0 until 3) {
            for (x in 0 until 3) {
                val label = "${cols[x]}${y + 1}"
                val role = if (label == refLabel) "reference" else "measured"
                out.add(upsertPoint(roomId, geometryRev, label, x, y, zone = 0, accessible = true, role = role))
            }
        }
        return out
    }

    fun ensureSession(record: SessionRecord) {
        dbWrite().insertWithOnConflict(
            "sessions",
            null,
            ContentValues().apply {
                put("session_id", record.sessionId)
                put("room_id", record.roomId)
                put("geometry_rev", record.geometryRev)
                put("profile_id", record.profileId)
                put("build_version", record.buildVersion)
                put("settings_rev", record.settingsRev)
                put("algorithm_rev", record.algorithmRev)
                put("mode", record.mode)
                put("start_ns", record.startNs)
                put("end_ns", record.endNs)
                put("clock_domain", record.clockDomain)
                put("orientation", record.orientation)
                put("conditions_json", record.conditionsJson)
                put("pass_direction", record.passDirection)
                put("created_wall_ms", record.createdWallMs)
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    override fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult =
        commitVisit(
            frozen = frozen,
            analysis = analysis,
            visitId = "vt_${frozen.request.attemptId}",
            profileId = "local_default",
            buildVersion = "0.2-dev",
            role = "point",
            decision = if (analysis.failure.name == "NONE") "accepted" else "rejected",
            decisionReason = if (analysis.failure.name == "NONE") null else analysis.failure.name.lowercase()
        )

    fun commitVisit(
        frozen: FrozenVisit,
        analysis: AnalysisResult,
        visitId: String,
        profileId: String,
        buildVersion: String,
        role: String,
        decision: String,
        decisionReason: String? = null,
        passDirection: String = "single",
        fault: CommitFault = CommitFault.NONE
    ): SaveResult {
        val sampleBytes = frozen.copySampleBytes()
        val contentHash = RawChunkStore.sha256Hex(sampleBytes)

        // Idempotent duplicate check (same visit ID + same content hash returns existing without duplicating).
        dbRead().rawQuery("SELECT content_hash FROM visits WHERE visit_id = ?", arrayOf(visitId)).use { c ->
            if (c.moveToFirst()) {
                val existingHash = c.getString(0)
                return if (existingHash == contentHash) {
                    SaveResult.Committed(visitId, deduplicated = true)
                } else {
                    SaveResult.Failed("visit_id_conflict", retryable = false)
                }
            }
        }

        ensureDeviceProfile(profileId, "android-local", 37, "Android", "{}", verified = true)
        val now = clockWallMs()
        ensureSession(
            SessionRecord(
                sessionId = frozen.request.sessionId,
                roomId = frozen.request.roomId,
                geometryRev = frozen.request.geometryRevision,
                profileId = profileId,
                buildVersion = buildVersion,
                settingsRev = frozen.request.settingsRevision,
                algorithmRev = analysis.algorithmRevision,
                mode = frozen.request.mode.name.lowercase(),
                startNs = frozen.recordStartNs,
                endNs = frozen.recordEndNs,
                clockDomain = frozen.stream.clockDomain.name,
                orientation = frozen.request.pose.orientationLabel,
                conditionsJson = StrictJson.encode(frozen.request.operatingConditions),
                passDirection = passDirection,
                createdWallMs = now
            )
        )

        val retainRaw = frozen.request.retention == RetentionChoice.RAW_OPT_IN_24H
        val rawExpiryMs: Long? = if (retainRaw) now + RAW_RETENTION_MS else null
        var chunkMeta: ChunkMetadata? = null
        if (retainRaw) {
            try {
                val chunkFault = when (fault) {
                    CommitFault.BEFORE_CHUNK_RENAME -> RawChunkStore.FaultPoint.BEFORE_RENAME
                    CommitFault.AFTER_RENAME_BEFORE_DB_COMMIT -> RawChunkStore.FaultPoint.AFTER_RENAME_BEFORE_COMMIT
                    else -> RawChunkStore.FaultPoint.NONE
                }
                chunkMeta = chunks.stageWriteAndRename(
                    chunkId = "ch_${visitId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}",
                    streamType = frozen.stream.streamType,
                    unit = frozen.stream.unit,
                    clockDomain = frozen.stream.clockDomain.name,
                    originNs = frozen.stream.originNs,
                    recordCount = frozen.sampleCount,
                    recordBytes = frozen.stream.byteStride,
                    payloadNativeEndian = sampleBytes,
                    faultPoint = chunkFault
                )
            } catch (t: Throwable) {
                return SaveResult.Failed(t.message ?: "chunk_write_failed", retryable = true)
            }
        } else if (fault == CommitFault.BEFORE_CHUNK_RENAME || fault == CommitFault.AFTER_RENAME_BEFORE_DB_COMMIT) {
            return SaveResult.Failed("injected_fault_${fault.name.lowercase()}", retryable = true)
        }

        val bins = computeCoarseBins(sampleBytes, frozen.sampleCount, BIN_WIDTH_NS)
        val db = dbWrite()
        db.beginTransaction()
        try {
            val attemptNum = db.rawQuery(
                "SELECT COALESCE(MAX(attempt_num), 0) + 1 FROM visits WHERE session_id = ? AND point_id = ?",
                arrayOf(frozen.request.sessionId, frozen.request.pointId)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }

            db.insertOrThrow("visits", null, ContentValues().apply {
                put("visit_id", visitId)
                put("session_id", frozen.request.sessionId)
                put("room_id", frozen.request.roomId)
                put("geometry_rev", frozen.request.geometryRevision)
                put("point_id", frozen.request.pointId)
                put("attempt_num", attemptNum)
                put("role", role)
                put("start_ns", frozen.recordStartNs)
                put("end_ns", frozen.recordEndNs)
                put("clock_domain", frozen.stream.clockDomain.name)
                put("decision", decision)
                put("reason", decisionReason)
                put("content_hash", contentHash)
                put("retention_policy", if (retainRaw) "raw_opt_in_24h" else "summary_only")
                if (rawExpiryMs != null) put("raw_expires_wall_ms", rawExpiryMs) else putNull("raw_expires_wall_ms")
                put("created_wall_ms", now)
            })

            val streamId = "st_${visitId}_mag"
            val accSummary = StrictJson.encode(
                mapOf(
                    "unreliable_count" to analysis.unreliableCount,
                    "unknown_count" to analysis.unknownAccuracyCount,
                    "min_accuracy" to analysis.minAccuracy,
                    "max_accuracy" to analysis.maxAccuracy
                )
            )
            db.insertOrThrow("streams", null, ContentValues().apply {
                put("stream_id", streamId)
                put("visit_id", visitId)
                put("stream_type", frozen.stream.streamType)
                put("unit", frozen.stream.unit)
                put("clock_domain", frozen.stream.clockDomain.name)
                put("byte_layout", "int64_ns,f32_xyz,i32_acc")
                put("event_count", frozen.sampleCount)
                put("dropped_count", frozen.droppedMagCount)
                put("accuracy_summary_json", accSummary)
                if (chunkMeta != null) {
                    put("chunk_filename", chunkMeta.filename)
                    put("chunk_bytes", chunkMeta.totalFileBytes)
                    put("chunk_sha256", chunkMeta.payloadSha256)
                    put("raw_state", "available")
                } else {
                    putNull("chunk_filename")
                    putNull("chunk_bytes")
                    putNull("chunk_sha256")
                    put("raw_state", "not_retained")
                }
            })

            for (bin in bins) {
                db.insertOrThrow("raw_bins", null, ContentValues().apply {
                    put("stream_id", streamId)
                    put("bin_idx", bin.binIdx)
                    put("start_ns", bin.startNs)
                    put("end_ns", bin.endNs)
                    put("sample_count", bin.sampleCount)
                    put("min_val", bin.minVal)
                    put("median_val", bin.medianVal)
                    put("max_val", bin.maxVal)
                })
            }

            for ((idx, ch) in analysis.channels.withIndex()) {
                val rId = "rd_${visitId}_$idx"
                insertReading(
                    db,
                    ReadingRecord(
                        readingId = rId,
                        visitId = visitId,
                        streamId = streamId,
                        quantity = ch.quantity,
                        unit = ch.unit,
                        value = ch.value,
                        fieldState = ch.fieldState,
                        origin = ch.origin,
                        qualityFlags = ch.qualityFlags,
                        spreadQ10 = ch.spreadQ10,
                        spreadQ90 = ch.spreadQ90,
                        mad = ch.mad,
                        usableDurationNs = ch.usableSpanNs,
                        sampleCount = ch.sampleCount,
                        reason = ch.reason,
                        processingRev = analysis.algorithmRevision
                    )
                )
            }
            db.setTransactionSuccessful()
        } catch (t: Throwable) {
            return SaveResult.Failed(t.message ?: "db_commit_failed", retryable = true)
        } finally {
            db.endTransaction()
        }

        if (fault == CommitFault.AFTER_DB_COMMIT_SIMULATED_RETRY) {
            // Simulate caller retrying after commit completed but response was lost.
            return commitVisit(
                frozen, analysis, visitId, profileId, buildVersion,
                role, decision, decisionReason, passDirection, CommitFault.NONE
            )
        }
        return SaveResult.Committed(visitId, deduplicated = false)
    }

    fun recordInaccessiblePointVisit(
        sessionId: String,
        roomId: String,
        geometryRev: Int,
        pointId: String,
        reason: String,
        nowNs: Long
    ): String {
        val visitId = "vt_inacc_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val now = clockWallMs()
        val db = dbWrite()
        db.beginTransaction()
        try {
            val attemptNum = db.rawQuery(
                "SELECT COALESCE(MAX(attempt_num), 0) + 1 FROM visits WHERE session_id = ? AND point_id = ?",
                arrayOf(sessionId, pointId)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }
            db.insertOrThrow("visits", null, ContentValues().apply {
                put("visit_id", visitId)
                put("session_id", sessionId)
                put("room_id", roomId)
                put("geometry_rev", geometryRev)
                put("point_id", pointId)
                put("attempt_num", attemptNum)
                put("role", "inaccessible")
                put("start_ns", nowNs)
                put("end_ns", nowNs)
                put("clock_domain", "ELAPSED_REALTIME_NS")
                put("decision", "unavailable")
                put("reason", reason)
                put("content_hash", RawChunkStore.sha256Hex("inaccessible:$pointId:$reason".toByteArray()))
                put("retention_policy", "summary_only")
                putNull("raw_expires_wall_ms")
                put("created_wall_ms", now)
            })
            insertReading(
                db,
                ReadingRecord(
                    readingId = "rd_${visitId}_0",
                    visitId = visitId,
                    streamId = null,
                    quantity = "magnetic_total_median",
                    unit = "uT",
                    value = null,
                    fieldState = FieldState.UNAVAILABLE,
                    origin = OriginKind.USER_REPORT,
                    qualityFlags = 0,
                    spreadQ10 = null,
                    spreadQ90 = null,
                    mad = null,
                    usableDurationNs = 0L,
                    sampleCount = 0,
                    reason = reason,
                    processingRev = "manual-1"
                )
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return visitId
    }

    fun insertReading(db: SQLiteDatabase, r: ReadingRecord) {
        db.insertOrThrow("readings", null, ContentValues().apply {
            put("reading_id", r.readingId)
            put("visit_id", r.visitId)
            if (r.streamId != null) put("stream_id", r.streamId) else putNull("stream_id")
            put("quantity", r.quantity)
            put("unit", r.unit)
            if (r.value != null) put("value", r.value) else putNull("value")
            put("field_state", r.fieldState.name.lowercase())
            put("origin", r.origin.name.lowercase())
            put("quality_flags", r.qualityFlags)
            if (r.spreadQ10 != null) put("spread_q10", r.spreadQ10) else putNull("spread_q10")
            if (r.spreadQ90 != null) put("spread_q90", r.spreadQ90) else putNull("spread_q90")
            if (r.mad != null) put("mad", r.mad) else putNull("mad")
            put("usable_duration_ns", r.usableDurationNs)
            put("sample_count", r.sampleCount)
            if (r.reason != null) put("reason", r.reason) else putNull("reason")
            put("processing_rev", r.processingRev)
        })
    }

    fun addRecalculatedReading(r: ReadingRecord) {
        insertReading(dbWrite(), r)
    }

    fun saveComparison(c: ComparisonRecord) {
        dbWrite().insertOrReplace(
            "comparisons",
            null,
            ContentValues().apply {
                put("comparison_id", c.comparisonId)
                put("current_reading_id", c.currentReadingId)
                put("baseline_reading_ids_json", StrictJson.encode(c.baselineReadingIds))
                put("reference_reading_ids_json", StrictJson.encode(c.referenceReadingIds))
                if (c.rawDelta != null) put("raw_delta", c.rawDelta) else putNull("raw_delta")
                if (c.robustScale != null) put("robust_scale", c.robustScale) else putNull("robust_scale")
                if (c.changeIndex != null) put("change_index", c.changeIndex) else putNull("change_index")
                put("scale_rev", c.scaleRev)
                put("unit", c.unit)
                put("invalidated", if (c.invalidated) 1 else 0)
                put("created_wall_ms", c.createdWallMs)
            }
        )
    }

    private fun SQLiteDatabase.insertOrReplace(table: String, nullHack: String?, values: ContentValues): Long =
        insertWithOnConflict(table, nullHack, values, SQLiteDatabase.CONFLICT_REPLACE)

    fun saveEstimate(
        estimateId: String,
        roomId: String,
        geometryRev: Int,
        targetPointId: String,
        quantity: String,
        unit: String,
        epoch: Long,
        supportPointIds: List<String>,
        method: String,
        paramsJson: String,
        value: Double?,
        modelSd: Double?,
        abstentionReason: String?
    ) {
        dbWrite().insertOrReplace("estimates", null, ContentValues().apply {
            put("estimate_id", estimateId)
            put("room_id", roomId)
            put("geometry_rev", geometryRev)
            put("target_point_id", targetPointId)
            put("quantity", quantity)
            put("unit", unit)
            put("epoch", epoch)
            put("support_point_ids_json", StrictJson.encode(supportPointIds))
            put("method", method)
            put("params_json", paramsJson)
            if (value != null) put("value", value) else putNull("value")
            if (modelSd != null) put("model_sd", modelSd) else putNull("model_sd")
            putNull("interval_lo")
            putNull("interval_hi")
            if (abstentionReason != null) put("abstention_reason", abstentionReason) else putNull("abstention_reason")
            put("invalidated", 0)
        })
    }

    fun listRooms(): List<RoomRecord> {
        val out = mutableListOf<RoomRecord>()
        dbRead().rawQuery(
            "SELECT room_id, alias, is_grid, height_convention, current_geometry_rev, created_wall_ms FROM rooms ORDER BY created_wall_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(RoomRecord(c.getString(0), c.getString(1), c.getInt(2) == 1, c.getString(3), c.getInt(4), c.getLong(5)))
            }
        }
        return out
    }

    fun listPoints(roomId: String, geometryRev: Int): List<PointRecord> {
        val out = mutableListOf<PointRecord>()
        dbRead().rawQuery(
            """
            SELECT point_id, room_id, geometry_rev, label, x, y, zone, accessible, role, inaccessible_reason
            FROM points WHERE room_id = ? AND geometry_rev = ? ORDER BY COALESCE(y, 99), COALESCE(x, 99), label
            """.trimIndent(),
            arrayOf(roomId, geometryRev.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PointRecord(
                        c.getString(0), c.getString(1), c.getInt(2), c.getString(3),
                        if (c.isNull(4)) null else c.getInt(4),
                        if (c.isNull(5)) null else c.getInt(5),
                        c.getInt(6), c.getInt(7) == 1, c.getString(8),
                        if (c.isNull(9)) null else c.getString(9)
                    )
                )
            }
        }
        return out
    }

    fun listSessions(roomId: String? = null): List<SessionRecord> {
        val out = mutableListOf<SessionRecord>()
        val sql = if (roomId != null) {
            "SELECT session_id, room_id, geometry_rev, profile_id, build_version, settings_rev, algorithm_rev, mode, start_ns, end_ns, clock_domain, orientation, conditions_json, pass_direction, created_wall_ms FROM sessions WHERE room_id = ? ORDER BY created_wall_ms DESC"
        } else {
            "SELECT session_id, room_id, geometry_rev, profile_id, build_version, settings_rev, algorithm_rev, mode, start_ns, end_ns, clock_domain, orientation, conditions_json, pass_direction, created_wall_ms FROM sessions ORDER BY created_wall_ms DESC"
        }
        dbRead().rawQuery(sql, if (roomId != null) arrayOf(roomId) else null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    SessionRecord(
                        c.getString(0), c.getString(1), c.getInt(2), c.getString(3), c.getString(4),
                        c.getInt(5), c.getString(6), c.getString(7), c.getLong(8), c.getLong(9),
                        c.getString(10), c.getString(11), c.getString(12), c.getString(13), c.getLong(14)
                    )
                )
            }
        }
        return out
    }

    fun listVisits(roomId: String? = null): List<VisitRecord> {
        val out = mutableListOf<VisitRecord>()
        val sql = if (roomId != null) {
            "SELECT visit_id, session_id, room_id, geometry_rev, point_id, attempt_num, role, start_ns, end_ns, clock_domain, decision, reason, content_hash, retention_policy, raw_expires_wall_ms, created_wall_ms FROM visits WHERE room_id = ? ORDER BY created_wall_ms DESC, attempt_num DESC"
        } else {
            "SELECT visit_id, session_id, room_id, geometry_rev, point_id, attempt_num, role, start_ns, end_ns, clock_domain, decision, reason, content_hash, retention_policy, raw_expires_wall_ms, created_wall_ms FROM visits ORDER BY created_wall_ms DESC, attempt_num DESC"
        }
        dbRead().rawQuery(sql, if (roomId != null) arrayOf(roomId) else null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    VisitRecord(
                        c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4),
                        c.getInt(5), c.getString(6), c.getLong(7), c.getLong(8), c.getString(9),
                        c.getString(10), if (c.isNull(11)) null else c.getString(11), c.getString(12),
                        c.getString(13), if (c.isNull(14)) null else c.getLong(14), c.getLong(15)
                    )
                )
            }
        }
        return out
    }

    fun listReadingsForVisit(visitId: String): List<ReadingRecord> {
        val out = mutableListOf<ReadingRecord>()
        dbRead().rawQuery(
            """
            SELECT reading_id, visit_id, stream_id, quantity, unit, value, field_state, origin,
                   quality_flags, spread_q10, spread_q90, mad, usable_duration_ns, sample_count, reason, processing_rev
            FROM readings WHERE visit_id = ? ORDER BY quantity, processing_rev
            """.trimIndent(),
            arrayOf(visitId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ReadingRecord(
                        c.getString(0), c.getString(1),
                        if (c.isNull(2)) null else c.getString(2),
                        c.getString(3), c.getString(4),
                        if (c.isNull(5)) null else c.getDouble(5),
                        FieldState.valueOf(c.getString(6).uppercase()),
                        OriginKind.valueOf(c.getString(7).uppercase()),
                        c.getInt(8),
                        if (c.isNull(9)) null else c.getDouble(9),
                        if (c.isNull(10)) null else c.getDouble(10),
                        if (c.isNull(11)) null else c.getDouble(11),
                        c.getLong(12), c.getInt(13),
                        if (c.isNull(14)) null else c.getString(14),
                        c.getString(15)
                    )
                )
            }
        }
        return out
    }

    fun listStreamsForVisit(visitId: String): List<StreamRecord> {
        val out = mutableListOf<StreamRecord>()
        dbRead().rawQuery(
            """
            SELECT stream_id, visit_id, stream_type, unit, clock_domain, byte_layout, event_count,
                   dropped_count, accuracy_summary_json, chunk_filename, chunk_bytes, chunk_sha256, raw_state
            FROM streams WHERE visit_id = ?
            """.trimIndent(),
            arrayOf(visitId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StreamRecord(
                        c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                        c.getString(5), c.getInt(6), c.getInt(7), c.getString(8),
                        if (c.isNull(9)) null else c.getString(9),
                        if (c.isNull(10)) null else c.getLong(10),
                        if (c.isNull(11)) null else c.getString(11),
                        c.getString(12)
                    )
                )
            }
        }
        return out
    }

    fun listRawBins(streamId: String): List<RawBinRecord> {
        val out = mutableListOf<RawBinRecord>()
        dbRead().rawQuery(
            "SELECT stream_id, bin_idx, start_ns, end_ns, sample_count, min_val, median_val, max_val FROM raw_bins WHERE stream_id = ? ORDER BY bin_idx",
            arrayOf(streamId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    RawBinRecord(c.getString(0), c.getInt(1), c.getLong(2), c.getLong(3), c.getInt(4), c.getDouble(5), c.getDouble(6), c.getDouble(7))
                )
            }
        }
        return out
    }

    fun listComparisons(includeInvalidated: Boolean = true): List<ComparisonRecord> {
        val out = mutableListOf<ComparisonRecord>()
        val sql = if (includeInvalidated) {
            "SELECT comparison_id, current_reading_id, baseline_reading_ids_json, reference_reading_ids_json, raw_delta, robust_scale, change_index, scale_rev, unit, invalidated, created_wall_ms FROM comparisons"
        } else {
            "SELECT comparison_id, current_reading_id, baseline_reading_ids_json, reference_reading_ids_json, raw_delta, robust_scale, change_index, scale_rev, unit, invalidated, created_wall_ms FROM comparisons WHERE invalidated = 0"
        }
        dbRead().rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val baseList = parseStringList(c.getString(2))
                val refList = parseStringList(c.getString(3))
                out.add(
                    ComparisonRecord(
                        c.getString(0), c.getString(1), baseList, refList,
                        if (c.isNull(4)) null else c.getDouble(4),
                        if (c.isNull(5)) null else c.getDouble(5),
                        if (c.isNull(6)) null else c.getDouble(6),
                        c.getString(7), c.getString(8), c.getInt(9) == 1, c.getLong(10)
                    )
                )
            }
        }
        return out
    }

    fun loadRawForReplay(visitId: String): Pair<RawChunkStatus, LoadedChunk?> {
        val now = clockWallMs()
        val exp = dbRead().rawQuery("SELECT raw_expires_wall_ms FROM visits WHERE visit_id = ?", arrayOf(visitId)).use { c ->
            if (!c.moveToFirst()) return RawChunkStatus.MISSING to null
            if (c.isNull(0)) null else c.getLong(0)
        }
        if (exp != null && now >= exp) {
            reconcileOnStartup()
            return RawChunkStatus.EXPIRED to null
        }
        val stream = listStreamsForVisit(visitId).firstOrNull() ?: return RawChunkStatus.MISSING to null
        val fname = stream.chunkFilename ?: return (if (stream.rawState == "expired") RawChunkStatus.EXPIRED else RawChunkStatus.MISSING) to null
        if (stream.rawState != "available") {
            return when (stream.rawState) {
                "expired" -> RawChunkStatus.EXPIRED
                "corrupt" -> RawChunkStatus.CORRUPT
                else -> RawChunkStatus.MISSING
            } to null
        }
        val res = chunks.verifyAndRead(fname, stream.chunkBytes, stream.chunkSha256)
        if (res.first != RawChunkStatus.AVAILABLE) {
            dbWrite().update(
                "streams",
                ContentValues().apply { put("raw_state", res.first.name.lowercase()) },
                "stream_id = ?",
                arrayOf(stream.streamId)
            )
        }
        return res
    }

    fun reconcileOnStartup(): ReconcileReport {
        val now = clockWallMs()
        val db = dbWrite()
        var pendingCleared = 0
        var expiredMarked = 0
        var missingMarked = 0
        var corruptMarked = 0

        // 1. Retry queued deletions.
        val pending = mutableListOf<Pair<String, String>>()
        db.rawQuery("SELECT file_id, filename FROM pending_file_deletes", null).use { c ->
            while (c.moveToNext()) pending.add(c.getString(0) to c.getString(1))
        }
        for ((id, fname) in pending) {
            if (chunks.deleteFile(fname)) {
                db.delete("pending_file_deletes", "file_id = ?", arrayOf(id))
                pendingCleared++
            }
        }

        // 2. Enforce 24-hour opt-in raw expiry (preserve summaries and bins!).
        val toExpire = mutableListOf<Pair<String, String?>>()
        db.rawQuery(
            """
            SELECT s.stream_id, s.chunk_filename FROM streams s
            JOIN visits v ON v.visit_id = s.visit_id
            WHERE s.raw_state = 'available' AND v.raw_expires_wall_ms IS NOT NULL AND v.raw_expires_wall_ms <= ?
            """.trimIndent(),
            arrayOf(now.toString())
        ).use { c ->
            while (c.moveToNext()) toExpire.add(c.getString(0) to if (c.isNull(1)) null else c.getString(1))
        }
        for ((streamId, fname) in toExpire) {
            db.beginTransaction()
            try {
                if (fname != null) {
                    db.insertOrThrow("pending_file_deletes", null, ContentValues().apply {
                        put("file_id", "del_${UUID.randomUUID().toString().replace("-", "").take(10)}")
                        put("filename", fname)
                        put("queued_wall_ms", now)
                    })
                }
                db.update(
                    "streams",
                    ContentValues().apply {
                        put("raw_state", "expired")
                        putNull("chunk_filename")
                        putNull("chunk_bytes")
                        putNull("chunk_sha256")
                    },
                    "stream_id = ?",
                    arrayOf(streamId)
                )
                db.setTransactionSuccessful()
                expiredMarked++
            } finally {
                db.endTransaction()
            }
        }
        // Flush any newly queued expired chunk deletes.
        val afterExp = mutableListOf<Pair<String, String>>()
        db.rawQuery("SELECT file_id, filename FROM pending_file_deletes", null).use { c ->
            while (c.moveToNext()) afterExp.add(c.getString(0) to c.getString(1))
        }
        for ((id, fname) in afterExp) {
            if (chunks.deleteFile(fname)) {
                db.delete("pending_file_deletes", "file_id = ?", arrayOf(id))
                pendingCleared++
            }
        }

        // 3. Reconcile remaining referenced chunks against lengths and SHA-256 digests.
        val referenced = mutableSetOf<String>()
        val activeStreams = mutableListOf<Triple<String, String, Pair<Long?, String?>>>()
        db.rawQuery(
            "SELECT stream_id, chunk_filename, chunk_bytes, chunk_sha256 FROM streams WHERE chunk_filename IS NOT NULL AND raw_state = 'available'",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val fname = c.getString(1)
                referenced.add(fname)
                activeStreams.add(
                    Triple(
                        c.getString(0),
                        fname,
                        (if (c.isNull(2)) null else c.getLong(2)) to (if (c.isNull(3)) null else c.getString(3))
                    )
                )
            }
        }
        for ((streamId, fname, meta) in activeStreams) {
            val (status, _) = chunks.verifyAndRead(fname, meta.first, meta.second)
            if (status != RawChunkStatus.AVAILABLE) {
                db.update(
                    "streams",
                    ContentValues().apply { put("raw_state", status.name.lowercase()) },
                    "stream_id = ?",
                    arrayOf(streamId)
                )
                if (status == RawChunkStatus.MISSING) missingMarked++ else corruptMarked++
            }
        }

        // 4. Delete unreferenced `.flch` and abandoned `.tmp` files under owned directory.
        val orphans = chunks.reclaimOrphans(referenced)
        return ReconcileReport(pendingCleared, orphans, expiredMarked, missingMarked, corruptMarked)
    }

    fun eraseVisit(visitId: String, fault: CommitFault = CommitFault.NONE): Boolean {
        val db = dbWrite()
        val now = clockWallMs()
        db.beginTransaction()
        try {
            val pointId: String?
            val readingIds = mutableListOf<String>()
            val files = mutableListOf<String>()
            pointId = db.rawQuery("SELECT point_id FROM visits WHERE visit_id = ?", arrayOf(visitId)).use { c ->
                if (!c.moveToFirst()) null else c.getString(0)
            } ?: return false

            db.rawQuery("SELECT reading_id FROM readings WHERE visit_id = ?", arrayOf(visitId)).use { c ->
                while (c.moveToNext()) readingIds.add(c.getString(0))
            }
            db.rawQuery("SELECT chunk_filename FROM streams WHERE visit_id = ? AND chunk_filename IS NOT NULL", arrayOf(visitId)).use { c ->
                while (c.moveToNext()) files.add(c.getString(0))
            }
            // Invalidate dependent comparisons referencing any deleted reading.
            val allComps = listComparisons(includeInvalidated = false)
            for (comp in allComps) {
                val hits = readingIds.any { it in comp.baselineReadingIds || it in comp.referenceReadingIds || it == comp.currentReadingId }
                if (hits) {
                    db.update("comparisons", ContentValues().apply { put("invalidated", 1) }, "comparison_id = ?", arrayOf(comp.comparisonId))
                }
            }
            // Invalidate dependent estimates whose support includes this visit's point.
            db.rawQuery("SELECT estimate_id, support_point_ids_json FROM estimates WHERE invalidated = 0", null).use { c ->
                while (c.moveToNext()) {
                    val estId = c.getString(0)
                    val supports = parseStringList(c.getString(1))
                    if (pointId in supports) {
                        db.update("estimates", ContentValues().apply { put("invalidated", 1) }, "estimate_id = ?", arrayOf(estId))
                    }
                }
            }
            for (f in files) {
                db.insertOrThrow("pending_file_deletes", null, ContentValues().apply {
                    put("file_id", "del_${UUID.randomUUID().toString().replace("-", "").take(10)}")
                    put("filename", f)
                    put("queued_wall_ms", now)
                })
            }
            db.delete("visits", "visit_id = ?", arrayOf(visitId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (fault == CommitFault.INTERRUPTED_DELETE_AFTER_QUEUE) {
            return true
        }
        reconcileOnStartup()
        return true
    }

    fun eraseRoom(roomId: String): Boolean {
        val db = dbWrite()
        val now = clockWallMs()
        db.beginTransaction()
        try {
            val files = mutableListOf<String>()
            db.rawQuery(
                "SELECT s.chunk_filename FROM streams s JOIN visits v ON v.visit_id = s.visit_id WHERE v.room_id = ? AND s.chunk_filename IS NOT NULL",
                arrayOf(roomId)
            ).use { c ->
                while (c.moveToNext()) files.add(c.getString(0))
            }
            for (f in files) {
                db.insertOrThrow("pending_file_deletes", null, ContentValues().apply {
                    put("file_id", "del_${UUID.randomUUID().toString().replace("-", "").take(10)}")
                    put("filename", f)
                    put("queued_wall_ms", now)
                })
            }
            val deleted = db.delete("rooms", "room_id = ?", arrayOf(roomId))
            db.setTransactionSuccessful()
            if (deleted == 0) return false
        } finally {
            db.endTransaction()
        }
        reconcileOnStartup()
        return true
    }

    fun eraseAll(diaryStore: DiaryStore? = null) {
        val db = dbWrite()
        val now = clockWallMs()
        db.beginTransaction()
        try {
            db.rawQuery("SELECT chunk_filename FROM streams WHERE chunk_filename IS NOT NULL", null).use { c ->
                while (c.moveToNext()) {
                    db.insertOrThrow("pending_file_deletes", null, ContentValues().apply {
                        put("file_id", "del_${UUID.randomUUID().toString().replace("-", "").take(10)}")
                        put("filename", c.getString(0))
                        put("queued_wall_ms", now)
                    })
                }
            }
            db.delete("comparisons", null, null)
            db.delete("estimates", null, null)
            db.delete("rooms", null, null)
            db.delete("imported_packages", null, null)
            db.delete("device_profiles", null, null)
            diaryStore?.eraseAllInTransaction(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        reconcileOnStartup()
    }

    private fun parseStringList(json: String): List<String> = try {
        val wrapped = StrictJson.parseObject("{\"a\":$json}")
        @Suppress("UNCHECKED_CAST")
        (wrapped["a"] as? List<Any?>)?.filterIsInstance<String>() ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    companion object {
        const val RAW_RETENTION_MS = 24L * 60L * 60L * 1000L
        const val BIN_WIDTH_NS = 1_000_000_000L // coarse 1 s bins; empty bins remain absent

        fun computeCoarseBins(sampleBytes: ByteArray, sampleCount: Int, binWidthNs: Long): List<RawBinRecord> {
            if (sampleCount <= 0 || sampleBytes.size < sampleCount * 24) return emptyList()
            val buf = ByteBuffer.wrap(sampleBytes).order(ByteOrder.nativeOrder())
            val buckets = sortedMapOf<Int, MutableList<Double>>()
            for (i in 0 until sampleCount) {
                val ns = buf.long
                val x = buf.float.toDouble()
                val y = buf.float.toDouble()
                val z = buf.float.toDouble()
                buf.int // accuracy
                if (!x.isFinite() || !y.isFinite() || !z.isFinite() || ns < 0) continue
                val norm = sqrt(x * x + y * y + z * z)
                val binIdx = (ns / binWidthNs).toInt()
                buckets.getOrPut(binIdx) { mutableListOf() }.add(norm)
            }
            return buckets.map { (binIdx, vals) ->
                vals.sort()
                val mid = vals.size / 2
                val med = if (vals.size % 2 == 1) vals[mid] else 0.5 * (vals[mid - 1] + vals[mid])
                RawBinRecord(
                    streamId = "",
                    binIdx = binIdx,
                    startNs = binIdx * binWidthNs,
                    endNs = (binIdx + 1) * binWidthNs,
                    sampleCount = vals.size,
                    minVal = vals.first(),
                    medianVal = med,
                    maxVal = vals.last()
                )
            }
        }
    }
}
