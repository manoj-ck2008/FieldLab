package dev.fieldlab.probe.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.evidence.ChannelDecision
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.QualificationLevel
import dev.fieldlab.probe.evidence.ReviewedVisitBundle
import dev.fieldlab.probe.evidence.StreamQualityFacts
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

data class VisitContextRecord(
    val visitId: String,
    val attemptId: String,
    val stopId: String?,
    val passId: String?,
    val lineageId: String,
    val sourceSeq: Long?,
    val localCommitSeq: Long,
    val orientation: String,
    val handsetMarker: String,
    val heightMm: Int?,
    val heightConvention: String,
    val mounting: String,
    val surfaceLabel: String,
    val conditionsJson: String,
    val policyRev: String,
    val settingsRev: Int,
    val contextKnown: Boolean,
    val legacyAmbiguous: Boolean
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

data class ChannelDecisionRecord(
    val readingId: String,
    val policyRev: String,
    val qualification: QualificationLevel,
    val mapOk: Boolean,
    val baselineOk: Boolean,
    val referenceOk: Boolean,
    val fitOk: Boolean,
    val reasons: List<String>,
    val coverageFrac: Double?,
    val motionStatus: String,
    val supportProvenance: String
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

data class ChannelObservationRecord(
    val observationId: String,
    val visitId: String?,
    val passId: String?,
    val channelKind: String,
    val label: String,
    val unit: String,
    val clockDomain: String,
    val eventNs: Long?,
    val receiptNs: Long?,
    val valuePrimary: Double?,
    val valueSecondary: Double?,
    val eligible: Boolean,
    val reason: String?,
    val metadataJson: String,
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
 * Single serialized SQLite writer & repository enforcing W02/W03 identity, per-channel eligibility,
 * atomic chunk + DB commit, operation receipts, crash recovery, cascade invalidation, and deletion.
 */
class VisitStore(
    private val dbHelper: FieldLabDatabase,
    val chunks: RawChunkStore,
    val writeLock: Any = Any(),
    private val defaultProfileProvider: ((SQLiteDatabase) -> DeviceProfileSpec)? = null,
    private val clockWallMs: () -> Long = { System.currentTimeMillis() }
) : VisitSaveSink {

    enum class CommitFault {
        NONE,
        BEFORE_CHUNK_RENAME,
        AFTER_RENAME_BEFORE_DB_COMMIT,
        DURING_DB_TRANSACTION,
        AFTER_DB_COMMIT_SIMULATED_RETRY,
        INTERRUPTED_DELETE_AFTER_QUEUE
    }

    internal fun dbWrite(): SQLiteDatabase = dbHelper.writableDatabase
    internal fun dbRead(): SQLiteDatabase = dbHelper.readableDatabase

    internal fun nextSequenceLocked(db: SQLiteDatabase, key: String): Long {
        val current = db.rawQuery("SELECT next_val FROM local_sequences WHERE seq_key = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 1L
        }
        db.insertWithOnConflict(
            "local_sequences",
            null,
            ContentValues().apply {
                put("seq_key", key)
                put("next_val", current + 1L)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return current
    }

    internal fun ensureDeviceProfileInTx(db: SQLiteDatabase, spec: DeviceProfileSpec, nowWallMs: Long) {
        db.insertWithOnConflict(
            "device_profiles",
            null,
            ContentValues().apply {
                put("profile_id", spec.profileId)
                put("build_family", spec.buildFamily)
                put("api_level", spec.apiLevel)
                put("os_family", spec.osFamily)
                put("sensors_json", spec.sensorsJson)
                put("verified", if (spec.verified) 1 else 0)
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
        db.insertWithOnConflict(
            "device_profile_revs",
            null,
            ContentValues().apply {
                put("profile_id", spec.profileId)
                put("profile_rev", spec.profileRev)
                put("lineage_id", spec.lineageId)
                put("api_level", spec.apiLevel)
                put("build_family", spec.buildFamily)
                put("sensor_fingerprint", spec.sensorFingerprint)
                put("config_json", spec.sensorsJson)
                put("verified", if (spec.verified) 1 else 0)
                put("created_wall_ms", nowWallMs)
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    fun ensureDeviceProfile(
        profileId: String,
        buildFamily: String,
        apiLevel: Int,
        osFamily: String,
        sensorsJson: String,
        verified: Boolean,
        lineageId: String = "lin_$profileId"
    ) = synchronized(writeLock) {
        val db = dbWrite()
        db.beginTransaction()
        try {
            ensureDeviceProfileInTx(
                db,
                DeviceProfileSpec(
                    profileId = profileId,
                    profileRev = 1,
                    lineageId = lineageId,
                    buildFamily = buildFamily,
                    apiLevel = apiLevel,
                    osFamily = osFamily,
                    sensorFingerprint = RawChunkStore.sha256Hex("$profileId|$sensorsJson".toByteArray()).take(16),
                    sensorsJson = sensorsJson,
                    verified = verified
                ),
                clockWallMs()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun createRoom(
        alias: String,
        isGrid: Boolean,
        heightConvention: String = "table-height",
        roomId: String = "rm_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): RoomRecord = synchronized(writeLock) {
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
        RoomRecord(roomId, alias, isGrid, heightConvention, 1, now)
    }

    fun renameRoomAlias(roomId: String, newAlias: String) = synchronized(writeLock) {
        val updated = dbWrite().update(
            "rooms",
            ContentValues().apply { put("alias", newAlias) },
            "room_id = ?",
            arrayOf(roomId)
        )
        require(updated == 1) { "Room not found: $roomId" }
    }

    fun createGeometryRevision(roomId: String, note: String): Int = synchronized(writeLock) {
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
            next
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
    ): PointRecord = synchronized(writeLock) {
        val db = dbWrite()
        db.rawQuery(
            "SELECT point_id, x, y FROM points WHERE room_id = ? AND geometry_rev = ? AND label = ?",
            arrayOf(roomId, geometryRev.toString(), label)
        ).use { c ->
            if (c.moveToFirst()) {
                val existingId = c.getString(0)
                val ex = if (c.isNull(1)) x else c.getInt(1)
                val ey = if (c.isNull(2)) y else c.getInt(2)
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
                return PointRecord(existingId, roomId, geometryRev, label, ex, ey, zone, accessible, role, inaccessibleReason)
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
        PointRecord(pointId, roomId, geometryRev, label, x, y, zone, accessible, role, inaccessibleReason)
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

    fun ensureDenseGrid(roomId: String, geometryRev: Int, size: Int): List<PointRecord> {
        require(size == 5 || size == 9) { "Dense grid size must be 5 or 9" }
        val refX = size / 2
        val refY = size / 2
        val out = mutableListOf<PointRecord>()
        for (y in 0 until size) {
            for (x in 0 until size) {
                val label = "${('A'.code + x).toChar()}${y + 1}"
                val role = if (x == refX && y == refY) "reference" else "measured"
                out.add(upsertPoint(roomId, geometryRev, label, x, y, zone = 0, accessible = true, role = role))
            }
        }
        return out
    }

    fun ensureSession(record: SessionRecord) = synchronized(writeLock) {
        insertSessionInTx(dbWrite(), record)
    }

    internal fun insertSessionInTx(db: SQLiteDatabase, record: SessionRecord) {
        db.insertWithOnConflict(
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

    override fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult {
        val motion = MagneticQuality.screenMotion(frozen.imuSamples, frozen.recordStartNs, frozen.recordEndNs)
        val profile = synchronized(writeLock) {
            defaultProfileProvider?.invoke(dbWrite()) ?: fallbackLocalProfile(dbWrite(), "local_default", verified = false)
        }
        val bundle = EligibilityPolicy.evaluate(
            request = frozen.request,
            native = analysis,
            motion = motion,
            streamFacts = StreamQualityFacts.fromFrozen(frozen),
            profileVerified = profile.verified
        )
        return commitReviewedVisit(
            frozen = frozen,
            bundle = bundle,
            profile = profile,
            buildVersion = "0.3-local",
            role = frozen.request.passRole
        )
    }

    /**
     * Legacy compatibility entry point (preserved for existing P03/W02 tests) routed through
     * the single transactional commit path with unique per-attempt sessions and actual API level.
     */
    fun commitVisit(
        frozen: FrozenVisit,
        analysis: AnalysisResult,
        visitId: String,
        profileId: String,
        buildVersion: String,
        role: String,
        decision: String,
        decisionReason: String? = null,
        passDirection: String = frozen.request.passDirection,
        fault: CommitFault = CommitFault.NONE,
        motionPolicy: MotionPolicy = MotionPolicy(),
        profileVerified: Boolean = true
    ): SaveResult {
        val motion = MagneticQuality.screenMotion(frozen.imuSamples, frozen.recordStartNs, frozen.recordEndNs, motionPolicy)
        val evaluated = EligibilityPolicy.evaluate(
            request = frozen.request,
            native = analysis,
            motion = motion,
            streamFacts = StreamQualityFacts.fromFrozen(frozen),
            profileVerified = profileVerified
        )
        val effectiveBundle = evaluated.copy(
            visitDecision = decision,
            visitReason = decisionReason ?: evaluated.visitReason
        )
        val profile = synchronized(writeLock) {
            fallbackLocalProfile(dbWrite(), profileId, verified = profileVerified)
        }
        return commitReviewedVisit(
            frozen = frozen,
            bundle = effectiveBundle,
            profile = profile,
            buildVersion = buildVersion,
            role = role,
            visitIdOverride = visitId,
            passDirectionOverride = passDirection,
            fault = fault
        )
    }

    /**
     * Single authoritative W03 commit path.
     * Stages opted-in raw bytes first, then writes profile, unique session, visit, visit_context,
     * stream, stream_diagnostics, coarse bins, readings, channel_decisions, motion_windows,
     * optional vibration observation, pass_stops/passes update, and operation_receipts in ONE transaction.
     */
    fun commitReviewedVisit(
        frozen: FrozenVisit,
        bundle: ReviewedVisitBundle,
        profile: DeviceProfileSpec,
        buildVersion: String,
        role: String = frozen.request.passRole,
        visitIdOverride: String? = null,
        passDirectionOverride: String? = null,
        fault: CommitFault = CommitFault.NONE
    ): SaveResult = synchronized(writeLock) {
        val visitId = visitIdOverride ?: "vt_${frozen.request.attemptId}"
        val operationId = "op_visit_${frozen.request.attemptId}_$visitId"
        val sampleBytes = frozen.copySampleBytes()
        val sampleHash = RawChunkStore.sha256Hex(sampleBytes)
        val canonicalDigest = RawChunkStore.sha256Hex(
            buildString {
                append(sampleHash).append('|')
                append(frozen.request.roomId).append('|').append(frozen.request.geometryRevision).append('|')
                append(frozen.request.pointId).append('|').append(frozen.request.passId).append('|')
                append(frozen.request.stopId).append('|').append(frozen.request.pose.orientationLabel).append('|')
                append(frozen.request.pose.handsetMarker).append('|').append(frozen.request.pose.heightMm).append('|')
                append(frozen.request.retention.name).append('|').append(bundle.policyRevision).append('|')
                append(bundle.visitDecision).append('|').append(bundle.analysis.algorithmRevision)
            }.toByteArray()
        )

        // 1. Operation receipt lookup takes precedence over stale pass revision (W03.1).
        dbRead().rawQuery(
            "SELECT content_digest, committed_id, pass_revision FROM operation_receipts WHERE operation_id = ?",
            arrayOf(operationId)
        ).use { c ->
            if (c.moveToFirst()) {
                val existingDigest = c.getString(0)
                val committedId = c.getString(1)
                val committedPassRev = if (c.isNull(2)) null else c.getInt(2)
                return@synchronized if (existingDigest == canonicalDigest) {
                    SaveResult.Committed(committedId, deduplicated = true, passRevision = committedPassRev)
                } else {
                    SaveResult.Failed("operation_digest_conflict", retryable = false)
                }
            }
        }
        // Also check direct visit_id idempotency for legacy callers.
        dbRead().rawQuery("SELECT content_hash FROM visits WHERE visit_id = ?", arrayOf(visitId)).use { c ->
            if (c.moveToFirst()) {
                val existingHash = c.getString(0)
                return@synchronized if (existingHash == sampleHash) {
                    SaveResult.Committed(visitId, deduplicated = true)
                } else {
                    SaveResult.Failed("visit_id_conflict", retryable = false)
                }
            }
        }

        val now = clockWallMs()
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
                return@synchronized SaveResult.Failed(t.message ?: "chunk_write_failed", retryable = true)
            }
        } else if (fault == CommitFault.BEFORE_CHUNK_RENAME || fault == CommitFault.AFTER_RENAME_BEFORE_DB_COMMIT) {
            return@synchronized SaveResult.Failed("injected_fault_${fault.name.lowercase()}", retryable = true)
        }

        val bins = computeCoarseBins(sampleBytes, frozen.sampleCount, BIN_WIDTH_NS)
        val uniqueSessionId = "sess_${visitId}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val direction = passDirectionOverride ?: frozen.request.passDirection
        val normalizedRole = normalizeVisitRole(role)
        val db = dbWrite()
        var newPassRevision: Int? = null

        db.beginTransaction()
        try {
            // Check expected pass revision inside transaction before any mutation.
            val passId = frozen.request.passId
            val expectedRev = frozen.request.expectedPassRevision
            if (passId != null && expectedRev != null) {
                val curRev = db.rawQuery("SELECT revision FROM passes WHERE pass_id = ?", arrayOf(passId)).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else null
                } ?: throw IllegalStateException("pass_not_found:$passId")
                if (curRev != expectedRev) {
                    throw IllegalStateException("stale_pass_revision:expected=$expectedRev,actual=$curRev")
                }
            }

            ensureDeviceProfileInTx(db, profile, now)

            val condMap = LinkedHashMap(frozen.request.operatingConditions)
            val condJson = StrictJson.encode(condMap)
            insertSessionInTx(
                db,
                SessionRecord(
                    sessionId = uniqueSessionId,
                    roomId = frozen.request.roomId,
                    geometryRev = frozen.request.geometryRevision,
                    profileId = profile.profileId,
                    buildVersion = buildVersion,
                    settingsRev = frozen.request.settingsRevision,
                    algorithmRev = bundle.analysis.algorithmRevision,
                    mode = frozen.request.mode.name.lowercase(),
                    startNs = frozen.recordStartNs,
                    endNs = frozen.recordEndNs,
                    clockDomain = frozen.stream.clockDomain.name,
                    orientation = frozen.request.pose.orientationLabel,
                    conditionsJson = condJson,
                    passDirection = direction,
                    createdWallMs = now
                )
            )

            val attemptNum = db.rawQuery(
                "SELECT COALESCE(MAX(attempt_num), 0) + 1 FROM visits WHERE room_id = ? AND point_id = ?",
                arrayOf(frozen.request.roomId, frozen.request.pointId)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }

            db.insertOrThrow("visits", null, ContentValues().apply {
                put("visit_id", visitId)
                put("session_id", uniqueSessionId)
                put("room_id", frozen.request.roomId)
                put("geometry_rev", frozen.request.geometryRevision)
                put("point_id", frozen.request.pointId)
                put("attempt_num", attemptNum)
                put("role", normalizedRole)
                put("start_ns", frozen.recordStartNs)
                put("end_ns", frozen.recordEndNs)
                put("clock_domain", frozen.stream.clockDomain.name)
                put("decision", bundle.visitDecision)
                if (bundle.visitReason != null) put("reason", bundle.visitReason) else putNull("reason")
                put("content_hash", sampleHash)
                put("retention_policy", if (retainRaw) "raw_opt_in_24h" else "summary_only")
                if (rawExpiryMs != null) put("raw_expires_wall_ms", rawExpiryMs) else putNull("raw_expires_wall_ms")
                put("created_wall_ms", now)
            })

            val localCommitSeq = nextSequenceLocked(db, "local_commit_seq")
            val sourceSeq = nextSequenceLocked(db, "local_source_seq")
            db.insertOrThrow("visit_context", null, ContentValues().apply {
                put("visit_id", visitId)
                put("attempt_id", "${frozen.request.attemptId}_$visitId")
                if (frozen.request.stopId != null) put("stop_id", frozen.request.stopId) else putNull("stop_id")
                if (passId != null) put("pass_id", passId) else putNull("pass_id")
                put("lineage_id", profile.lineageId)
                put("source_seq", sourceSeq)
                put("local_commit_seq", localCommitSeq)
                put("orientation", frozen.request.pose.orientationLabel)
                put("handset_marker", frozen.request.pose.handsetMarker)
                val heightMm = frozen.request.pose.heightMm ?: frozen.request.pose.heightCm?.times(10)
                if (heightMm != null) put("height_mm", heightMm) else putNull("height_mm")
                put("height_convention", frozen.request.pose.heightConvention)
                put("mounting", frozen.request.pose.mounting)
                put("surface_label", frozen.request.pose.surfaceLabel)
                put("conditions_json", condJson)
                put("policy_rev", bundle.policyRevision)
                put("settings_rev", frozen.request.settingsRevision)
                put("context_known", 1)
                put("legacy_ambiguous", 0)
            })

            val streamId = "st_${visitId}_mag"
            val accSummary = StrictJson.encode(
                linkedMapOf(
                    "unreliable_count" to bundle.analysis.unreliableCount,
                    "unknown_count" to bundle.analysis.unknownAccuracyCount,
                    "min_accuracy" to bundle.analysis.minAccuracy,
                    "max_accuracy" to bundle.analysis.maxAccuracy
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

            val sf = bundle.streamFacts
            db.insertOrThrow("stream_diagnostics", null, ContentValues().apply {
                put("stream_id", streamId)
                put("source_type", frozen.stream.streamType)
                putNull("max_range")
                put("min_accuracy", bundle.analysis.minAccuracy)
                put("max_accuracy", bundle.analysis.maxAccuracy)
                put("dropped_count", sf.droppedMagCount)
                put("clipped_count", bundle.motion.windows.count { it.reasons.contains("imu_clip_or_nonfinite") })
                put("late_count", sf.lateMagCount)
                put("backward_receipt_count", sf.backwardReceiptCount)
                if (sf.firstEventRelNs != null) put("first_event_ns", sf.firstEventRelNs) else putNull("first_event_ns")
                if (sf.lastEventRelNs != null) put("last_event_ns", sf.lastEventRelNs) else putNull("last_event_ns")
                put("clock_domain", frozen.stream.clockDomain.name)
                if (sf.minReceiptLatencyNs != null) put("min_receipt_latency_ns", sf.minReceiptLatencyNs) else putNull("min_receipt_latency_ns")
                if (sf.maxReceiptLatencyNs != null) put("max_receipt_latency_ns", sf.maxReceiptLatencyNs) else putNull("max_receipt_latency_ns")
                put("imu_overflowed", if (sf.imuOverflowed) 1 else 0)
                put("dropped_imu_count", sf.droppedImuCount)
                put("optional_failures_json", StrictJson.encode(sf.optionalStreamFailures))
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

            for ((idx, ch) in bundle.channels.withIndex()) {
                val rId = "rd_${visitId}_$idx"
                validateFiniteIfPresent(ch.value, ch.quantity)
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
                        reason = ch.primaryReason,
                        processingRev = bundle.analysis.algorithmRevision
                    )
                )
                insertChannelDecisionInTx(db, rId, bundle.policyRevision, ch)
            }

            for (w in bundle.motion.windows) {
                db.insertOrThrow("motion_windows", null, ContentValues().apply {
                    put("visit_id", visitId)
                    put("window_idx", w.windowIndex)
                    put("start_ns", w.startNs)
                    put("end_ns", w.endNs)
                    put("accel_count", w.accelCount)
                    put("gyro_count", w.gyroCount)
                    if (w.accelNormSpreadMs2 != null) put("accel_norm_spread", w.accelNormSpreadMs2) else putNull("accel_norm_spread")
                    if (w.gravityShiftDeg != null) put("gravity_shift_deg", w.gravityShiftDeg) else putNull("gravity_shift_deg")
                    if (w.gyroRmsRadS != null) put("gyro_rms", w.gyroRmsRadS) else putNull("gyro_rms")
                    if (w.gyroPeakRadS != null) put("gyro_peak", w.gyroPeakRadS) else putNull("gyro_peak")
                    if (w.accelResidualRmsMs2 != null) put("accel_residual_rms", w.accelResidualRmsMs2) else putNull("accel_residual_rms")
                    put("status", w.status.name.lowercase())
                    put("reasons_json", StrictJson.encode(w.reasons))
                })
            }

            // Persist optional stationary vibration summary (W11 / P07.02).
            bundle.vibrationDecision?.let { vib ->
                db.insertOrThrow("channel_observations", null, ContentValues().apply {
                    put("observation_id", "obs_vib_$visitId")
                    put("visit_id", visitId)
                    if (passId != null) put("pass_id", passId) else putNull("pass_id")
                    put("channel_kind", "vibration")
                    put("label", "stationary_vibration_rms")
                    put("unit", vib.unit)
                    put("clock_domain", frozen.stream.clockDomain.name)
                    put("event_ns", frozen.recordStartNs)
                    put("receipt_ns", frozen.finishReceiptNs)
                    if (vib.value != null) put("value_primary", vib.value) else putNull("value_primary")
                    putNull("value_secondary")
                    put("eligible", if (vib.value != null) 1 else 0)
                    if (vib.primaryReason != null) put("reason", vib.primaryReason) else putNull("reason")
                    put(
                        "metadata_json",
                        StrictJson.encode(
                            linkedMapOf(
                                "mounting" to frozen.request.pose.mounting,
                                "surface" to frozen.request.pose.surfaceLabel,
                                "orientation" to frozen.request.pose.orientationLabel,
                                "policy_rev" to bundle.motion.policyRevision,
                                "accepted_windows" to bundle.motion.windows.count { it.accelResidualRmsMs2 != null }
                            )
                        )
                    )
                    put("created_wall_ms", now)
                })
            }

            // Atomically update pass_stops selection and bump pass revision if bound to a pass stop.
            val stopId = frozen.request.stopId
            if (passId != null && stopId != null) {
                newPassRevision = updateStopOnVisitCommitInTx(
                    db = db,
                    passId = passId,
                    stopId = stopId,
                    visitId = visitId,
                    decision = bundle.visitDecision,
                    reason = bundle.visitReason,
                    localSeq = localCommitSeq
                )
            }

            if (fault == CommitFault.DURING_DB_TRANSACTION) {
                throw IllegalStateException("Injected fault: DURING_DB_TRANSACTION")
            }

            db.insertOrThrow("operation_receipts", null, ContentValues().apply {
                put("operation_id", operationId)
                put("operation_kind", "visit_commit")
                put("content_digest", canonicalDigest)
                put("committed_id", visitId)
                if (newPassRevision != null) put("pass_revision", newPassRevision) else putNull("pass_revision")
                put("created_wall_ms", now)
            })

            db.setTransactionSuccessful()
        } catch (t: Throwable) {
            return@synchronized SaveResult.Failed(t.message ?: "db_commit_failed", retryable = true)
        } finally {
            db.endTransaction()
        }

        if (fault == CommitFault.AFTER_DB_COMMIT_SIMULATED_RETRY) {
            return@synchronized commitReviewedVisit(
                frozen = frozen,
                bundle = bundle,
                profile = profile,
                buildVersion = buildVersion,
                role = role,
                visitIdOverride = visitId,
                passDirectionOverride = passDirectionOverride,
                fault = CommitFault.NONE
            )
        }
        SaveResult.Committed(visitId, deduplicated = false, passRevision = newPassRevision)
    }

    internal fun insertChannelDecisionInTx(
        db: SQLiteDatabase,
        readingId: String,
        policyRev: String,
        ch: ChannelDecision
    ) {
        db.insertWithOnConflict(
            "channel_decisions",
            null,
            ContentValues().apply {
                put("reading_id", readingId)
                put("policy_rev", policyRev)
                put("qualification", ch.qualification.name.lowercase())
                put("map_ok", if (ch.mapEligible) 1 else 0)
                put("baseline_ok", if (ch.baselineEligible) 1 else 0)
                put("reference_ok", if (ch.referenceEligible) 1 else 0)
                put("fit_ok", if (ch.fitEligible) 1 else 0)
                put("reasons_json", StrictJson.encode(ch.reasons))
                if (ch.coverageFraction != null) put("coverage_frac", ch.coverageFraction) else putNull("coverage_frac")
                put("motion_status", ch.motionStatus.name.lowercase())
                put("support_provenance", ch.supportProvenance)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    internal fun updateStopOnVisitCommitInTx(
        db: SQLiteDatabase,
        passId: String,
        stopId: String,
        visitId: String,
        decision: String,
        reason: String?,
        localSeq: Long
    ): Int {
        val currentState = db.rawQuery(
            "SELECT state, selected_visit_id FROM pass_stops WHERE stop_id = ? AND pass_id = ?",
            arrayOf(stopId, passId)
        ).use { c ->
            require(c.moveToFirst()) { "stop_not_found:$stopId" }
            c.getString(0) to if (c.isNull(1)) null else c.getString(1)
        }
        if (decision == "accepted") {
            db.update(
                "pass_stops",
                ContentValues().apply {
                    put("state", "completed")
                    put("selected_visit_id", visitId)
                    if (reason != null) put("reason", reason) else putNull("reason")
                },
                "stop_id = ?",
                arrayOf(stopId)
            )
        } else if (currentState.first != "completed") {
            db.update(
                "pass_stops",
                ContentValues().apply {
                    put("state", "rejected_only")
                    put("selected_visit_id", visitId)
                    put("reason", reason ?: "rejected")
                },
                "stop_id = ?",
                arrayOf(stopId)
            )
        }
        return refreshPassStatusAndBumpRevisionInTx(db, passId, localSeq)
    }

    internal fun refreshPassStatusAndBumpRevisionInTx(db: SQLiteDatabase, passId: String, localSeq: Long): Int {
        var total = 0
        var completed = 0
        var unresolved = 0
        db.rawQuery("SELECT state FROM pass_stops WHERE pass_id = ?", arrayOf(passId)).use { c ->
            while (c.moveToNext()) {
                total++
                when (c.getString(0)) {
                    "completed" -> completed++
                    "pending", "rejected_only" -> unresolved++
                }
            }
        }
        val curRev = db.rawQuery("SELECT revision, status FROM passes WHERE pass_id = ?", arrayOf(passId)).use { c ->
            require(c.moveToFirst()) { "pass_not_found:$passId" }
            c.getInt(0) to c.getString(1)
        }
        val nextRev = curRev.first + 1
        val nextStatus = when {
            curRev.second == "cancelled" -> "cancelled"
            total > 0 && unresolved == 0 && completed == total -> "complete"
            total > 0 && unresolved == 0 -> "partial"
            else -> "active"
        }
        db.update(
            "passes",
            ContentValues().apply {
                put("revision", nextRev)
                put("status", nextStatus)
                if (nextStatus == "complete" || nextStatus == "partial") {
                    put("ended_seq", localSeq)
                }
            },
            "pass_id = ?",
            arrayOf(passId)
        )
        return nextRev
    }

    /**
     * Atomically records an inaccessible/blocked point visit (F05):
     * ensures parent profile + unique minimal session exist inside the same transaction so
     * blocking the first stop in an empty room never causes an FK error or partial point edit.
     */
    fun recordInaccessiblePointVisit(
        sessionId: String,
        roomId: String,
        geometryRev: Int,
        pointId: String,
        reason: String,
        nowNs: Long,
        passId: String? = null,
        stopId: String? = null,
        expectedPassRevision: Int? = null
    ): String = synchronized(writeLock) {
        val visitId = "vt_inacc_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val uniqueSess = "sess_${visitId}"
        val now = clockWallMs()
        val db = dbWrite()
        db.beginTransaction()
        try {
            if (passId != null && expectedPassRevision != null) {
                val curRev = db.rawQuery("SELECT revision FROM passes WHERE pass_id = ?", arrayOf(passId)).use { c ->
                    require(c.moveToFirst()) { "pass_not_found:$passId" }
                    c.getInt(0)
                }
                require(curRev == expectedPassRevision) { "stale_pass_revision" }
            }

            val profile = defaultProfileProvider?.invoke(db) ?: fallbackLocalProfile(db, "local_default", verified = false)
            ensureDeviceProfileInTx(db, profile, now)
            insertSessionInTx(
                db,
                SessionRecord(
                    sessionId = uniqueSess,
                    roomId = roomId,
                    geometryRev = geometryRev,
                    profileId = profile.profileId,
                    buildVersion = "0.3-local",
                    settingsRev = 1,
                    algorithmRev = "manual-1",
                    mode = "inaccessible",
                    startNs = nowNs,
                    endNs = nowNs,
                    clockDomain = "ELAPSED_REALTIME_NS",
                    orientation = "not_applicable",
                    conditionsJson = "{}",
                    passDirection = "inaccessible",
                    createdWallMs = now
                )
            )

            val attemptNum = db.rawQuery(
                "SELECT COALESCE(MAX(attempt_num), 0) + 1 FROM visits WHERE room_id = ? AND point_id = ?",
                arrayOf(roomId, pointId)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }

            db.insertOrThrow("visits", null, ContentValues().apply {
                put("visit_id", visitId)
                put("session_id", uniqueSess)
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
                put("content_hash", RawChunkStore.sha256Hex("inaccessible:$pointId:$reason:$nowNs".toByteArray()))
                put("retention_policy", "summary_only")
                putNull("raw_expires_wall_ms")
                put("created_wall_ms", now)
            })

            val commitSeq = nextSequenceLocked(db, "local_commit_seq")
            val sourceSeq = nextSequenceLocked(db, "local_source_seq")
            db.insertOrThrow("visit_context", null, ContentValues().apply {
                put("visit_id", visitId)
                put("attempt_id", "att_$visitId")
                if (stopId != null) put("stop_id", stopId) else putNull("stop_id")
                if (passId != null) put("pass_id", passId) else putNull("pass_id")
                put("lineage_id", profile.lineageId)
                put("source_seq", sourceSeq)
                put("local_commit_seq", commitSeq)
                put("orientation", "not_applicable")
                put("handset_marker", "not_applicable")
                putNull("height_mm")
                put("height_convention", "not_applicable")
                put("mounting", "not_applicable")
                put("surface_label", "not_applicable")
                put("conditions_json", "{}")
                put("policy_rev", EligibilityPolicy.DEFAULT_POLICY_REV)
                put("settings_rev", 1)
                put("context_known", 1)
                put("legacy_ambiguous", 0)
            })

            val rdId = "rd_${visitId}_0"
            insertReading(
                db,
                ReadingRecord(
                    readingId = rdId,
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
            db.insertOrThrow("channel_decisions", null, ContentValues().apply {
                put("reading_id", rdId)
                put("policy_rev", EligibilityPolicy.DEFAULT_POLICY_REV)
                put("qualification", "unavailable")
                put("map_ok", 0)
                put("baseline_ok", 0)
                put("reference_ok", 0)
                put("fit_ok", 0)
                put("reasons_json", StrictJson.encode(listOf(reason)))
                putNull("coverage_frac")
                put("motion_status", "not_applicable")
                put("support_provenance", "user_inaccessible")
            })

            if (passId != null && stopId != null) {
                db.update(
                    "pass_stops",
                    ContentValues().apply {
                        put("state", "blocked")
                        put("selected_visit_id", visitId)
                        put("reason", reason)
                    },
                    "stop_id = ? AND pass_id = ?",
                    arrayOf(stopId, passId)
                )
                refreshPassStatusAndBumpRevisionInTx(db, passId, commitSeq)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        visitId
    }

    fun insertReading(db: SQLiteDatabase, r: ReadingRecord) {
        validateFiniteIfPresent(r.value, r.quantity)
        validateFiniteIfPresent(r.spreadQ10, "${r.quantity}.q10")
        validateFiniteIfPresent(r.spreadQ90, "${r.quantity}.q90")
        validateFiniteIfPresent(r.mad, "${r.quantity}.mad")
        require(r.unit in ExchangeCodec.ALLOWED_UNITS) { "Unsupported unit ${r.unit} for ${r.quantity}" }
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

    fun addRecalculatedReading(r: ReadingRecord) = synchronized(writeLock) {
        insertReading(dbWrite(), r)
    }

    fun saveComparison(
        c: ComparisonRecord,
        sourceScope: String = "local",
        cutoffSeq: Long? = null,
        baselineSelection: String = "all_eligible_earlier",
        referenceScope: String = "pass_as_of",
        policyRev: String = EligibilityPolicy.DEFAULT_POLICY_REV,
        baselineMedian: Double? = null,
        mad: Double? = null,
        indexWithheldReason: String? = null,
        referenceStatus: String = "unknown",
        referenceStartVal: Double? = null,
        referenceMidVal: Double? = null,
        referenceEndVal: Double? = null,
        referenceReturnDelta: Double? = null,
        mismatchReasons: List<String> = emptyList(),
        attributionNote: String = ""
    ) = synchronized(writeLock) {
        val db = dbWrite()
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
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
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.delete("comparison_inputs", "comparison_id = ?", arrayOf(c.comparisonId))
            fun insertInput(rdId: String, kind: String, ordinal: Int) {
                val procRev = db.rawQuery("SELECT processing_rev FROM readings WHERE reading_id = ?", arrayOf(rdId)).use { cur ->
                    if (cur.moveToFirst()) cur.getString(0) else null
                } ?: return
                db.insertWithOnConflict(
                    "comparison_inputs",
                    null,
                    ContentValues().apply {
                        put("comparison_id", c.comparisonId)
                        put("source_reading_id", rdId)
                        put("source_kind", kind)
                        put("ordinal", ordinal)
                        put("processing_rev", procRev)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }
            insertInput(c.currentReadingId, "current", 0)
            c.baselineReadingIds.forEachIndexed { idx, id -> insertInput(id, "baseline", idx) }
            c.referenceReadingIds.forEachIndexed { idx, id -> insertInput(id, "reference_other", idx) }

            db.insertWithOnConflict(
                "comparison_meta",
                null,
                ContentValues().apply {
                    put("comparison_id", c.comparisonId)
                    put("source_scope", sourceScope)
                    if (cutoffSeq != null) put("cutoff_seq", cutoffSeq) else putNull("cutoff_seq")
                    put("baseline_selection", baselineSelection)
                    put("reference_scope", referenceScope)
                    put("policy_rev", policyRev)
                    if (baselineMedian != null) put("baseline_median", baselineMedian) else putNull("baseline_median")
                    if (mad != null) put("mad", mad) else putNull("mad")
                    if (indexWithheldReason != null) put("index_withheld_reason", indexWithheldReason) else putNull("index_withheld_reason")
                    put("reference_status", referenceStatus)
                    if (referenceStartVal != null) put("reference_start_val", referenceStartVal) else putNull("reference_start_val")
                    if (referenceMidVal != null) put("reference_mid_val", referenceMidVal) else putNull("reference_mid_val")
                    if (referenceEndVal != null) put("reference_end_val", referenceEndVal) else putNull("reference_end_val")
                    if (referenceReturnDelta != null) put("reference_return_delta", referenceReturnDelta) else putNull("reference_return_delta")
                    put("auto_drift_subtracted", 0)
                    put("mismatch_reasons_json", StrictJson.encode(mismatchReasons))
                    put("attribution_note", attributionNote)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveChannelObservation(obs: ChannelObservationRecord) = synchronized(writeLock) {
        dbWrite().insertWithOnConflict(
            "channel_observations",
            null,
            ContentValues().apply {
                put("observation_id", obs.observationId)
                if (obs.visitId != null) put("visit_id", obs.visitId) else putNull("visit_id")
                if (obs.passId != null) put("pass_id", obs.passId) else putNull("pass_id")
                put("channel_kind", obs.channelKind)
                put("label", obs.label)
                put("unit", obs.unit)
                put("clock_domain", obs.clockDomain)
                if (obs.eventNs != null) put("event_ns", obs.eventNs) else putNull("event_ns")
                if (obs.receiptNs != null) put("receipt_ns", obs.receiptNs) else putNull("receipt_ns")
                if (obs.valuePrimary != null) put("value_primary", obs.valuePrimary) else putNull("value_primary")
                if (obs.valueSecondary != null) put("value_secondary", obs.valueSecondary) else putNull("value_secondary")
                put("eligible", if (obs.eligible) 1 else 0)
                if (obs.reason != null) put("reason", obs.reason) else putNull("reason")
                put("metadata_json", obs.metadataJson)
                put("created_wall_ms", obs.createdWallMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun listChannelObservations(channelKind: String? = null, visitId: String? = null): List<ChannelObservationRecord> {
        val out = mutableListOf<ChannelObservationRecord>()
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (channelKind != null) {
            where.add("channel_kind = ?")
            args.add(channelKind)
        }
        if (visitId != null) {
            where.add("visit_id = ?")
            args.add(visitId)
        }
        val sql = buildString {
            append(
                """
                SELECT observation_id, visit_id, pass_id, channel_kind, label, unit, clock_domain,
                       event_ns, receipt_ns, value_primary, value_secondary, eligible, reason,
                       metadata_json, created_wall_ms
                FROM channel_observations
                """.trimIndent()
            )
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY created_wall_ms DESC")
        }
        dbRead().rawQuery(sql, if (args.isEmpty()) null else args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChannelObservationRecord(
                        observationId = c.getString(0),
                        visitId = if (c.isNull(1)) null else c.getString(1),
                        passId = if (c.isNull(2)) null else c.getString(2),
                        channelKind = c.getString(3),
                        label = c.getString(4),
                        unit = c.getString(5),
                        clockDomain = c.getString(6),
                        eventNs = if (c.isNull(7)) null else c.getLong(7),
                        receiptNs = if (c.isNull(8)) null else c.getLong(8),
                        valuePrimary = if (c.isNull(9)) null else c.getDouble(9),
                        valueSecondary = if (c.isNull(10)) null else c.getDouble(10),
                        eligible = c.getInt(11) == 1,
                        reason = if (c.isNull(12)) null else c.getString(12),
                        metadataJson = c.getString(13),
                        createdWallMs = c.getLong(14)
                    )
                )
            }
        }
        return out
    }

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
    ) = synchronized(writeLock) {
        val db = dbWrite()
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                "estimates",
                null,
                ContentValues().apply {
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
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.delete("derived_inputs", "derived_id = ? AND derived_kind = 'estimate'", arrayOf(estimateId))
            supportPointIds.forEachIndexed { idx, ptId ->
                db.insertWithOnConflict(
                    "derived_inputs",
                    null,
                    ContentValues().apply {
                        put("derived_id", estimateId)
                        put("derived_kind", "estimate")
                        put("source_id", ptId)
                        put("source_kind", "point")
                        put("role", "support")
                        put("ordinal", idx)
                        put("processing_rev", method)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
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

    fun listAllPoints(): List<PointRecord> {
        val out = mutableListOf<PointRecord>()
        dbRead().rawQuery(
            """
            SELECT point_id, room_id, geometry_rev, label, x, y, zone, accessible, role, inaccessible_reason
            FROM points ORDER BY room_id, geometry_rev, COALESCE(y, 99), COALESCE(x, 99), label
            """.trimIndent(),
            null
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
            """
            SELECT v.visit_id, v.session_id, v.room_id, v.geometry_rev, v.point_id, v.attempt_num,
                   v.role, v.start_ns, v.end_ns, v.clock_domain, v.decision, v.reason, v.content_hash,
                   v.retention_policy, v.raw_expires_wall_ms, v.created_wall_ms
            FROM visits v
            LEFT JOIN visit_context vc ON vc.visit_id = v.visit_id
            WHERE v.room_id = ?
            ORDER BY COALESCE(vc.local_commit_seq, v.rowid) DESC
            """.trimIndent()
        } else {
            """
            SELECT v.visit_id, v.session_id, v.room_id, v.geometry_rev, v.point_id, v.attempt_num,
                   v.role, v.start_ns, v.end_ns, v.clock_domain, v.decision, v.reason, v.content_hash,
                   v.retention_policy, v.raw_expires_wall_ms, v.created_wall_ms
            FROM visits v
            LEFT JOIN visit_context vc ON vc.visit_id = v.visit_id
            ORDER BY COALESCE(vc.local_commit_seq, v.rowid) DESC
            """.trimIndent()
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

    fun getVisitContext(visitId: String): VisitContextRecord? = listVisitContexts(visitId).firstOrNull()

    fun listVisitContexts(visitId: String? = null): List<VisitContextRecord> {
        val out = mutableListOf<VisitContextRecord>()
        val sql = buildString {
            append(
                """
                SELECT visit_id, attempt_id, stop_id, pass_id, lineage_id, source_seq, local_commit_seq,
                       orientation, handset_marker, height_mm, height_convention, mounting, surface_label,
                       conditions_json, policy_rev, settings_rev, context_known, legacy_ambiguous
                FROM visit_context
                """.trimIndent()
            )
            if (visitId != null) append(" WHERE visit_id = ?")
            append(" ORDER BY local_commit_seq ASC")
        }
        dbRead().rawQuery(sql, if (visitId != null) arrayOf(visitId) else null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    VisitContextRecord(
                        visitId = c.getString(0),
                        attemptId = c.getString(1),
                        stopId = if (c.isNull(2)) null else c.getString(2),
                        passId = if (c.isNull(3)) null else c.getString(3),
                        lineageId = c.getString(4),
                        sourceSeq = if (c.isNull(5)) null else c.getLong(5),
                        localCommitSeq = c.getLong(6),
                        orientation = c.getString(7),
                        handsetMarker = c.getString(8),
                        heightMm = if (c.isNull(9)) null else c.getInt(9),
                        heightConvention = c.getString(10),
                        mounting = c.getString(11),
                        surfaceLabel = c.getString(12),
                        conditionsJson = c.getString(13),
                        policyRev = c.getString(14),
                        settingsRev = c.getInt(15),
                        contextKnown = c.getInt(16) == 1,
                        legacyAmbiguous = c.getInt(17) == 1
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

    fun listChannelDecisionsForVisit(visitId: String): List<ChannelDecisionRecord> {
        val out = mutableListOf<ChannelDecisionRecord>()
        dbRead().rawQuery(
            """
            SELECT cd.reading_id, cd.policy_rev, cd.qualification, cd.map_ok, cd.baseline_ok,
                   cd.reference_ok, cd.fit_ok, cd.reasons_json, cd.coverage_frac,
                   cd.motion_status, cd.support_provenance
            FROM channel_decisions cd
            JOIN readings r ON r.reading_id = cd.reading_id
            WHERE r.visit_id = ?
            """.trimIndent(),
            arrayOf(visitId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChannelDecisionRecord(
                        readingId = c.getString(0),
                        policyRev = c.getString(1),
                        qualification = QualificationLevel.valueOf(c.getString(2).uppercase()),
                        mapOk = c.getInt(3) == 1,
                        baselineOk = c.getInt(4) == 1,
                        referenceOk = c.getInt(5) == 1,
                        fitOk = c.getInt(6) == 1,
                        reasons = parseStringList(c.getString(7)),
                        coverageFrac = if (c.isNull(8)) null else c.getDouble(8),
                        motionStatus = c.getString(9),
                        supportProvenance = c.getString(10)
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
            "SELECT comparison_id, current_reading_id, baseline_reading_ids_json, reference_reading_ids_json, raw_delta, robust_scale, change_index, scale_rev, unit, invalidated, created_wall_ms FROM comparisons ORDER BY created_wall_ms DESC"
        } else {
            "SELECT comparison_id, current_reading_id, baseline_reading_ids_json, reference_reading_ids_json, raw_delta, robust_scale, change_index, scale_rev, unit, invalidated, created_wall_ms FROM comparisons WHERE invalidated = 0 ORDER BY created_wall_ms DESC"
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
        val exp = dbRead().rawQuery("SELECT raw_expires_wall_ms, created_wall_ms FROM visits WHERE visit_id = ?", arrayOf(visitId)).use { c ->
            if (!c.moveToFirst()) return RawChunkStatus.MISSING to null
            (if (c.isNull(0)) null else c.getLong(0)) to c.getLong(1)
        }
        val expiresAt = exp.first
        val createdAt = exp.second
        // W03.5: If wall clock rolled back before visit creation, withhold raw access safely.
        if (expiresAt != null && now < createdAt) {
            return RawChunkStatus.EXPIRED to null
        }
        if (expiresAt != null && now >= expiresAt) {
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
            synchronized(writeLock) {
                dbWrite().update(
                    "streams",
                    ContentValues().apply { put("raw_state", res.first.name.lowercase()) },
                    "stream_id = ?",
                    arrayOf(stream.streamId)
                )
            }
        }
        return res
    }

    fun reconcileOnStartup(): ReconcileReport = synchronized(writeLock) {
        val now = clockWallMs()
        val db = dbWrite()
        var pendingCleared = 0
        var expiredMarked = 0
        var missingMarked = 0
        var corruptMarked = 0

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

        val orphans = chunks.reclaimOrphans(referenced)
        ReconcileReport(pendingCleared, orphans, expiredMarked, missingMarked, corruptMarked)
    }

    fun eraseVisit(visitId: String, fault: CommitFault = CommitFault.NONE): Boolean = synchronized(writeLock) {
        val db = dbWrite()
        val now = clockWallMs()
        db.beginTransaction()
        try {
            val visitInfo = db.rawQuery("SELECT point_id, session_id FROM visits WHERE visit_id = ?", arrayOf(visitId)).use { c ->
                if (!c.moveToFirst()) null else c.getString(0) to c.getString(1)
            } ?: return@synchronized false
            val pointId = visitInfo.first

            val readingIds = mutableListOf<String>()
            val files = mutableListOf<String>()
            val affectedPassIds = mutableSetOf<String>()

            db.rawQuery("SELECT reading_id FROM readings WHERE visit_id = ?", arrayOf(visitId)).use { c ->
                while (c.moveToNext()) readingIds.add(c.getString(0))
            }
            db.rawQuery("SELECT chunk_filename FROM streams WHERE visit_id = ? AND chunk_filename IS NOT NULL", arrayOf(visitId)).use { c ->
                while (c.moveToNext()) files.add(c.getString(0))
            }
            db.rawQuery("SELECT pass_id, stop_id FROM pass_stops WHERE selected_visit_id = ?", arrayOf(visitId)).use { c ->
                while (c.moveToNext()) {
                    val pId = c.getString(0)
                    val sId = c.getString(1)
                    affectedPassIds.add(pId)
                    db.update(
                        "pass_stops",
                        ContentValues().apply {
                            put("state", "pending")
                            putNull("selected_visit_id")
                            put("reason", "selected_visit_deleted")
                        },
                        "stop_id = ?",
                        arrayOf(sId)
                    )
                }
            }

            // Invalidate dependent comparisons via both indexed comparison_inputs and legacy JSON.
            for (rId in readingIds) {
                db.execSQL(
                    "UPDATE comparisons SET invalidated = 1 WHERE comparison_id IN (SELECT comparison_id FROM comparison_inputs WHERE source_reading_id = ?)",
                    arrayOf(rId)
                )
                db.execSQL(
                    "UPDATE evidence_cards SET invalidated = 1 WHERE card_id IN (SELECT derived_id FROM derived_inputs WHERE derived_kind = 'evidence_card' AND source_id = ?)",
                    arrayOf(rId)
                )
            }
            db.execSQL(
                "UPDATE evidence_cards SET invalidated = 1 WHERE card_id IN (SELECT derived_id FROM derived_inputs WHERE derived_kind = 'evidence_card' AND source_id = ?)",
                arrayOf(visitId)
            )
            val allComps = listComparisons(includeInvalidated = false)
            for (comp in allComps) {
                val hits = readingIds.any { it in comp.baselineReadingIds || it in comp.referenceReadingIds || it == comp.currentReadingId }
                if (hits) {
                    db.update("comparisons", ContentValues().apply { put("invalidated", 1) }, "comparison_id = ?", arrayOf(comp.comparisonId))
                }
            }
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
            // Clean up now-orphaned per-attempt session if no other visit references it.
            db.execSQL(
                "DELETE FROM sessions WHERE session_id = ? AND NOT EXISTS (SELECT 1 FROM visits WHERE session_id = ?)",
                arrayOf(visitInfo.second, visitInfo.second)
            )
            val seq = nextSequenceLocked(db, "local_commit_seq")
            for (pId in affectedPassIds) {
                refreshPassStatusAndBumpRevisionInTx(db, pId, seq)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (fault == CommitFault.INTERRUPTED_DELETE_AFTER_QUEUE) {
            return@synchronized true
        }
        reconcileOnStartup()
        true
    }

    fun eraseRoom(roomId: String): Boolean = synchronized(writeLock) {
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
            if (deleted == 0) return@synchronized false
        } finally {
            db.endTransaction()
        }
        reconcileOnStartup()
        true
    }

    fun eraseAll(diaryStore: DiaryStore? = null) = synchronized(writeLock) {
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
            db.delete("comparison_inputs", null, null)
            db.delete("comparison_meta", null, null)
            db.delete("comparisons", null, null)
            db.delete("derived_inputs", null, null)
            db.delete("evidence_cards", null, null)
            db.delete("estimates", null, null)
            db.delete("channel_observations", null, null)
            db.delete("passes", null, null)
            db.delete("rooms", null, null)
            db.delete("imported_packages", null, null)
            db.delete("import_lineage", null, null)
            db.delete("operation_receipts", null, null)
            db.delete("device_profiles", null, null)
            diaryStore?.eraseAllInTransaction(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        reconcileOnStartup()
    }

    private fun fallbackLocalProfile(db: SQLiteDatabase, profileId: String, verified: Boolean): DeviceProfileSpec {
        val sdk = runCatching { android.os.Build.VERSION.SDK_INT }.getOrDefault(0)
        val model = runCatching { "${android.os.Build.MANUFACTURER}-${android.os.Build.MODEL}" }.getOrDefault("local-device")
        return DeviceProfileSpec(
            profileId = profileId,
            profileRev = 1,
            lineageId = "lin_$profileId",
            buildFamily = model,
            apiLevel = sdk,
            osFamily = "Android",
            sensorFingerprint = RawChunkStore.sha256Hex("$profileId|$model|$sdk".toByteArray()).take(16),
            sensorsJson = "{}",
            verified = verified
        )
    }

    private fun normalizeVisitRole(role: String): String = when (role) {
        "point", "reference_start", "reference_mid", "reference_end", "control", "inaccessible" -> role
        "aba_a1", "aba_b", "aba_a2" -> "control"
        else -> "point"
    }

    private fun validateFiniteIfPresent(value: Double?, label: String) {
        if (value != null) {
            require(value.isFinite()) { "Nonfinite numeric value rejected for $label" }
        }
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
        const val BIN_WIDTH_NS = 1_000_000_000L

        fun computeCoarseBins(sampleBytes: ByteArray, sampleCount: Int, binWidthNs: Long): List<RawBinRecord> {
            if (sampleCount <= 0 || sampleBytes.size < sampleCount * 24) return emptyList()
            val buf = ByteBuffer.wrap(sampleBytes).order(ByteOrder.nativeOrder())
            val buckets = sortedMapOf<Int, MutableList<Double>>()
            for (i in 0 until sampleCount) {
                val ns = buf.long
                val x = buf.float.toDouble()
                val y = buf.float.toDouble()
                val z = buf.float.toDouble()
                buf.int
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
