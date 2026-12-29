package dev.fieldlab.probe.ui

import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CameraLensInventory
import dev.fieldlab.probe.capture.CaptureMode
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.LuxReading
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.WifiLiveState
import dev.fieldlab.probe.data.ConfirmedExportPreview
import dev.fieldlab.probe.data.DeviceProfileSpec
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.ExportSelection
import dev.fieldlab.probe.data.ImportOptions
import dev.fieldlab.probe.data.ImportResult
import dev.fieldlab.probe.data.PassStore
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.AbaContrastSummary
import dev.fieldlab.probe.evidence.ComparisonEngine
import dev.fieldlab.probe.evidence.ComparisonOutcome
import dev.fieldlab.probe.evidence.ComparisonRequest
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.EvidenceAssembler
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.MotionPolicy
import dev.fieldlab.probe.evidence.NextPoint
import dev.fieldlab.probe.evidence.PointSurveyStatus
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.ReviewedVisitBundle
import dev.fieldlab.probe.evidence.StreamQualityFacts
import dev.fieldlab.probe.evidence.WifiLegRole
import dev.fieldlab.probe.evidence.WifiLegSession
import dev.fieldlab.probe.evidence.WifiSessionResult
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.session.CapturePhase
import dev.fieldlab.probe.session.CaptureSnapshot
import dev.fieldlab.probe.session.FrozenVisit
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.session.VisitSaveSink
import dev.fieldlab.probe.survey.PassReducer
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.survey.StopState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Application-scoped / configuration-retained UI state controller (W06).
 *
 * Enforces:
 * - Zero SQLite reads, native preparation, or exchange IO on the UI thread.
 * - Monotonic readRevision cancels/discards obsolete async reads on rapid room/visit changes (F12).
 * - Single authoritative save path routed through CaptureCoordinator.save() -> VisitStore.commitReviewedVisit().
 * - Consumable UiEffect IDs delivered once.
 */
class FieldLabController(
    val visitStore: VisitStore,
    val passStore: PassStore,
    val diaryStore: DiaryStore,
    val exchangeService: ExchangeService,
    val analyzer: NativeAnalyzer,
    val coordinator: CaptureCoordinator,
    private val ioExecutor: (Runnable) -> Unit,
    private val uiDispatcher: (Runnable) -> Unit,
    private val buildVersion: String,
    private val apiLevel: Int,
    private val buildFamily: String,
    private val motionPolicy: MotionPolicy = MotionPolicy(),
    private val profileVerified: Boolean = false
) {
    private val readSeq = AtomicLong(0L)
    private val dataRev = AtomicLong(0L)
    private val effectSeq = AtomicLong(0L)
    private val exportPreviewSeq = AtomicLong(0L)
    private val wifiLegSession = WifiLegSession()

    @Volatile
    private var pendingConfirmedExport: ConfirmedExportPreview? = null

    @Volatile
    private var pendingReviewedBundle: ReviewedVisitBundle? = null

    private val _state = MutableStateFlow(
        SurveyUiState(
            nativeAvailable = analyzer.isAvailable(),
            captureSnapshot = coordinator.snapshot()
        )
    )
    val state: StateFlow<SurveyUiState> = _state.asStateFlow()

    private val _effect = MutableStateFlow<UiEffect?>(null)
    val effect: StateFlow<UiEffect?> = _effect.asStateFlow()

    val saveSink: VisitSaveSink = object : VisitSaveSink {
        override fun commit(frozen: FrozenVisit, analysis: AnalysisResult): SaveResult {
            val bundle = pendingReviewedBundle?.takeIf { it.request.attemptId == frozen.request.attemptId }
                ?: evaluateBundle(frozen, analysis)
            val profile = synchronized(visitStore.writeLock) {
                DeviceProfileSpec.buildLocal(
                    db = visitStore.dbWrite(),
                    capabilities = _state.value.capabilities,
                    apiLevel = apiLevel,
                    buildFamily = buildFamily,
                    verified = profileVerified
                )
            }
            return visitStore.commitReviewedVisit(
                frozen = frozen,
                bundle = bundle,
                profile = profile,
                buildVersion = buildVersion,
                role = frozen.request.passRole
            )
        }
    }

    init {
        coordinator.addListener(::onCaptureSnapshot)
    }

    fun initializeStaticCapabilities(capabilities: List<CapabilityInfo>, lenses: List<CameraLensInventory>) {
        _state.update { it.copy(capabilities = capabilities, lenses = lenses, nativeAvailable = analyzer.isAvailable()) }
        reconcileAndReload()
    }

    fun restoreSavedSelection(
        screenKey: String?,
        roomId: String?,
        passId: String?,
        compareVisitId: String?,
        interruptedNotice: String? = null
    ) {
        val restoredScreen = AppScreen.entries.firstOrNull { it.routeKey == screenKey } ?: AppScreen.START
        val safeScreen = if (restoredScreen == AppScreen.CAPTURE && coordinator.snapshot().phase == CapturePhase.IDLE) {
            AppScreen.SETUP
        } else {
            restoredScreen
        }
        invalidateExportPreview()
        _state.update {
            it.copy(
                screen = safeScreen,
                selectedRoomId = roomId ?: it.selectedRoomId,
                activePassId = passId ?: it.activePassId,
                compareVisitId = compareVisitId ?: it.compareVisitId,
                exportPreview = null,
                interruptedDraftNotice = interruptedNotice ?: it.interruptedDraftNotice
            )
        }
        reloadWorkspace()
    }

    fun consumeEffect(id: Long) {
        if (_effect.value?.id == id) _effect.value = null
    }

    fun navigate(screen: AppScreen) {
        _state.update { it.copy(screen = screen, interruptedDraftNotice = null) }
        if (screen == AppScreen.MAP || screen == AppScreen.COMPARE || screen == AppScreen.HISTORY || screen == AppScreen.EVIDENCE || screen == AppScreen.CONTEXT) {
            reloadWorkspace()
        }
    }

    fun updateWifiState(wifi: WifiLiveState) {
        wifi.latest?.let { obs -> wifiLegSession.recordObservation(obs) }
        _state.update { it.copy(wifiState = wifi) }
    }

    fun startWifiLeg(role: WifiLegRole, trafficContext: String = "idle", nowElapsedNs: Long = System.nanoTime()): WifiSessionResult? {
        wifiLegSession.startLeg(role, nowElapsedNs, trafficContext)
        _state.value.wifiState.latest?.let { wifiLegSession.recordObservation(it) }
        val result = wifiLegSession.evaluate(nowElapsedNs)
        val reason = result.comparison?.statusReason ?: result.incompleteReason ?: "collecting"
        _state.update { it.copy(lastStatusMessage = "Wi-Fi ${role.name.lowercase()} leg active: $reason") }
        return result
    }

    fun finishWifiLeg(nowElapsedNs: Long = System.nanoTime()): WifiSessionResult {
        wifiLegSession.endLeg(nowElapsedNs)
        val result = wifiLegSession.evaluate(nowElapsedNs)
        val cmp = result.comparison
        val msg = if (cmp != null) {
            "Wi-Fi comparison (${if (cmp.trendEligible) "eligible" else "withheld"}): ${cmp.explanation}"
        } else {
            "Wi-Fi comparison withheld: ${result.incompleteReason ?: "incomplete_legs"}"
        }
        _state.update { it.copy(lastStatusMessage = msg) }
        return result
    }

    fun resetWifiLegs() {
        wifiLegSession.onRestart()
        _state.update { it.copy(lastStatusMessage = "Wi-Fi 3-leg session reset.") }
    }

    fun updateLuxState(lux: LuxReading) {
        _state.update { it.copy(luxState = lux) }
    }

    fun selectRoom(roomId: String) {
        _state.update {
            it.copy(
                selectedRoomId = roomId,
                activePassId = null,
                activePassProjection = null,
                selectedPointId = null
            )
        }
        reloadWorkspace()
    }

    fun selectPoint(pointId: String?, label: String) {
        _state.update { it.copy(selectedPointId = pointId, selectedPointLabel = label) }
    }

    fun selectRouteKind(kind: RouteKind) {
        _state.update { it.copy(selectedRouteKind = kind) }
    }

    fun selectAbaPoints(pointAId: String?, pointBId: String?) {
        _state.update { it.copy(abaPointAId = pointAId, abaPointBId = pointBId) }
    }

    fun selectSettleSeconds(seconds: Int) {
        _state.update { it.copy(settleSeconds = seconds.coerceIn(2, 15)) }
    }

    fun selectPass(passId: String) {
        _state.update { it.copy(activePassId = passId) }
        reloadWorkspace()
    }

    fun selectCompareVisit(visitId: String, scope: ReferenceScope = _state.value.comparisonReferenceScope) {
        _state.update {
            it.copy(
                compareVisitId = visitId,
                comparisonReferenceScope = scope,
                compareReplayReport = null,
                screen = AppScreen.COMPARE
            )
        }
        reloadWorkspace()
    }

    fun setComparisonReferenceScope(scope: ReferenceScope) {
        _state.update { it.copy(comparisonReferenceScope = scope) }
        reloadWorkspace()
    }

    fun toggleMapScaleLock(lock: Boolean) {
        _state.update { cur ->
            if (!lock) {
                cur.copy(lockedMapScale = null)
            } else {
                val vals = cur.activePassProjection?.cells?.mapNotNull { it.qualifiedValueUt ?: it.diagnosticValueUt }.orEmpty()
                val lo = vals.minOrNull() ?: 0.0
                val hi = vals.maxOrNull()?.takeIf { it > lo } ?: (lo + 1.0)
                cur.copy(lockedMapScale = LockedMapScale(lo, hi, "uT", "magnetic_total_median"))
            }
        }
    }

    private fun invalidateExportPreview() {
        exportPreviewSeq.incrementAndGet()
        pendingConfirmedExport = null
    }

    fun toggleExportVisitSelection(visitId: String) {
        invalidateExportPreview()
        _state.update { cur ->
            val next = cur.selectedExportVisitIds.toMutableSet()
            if (!next.add(visitId)) next.remove(visitId)
            cur.copy(selectedExportVisitIds = next.toSet(), exportPreview = null)
        }
    }

    fun setAllExportVisitsSelected(selected: Boolean) {
        invalidateExportPreview()
        _state.update { cur ->
            val next = if (selected) cur.allVisits.map { it.visitId }.toSet() else emptySet()
            cur.copy(selectedExportVisitIds = next, exportPreview = null)
        }
    }

    fun toggleExportDiarySelection(diaryId: String) {
        invalidateExportPreview()
        _state.update { cur ->
            val next = cur.selectedExportDiaryIds.toMutableSet()
            if (!next.add(diaryId)) next.remove(diaryId)
            cur.copy(selectedExportDiaryIds = next.toSet(), exportPreview = null)
        }
    }

    fun setAllExportDiarySelected(selected: Boolean) {
        invalidateExportPreview()
        _state.update { cur ->
            val next = if (selected) cur.diaryEntries.map { it.diaryId }.toSet() else emptySet()
            cur.copy(selectedExportDiaryIds = next, exportPreview = null)
        }
    }

    fun setExportOptions(includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) {
        invalidateExportPreview()
        _state.update { cur ->
            cur.copy(
                exportIncludeRaw = includeRaw,
                exportIncludeDiary = includeDiary,
                exportDeIdentify = deIdentify,
                exportPreview = null
            )
        }
    }

    fun createRoom(alias: String, isGrid: Boolean, gridSize: Int = 3) {
        val clean = alias.trim()
        if (clean.isEmpty()) return
        ioExecutor(Runnable {
            val rm = visitStore.createRoom(clean, isGrid)
            if (isGrid) {
                if (gridSize == 5 || gridSize == 9) {
                    visitStore.ensureDenseGrid(rm.roomId, rm.currentGeometryRev, gridSize)
                } else {
                    visitStore.ensureDefault3x3Grid(rm.roomId, rm.currentGeometryRev)
                }
            }
            bumpDataAndReload(selectedRoomIdOverride = rm.roomId, status = "Created room '${rm.alias}'.")
        })
    }

    fun addLandmarkPoint(label: String, isReference: Boolean = false) {
        val clean = label.trim()
        val rm = _state.value.activeRoom ?: return
        if (clean.isEmpty()) return
        ioExecutor(Runnable {
            val pt = visitStore.upsertPoint(
                roomId = rm.roomId,
                geometryRev = rm.currentGeometryRev,
                label = clean,
                role = if (isReference) "reference" else "landmark"
            )
            bumpDataAndReload(status = "Added landmark '${pt.label}'.")
        })
    }

    fun startNewPass(routeKind: RouteKind, pointIdOverride: String? = null) {
        ioExecutor(Runnable {
            val rm = _state.value.activeRoom ?: visitStore.createRoom("Default Room", isGrid = true).also {
                visitStore.ensureDefault3x3Grid(it.roomId, it.currentGeometryRev)
            }
            val pts = visitStore.listPoints(rm.roomId, rm.currentGeometryRev).ifEmpty {
                if (rm.isGrid) visitStore.ensureDefault3x3Grid(rm.roomId, rm.currentGeometryRev)
                else listOf(visitStore.upsertPoint(rm.roomId, rm.currentGeometryRev, "L1", role = "landmark"))
            }
            val planned = when (routeKind) {
                RouteKind.FORWARD -> PassReducer.plan3x3(pts, reverse = false)
                RouteKind.REVERSE -> PassReducer.plan3x3(pts, reverse = true)
                RouteKind.QUICK_ABA -> {
                    val acc = pts.filter { it.accessible }
                    val pA = acc.firstOrNull { it.pointId == _state.value.abaPointAId } ?: acc.firstOrNull()
                    val pB = acc.firstOrNull { it.pointId == _state.value.abaPointBId && it.pointId != pA?.pointId }
                        ?: acc.firstOrNull { it.pointId != pA?.pointId }
                    if (pA == null || pB == null) {
                        postStatus("Quick A-B-A requires two distinct accessible points.")
                        return@Runnable
                    }
                    PassReducer.planQuickAba(pA, pB)
                }
                RouteKind.LANDMARKS -> PassReducer.planLandmarks(pts, pts.firstOrNull { it.role == "reference" })
                RouteKind.DENSE_5X5 -> {
                    val densePts = if (pts.size < 25) visitStore.ensureDenseGrid(rm.roomId, rm.currentGeometryRev, 5) else pts
                    PassReducer.planDenseGrid(5, densePts)
                }
                RouteKind.DENSE_9X9 -> {
                    val densePts = if (pts.size < 81) visitStore.ensureDenseGrid(rm.roomId, rm.currentGeometryRev, 9) else pts
                    PassReducer.planDenseGrid(9, densePts)
                }
                else -> {
                    val target = pts.firstOrNull { it.pointId == pointIdOverride }
                        ?: pts.firstOrNull { it.label == _state.value.selectedPointLabel }
                        ?: pts.first()
                    PassReducer.planSingle(target)
                }
            }
            val created = passStore.createPass(rm.roomId, rm.currentGeometryRev, routeKind, planned)
            val firstStop = created.nextStop
            val firstLabel = pts.firstOrNull { it.pointId == firstStop?.pointId }?.label ?: _state.value.selectedPointLabel
            uiDispatcher(Runnable {
                _state.update {
                    it.copy(
                        selectedRoomId = rm.roomId,
                        activePassId = created.pass.passId,
                        selectedRouteKind = routeKind,
                        selectedPointId = firstStop?.pointId,
                        selectedPointLabel = firstLabel,
                        screen = AppScreen.SETUP
                    )
                }
            })
            bumpDataAndReload(selectedRoomIdOverride = rm.roomId, activePassIdOverride = created.pass.passId)
        })
    }

    fun endActivePassPartial() {
        val pass = _state.value.activePassProjection?.summary?.pass ?: return
        ioExecutor(Runnable {
            runCatching { passStore.endPassPartial(pass.passId, pass.revision) }
            bumpDataAndReload(status = "Marked pass ${pass.direction} partial.")
        })
    }

    fun markStopBlocked(stopId: String, pointId: String, reason: String = "blocked_by_user") {
        val snap = _state.value
        val pass = snap.activePassProjection?.summary?.pass
        ioExecutor(Runnable {
            val rm = snap.activeRoom ?: return@Runnable
            runCatching {
                visitStore.recordInaccessiblePointVisit(
                    sessionId = "inacc_${rm.roomId}",
                    roomId = rm.roomId,
                    geometryRev = rm.currentGeometryRev,
                    pointId = pointId,
                    reason = reason,
                    nowNs = System.nanoTime(),
                    passId = pass?.passId,
                    stopId = stopId,
                    expectedPassRevision = pass?.revision
                )
            }.onFailure { err ->
                postStatus("Could not mark stop blocked: ${err.message}")
                return@Runnable
            }
            bumpDataAndReload(status = "Recorded blocked stop ($reason).")
        })
    }

    fun beginCapture(
        poseLabel: String,
        marker: String,
        heightCmText: String,
        mounting: String,
        surfaceLabel: String,
        retention: RetentionChoice,
        comfortRating: Int?,
        comfortWilling: Boolean?,
        comfortNote: String
    ) {
        val cur = _state.value
        ioExecutor(Runnable {
            val rm = cur.activeRoom ?: visitStore.createRoom("Default Room", isGrid = true).also {
                visitStore.ensureDefault3x3Grid(it.roomId, it.currentGeometryRev)
            }
            val pts = visitStore.listPoints(rm.roomId, rm.currentGeometryRev).ifEmpty {
                visitStore.ensureDefault3x3Grid(rm.roomId, rm.currentGeometryRev)
            }
            val activePassSummary = cur.activePassId?.let { passStore.loadPassMapProjection(it)?.summary }
            val nextStop = activePassSummary?.nextStop
            val targetPoint = nextStop?.let { st -> pts.firstOrNull { it.pointId == st.pointId } }
                ?: pts.firstOrNull { it.pointId == cur.selectedPointId }
                ?: pts.firstOrNull { it.label == cur.selectedPointLabel }
                ?: visitStore.upsertPoint(rm.roomId, rm.currentGeometryRev, cur.selectedPointLabel)

            // Ensure a pass & stop exist for every capture so progress and references are durable (W04).
            val (passId, stopId, passRole, passDir, passRev) = if (activePassSummary != null && nextStop != null && activePassSummary.pass.roomId == rm.roomId) {
                Quint(activePassSummary.pass.passId, nextStop.stopId, nextStop.role, activePassSummary.pass.direction, activePassSummary.pass.revision)
            } else {
                val single = passStore.createPass(rm.roomId, rm.currentGeometryRev, RouteKind.SINGLE, PassReducer.planSingle(targetPoint))
                val st = single.stops.first()
                Quint(single.pass.passId, st.stopId, st.role, single.pass.direction, single.pass.revision)
            }

            if (comfortRating != null) {
                diaryStore.addEntry(
                    comfortRating = comfortRating,
                    activity = "pre-capture",
                    interruptions = "",
                    willingToRepeat = comfortWilling,
                    note = comfortNote.ifBlank { null },
                    consentAcknowledged = true,
                    roomAliasOptional = rm.alias,
                    pointLabelOptional = targetPoint.label
                )
            }

            val heightCm = heightCmText.trim().toIntOrNull()?.takeIf { it in 0..400 }
            val attemptId = UUID.randomUUID().toString().replace("-", "").take(16)
            val req = CaptureRequest(
                attemptId = attemptId,
                sessionId = "sess_$attemptId",
                roomId = rm.roomId,
                geometryRevision = rm.currentGeometryRev,
                pointId = targetPoint.pointId,
                mode = CaptureMode.MAGNETIC_CALIBRATED,
                pose = PoseSpec(
                    orientationLabel = poseLabel.trim().ifEmpty { "flat-face-up-portrait" },
                    handsetMarker = marker.trim().ifEmpty { "bottom-centre-usb-port" },
                    heightCm = heightCm,
                    heightMm = heightCm?.times(10),
                    heightConvention = rm.heightConvention,
                    mounting = mounting.trim().ifEmpty { "resting-flat" },
                    surfaceLabel = surfaceLabel.trim().ifEmpty { "table-or-tripod" }
                ),
                settleNs = cur.settleSeconds * 1_000_000_000L,
                recordNs = 12_000_000_000L,
                retention = retention,
                includeImu = true,
                operatingConditions = linkedMapOf("mounting" to mounting, "surface" to surfaceLabel),
                passId = passId,
                stopId = stopId,
                passRole = passRole,
                passDirection = passDir,
                expectedPassRevision = passRev
            )
            uiDispatcher(Runnable {
                _state.update {
                    it.copy(
                        selectedRoomId = rm.roomId,
                        activePassId = passId,
                        selectedPointId = targetPoint.pointId,
                        selectedPointLabel = targetPoint.label
                    )
                }
                if (coordinator.start(req)) {
                    _state.update { it.copy(screen = AppScreen.CAPTURE) }
                }
            })
        })
    }

    fun cancelCapture(reason: String = "Cancelled by user.") {
        coordinator.cancelActive(reason)
    }

    fun saveReviewedVisit() {
        val snap = _state.value.captureSnapshot
        if (snap.phase != CapturePhase.REVIEW) return
        coordinator.save(snap.generation, saveSink)
    }

    fun retakeReviewedVisit() {
        val snap = _state.value.captureSnapshot
        if (snap.phase == CapturePhase.SAVING) return
        pendingReviewedBundle = null
        coordinator.discard(snap.generation)
        _state.update { it.copy(reviewMotion = null, reviewBundle = null, screen = AppScreen.SETUP) }
    }

    fun discardReviewedVisit() {
        val snap = _state.value.captureSnapshot
        if (snap.phase == CapturePhase.SAVING) return
        pendingReviewedBundle = null
        coordinator.discard(snap.generation)
        _state.update { it.copy(reviewMotion = null, reviewBundle = null, screen = AppScreen.START) }
    }

    fun repeatComparedPoint() {
        val v = _state.value.compareVisit
        if (v == null) {
            navigate(AppScreen.SETUP)
            return
        }
        val lbl = _state.value.pointLabelsById[v.pointId] ?: _state.value.selectedPointLabel
        _state.update {
            it.copy(
                selectedRoomId = v.roomId,
                selectedPointId = v.pointId,
                selectedPointLabel = lbl,
                selectedRouteKind = RouteKind.SINGLE,
                activePassId = null,
                screen = AppScreen.SETUP
            )
        }
        reloadWorkspace()
    }

    fun replayComparedVisitFromDestination() {
        val visitId = _state.value.compareVisit?.visitId ?: return
        ioExecutor(Runnable {
            val report = exchangeService.replayImportedVisit(visitId, analyzer, saveRecalculationRev = null)
            uiDispatcher(Runnable {
                _state.update {
                    it.copy(
                        compareReplayReport = report,
                        lastStatusMessage = if (report.ok) {
                            "Destination replay matched (${report.replayedEventCount} samples, diff=${"%.6f".format(Locale.US, report.totalDiffUt ?: 0.0)} uT)."
                        } else {
                            "Replay unavailable: ${report.error}"
                        }
                    )
                }
            })
        })
    }

    fun addDiaryEntry(rating: Int, activity: String, interruptions: String, willing: Boolean?, note: String?) {
        ioExecutor(Runnable {
            diaryStore.addEntry(rating, activity, interruptions, willing, note, consentAcknowledged = true)
            bumpDataAndReload(status = "Saved voluntary comfort entry.")
        })
    }

    fun pairDiaryEntries(firstId: String, secondId: String) {
        if (firstId == secondId) return
        ioExecutor(Runnable {
            runCatching { diaryStore.createPair(firstId, secondId) }
                .onSuccess { bumpDataAndReload(status = "Created explicit diary pair.") }
                .onFailure { postStatus("Pairing failed: ${it.message}") }
        })
    }

    fun deleteDiaryEntry(diaryId: String) {
        ioExecutor(Runnable {
            diaryStore.deleteEntry(diaryId)
            bumpDataAndReload(status = "Deleted diary entry and invalidated dependent cards.")
        })
    }

    fun eraseAllDiary() {
        ioExecutor(Runnable {
            diaryStore.eraseAll()
            bumpDataAndReload(status = "Deleted all diary entries.")
        })
    }

    fun renameRoom(roomId: String, newAlias: String) {
        val clean = newAlias.trim()
        if (clean.isEmpty()) return
        ioExecutor(Runnable {
            visitStore.renameRoomAlias(roomId, clean)
            bumpDataAndReload(status = "Renamed room alias (ID preserved).")
        })
    }

    fun deleteVisit(visitId: String) {
        ioExecutor(Runnable {
            visitStore.eraseVisit(visitId)
            bumpDataAndReload(status = "Deleted visit and invalidated dependent outputs.")
        })
    }

    fun deleteRoom(roomId: String) {
        ioExecutor(Runnable {
            visitStore.eraseRoom(roomId)
            bumpDataAndReload(status = "Deleted room and associated visits.")
        })
    }

    fun eraseAllLocalData() {
        ioExecutor(Runnable {
            visitStore.eraseAll(diaryStore)
            bumpDataAndReload(selectedRoomIdOverride = null, activePassIdOverride = null, status = "Deleted all local data.")
        })
    }

    fun previewExport(includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) {
        val reqGen = exportPreviewSeq.incrementAndGet()
        pendingConfirmedExport = null
        _state.update { cur ->
            cur.copy(
                exportIncludeRaw = includeRaw,
                exportIncludeDiary = includeDiary,
                exportDeIdentify = deIdentify,
                exportPreview = null
            )
        }
        val cur = _state.value
        val visitIdsSnapshot = cur.selectedExportVisitIds.toSet()
        if (visitIdsSnapshot.isEmpty()) {
            postStatus("Select at least one visit to preview export.")
            return
        }
        val diaryIdsSnapshot = if (includeDiary) cur.selectedExportDiaryIds.toSet() else emptySet()
        val expectedDataRev = dataRev.get()
        val sel = ExportSelection(
            visitIds = visitIdsSnapshot,
            diaryIds = diaryIdsSnapshot,
            includeRawCsv = includeRaw,
            includeDiary = includeDiary,
            deIdentify = deIdentify,
            appVersion = buildVersion
        ).immutableCopy()

        ioExecutor(Runnable {
            val planResult = runCatching { exchangeService.planExport(sel) }
            uiDispatcher(Runnable {
                if (exportPreviewSeq.get() != reqGen || dataRev.get() != expectedDataRev) {
                    return@Runnable
                }
                val latest = _state.value
                val expectedDiaryNow = if (includeDiary) latest.selectedExportDiaryIds else emptySet()
                if (latest.selectedExportVisitIds != sel.visitIds ||
                    expectedDiaryNow != sel.diaryIds ||
                    latest.exportIncludeRaw != sel.includeRawCsv ||
                    latest.exportIncludeDiary != sel.includeDiary ||
                    latest.exportDeIdentify != sel.deIdentify
                ) {
                    return@Runnable
                }
                planResult.onSuccess { preview ->
                    val confirmed = ConfirmedExportPreview(
                        requestGeneration = reqGen,
                        dataRevision = expectedDataRev,
                        selection = sel,
                        preview = preview
                    )
                    _state.update { it.copy(exportPreview = confirmed, dataRevision = expectedDataRev) }
                }.onFailure { err ->
                    _state.update {
                        it.copy(
                            exportPreview = null,
                            lastStatusMessage = "Export preview unavailable: ${err.message}"
                        )
                    }
                }
            })
        })
    }

    fun requestExportLaunch(includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) {
        val cur = _state.value
        val confirmed = cur.exportPreview
        val expectedDiaryNow = if (includeDiary) cur.selectedExportDiaryIds else emptySet()
        val matchesConfirmed = confirmed != null &&
            confirmed.selection.visitIds.isNotEmpty() &&
            confirmed.requestGeneration == exportPreviewSeq.get() &&
            confirmed.dataRevision == dataRev.get() &&
            confirmed.selection.visitIds == cur.selectedExportVisitIds &&
            confirmed.selection.diaryIds == expectedDiaryNow &&
            confirmed.selection.includeRawCsv == includeRaw &&
            confirmed.selection.includeDiary == includeDiary &&
            confirmed.selection.deIdentify == deIdentify

        if (!matchesConfirmed || confirmed == null) {
            pendingConfirmedExport = null
            postStatus("Confirm an up-to-date export preview for selected visits before exporting.")
            return
        }
        pendingConfirmedExport = confirmed
        _effect.value = UiEffect.LaunchExportPicker(effectSeq.incrementAndGet(), "fieldlab-survey-v2.zip")
    }

    fun completeExportToStream(output: OutputStream?) {
        val confirmed = pendingConfirmedExport
        pendingConfirmedExport = null
        if (output == null) {
            postStatus("Export cancelled. Original visits untouched.")
            return
        }
        val cur = _state.value
        val validNow = confirmed != null &&
            confirmed.selection.visitIds.isNotEmpty() &&
            confirmed.requestGeneration == exportPreviewSeq.get() &&
            confirmed.dataRevision == dataRev.get() &&
            cur.exportPreview == confirmed &&
            cur.selectedExportVisitIds == confirmed.selection.visitIds
        if (!validNow || confirmed == null) {
            runCatching { output.close() }
            invalidateExportPreview()
            _state.update {
                it.copy(
                    exportPreview = null,
                    lastStatusMessage = "Export blocked: selection or source data changed after preview. Refresh preview and try again."
                )
            }
            return
        }
        ioExecutor(Runnable {
            val msg = runCatching {
                output.use { stream ->
                    if (exportPreviewSeq.get() != confirmed.requestGeneration || dataRev.get() != confirmed.dataRevision) {
                        throw IllegalStateException("Source data or selection changed before export write")
                    }
                    val res = exchangeService.exportToStream(confirmed.selection, stream)
                    "Exported v${res.schemaVersion} (${res.entryNames.size} entries, ${res.bytesWritten} B), SHA=${res.packageSha256.take(12)}. ${res.omittedDependenciesNote ?: ""}"
                }
            }.getOrElse {
                invalidateExportPreview()
                uiDispatcher(Runnable { _state.update { s -> s.copy(exportPreview = null) } })
                "Export blocked/failed: ${it.message}. Discard any incomplete external file."
            }
            postStatus(msg)
        })
    }

    fun requestImportLaunch() {
        _effect.value = UiEffect.LaunchImportPicker(effectSeq.incrementAndGet())
    }

    fun completeImportFromStream(input: InputStream?, retainRawOptIn: Boolean) {
        if (input == null) {
            postStatus("Import cancelled.")
            return
        }
        ioExecutor(Runnable {
            val msg = runCatching {
                input.use { stream ->
                    when (val res = exchangeService.importFromStream(stream, ImportOptions(retainRawOptIn = retainRawOptIn))) {
                        is ImportResult.Imported ->
                            "Imported ${res.roomsImported} rooms, ${res.passesImported} passes, ${res.visitsImported} visits, ${res.readingsImported} readings, ${res.rawFilesRetained}/${res.rawFilesImported} raw chunks retained, ${res.diaryImported} diary."
                        is ImportResult.Duplicate -> "Duplicate package ignored (SHA=${res.packageSha256.take(12)})."
                        is ImportResult.Rejected -> "Import rejected: ${res.reason}"
                    }
                }
            }.getOrElse { "Import failed: ${it.message}" }
            bumpDataAndReload(status = msg)
        })
    }

    fun reconcileAndReload() {
        ioExecutor(Runnable {
            val r = visitStore.reconcileOnStartup()
            val msg = if (r.pendingDeletesCleared + r.orphansRemoved + r.expiredMarked + r.corruptMarked + r.missingMarked > 0) {
                "Reconciled: cleared=${r.pendingDeletesCleared}, orphans=${r.orphansRemoved}, expired=${r.expiredMarked}, missing=${r.missingMarked}, corrupt=${r.corruptMarked}"
            } else null
            bumpDataAndReload(status = msg)
        })
    }

    fun runOpticsSyntheticSelfTest() {
        ioExecutor(Runnable {
            val w = 320
            val h = 320
            fun img(amp: Double): FloatArray = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                val dx = x - 160.0
                val dy = y - 160.0
                val g = if (amp > 0.0) exp(-(dx * dx + dy * dy) / (2.0 * 35.0 * 35.0)) else 0.0
                val sx = x + amp * g
                val sy = y + amp * 0.6 * g
                (128.0 + 28.0 * sin(0.57 * sx + 0.19 * sy) + 24.0 * cos(0.41 * sy - 0.31 * sx) +
                    18.0 * sin(0.93 * sx - 0.77 * sy) + 15.0 * cos(1.13 * sx + 0.89 * sy)).coerceIn(5.0, 250.0).toFloat()
            }
            val ref = img(0.0)
            val warp = img(0.9)
            val same = NativeBridge.analyseOptics(w, h, ref, ref, ref)
            val local = NativeBridge.analyseOptics(w, h, ref, ref, warp)
            val text = if (same == null || local == null) {
                "Native optics bridge unavailable."
            } else {
                "SYNTHETIC FIXTURE RESULT\nIdentical: status=${same[0].toInt()}, matched=${same[1].toInt()}, deltaP90=${"%.5f".format(Locale.US, same[4])} px\nLocal warp: status=${local[0].toInt()}, matched=${local[1].toInt()}, deltaP90=${"%.4f".format(Locale.US, local[4])} px"
            }
            uiDispatcher(Runnable { _state.update { it.copy(opticsSelfTestOutput = text) } })
        })
    }

    fun jumpToNextRecommendedPoint() {
        val rec = _state.value.nextPointRecommendation ?: return
        if (rec.finished || rec.pointId == null || rec.label == null) return
        _state.update {
            it.copy(
                selectedPointId = rec.pointId,
                selectedPointLabel = rec.label,
                screen = AppScreen.SETUP
            )
        }
        reloadWorkspace()
    }

    private fun onCaptureSnapshot(snap: CaptureSnapshot) {
        if (snap.phase == CapturePhase.REVIEW && snap.frozenVisit != null && snap.analysisResult != null) {
            val bundle = evaluateBundle(snap.frozenVisit, snap.analysisResult)
            pendingReviewedBundle = bundle
            _state.update { cur ->
                cur.copy(
                    captureSnapshot = snap,
                    reviewMotion = bundle.motion,
                    reviewBundle = bundle,
                    screen = if (cur.screen == AppScreen.CAPTURE) AppScreen.REVIEW else cur.screen
                )
            }
            return
        }
        if (snap.committedVisitId != null && snap.committedEffectId != null && _state.value.captureSnapshot.committedEffectId != snap.committedEffectId) {
            pendingReviewedBundle = null
            val committedId = snap.committedVisitId
            _state.update { cur ->
                cur.copy(
                    captureSnapshot = snap,
                    reviewMotion = null,
                    reviewBundle = null,
                    compareVisitId = committedId,
                    screen = AppScreen.COMPARE
                )
            }
            _effect.value = UiEffect.Navigate(snap.committedEffectId, AppScreen.COMPARE, committedId)
            bumpDataAndReload()
            return
        }
        _state.update { it.copy(captureSnapshot = snap) }
    }

    private fun evaluateBundle(frozen: FrozenVisit, analysis: AnalysisResult): ReviewedVisitBundle {
        val motion = MagneticQuality.screenMotion(frozen.imuSamples, frozen.recordStartNs, frozen.recordEndNs, motionPolicy)
        return EligibilityPolicy.evaluate(
            request = frozen.request,
            native = analysis,
            motion = motion,
            streamFacts = StreamQualityFacts.fromFrozen(frozen),
            profileVerified = profileVerified
        )
    }

    private fun bumpDataAndReload(
        selectedRoomIdOverride: String? = KEEP_SENTINEL,
        activePassIdOverride: String? = KEEP_SENTINEL,
        status: String? = null
    ) {
        val nextRev = dataRev.incrementAndGet()
        invalidateExportPreview()
        uiDispatcher(Runnable {
            _state.update { cur ->
                cur.copy(
                    dataRevision = nextRev,
                    selectedRoomId = if (selectedRoomIdOverride == KEEP_SENTINEL) cur.selectedRoomId else selectedRoomIdOverride,
                    activePassId = if (activePassIdOverride == KEEP_SENTINEL) cur.activePassId else activePassIdOverride,
                    exportPreview = null,
                    lastStatusMessage = status ?: cur.lastStatusMessage
                )
            }
            reloadWorkspace()
        })
    }

    /**
     * Loads a consistent workspace snapshot off the UI thread.
     * Monotonic readToken guarantees slow earlier reads NEVER replace a newer room or visit selection (F12).
     */
    fun reloadWorkspace() {
        val readToken = readSeq.incrementAndGet()
        val snapReq = _state.value
        ioExecutor(Runnable {
            val rev = dataRev.get()
            val rooms = visitStore.listRooms()
            val activeRoom = rooms.firstOrNull { it.roomId == snapReq.selectedRoomId } ?: rooms.firstOrNull()
            val points = activeRoom?.let { visitStore.listPoints(it.roomId, it.currentGeometryRev) } ?: emptyList()
            val allVisits = visitStore.listVisits()
            val allPoints = visitStore.listAllPoints()
            val labelMap = allPoints.associate { it.pointId to it.label }
            val passes = activeRoom?.let { passStore.listPasses(it.roomId) } ?: emptyList()
            val chosenPassId = snapReq.activePassId?.takeIf { id -> passes.any { it.passId == id } } ?: passes.firstOrNull()?.passId
            val passProj = chosenPassId?.let { passStore.loadPassMapProjection(it) }

            // Explicit compare visit lookup: missing/deleted visit stays unavailable (never falls back to newest!).
            val requestedCmpId = snapReq.compareVisitId
            val compareVisit = requestedCmpId?.let { id -> allVisits.firstOrNull { it.visitId == id } }
            val compareUnavailable = requestedCmpId != null && compareVisit == null

            var cmpOutcome: ComparisonOutcome? = null
            var abaSummary: AbaContrastSummary? = null
            var cmpBins = emptyList<dev.fieldlab.probe.data.RawBinRecord>()
            if (compareVisit != null) {
                val roomComps = passStore.loadComparableReadingsForRoom(compareVisit.roomId)
                val curComp = roomComps.firstOrNull { it.visitId == compareVisit.visitId }
                if (curComp != null) {
                    val refs = roomComps.filter { it.isReference }
                    cmpOutcome = ComparisonEngine.compare(
                        current = curComp,
                        candidates = roomComps,
                        referenceVisits = refs,
                        validatedRepeatabilityFloor = null,
                        request = ComparisonRequest(
                            currentReadingId = curComp.readingId,
                            referenceScope = snapReq.comparisonReferenceScope,
                            allowDescriptiveUnvalidated = true
                        )
                    )
                    if (curComp.passId != null) {
                        val passObj = passStore.getPass(curComp.passId)
                        if (passObj?.routeKind == RouteKind.QUICK_ABA) {
                            val passReadings = roomComps.filter { it.passId == curComp.passId }.sortedBy { it.stopOrdinal }
                            if (passReadings.size == 3) {
                                abaSummary = ComparisonEngine.computeAbaContrast(
                                    passReadings[0], passReadings[1], passReadings[2],
                                    labelMap[passReadings[0].pointId] ?: "A",
                                    labelMap[passReadings[1].pointId] ?: "B"
                                )
                            }
                        }
                    }
                }
                val st = visitStore.listStreamsForVisit(compareVisit.visitId).firstOrNull()
                if (st != null) cmpBins = visitStore.listRawBins(st.streamId)
            }

            val diaryEntries = diaryStore.listEntries()
            val diaryPairs = diaryStore.listPairs()
            val changedPairs = diaryStore.listChangedPairs()
            val vibObs = visitStore.listChannelObservations("vibration")

            // Grounded evidence & next-point calculation (W14).
            val refDrifting = cmpOutcome?.reference?.stable == false
            val activePassSummary = passProj?.summary
            val statuses = points.map { p ->
                val cell = passProj?.cells?.firstOrNull { it.pointId == p.pointId }
                val pv = allVisits.filter { it.pointId == p.pointId }
                val lastSeq = pv.mapNotNull { visitStore.getVisitContext(it.visitId)?.localCommitSeq }.maxOrNull()
                PointSurveyStatus(
                    pointId = p.pointId,
                    label = p.label,
                    accessible = p.accessible && cell?.blockedInPass != true,
                    isReference = p.role == "reference",
                    hasRejectedAttempt = cell?.rejectedOnly == true,
                    measuredCount = (cell?.qualifiedCount ?: 0) + (cell?.diagnosticCount ?: 0),
                    lastVisitedNs = pv.maxOfOrNull { it.createdWallMs } ?: 0L,
                    lastVisitedSeq = lastSeq
                )
            }
            val explorationStep = activePassSummary?.pass?.explorationStep ?: 0
            val rec = NextPoint.recommend(
                points = statuses,
                referenceDrifting = refDrifting,
                explorationStepCounter = explorationStep,
                stabilityValidated = false,
                roomId = activeRoom?.roomId,
                passId = activePassSummary?.pass?.passId,
                passRevision = activePassSummary?.pass?.revision,
                activeRouteInProgress = activePassSummary?.nextStop != null
            )
            val assembled = EvidenceAssembler.assemble(
                comparison = cmpOutcome,
                motion = null,
                reference = cmpOutcome?.reference,
                wifiComparison = wifiLegSession.evaluate(System.nanoTime()).comparison?.takeIf { it.trendEligible },
                changedDiaryPairs = changedPairs.map { it.second.diaryId to it.third.diaryId },
                magneticObservationIds = compareVisit?.let { listOf(it.visitId) } ?: emptyList(),
                cutoffSeq = compareVisit?.let { visitStore.getVisitContext(it.visitId)?.localCommitSeq }
            )
            val cards = assembled.cards

            // Discard obsolete read if another read started after this one (F12).
            if (readSeq.get() != readToken) return@Runnable

            uiDispatcher(Runnable {
                if (readSeq.get() != readToken) return@Runnable
                val validVisitIds = allVisits.mapTo(HashSet()) { it.visitId }
                val validDiaryIds = diaryEntries.mapTo(HashSet()) { it.diaryId }
                _state.update { cur ->
                    val prunedVisits = cur.selectedExportVisitIds.filterTo(LinkedHashSet()) { it in validVisitIds }.toSet()
                    val prunedDiaries = cur.selectedExportDiaryIds.filterTo(LinkedHashSet()) { it in validDiaryIds }.toSet()
                    val selectionChanged = prunedVisits != cur.selectedExportVisitIds || prunedDiaries != cur.selectedExportDiaryIds
                    cur.copy(
                        dataRevision = rev,
                        rooms = rooms,
                        selectedRoomId = activeRoom?.roomId,
                        points = points,
                        passes = passes,
                        activePassId = chosenPassId,
                        activePassProjection = passProj,
                        allVisits = allVisits,
                        pointLabelsById = labelMap,
                        compareVisit = compareVisit,
                        compareVisitUnavailable = compareUnavailable,
                        comparisonOutcome = cmpOutcome,
                        abaSummary = abaSummary,
                        compareBins = cmpBins,
                        diaryEntries = diaryEntries,
                        diaryPairs = diaryPairs,
                        vibrationObservations = vibObs,
                        evidenceCards = cards,
                        nextPointRecommendation = rec,
                        selectedExportVisitIds = prunedVisits,
                        selectedExportDiaryIds = prunedDiaries,
                        exportPreview = if (selectionChanged || cur.exportPreview?.dataRevision != rev) null else cur.exportPreview
                    )
                }
            })
        })
    }

    private fun postStatus(message: String) {
        uiDispatcher(Runnable { _state.update { it.copy(lastStatusMessage = message) } })
    }

    private data class Quint<A, B, C, D, E>(val first: A, val second: B, val third: C, val fourth: D, val fifth: E)

    companion object {
        private const val KEEP_SENTINEL = "__KEEP__"
    }
}
