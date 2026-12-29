package dev.fieldlab.probe.survey

import dev.fieldlab.probe.data.PointRecord

enum class RouteKind(val wireName: String) {
    SINGLE("single"),
    FORWARD("forward"),
    REVERSE("reverse"),
    QUICK_ABA("quick_aba"),
    LANDMARKS("landmarks"),
    DENSE_5X5("dense_5x5"),
    DENSE_9X9("dense_9x9"),
    LEGACY("legacy");

    companion object {
        fun fromWire(w: String): RouteKind = entries.firstOrNull { it.wireName == w } ?: SINGLE
    }
}

enum class PassStatus(val wireName: String) {
    DRAFT("draft"),
    ACTIVE("active"),
    SUSPENDED("suspended"),
    PARTIAL("partial"),
    COMPLETE("complete"),
    CANCELLED("cancelled");

    companion object {
        fun fromWire(w: String): PassStatus = entries.firstOrNull { it.wireName == w } ?: ACTIVE
    }
}

enum class StopState(val wireName: String) {
    PENDING("pending"),
    COMPLETED("completed"),
    BLOCKED("blocked"),
    SKIPPED("skipped"),
    REJECTED_ONLY("rejected_only");

    companion object {
        fun fromWire(w: String): StopState = entries.firstOrNull { it.wireName == w } ?: PENDING
    }
}

enum class ReferenceControlStatus {
    COMPLETE_QUALIFIED,
    COMPLETE_DIAGNOSTIC,
    INCOMPLETE_MISSING_ROLES,
    INCOMPLETE_BLOCKED_REFERENCE,
    NOT_APPLICABLE
}

data class PlannedStop(
    val ordinal: Int,
    val pointId: String,
    val label: String,
    val role: String
)

data class PassRecord(
    val passId: String,
    val roomId: String,
    val geometryRev: Int,
    val routeKind: RouteKind,
    val routeRev: Int,
    val direction: String,
    val referencePointId: String?,
    val epoch: Int,
    val status: PassStatus,
    val startedSeq: Long,
    val endedSeq: Long?,
    val revision: Int,
    val explorationStep: Int,
    val createdWallMs: Long
)

data class PassStopRecord(
    val stopId: String,
    val passId: String,
    val ordinal: Int,
    val pointId: String,
    val role: String,
    val state: StopState,
    val selectedVisitId: String?,
    val reason: String?
)

data class PassProgressSummary(
    val pass: PassRecord,
    val stops: List<PassStopRecord>,
    val nextStop: PassStopRecord?,
    val totalStops: Int,
    val uniquePoints: Int,
    val completedStops: Int,
    val qualifiedStops: Int,
    val diagnosticStops: Int,
    val blockedStops: Int,
    val skippedStops: Int,
    val rejectedOnlyStops: Int,
    val totalAttempts: Int,
    val operationalComplete: Boolean,
    val coverageComplete: Boolean,
    val referenceControlStatus: ReferenceControlStatus,
    val fullyQualifiedComplete: Boolean
)

/**
 * Pure immutable route factory and pass reducer (W04 / P05.02 / P05.04 / P05.05 / W13).
 * Next stop is always the earliest unresolved occurrence by ordinal, never "first empty cell".
 */
object PassReducer {
    val FORWARD_3X3_LABELS = listOf("B2", "A1", "B1", "C1", "A2", "B2", "C2", "A3", "B3", "C3", "B2")
    val REVERSE_3X3_LABELS = listOf("B2", "C3", "B3", "A3", "C2", "B2", "A2", "C1", "B1", "A1", "B2")

    fun gridLabel(x: Int, y: Int): String = "${('A'.code + x).toChar()}${y + 1}"

    fun planSingle(point: PointRecord): List<PlannedStop> =
        listOf(PlannedStop(1, point.pointId, point.label, if (point.role == "reference") "reference_start" else "point"))

    fun plan3x3(points: List<PointRecord>, reverse: Boolean): List<PlannedStop> {
        val byLabel = points.associateBy { it.label }
        val labels = if (reverse) REVERSE_3X3_LABELS else FORWARD_3X3_LABELS
        return labels.mapIndexed { idx, lbl ->
            val pt = requireNotNull(byLabel[lbl]) { "Missing 3x3 grid point $lbl" }
            val role = when (idx) {
                0 -> "reference_start"
                5 -> "reference_mid"
                10 -> "reference_end"
                else -> "point"
            }
            PlannedStop(idx + 1, pt.pointId, pt.label, role)
        }
    }

    fun planQuickAba(pointA: PointRecord, pointB: PointRecord): List<PlannedStop> {
        require(pointA.pointId != pointB.pointId) { "Quick A-B-A requires two distinct point IDs" }
        require(pointA.accessible && pointB.accessible) { "Quick A-B-A requires two accessible points" }
        return listOf(
            PlannedStop(1, pointA.pointId, pointA.label, "aba_a1"),
            PlannedStop(2, pointB.pointId, pointB.label, "aba_b"),
            PlannedStop(3, pointA.pointId, pointA.label, "aba_a2")
        )
    }

    fun planLandmarks(orderedPoints: List<PointRecord>, referencePoint: PointRecord? = null): List<PlannedStop> {
        require(orderedPoints.isNotEmpty()) { "Landmark pass requires at least one point" }
        val out = mutableListOf<PlannedStop>()
        var ord = 1
        if (referencePoint != null) {
            out.add(PlannedStop(ord++, referencePoint.pointId, referencePoint.label, "reference_start"))
        }
        val midInsert = if (referencePoint != null && orderedPoints.size >= 2) orderedPoints.size / 2 else -1
        orderedPoints.forEachIndexed { idx, pt ->
            if (idx == midInsert && referencePoint != null) {
                out.add(PlannedStop(ord++, referencePoint.pointId, referencePoint.label, "reference_mid"))
            }
            out.add(PlannedStop(ord++, pt.pointId, pt.label, "landmark"))
        }
        if (referencePoint != null) {
            out.add(PlannedStop(ord++, referencePoint.pointId, referencePoint.label, "reference_end"))
        }
        return out
    }

    fun planDenseGrid(size: Int, points: List<PointRecord>, refX: Int = size / 2, refY: Int = size / 2): List<PlannedStop> {
        require(size == 5 || size == 9) { "Dense engineering grid must be 5x5 or 9x9" }
        val byCoord = points.filter { it.x != null && it.y != null }.associateBy { it.x!! to it.y!! }
        val refPt = requireNotNull(byCoord[refX to refY]) { "Missing dense center reference ($refX,$refY)" }
        val body = mutableListOf<PointRecord>()
        for (y in 0 until size) {
            val xs = if (y % 2 == 0) (0 until size) else (size - 1 downTo 0)
            for (x in xs) {
                body.add(requireNotNull(byCoord[x to y]) { "Missing dense grid point ($x,$y)" })
            }
        }
        val midIdx = body.size / 2
        val out = mutableListOf<PlannedStop>()
        var ord = 1
        out.add(PlannedStop(ord++, refPt.pointId, refPt.label, "reference_start"))
        body.forEachIndexed { idx, pt ->
            if (idx == midIdx) out.add(PlannedStop(ord++, refPt.pointId, refPt.label, "reference_mid"))
            out.add(PlannedStop(ord++, pt.pointId, pt.label, "point"))
        }
        out.add(PlannedStop(ord++, refPt.pointId, refPt.label, "reference_end"))
        return out
    }

    fun summarize(
        pass: PassRecord,
        stops: List<PassStopRecord>,
        qualifiedVisitIds: Set<String>,
        diagnosticVisitIds: Set<String>,
        totalAttempts: Int
    ): PassProgressSummary {
        val ordered = stops.sortedBy { it.ordinal }
        val nextStop = ordered.firstOrNull { it.state == StopState.PENDING || it.state == StopState.REJECTED_ONLY }
        val completed = ordered.count { it.state == StopState.COMPLETED }
        val blocked = ordered.count { it.state == StopState.BLOCKED }
        val skipped = ordered.count { it.state == StopState.SKIPPED }
        val rejectedOnly = ordered.count { it.state == StopState.REJECTED_ONLY }
        val qualified = ordered.count { it.state == StopState.COMPLETED && it.selectedVisitId in qualifiedVisitIds }
        val diagnostic = ordered.count { it.state == StopState.COMPLETED && it.selectedVisitId in diagnosticVisitIds }

        val refStops = ordered.filter { it.role.startsWith("reference_") }
        val refStatus = when {
            refStops.isEmpty() -> ReferenceControlStatus.NOT_APPLICABLE
            refStops.any { it.state == StopState.BLOCKED || it.state == StopState.SKIPPED } ->
                ReferenceControlStatus.INCOMPLETE_BLOCKED_REFERENCE
            refStops.any { it.state != StopState.COMPLETED || it.selectedVisitId == null } ->
                ReferenceControlStatus.INCOMPLETE_MISSING_ROLES
            refStops.all { it.selectedVisitId in qualifiedVisitIds } ->
                ReferenceControlStatus.COMPLETE_QUALIFIED
            else -> ReferenceControlStatus.COMPLETE_DIAGNOSTIC
        }

        val operationalComplete = ordered.isNotEmpty() && nextStop == null
        val coverageComplete = ordered.isNotEmpty() && completed == ordered.size
        val fullyQualified = coverageComplete && (
            refStatus == ReferenceControlStatus.COMPLETE_QUALIFIED ||
                (refStatus == ReferenceControlStatus.NOT_APPLICABLE && qualified == ordered.size)
            )

        return PassProgressSummary(
            pass = pass,
            stops = ordered,
            nextStop = nextStop,
            totalStops = ordered.size,
            uniquePoints = ordered.map { it.pointId }.distinct().size,
            completedStops = completed,
            qualifiedStops = qualified,
            diagnosticStops = diagnostic,
            blockedStops = blocked,
            skippedStops = skipped,
            rejectedOnlyStops = rejectedOnly,
            totalAttempts = totalAttempts,
            operationalComplete = operationalComplete,
            coverageComplete = coverageComplete,
            referenceControlStatus = refStatus,
            fullyQualifiedComplete = fullyQualified
        )
    }

    fun checkResumeCompatibility(
        pass: PassRecord,
        currentGeometryRev: Int,
        lastProfileId: String?,
        currentProfileId: String,
        lastOrientation: String?,
        currentOrientation: String
    ): List<String> = buildList {
        if (pass.geometryRev != currentGeometryRev) add("geometry_revision_changed")
        if (lastProfileId != null && lastProfileId != currentProfileId) add("device_profile_changed")
        if (lastOrientation != null && lastOrientation != "unknown" && lastOrientation != currentOrientation) {
            add("orientation_changed")
        }
    }
}
