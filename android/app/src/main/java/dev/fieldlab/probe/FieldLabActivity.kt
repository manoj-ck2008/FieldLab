package dev.fieldlab.probe

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import dev.fieldlab.probe.capture.AndroidCapabilitiesReader
import dev.fieldlab.probe.capture.AndroidMonotonicClock
import dev.fieldlab.probe.capture.AndroidSensorSource
import dev.fieldlab.probe.capture.Camera2OpticalBackend
import dev.fieldlab.probe.capture.CameraInventory
import dev.fieldlab.probe.capture.HandlerScheduler
import dev.fieldlab.probe.capture.LuxSource
import dev.fieldlab.probe.capture.OpticalSessionController
import dev.fieldlab.probe.capture.WifiSource
import dev.fieldlab.probe.data.DeviceProfileSpec
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.PassStore
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.NextPointRecommendation
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.survey.RouteKind
import dev.fieldlab.probe.ui.AppScreen
import dev.fieldlab.probe.ui.CaptureIntent
import dev.fieldlab.probe.ui.CaptureScreen
import dev.fieldlab.probe.ui.CompareScreen
import dev.fieldlab.probe.ui.ContextScreen
import dev.fieldlab.probe.ui.DiaryScreen
import dev.fieldlab.probe.ui.EvidenceScreen
import dev.fieldlab.probe.ui.FieldLabController
import dev.fieldlab.probe.ui.FieldLabTheme
import dev.fieldlab.probe.ui.HistoryAndSettingsScreen
import dev.fieldlab.probe.ui.OpticsScreen
import dev.fieldlab.probe.ui.ReviewScreen
import dev.fieldlab.probe.ui.SetupScreen
import dev.fieldlab.probe.ui.StartScreen
import dev.fieldlab.probe.ui.SurveyMapScreen
import dev.fieldlab.probe.ui.UiEffect
import dev.fieldlab.probe.ui.WifiScreen
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.Executors

/**
 * Thin Android boundary hosting Compose, permissions, document pickers, and foreground lifecycle (W06).
 * Performs zero SQLite reads, native input assembly, sensor policy, or arithmetic during composition.
 */
class FieldLabActivity : ComponentActivity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("FieldLabCapture")
    private val analysisExec = Executors.newSingleThreadExecutor()
    private val ioExec = Executors.newSingleThreadExecutor()

    private lateinit var dbHelper: FieldLabDatabase
    private lateinit var controller: FieldLabController
    private lateinit var wifiSource: WifiSource
    private lateinit var luxSource: LuxSource

    @Volatile
    private var inForeground = false

    @Volatile
    private var destroyed = false

    private var pendingImportRetainRaw = false
    private var pendingOpticalCameraId: String? = null

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val cid = pendingOpticalCameraId
        pendingOpticalCameraId = null
        controller.onCameraPermissionResult(granted, cid)
    }

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val out = uri?.let { runCatching { contentResolver.openOutputStream(it, "wt") }.getOrNull() }
        controller.completeExportToStream(out)
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val input = uri?.let { runCatching { contentResolver.openInputStream(it) }.getOrNull() }
        val retain = pendingImportRetainRaw
        pendingImportRetainRaw = false
        controller.completeImportFromStream(input, retain)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        captureThread.start()
        val worker = Handler(captureThread.looper)
        val sensors = getSystemService(SensorManager::class.java)!!
        val connectivity = getSystemService(ConnectivityManager::class.java)!!

        dbHelper = FieldLabDatabase(this)
        val chunkDir = File(filesDir, "raw_chunks")
        val capReader = AndroidCapabilitiesReader(sensors)
        val caps = capReader.read()
        val visitStore = VisitStore(
            dbHelper = dbHelper,
            chunks = RawChunkStore(chunkDir),
            defaultProfileProvider = { db ->
                DeviceProfileSpec.buildLocal(
                    db = db,
                    capabilities = caps,
                    apiLevel = Build.VERSION.SDK_INT,
                    buildFamily = "${Build.MANUFACTURER}-${Build.MODEL}",
                    verified = false
                )
            }
        )
        val passStore = PassStore(visitStore)
        val diaryStore = DiaryStore(dbHelper)
        val exchangeService = ExchangeService(visitStore, diaryStore, dbHelper, passStore)
        wifiSource = WifiSource(connectivity, uiHandler)
        luxSource = LuxSource(sensors, worker)

        val safeAnalysisExec: (Runnable) -> Unit = { task ->
            if (!destroyed && !analysisExec.isShutdown) {
                runCatching { analysisExec.execute(task) }
            }
        }
        val safeIoExec: (Runnable) -> Unit = { task ->
            if (!destroyed && !ioExec.isShutdown) {
                runCatching { ioExec.execute(task) }
            }
        }
        val safeUiPost: (Runnable) -> Unit = { task ->
            if (!destroyed) uiHandler.post(task)
        }

        val analyzer = NativeAnalyzer()
        val coordinator = CaptureCoordinator(
            capabilities = capReader,
            source = AndroidSensorSource(sensors, worker, AndroidMonotonicClock()),
            analyzer = analyzer,
            clock = AndroidMonotonicClock(),
            captureScheduler = HandlerScheduler(worker),
            analysisExecutor = safeAnalysisExec,
            ioExecutor = safeIoExec,
            uiDispatcher = safeUiPost,
            visitSaveSink = null,
            isForeground = { inForeground }
        )

        lateinit var opticalController: OpticalSessionController
        opticalController = OpticalSessionController(
            backend = Camera2OpticalBackend(this),
            canAcquireOptical = {
                inForeground &&
                    !destroyed &&
                    BuildConfig.CAMERA_CAPTURE_ENABLED &&
                    coordinator.snapshot().phase == dev.fieldlab.probe.session.CapturePhase.IDLE
            },
            analyzer = FieldLabController::nativeOpticalAnalyzer,
            onStateChanged = { snap ->
                if (!destroyed && ::controller.isInitialized) {
                    controller.updateOpticalSnapshot(snap)
                }
            }
        )

        controller = FieldLabController(
            visitStore = visitStore,
            passStore = passStore,
            diaryStore = diaryStore,
            exchangeService = exchangeService,
            analyzer = analyzer,
            coordinator = coordinator,
            ioExecutor = safeIoExec,
            uiDispatcher = safeUiPost,
            buildVersion = BuildConfig.VERSION_NAME,
            apiLevel = Build.VERSION.SDK_INT,
            buildFamily = "${Build.MANUFACTURER}-${Build.MODEL}",
            profileVerified = false,
            cameraCaptureVariantEnabled = BuildConfig.CAMERA_CAPTURE_ENABLED,
            opticalController = opticalController
        )

        safeIoExec(Runnable {
            val lenses = CameraInventory.enumerate(this@FieldLabActivity)
            safeUiPost(Runnable {
                if (!destroyed) controller.initializeStaticCapabilities(caps, lenses)
            })
        })

        wifiSource.addListener { controller.updateWifiState(it) }
        luxSource.addObserver { controller.updateLuxState(it) }

        if (savedInstanceState != null) {
            val restoredScreen = savedInstanceState.getString(KEY_SCREEN)
            val interrupted = if (restoredScreen == AppScreen.CAPTURE.routeKey || restoredScreen == AppScreen.REVIEW.routeKey) {
                "An uncommitted capture draft was cleared when the process restarted. Start a fresh capture."
            } else null
            val restoredIntent: CaptureIntent? = when (savedInstanceState.getString(KEY_INTENT_KIND)) {
                "single" -> {
                    val rm = savedInstanceState.getString(KEY_INTENT_ROOM)
                    val pt = savedInstanceState.getString(KEY_INTENT_POINT)
                    val lbl = savedInstanceState.getString(KEY_INTENT_LABEL)
                    val rev = savedInstanceState.getInt(KEY_INTENT_GEOM_REV, 1)
                    if (rm != null && pt != null && lbl != null) CaptureIntent.SinglePoint(rm, rev, pt, lbl) else null
                }
                "guided" -> {
                    val pid = savedInstanceState.getString(KEY_INTENT_PASS)
                    val sid = savedInstanceState.getString(KEY_INTENT_STOP)
                    val rm = savedInstanceState.getString(KEY_INTENT_ROOM)
                    val pt = savedInstanceState.getString(KEY_INTENT_POINT)
                    val lbl = savedInstanceState.getString(KEY_INTENT_LABEL)
                    if (pid != null && sid != null && rm != null && pt != null && lbl != null) {
                        CaptureIntent.GuidedStop(
                            passId = pid,
                            passRevision = savedInstanceState.getInt(KEY_INTENT_PASS_REV, 1),
                            stopId = sid,
                            roomId = rm,
                            geometryRev = savedInstanceState.getInt(KEY_INTENT_GEOM_REV, 1),
                            pointId = pt,
                            pointLabel = lbl,
                            stopOrdinal = savedInstanceState.getInt(KEY_INTENT_ORDINAL, 1),
                            totalStops = savedInstanceState.getInt(KEY_INTENT_TOTAL, 1),
                            role = savedInstanceState.getString(KEY_INTENT_ROLE) ?: "point",
                            direction = savedInstanceState.getString(KEY_INTENT_DIR) ?: "forward"
                        )
                    } else null
                }
                else -> null
            }
            controller.restoreSavedSelection(
                screenKey = restoredScreen,
                roomId = savedInstanceState.getString(KEY_ROOM_ID),
                passId = savedInstanceState.getString(KEY_PASS_ID),
                compareVisitId = savedInstanceState.getString(KEY_COMPARE_VISIT_ID),
                interruptedNotice = interrupted,
                restoredIntent = restoredIntent
            )
        }

        setContent {
            val isDark = isSystemInDarkTheme()
            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
                    navigationBarStyle = if (isDark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                )
                onDispose {}
            }

            FieldLabTheme(darkTheme = isDark) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val uiState by controller.state.collectAsState()
                    val pendingEffect by controller.effect.collectAsState()

                    LaunchedEffect(pendingEffect) {
                        when (val eff = pendingEffect) {
                            is UiEffect.LaunchExportPicker -> {
                                controller.consumeEffect(eff.id)
                                exportLauncher.launch(eff.suggestedName)
                            }
                            is UiEffect.LaunchImportPicker -> {
                                controller.consumeEffect(eff.id)
                                importLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
                            }
                            is UiEffect.OpenProbeActivity -> {
                                controller.consumeEffect(eff.id)
                                startActivity(Intent(this@FieldLabActivity, ProbeActivity::class.java))
                            }
                            is UiEffect.RequestCameraPermission -> {
                                controller.consumeEffect(eff.id)
                                if (BuildConfig.CAMERA_CAPTURE_ENABLED) {
                                    pendingOpticalCameraId = eff.cameraId
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                } else {
                                    controller.onCameraPermissionResult(false, eff.cameraId)
                                }
                            }
                            is UiEffect.Navigate -> {
                                controller.consumeEffect(eff.id)
                            }
                            null -> Unit
                        }
                    }

                    LaunchedEffect(uiState.screen) {
                        if (uiState.screen == AppScreen.WIFI) {
                            wifiSource.start()
                            while (true) {
                                delay(1_000L)
                                wifiSource.refreshReceiptAge()
                            }
                        } else {
                            wifiSource.stop()
                        }
                    }

                    LaunchedEffect(uiState.screen) {
                        if (uiState.screen == AppScreen.CONTEXT) {
                            luxSource.start()
                            while (true) {
                                delay(1_000L)
                                luxSource.refreshAge()
                            }
                        } else {
                            luxSource.stop()
                        }
                    }

                    Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                        when (uiState.screen) {
                            AppScreen.START -> StartScreen(
                                capabilities = uiState.capabilities,
                                nativeAvailable = uiState.nativeAvailable,
                                visitCount = uiState.allVisits.size,
                                activePass = uiState.activePassProjection?.summary?.pass,
                                interruptedNotice = uiState.interruptedDraftNotice,
                                onRepeatPoint = {
                                    controller.selectRouteKind(RouteKind.SINGLE)
                                    controller.navigate(AppScreen.SETUP)
                                },
                                onSurveyRoom = { controller.startNewPass(RouteKind.FORWARD) },
                                onQuickAba = {
                                    controller.selectRouteKind(RouteKind.QUICK_ABA)
                                    controller.navigate(AppScreen.SETUP)
                                },
                                onResumePass = { controller.navigate(AppScreen.MAP) },
                                onNavigate = { controller.navigate(it) }
                            )

                            AppScreen.SETUP -> SetupScreen(
                                rooms = uiState.rooms,
                                selectedRoom = uiState.activeRoom,
                                points = uiState.points,
                                selectedPointId = uiState.selectedPointId,
                                selectedPointLabel = uiState.selectedPointLabel,
                                routeKind = uiState.selectedRouteKind,
                                captureIntent = uiState.captureIntent,
                                abaPointAId = uiState.abaPointAId,
                                abaPointBId = uiState.abaPointBId,
                                settleSeconds = uiState.settleSeconds,
                                activePassProjection = uiState.activePassProjection,
                                statusMessage = uiState.lastStatusMessage,
                                onCreateRoom = { alias, isGrid, size -> controller.createRoom(alias, isGrid, size) },
                                onAddLandmark = { lbl, isRef -> controller.addLandmarkPoint(lbl, isRef) },
                                onSelectRoom = { controller.selectRoom(it) },
                                onSelectPoint = { pid, lbl -> controller.selectPoint(pid, lbl) },
                                onSelectRouteKind = { controller.selectRouteKind(it) },
                                onSelectAbaPoints = { a, b -> controller.selectAbaPoints(a, b) },
                                onSelectSettleSeconds = { controller.selectSettleSeconds(it) },
                                onStartPass = { controller.startNewPass(it) },
                                onResumePass = { controller.resumeGuidedPass(it) },
                                onBeginCapture = { pose, marker, heightCm, mounting, surface, ret, rating, willing, note ->
                                    controller.beginCapture(pose, marker, heightCm, mounting, surface, ret, rating, willing, note)
                                },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.CAPTURE -> CaptureScreen(
                                pointLabel = uiState.selectedPointLabel,
                                snapshot = uiState.captureSnapshot,
                                onCancel = { controller.cancelCapture("Cancelled by user.") },
                                onBackIdle = { controller.navigate(AppScreen.SETUP) }
                            )

                            AppScreen.REVIEW -> ReviewScreen(
                                pointLabel = uiState.selectedPointLabel,
                                snapshot = uiState.captureSnapshot,
                                motion = uiState.reviewMotion,
                                bundle = uiState.reviewBundle,
                                onSave = { controller.saveReviewedVisit() },
                                onRetake = { controller.retakeReviewedVisit() },
                                onDiscard = { controller.discardReviewedVisit() }
                            )

                            AppScreen.COMPARE -> CompareScreen(
                                currentVisit = uiState.compareVisit,
                                visitUnavailable = uiState.compareVisitUnavailable,
                                pointLabel = uiState.compareVisit?.let { uiState.pointLabelsById[it.pointId] ?: it.pointId } ?: uiState.selectedPointLabel,
                                comparison = uiState.comparisonOutcome,
                                referenceScope = uiState.comparisonReferenceScope,
                                abaSummary = uiState.abaSummary,
                                bins = uiState.compareBins,
                                replayReport = uiState.compareReplayReport,
                                onChangeReferenceScope = { controller.setComparisonReferenceScope(it) },
                                onReplayRaw = { controller.replayComparedVisitFromDestination() },
                                onRepeatPoint = { controller.repeatComparedPoint() },
                                onOpenHistory = { controller.navigate(AppScreen.HISTORY) },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.MAP -> SurveyMapScreen(
                                roomAlias = uiState.activeRoom?.alias ?: "New room",
                                passes = uiState.passes,
                                projection = uiState.activePassProjection,
                                lockedScale = uiState.lockedMapScale,
                                onSelectPass = { controller.selectPass(it) },
                                onStartPass = { controller.startNewPass(it) },
                                onEndPassPartial = { controller.endActivePassPartial() },
                                onToggleLockScale = { controller.toggleMapScaleLock(it) },
                                onTapCell = { pid, lbl ->
                                    controller.selectPoint(pid, lbl)
                                    controller.navigate(AppScreen.SETUP)
                                },
                                onMarkStopBlocked = { sid, pid -> controller.markStopBlocked(sid, pid) },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.WIFI -> WifiScreen(
                                wifiState = uiState.wifiState,
                                statusMessage = uiState.lastStatusMessage,
                                onStartLeg = { role -> controller.startWifiLeg(role, nowElapsedNs = android.os.SystemClock.elapsedRealtimeNanos()) },
                                onFinishLeg = { controller.finishWifiLeg(nowElapsedNs = android.os.SystemClock.elapsedRealtimeNanos()) },
                                onResetLegs = { controller.resetWifiLegs() },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.CONTEXT -> ContextScreen(
                                lux = uiState.luxState,
                                vibrations = uiState.vibrationObservations,
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.DIARY -> DiaryScreen(
                                entries = uiState.diaryEntries,
                                pairs = uiState.diaryPairs,
                                onAdd = { r, act, intr, w, note -> controller.addDiaryEntry(r, act, intr, w, note) },
                                onPair = { a, b -> controller.pairDiaryEntries(a, b) },
                                onDelete = { controller.deleteDiaryEntry(it) },
                                onEraseAll = { controller.eraseAllDiary() },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.OPTICS -> OpticsScreen(
                                lenses = uiState.lenses,
                                cameraCaptureVariantEnabled = uiState.cameraCaptureVariantEnabled,
                                opticalSnapshot = uiState.opticalSnapshot,
                                selfTestOutput = uiState.opticsSelfTestOutput,
                                statusMessage = uiState.lastStatusMessage,
                                onStartLiveOptics = { cid ->
                                    val granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                                    controller.requestStartLiveOptics(cid, granted)
                                },
                                onCompleteLiveOptics = { controller.completeLiveOpticsAcquisition() },
                                onCancelLiveOptics = { controller.cancelLiveOptics() },
                                onRunSelfTest = { controller.runOpticsSyntheticSelfTest() },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.EVIDENCE -> EvidenceScreen(
                                cards = uiState.evidenceCards,
                                recommendation = uiState.nextPointRecommendation
                                    ?: NextPointRecommendation(null, null, "Loading room status...", finished = false),
                                onJumpToPoint = { controller.jumpToNextRecommendedPoint() },
                                onBack = { controller.navigate(AppScreen.START) }
                            )

                            AppScreen.HISTORY -> HistoryAndSettingsScreen(
                                rooms = uiState.rooms,
                                visits = uiState.allVisits,
                                diaryEntries = uiState.diaryEntries,
                                pointLabels = uiState.pointLabelsById,
                                selectedExportVisitIds = uiState.selectedExportVisitIds,
                                selectedExportDiaryIds = uiState.selectedExportDiaryIds,
                                exportIncludeRaw = uiState.exportIncludeRaw,
                                exportIncludeDiary = uiState.exportIncludeDiary,
                                exportDeIdentify = uiState.exportDeIdentify,
                                exportPreview = uiState.exportPreview,
                                canPreviewExport = uiState.canPreviewExport,
                                canLaunchExport = uiState.canLaunchConfirmedExport,
                                statusMessage = uiState.lastStatusMessage,
                                onToggleExportVisit = { controller.toggleExportVisitSelection(it) },
                                onSelectAllExportVisits = { controller.setAllExportVisitsSelected(it) },
                                onToggleExportDiary = { controller.toggleExportDiarySelection(it) },
                                onSelectAllExportDiary = { controller.setAllExportDiarySelected(it) },
                                onChangeExportOptions = { raw, diary, deId -> controller.setExportOptions(raw, diary, deId) },
                                onPreviewExport = { raw, diary, deId -> controller.previewExport(raw, diary, deId) },
                                onExportPackage = { raw, diary, deId -> controller.requestExportLaunch(raw, diary, deId) },
                                onImportPackage = { retain ->
                                    pendingImportRetainRaw = retain
                                    controller.requestImportLaunch()
                                },
                                onRenameRoom = { id, alias -> controller.renameRoom(id, alias) },
                                onDeleteRoom = { controller.deleteRoom(it) },
                                onOpenVisitCompare = { controller.selectCompareVisit(it) },
                                onDeleteVisit = { controller.deleteVisit(it) },
                                onReconcileStorage = { controller.reconcileAndReload() },
                                onEraseAll = { controller.eraseAllLocalData() },
                                onOpenProbe = { startActivity(Intent(this@FieldLabActivity, ProbeActivity::class.java)) },
                                onBack = { controller.navigate(AppScreen.START) }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val s = controller.state.value
        outState.putString(KEY_SCREEN, s.screen.routeKey)
        outState.putString(KEY_ROOM_ID, s.selectedRoomId)
        outState.putString(KEY_PASS_ID, s.activePassId)
        outState.putString(KEY_COMPARE_VISIT_ID, s.compareVisitId)
        when (val ci = s.captureIntent) {
            is CaptureIntent.SinglePoint -> {
                outState.putString(KEY_INTENT_KIND, "single")
                outState.putString(KEY_INTENT_ROOM, ci.roomId)
                outState.putInt(KEY_INTENT_GEOM_REV, ci.geometryRev)
                outState.putString(KEY_INTENT_POINT, ci.pointId)
                outState.putString(KEY_INTENT_LABEL, ci.pointLabel)
            }
            is CaptureIntent.GuidedStop -> {
                outState.putString(KEY_INTENT_KIND, "guided")
                outState.putString(KEY_INTENT_PASS, ci.passId)
                outState.putInt(KEY_INTENT_PASS_REV, ci.passRevision)
                outState.putString(KEY_INTENT_STOP, ci.stopId)
                outState.putString(KEY_INTENT_ROOM, ci.roomId)
                outState.putInt(KEY_INTENT_GEOM_REV, ci.geometryRev)
                outState.putString(KEY_INTENT_POINT, ci.pointId)
                outState.putString(KEY_INTENT_LABEL, ci.pointLabel)
                outState.putInt(KEY_INTENT_ORDINAL, ci.stopOrdinal)
                outState.putInt(KEY_INTENT_TOTAL, ci.totalStops)
                outState.putString(KEY_INTENT_ROLE, ci.role)
                outState.putString(KEY_INTENT_DIR, ci.direction)
            }
            null -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        val s = controller.state.value
        if (s.screen == AppScreen.WIFI) wifiSource.start()
        if (s.screen == AppScreen.CONTEXT) luxSource.start()
    }

    override fun onPause() {
        inForeground = false
        controller.cancelCapture("Visit cancelled when the screen lost focus.")
        controller.onOpticalPause()
        super.onPause()
    }

    override fun onStop() {
        wifiSource.stop()
        luxSource.stop()
        controller.onOpticalPause()
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        uiHandler.removeCallbacksAndMessages(null)
        controller.cancelCapture("Activity destroyed.")
        controller.onOpticalPause()
        analysisExec.shutdown()
        ioExec.shutdown()
        captureThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        private const val KEY_SCREEN = "fieldlab_screen"
        private const val KEY_ROOM_ID = "fieldlab_room_id"
        private const val KEY_PASS_ID = "fieldlab_pass_id"
        private const val KEY_COMPARE_VISIT_ID = "fieldlab_compare_visit_id"
        private const val KEY_INTENT_KIND = "fieldlab_intent_kind"
        private const val KEY_INTENT_ROOM = "fieldlab_intent_room"
        private const val KEY_INTENT_GEOM_REV = "fieldlab_intent_geom_rev"
        private const val KEY_INTENT_POINT = "fieldlab_intent_point"
        private const val KEY_INTENT_LABEL = "fieldlab_intent_label"
        private const val KEY_INTENT_PASS = "fieldlab_intent_pass"
        private const val KEY_INTENT_PASS_REV = "fieldlab_intent_pass_rev"
        private const val KEY_INTENT_STOP = "fieldlab_intent_stop"
        private const val KEY_INTENT_ORDINAL = "fieldlab_intent_ordinal"
        private const val KEY_INTENT_TOTAL = "fieldlab_intent_total"
        private const val KEY_INTENT_ROLE = "fieldlab_intent_role"
        private const val KEY_INTENT_DIR = "fieldlab_intent_dir"
    }
}
