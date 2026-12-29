package dev.fieldlab.probe.ui

import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CameraLensInventory
import dev.fieldlab.probe.capture.LuxReading
import dev.fieldlab.probe.capture.OpticalSessionSnapshot
import dev.fieldlab.probe.capture.WifiLiveState
import dev.fieldlab.probe.data.ChannelObservationRecord
import dev.fieldlab.probe.data.ConfirmedExportPreview
import dev.fieldlab.probe.data.DiaryEntry
import dev.fieldlab.probe.data.DiaryPairRecord
import dev.fieldlab.probe.data.ImportPreview
import dev.fieldlab.probe.data.PassMapProjection
import dev.fieldlab.probe.data.PointRecord
import dev.fieldlab.probe.data.RawBinRecord
import dev.fieldlab.probe.data.ReplayComparisonReport
import dev.fieldlab.probe.data.RoomRecord
import dev.fieldlab.probe.data.VisitRecord
import dev.fieldlab.probe.evidence.AbaContrastSummary
import dev.fieldlab.probe.evidence.ComparisonOutcome
import dev.fieldlab.probe.evidence.EvidenceCard
import dev.fieldlab.probe.evidence.MotionScreenResult
import dev.fieldlab.probe.evidence.NextPointRecommendation
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.ReviewedVisitBundle
import dev.fieldlab.probe.session.CaptureSnapshot
import dev.fieldlab.probe.survey.PassRecord
import dev.fieldlab.probe.survey.RouteKind

data class LockedMapScale(
    val minVal: Double,
    val maxVal: Double,
    val unit: String,
    val quantity: String
)

/**
 * Explicit capture intent decoupled from whatever pass is merely being viewed on Map/History (F12).
 * Single-point captures resolve strictly by (roomId, geometryRev, pointId) and are NEVER redirected
 * by an unfinished guided pass; guided stops resolve strictly by (passId, passRevision, stopId).
 */
sealed interface CaptureIntent {
    val roomId: String
    val geometryRev: Int
    val pointId: String
    val pointLabel: String

    data class SinglePoint(
        override val roomId: String,
        override val geometryRev: Int,
        override val pointId: String,
        override val pointLabel: String
    ) : CaptureIntent

    data class GuidedStop(
        val passId: String,
        val passRevision: Int,
        val stopId: String,
        override val roomId: String,
        override val geometryRev: Int,
        override val pointId: String,
        override val pointLabel: String,
        val stopOrdinal: Int,
        val totalStops: Int,
        val role: String,
        val direction: String
    ) : CaptureIntent
}

sealed interface UiEffect {
    val id: Long
    data class Navigate(override val id: Long, val screen: AppScreen, val visitId: String? = null) : UiEffect
    data class LaunchExportPicker(override val id: Long, val suggestedName: String) : UiEffect
    data class LaunchImportPicker(override val id: Long) : UiEffect
    data class OpenProbeActivity(override val id: Long) : UiEffect
    data class RequestCameraPermission(override val id: Long, val cameraId: String?) : UiEffect
}

/**
 * Immutable presentation state published by FieldLabController (W06).
 * All SQLite reads, comparisons, pass projections, and exchange operations run off the UI thread;
 * dataRevision discards obsolete async results on rapid room/visit switches (F12).
 */
data class SurveyUiState(
    val dataRevision: Long = 0L,
    val screen: AppScreen = AppScreen.START,
    val nativeAvailable: Boolean = false,
    val capabilities: List<CapabilityInfo> = emptyList(),
    val lenses: List<CameraLensInventory> = emptyList(),
    val rooms: List<RoomRecord> = emptyList(),
    val selectedRoomId: String? = null,
    val points: List<PointRecord> = emptyList(),
    val passes: List<PassRecord> = emptyList(),
    val activePassId: String? = null,
    val activePassProjection: PassMapProjection? = null,
    val selectedPointId: String? = null,
    val selectedPointLabel: String = "B2",
    val selectedRouteKind: RouteKind = RouteKind.SINGLE,
    val captureIntent: CaptureIntent? = null,
    val abaPointAId: String? = null,
    val abaPointBId: String? = null,
    val settleSeconds: Int = 2,
    val allVisits: List<VisitRecord> = emptyList(),
    val pointLabelsById: Map<String, String> = emptyMap(),
    val compareVisitId: String? = null,
    val compareVisit: VisitRecord? = null,
    val compareVisitUnavailable: Boolean = false,
    val comparisonOutcome: ComparisonOutcome? = null,
    val comparisonReferenceScope: ReferenceScope = ReferenceScope.AS_OF_CUTOFF,
    val abaSummary: AbaContrastSummary? = null,
    val compareBins: List<RawBinRecord> = emptyList(),
    val compareReplayReport: ReplayComparisonReport? = null,
    val captureSnapshot: CaptureSnapshot,
    val reviewMotion: MotionScreenResult? = null,
    val reviewBundle: ReviewedVisitBundle? = null,
    val lockedMapScale: LockedMapScale? = null,
    val diaryEntries: List<DiaryEntry> = emptyList(),
    val diaryPairs: List<DiaryPairRecord> = emptyList(),
    val vibrationObservations: List<ChannelObservationRecord> = emptyList(),
    val wifiState: WifiLiveState = WifiLiveState(false, "Wi-Fi observer stopped."),
    val luxState: LuxReading = LuxReading(false, null, null, null, null, null, false, "not_started"),
    val evidenceCards: List<EvidenceCard> = emptyList(),
    val nextPointRecommendation: NextPointRecommendation? = null,
    val cameraCaptureVariantEnabled: Boolean = false,
    val opticalSnapshot: OpticalSessionSnapshot? = null,
    val opticsSelfTestOutput: String? = null,
    val selectedExportVisitIds: Set<String> = emptySet(),
    val selectedExportDiaryIds: Set<String> = emptySet(),
    val exportIncludeRaw: Boolean = false,
    val exportIncludeDiary: Boolean = false,
    val exportDeIdentify: Boolean = true,
    val exportPreview: ConfirmedExportPreview? = null,
    val importPreview: ImportPreview? = null,
    val lastStatusMessage: String? = null,
    val interruptedDraftNotice: String? = null
) {
    val activeRoom: RoomRecord?
        get() = rooms.firstOrNull { it.roomId == selectedRoomId } ?: rooms.firstOrNull()

    val canPreviewExport: Boolean
        get() = selectedExportVisitIds.isNotEmpty()

    val canLaunchConfirmedExport: Boolean
        get() {
            val confirmed = exportPreview ?: return false
            if (selectedExportVisitIds.isEmpty()) return false
            val sel = confirmed.selection
            val expectedDiaries = if (exportIncludeDiary) selectedExportDiaryIds else emptySet()
            return confirmed.dataRevision == dataRevision &&
                sel.visitIds == selectedExportVisitIds &&
                sel.diaryIds == expectedDiaries &&
                sel.includeRawCsv == exportIncludeRaw &&
                sel.includeDiary == exportIncludeDiary &&
                sel.deIdentify == exportDeIdentify
        }
}
