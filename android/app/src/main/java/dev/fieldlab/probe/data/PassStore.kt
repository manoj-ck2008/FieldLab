package dev.fieldlab.probe.data

import android.content.ContentValues
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.evidence.ComparableVisitReading
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.QualificationLevel
import dev.fieldlab.probe.survey.PassProgressSummary
import dev.fieldlab.probe.survey.PassRecord
import dev.fieldlab.probe.survey.PassReducer
import dev.fieldlab.probe.survey.PassStatus
import dev.fieldlab.probe.survey.PassStopRecord
import dev.fieldlab.probe.survey.PlannedStop
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.survey.StopState
import java.util.UUID

data class PassMapCellProjection(
    val pointId: String,
    val label: String,
    val x: Int?,
    val y: Int?,
    val isReference: Boolean,
    val accessible: Boolean,
    val qualifiedValueUt: Double?,
    val qualifiedCount: Int,
    val diagnosticValueUt: Double?,
    val diagnosticCount: Int,
    val rejectedOnly: Boolean,
    val blockedInPass: Boolean
)

data class PassReferenceStopValue(
    val stopId: String,
    val ordinal: Int,
    val role: String,
    val state: StopState,
    val visitId: String?,
    val valueUt: Double?,
    val qualification: QualificationLevel?
)

data class PassMapProjection(
    val summary: PassProgressSummary,
    val cells: List<PassMapCellProjection>,
    val referenceStops: List<PassReferenceStopValue>
)

/**
 * Transactional pass and stop repository implementing W04 durable progress and grouped read projections.
 * Never runs query-per-cell-per-visit SQL during Compose rendering.
 */
class PassStore(
    private val visitStore: VisitStore,
    private val clockWallMs: () -> Long = { System.currentTimeMillis() }
) {
    fun createPass(
        roomId: String,
        geometryRev: Int,
        routeKind: RouteKind,
        stops: List<PlannedStop>,
        direction: String = routeKind.wireName,
        referencePointId: String? = stops.firstOrNull { it.role.startsWith("reference_") }?.pointId,
        epoch: Int = 1,
        passId: String = "ps_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): PassProgressSummary = synchronized(visitStore.writeLock) {
        require(stops.isNotEmpty()) { "Pass requires at least one planned stop" }
        val now = clockWallMs()
        val db = visitStore.dbWrite()
        val createdStops = mutableListOf<PassStopRecord>()
        val startedSeq: Long
        db.beginTransaction()
        try {
            startedSeq = visitStore.nextSequenceLocked(db, "local_commit_seq")
            db.insertOrThrow("passes", null, ContentValues().apply {
                put("pass_id", passId)
                put("room_id", roomId)
                put("geometry_rev", geometryRev)
                put("route_kind", routeKind.wireName)
                put("route_rev", 1)
                put("direction", direction)
                if (referencePointId != null) put("reference_point_id", referencePointId) else putNull("reference_point_id")
                put("epoch", epoch)
                put("status", PassStatus.ACTIVE.wireName)
                put("started_seq", startedSeq)
                putNull("ended_seq")
                put("revision", 1)
                put("exploration_step", 0)
                put("created_wall_ms", now)
            })
            for (st in stops) {
                val stopId = "st_${passId}_${st.ordinal}"
                db.insertOrThrow("pass_stops", null, ContentValues().apply {
                    put("stop_id", stopId)
                    put("pass_id", passId)
                    put("ordinal", st.ordinal)
                    put("point_id", st.pointId)
                    put("role", st.role)
                    put("state", StopState.PENDING.wireName)
                    putNull("selected_visit_id")
                    putNull("reason")
                })
                createdStops.add(
                    PassStopRecord(stopId, passId, st.ordinal, st.pointId, st.role, StopState.PENDING, null, null)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val pass = PassRecord(
            passId, roomId, geometryRev, routeKind, 1, direction, referencePointId,
            epoch, PassStatus.ACTIVE, startedSeq, null, 1, 0, now
        )
        PassReducer.summarize(pass, createdStops, emptySet(), emptySet(), 0)
    }

    fun endPassPartial(passId: String, expectedRevision: Int? = null): Int = synchronized(visitStore.writeLock) {
        val db = visitStore.dbWrite()
        db.beginTransaction()
        try {
            val curRev = db.rawQuery("SELECT revision FROM passes WHERE pass_id = ?", arrayOf(passId)).use { c ->
                require(c.moveToFirst()) { "pass_not_found:$passId" }
                c.getInt(0)
            }
            if (expectedRevision != null) require(curRev == expectedRevision) { "stale_pass_revision" }
            val nextRev = curRev + 1
            val seq = visitStore.nextSequenceLocked(db, "local_commit_seq")
            db.update(
                "passes",
                ContentValues().apply {
                    put("status", PassStatus.PARTIAL.wireName)
                    put("ended_seq", seq)
                    put("revision", nextRev)
                },
                "pass_id = ?",
                arrayOf(passId)
            )
            db.setTransactionSuccessful()
            nextRev
        } finally {
            db.endTransaction()
        }
    }

    fun skipStop(passId: String, stopId: String, reason: String, expectedRevision: Int? = null): Int =
        synchronized(visitStore.writeLock) {
            require(reason.isNotBlank()) { "Skip requires an explicit reason" }
            val db = visitStore.dbWrite()
            db.beginTransaction()
            try {
                val curRev = db.rawQuery("SELECT revision FROM passes WHERE pass_id = ?", arrayOf(passId)).use { c ->
                    require(c.moveToFirst()) { "pass_not_found:$passId" }
                    c.getInt(0)
                }
                if (expectedRevision != null) require(curRev == expectedRevision) { "stale_pass_revision" }
                val updated = db.update(
                    "pass_stops",
                    ContentValues().apply {
                        put("state", StopState.SKIPPED.wireName)
                        put("reason", reason)
                    },
                    "stop_id = ? AND pass_id = ?",
                    arrayOf(stopId, passId)
                )
                require(updated == 1) { "stop_not_found:$stopId" }
                val seq = visitStore.nextSequenceLocked(db, "local_commit_seq")
                val nextRev = visitStore.refreshPassStatusAndBumpRevisionInTx(db, passId, seq)
                db.setTransactionSuccessful()
                nextRev
            } finally {
                db.endTransaction()
            }
        }

    fun incrementExplorationStep(passId: String): Int = synchronized(visitStore.writeLock) {
        val db = visitStore.dbWrite()
        db.beginTransaction()
        try {
            val cur = db.rawQuery("SELECT exploration_step FROM passes WHERE pass_id = ?", arrayOf(passId)).use { c ->
                require(c.moveToFirst()) { "pass_not_found:$passId" }
                c.getInt(0)
            }
            val next = cur + 1
            db.update(
                "passes",
                ContentValues().apply { put("exploration_step", next) },
                "pass_id = ?",
                arrayOf(passId)
            )
            db.setTransactionSuccessful()
            next
        } finally {
            db.endTransaction()
        }
    }

    fun getPass(passId: String): PassRecord? {
        visitStore.dbRead().rawQuery(
            """
            SELECT pass_id, room_id, geometry_rev, route_kind, route_rev, direction, reference_point_id,
                   epoch, status, started_seq, ended_seq, revision, exploration_step, created_wall_ms
            FROM passes WHERE pass_id = ?
            """.trimIndent(),
            arrayOf(passId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readPassRow(c)
        }
    }

    fun listPasses(roomId: String? = null): List<PassRecord> {
        val out = mutableListOf<PassRecord>()
        val sql = if (roomId != null) {
            """
            SELECT pass_id, room_id, geometry_rev, route_kind, route_rev, direction, reference_point_id,
                   epoch, status, started_seq, ended_seq, revision, exploration_step, created_wall_ms
            FROM passes WHERE room_id = ? ORDER BY started_seq DESC
            """.trimIndent()
        } else {
            """
            SELECT pass_id, room_id, geometry_rev, route_kind, route_rev, direction, reference_point_id,
                   epoch, status, started_seq, ended_seq, revision, exploration_step, created_wall_ms
            FROM passes ORDER BY started_seq DESC
            """.trimIndent()
        }
        visitStore.dbRead().rawQuery(sql, if (roomId != null) arrayOf(roomId) else null).use { c ->
            while (c.moveToNext()) out.add(readPassRow(c))
        }
        return out
    }

    fun listStops(passId: String): List<PassStopRecord> {
        val out = mutableListOf<PassStopRecord>()
        visitStore.dbRead().rawQuery(
            """
            SELECT stop_id, pass_id, ordinal, point_id, role, state, selected_visit_id, reason
            FROM pass_stops WHERE pass_id = ? ORDER BY ordinal ASC
            """.trimIndent(),
            arrayOf(passId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PassStopRecord(
                        stopId = c.getString(0),
                        passId = c.getString(1),
                        ordinal = c.getInt(2),
                        pointId = c.getString(3),
                        role = c.getString(4),
                        state = StopState.fromWire(c.getString(5)),
                        selectedVisitId = if (c.isNull(6)) null else c.getString(6),
                        reason = if (c.isNull(7)) null else c.getString(7)
                    )
                )
            }
        }
        return out
    }

    /**
     * Bounded grouped query projection for a single pass (W04 / W06):
     * Reads stops, points, and selected readings + channel_decisions in 3 SQL queries total.
     */
    fun loadPassMapProjection(passId: String, quantity: String = "magnetic_total_median"): PassMapProjection? {
        val pass = getPass(passId) ?: return null
        val stops = listStops(passId)
        val points = visitStore.listPoints(pass.roomId, pass.geometryRev)

        // Query 2: All attempts in this pass + their primary reading & qualification in ONE joined query.
        data class VisitQualRow(
            val visitId: String,
            val stopId: String?,
            val pointId: String,
            val decision: String,
            val value: Double?,
            val qualification: QualificationLevel
        )
        val rows = mutableListOf<VisitQualRow>()
        visitStore.dbRead().rawQuery(
            """
            SELECT v.visit_id, vc.stop_id, v.point_id, v.decision, r.value,
                   COALESCE(cd.qualification, CASE WHEN v.decision = 'accepted' THEN 'diagnostic_only' ELSE 'rejected' END)
            FROM visit_context vc
            JOIN visits v ON v.visit_id = vc.visit_id
            LEFT JOIN readings r ON r.visit_id = v.visit_id AND r.quantity = ?
            LEFT JOIN channel_decisions cd ON cd.reading_id = r.reading_id
            WHERE vc.pass_id = ?
            GROUP BY v.visit_id
            """.trimIndent(),
            arrayOf(quantity, passId)
        ).use { c ->
            while (c.moveToNext()) {
                val qual = runCatching { QualificationLevel.valueOf(c.getString(5).uppercase()) }
                    .getOrDefault(QualificationLevel.DIAGNOSTIC_ONLY)
                rows.add(
                    VisitQualRow(
                        visitId = c.getString(0),
                        stopId = if (c.isNull(1)) null else c.getString(1),
                        pointId = c.getString(2),
                        decision = c.getString(3),
                        value = if (c.isNull(4)) null else c.getDouble(4),
                        qualification = qual
                    )
                )
            }
        }

        val byVisit = rows.associateBy { it.visitId }
        val qualifiedVisitIds = rows.filter { it.qualification == QualificationLevel.QUALIFIED && it.value != null }.map { it.visitId }.toSet()
        val diagnosticVisitIds = rows.filter { it.qualification == QualificationLevel.DIAGNOSTIC_ONLY && it.value != null }.map { it.visitId }.toSet()
        val summary = PassReducer.summarize(pass, stops, qualifiedVisitIds, diagnosticVisitIds, rows.size)

        val cells = points.map { pt ->
            val ptStops = stops.filter { it.pointId == pt.pointId }
            val selectedIds = ptStops.mapNotNull { it.selectedVisitId }
            val qualVals = selectedIds.mapNotNull { id ->
                byVisit[id]?.takeIf { it.qualification == QualificationLevel.QUALIFIED && it.value != null }?.value
            }
            val diagVals = selectedIds.mapNotNull { id ->
                byVisit[id]?.takeIf { it.qualification == QualificationLevel.DIAGNOSTIC_ONLY && it.value != null }?.value
            }
            val blockedInPass = ptStops.isNotEmpty() && ptStops.all { it.state == StopState.BLOCKED }
            val rejectedOnly = qualVals.isEmpty() && diagVals.isEmpty() &&
                (ptStops.any { it.state == StopState.REJECTED_ONLY } ||
                    rows.any { it.pointId == pt.pointId && it.decision == "rejected" })
            PassMapCellProjection(
                pointId = pt.pointId,
                label = pt.label,
                x = pt.x,
                y = pt.y,
                isReference = pt.pointId == pass.referencePointId || pt.role == "reference",
                accessible = pt.accessible && !blockedInPass,
                qualifiedValueUt = if (qualVals.isNotEmpty()) MagneticQuality.median(qualVals) else null,
                qualifiedCount = qualVals.size,
                diagnosticValueUt = if (diagVals.isNotEmpty()) MagneticQuality.median(diagVals) else null,
                diagnosticCount = diagVals.size,
                rejectedOnly = rejectedOnly,
                blockedInPass = blockedInPass
            )
        }

        val refStops = stops.filter { it.role.startsWith("reference_") }.map { st ->
            val vr = st.selectedVisitId?.let { byVisit[it] }
            PassReferenceStopValue(
                stopId = st.stopId,
                ordinal = st.ordinal,
                role = st.role,
                state = st.state,
                visitId = st.selectedVisitId,
                valueUt = vr?.value,
                qualification = vr?.qualification
            )
        }

        return PassMapProjection(summary, cells, refStops)
    }

    /**
     * Loads all comparable readings for a room in ONE joined query (W05 / W06 — zero N+1 SQL).
     */
    fun loadComparableReadingsForRoom(
        roomId: String,
        quantity: String = "magnetic_total_median",
        processingRev: String? = null
    ): List<ComparableVisitReading> {
        val out = mutableListOf<ComparableVisitReading>()
        val args = mutableListOf(roomId, quantity)
        val revClause = if (processingRev != null) {
            args.add(processingRev)
            "AND r.processing_rev = ?"
        } else ""
        visitStore.dbRead().rawQuery(
            """
            SELECT r.reading_id, v.visit_id, v.room_id, v.geometry_rev, v.point_id,
                   s.profile_id, dp.verified, s.mode, r.quantity, r.unit,
                   COALESCE(vc.orientation, s.orientation),
                   COALESCE(vc.handset_marker, 'unknown'),
                   vc.height_mm,
                   COALESCE(vc.height_convention, rm.height_convention),
                   COALESCE(vc.mounting, 'unknown'),
                   COALESCE(vc.surface_label, 'unknown'),
                   COALESCE(vc.conditions_json, s.conditions_json),
                   r.processing_rev, r.field_state, r.value,
                   COALESCE(vc.local_commit_seq, v.rowid),
                   vc.source_seq,
                   COALESCE(vc.lineage_id, 'legacy_local'),
                   vc.pass_id,
                   vc.stop_id,
                   COALESCE(ps.role, v.role),
                   COALESCE(ps.ordinal, 0),
                   COALESCE(pa.epoch, 1),
                   COALESCE(pa.direction, s.pass_direction),
                   COALESCE(vc.context_known, 0),
                   COALESCE(vc.settings_rev, s.settings_rev),
                   COALESCE(cd.qualification, CASE WHEN v.decision = 'accepted' THEN 'diagnostic_only' ELSE 'rejected' END),
                   COALESCE(cd.baseline_ok, 0),
                   COALESCE(cd.reference_ok, 0),
                   v.created_wall_ms
            FROM visits v
            JOIN readings r ON r.visit_id = v.visit_id
            JOIN sessions s ON s.session_id = v.session_id
            JOIN rooms rm ON rm.room_id = v.room_id
            JOIN device_profiles dp ON dp.profile_id = s.profile_id
            LEFT JOIN visit_context vc ON vc.visit_id = v.visit_id
            LEFT JOIN pass_stops ps ON ps.stop_id = vc.stop_id
            LEFT JOIN passes pa ON pa.pass_id = vc.pass_id
            LEFT JOIN channel_decisions cd ON cd.reading_id = r.reading_id
            WHERE v.room_id = ? AND r.quantity = ? $revClause
            ORDER BY COALESCE(vc.local_commit_seq, v.rowid) ASC
            """.trimIndent(),
            args.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                val role = c.getString(25)
                val qual = runCatching { QualificationLevel.valueOf(c.getString(31).uppercase()) }
                    .getOrDefault(QualificationLevel.DIAGNOSTIC_ONLY)
                out.add(
                    ComparableVisitReading(
                        readingId = c.getString(0),
                        visitId = c.getString(1),
                        roomId = c.getString(2),
                        geometryRev = c.getInt(3),
                        pointId = c.getString(4),
                        profileId = c.getString(5),
                        profileVerified = c.getInt(6) == 1,
                        mode = c.getString(7),
                        quantity = c.getString(8),
                        unit = c.getString(9),
                        pose = c.getString(10),
                        handsetMarker = c.getString(11),
                        heightMm = if (c.isNull(12)) null else c.getInt(12),
                        heightConvention = c.getString(13),
                        mounting = c.getString(14),
                        surfaceLabel = c.getString(15),
                        conditionsSignature = c.getString(16),
                        processingRev = c.getString(17),
                        fieldState = FieldState.valueOf(c.getString(18).uppercase()),
                        value = if (c.isNull(19)) null else c.getDouble(19),
                        timestampNs = c.getLong(20),
                        sourceSeq = if (c.isNull(21)) null else c.getLong(21),
                        lineageId = c.getString(22),
                        passId = if (c.isNull(23)) null else c.getString(23),
                        stopId = if (c.isNull(24)) null else c.getString(24),
                        isReference = role.startsWith("reference_"),
                        referenceRole = role,
                        stopOrdinal = c.getInt(26),
                        epoch = c.getInt(27),
                        passDirection = c.getString(28),
                        contextKnown = c.getInt(29) == 1,
                        settingsRev = c.getInt(30),
                        qualification = qual,
                        baselineEligible = c.getInt(32) == 1,
                        referenceEligible = c.getInt(33) == 1,
                        createdWallMs = c.getLong(34)
                    )
                )
            }
        }
        return out
    }

    private fun readPassRow(c: android.database.Cursor): PassRecord = PassRecord(
        passId = c.getString(0),
        roomId = c.getString(1),
        geometryRev = c.getInt(2),
        routeKind = RouteKind.fromWire(c.getString(3)),
        routeRev = c.getInt(4),
        direction = c.getString(5),
        referencePointId = if (c.isNull(6)) null else c.getString(6),
        epoch = c.getInt(7),
        status = PassStatus.fromWire(c.getString(8)),
        startedSeq = c.getLong(9),
        endedSeq = if (c.isNull(10)) null else c.getLong(10),
        revision = c.getInt(11),
        explorationStep = c.getInt(12),
        createdWallMs = c.getLong(13)
    )
}
