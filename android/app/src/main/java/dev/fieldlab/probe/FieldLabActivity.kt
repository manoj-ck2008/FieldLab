package dev.fieldlab.probe

import android.content.Intent
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.graphics.Color as AndroidColor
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.fieldlab.probe.capture.AndroidCapabilitiesReader
import dev.fieldlab.probe.capture.AndroidMonotonicClock
import dev.fieldlab.probe.capture.AndroidSensorSource
import dev.fieldlab.probe.capture.CameraInventory
import dev.fieldlab.probe.capture.CaptureMode
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.HandlerScheduler
import dev.fieldlab.probe.capture.LuxSource
import dev.fieldlab.probe.capture.PoseSpec
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.capture.WifiSource
import dev.fieldlab.probe.data.DiaryStore
import dev.fieldlab.probe.data.ExchangeService
import dev.fieldlab.probe.data.ExportSelection
import dev.fieldlab.probe.data.FieldLabDatabase
import dev.fieldlab.probe.data.ImportResult
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.VisitStore
import dev.fieldlab.probe.evidence.ComparableVisitReading
import dev.fieldlab.probe.evidence.ComparisonEngine
import dev.fieldlab.probe.evidence.EvidenceContext
import dev.fieldlab.probe.evidence.MagneticQuality
import dev.fieldlab.probe.evidence.NextPoint
import dev.fieldlab.probe.evidence.PointSurveyStatus
import dev.fieldlab.probe.evidence.Rules
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.session.CapturePhase
import dev.fieldlab.probe.session.CaptureSnapshot
import dev.fieldlab.probe.session.SaveResult
import dev.fieldlab.probe.ui.AppScreen
import dev.fieldlab.probe.ui.CaptureScreen
import dev.fieldlab.probe.ui.CompareScreen
import dev.fieldlab.probe.ui.ContextScreen
import dev.fieldlab.probe.ui.DiaryScreen
import dev.fieldlab.probe.ui.EvidenceScreen
import dev.fieldlab.probe.ui.FieldLabTheme
import dev.fieldlab.probe.ui.HistoryAndSettingsScreen
import dev.fieldlab.probe.ui.MapCellUi
import dev.fieldlab.probe.ui.OpticsScreen
import dev.fieldlab.probe.ui.ReviewScreen
import dev.fieldlab.probe.ui.SetupScreen
import dev.fieldlab.probe.ui.StartScreen
import dev.fieldlab.probe.ui.SurveyMapScreen
import dev.fieldlab.probe.ui.SurveyRoutes
import dev.fieldlab.probe.ui.WifiScreen
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class FieldLabActivity : ComponentActivity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("FieldLabCapture")
    private val analysisExec = Executors.newSingleThreadExecutor()
    private val ioExec = Executors.newSingleThreadExecutor()

    private lateinit var dbHelper: FieldLabDatabase
    private lateinit var visitStore: VisitStore
    private lateinit var diaryStore: DiaryStore
    private lateinit var exchangeService: ExchangeService
    private lateinit var coordinator: CaptureCoordinator
    private lateinit var capReader: AndroidCapabilitiesReader
    private lateinit var wifiSource: WifiSource
    private lateinit var luxSource: LuxSource

    private var pendingExportSelection: ExportSelection? = null
    private var lastActionMessage = mutableStateOf<String?>(null)
    private var dataEpoch = mutableIntStateOf(0)

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val sel = pendingExportSelection
        pendingExportSelection = null
        if (uri == null || sel == null) {
            lastActionMessage.value = "Export cancelled. Original visits untouched."
            return@registerForActivityResult
        }
        ioExec.execute {
            val msg = runCatching {
                val out = requireNotNull(contentResolver.openOutputStream(uri, "wt"))
                out.use { stream ->
                    val res = exchangeService.exportToStream(sel, stream)
                    "Exported ${res.entryNames.size} entries (${res.bytesWritten} B), SHA=${res.packageSha256.take(12)}. ${res.omittedDependenciesNote ?: ""}"
                }
            }.getOrElse { "Export failed: ${it.message}. Discard incomplete file." }
            uiHandler.post { lastActionMessage.value = msg }
        }
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            lastActionMessage.value = "Import cancelled."
            return@registerForActivityResult
        }
        ioExec.execute {
            val msg = runCatching {
                val input = requireNotNull(contentResolver.openInputStream(uri))
                input.use { stream ->
                    when (val res = exchangeService.importFromStream(stream)) {
                        is ImportResult.Imported -> "Imported ${res.roomsImported} rooms, ${res.visitsImported} visits, ${res.readingsImported} readings, ${res.rawFilesImported} raw CSVs, ${res.diaryImported} diary."
                        is ImportResult.Duplicate -> "Duplicate package ignored (SHA=${res.packageSha256.take(12)})."
                        is ImportResult.Rejected -> "Import rejected: ${res.reason}"
                    }
                }
            }.getOrElse { "Import failed: ${it.message}" }
            uiHandler.post {
                lastActionMessage.value = msg
                dataEpoch.intValue++
            }
        }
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
        visitStore = VisitStore(dbHelper, RawChunkStore(chunkDir))
        diaryStore = DiaryStore(dbHelper)
        exchangeService = ExchangeService(visitStore, diaryStore, dbHelper)
        capReader = AndroidCapabilitiesReader(sensors)
        wifiSource = WifiSource(connectivity, uiHandler)
        luxSource = LuxSource(sensors, worker)

        val analyzer = NativeAnalyzer()
        coordinator = CaptureCoordinator(
            capabilities = capReader,
            source = AndroidSensorSource(sensors, worker, AndroidMonotonicClock()),
            analyzer = analyzer,
            clock = AndroidMonotonicClock(),
            captureScheduler = HandlerScheduler(worker),
            analysisExecutor = { analysisExec.execute(it) },
            ioExecutor = { ioExec.execute(it) },
            uiDispatcher = { uiHandler.post(it) },
            visitSaveSink = visitStore
        )

        ioExec.execute {
            val report = visitStore.reconcileOnStartup()
            if (report.orphansRemoved + report.expiredMarked + report.corruptMarked + report.missingMarked > 0) {
                uiHandler.post {
                    lastActionMessage.value = "Reconciled: expired=${report.expiredMarked}, orphans=${report.orphansRemoved}, corrupt=${report.corruptMarked}, missing=${report.missingMarked}"
                }
            }
        }

        setContent {
            val isDark = isSystemInDarkTheme()
            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    }
                )
                onDispose {}
            }
            FieldLabTheme(darkTheme = isDark) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var routeKey by rememberSaveable { mutableStateOf(AppScreen.START.routeKey) }
                    var selectedRoomId by rememberSaveable { mutableStateOf<String?>(null) }
                    var selectedPointLabel by rememberSaveable { mutableStateOf("B2") }
                    var routeMode by rememberSaveable { mutableStateOf("single") }
                    var compareVisitId by rememberSaveable { mutableStateOf<String?>(null) }
                    var snap by remember { mutableStateOf(coordinator.snapshot()) }
                    var wifiState by remember { mutableStateOf(wifiSource.state()) }
                    var luxState by remember { mutableStateOf(luxSource.state()) }
                    var opticsSelfTest by remember { mutableStateOf<String?>(null) }

                    val epoch = dataEpoch.intValue
                    val lastMsg = lastActionMessage.value
                    val rooms = remember(epoch) { visitStore.listRooms() }
                    val activeRoom = remember(rooms, selectedRoomId) {
                        rooms.firstOrNull { it.roomId == selectedRoomId } ?: rooms.firstOrNull()
                    }
                    val points = remember(activeRoom, epoch) {
                        activeRoom?.let { visitStore.listPoints(it.roomId, it.currentGeometryRev) } ?: emptyList()
                    }
                    val allVisits = remember(epoch) { visitStore.listVisits() }
                    val pointLabelMap = remember(rooms, epoch) {
                        val map = mutableMapOf<String, String>()
                        rooms.forEach { r -> visitStore.listPoints(r.roomId, r.currentGeometryRev).forEach { map[it.pointId] = it.label } }
                        map
                    }
                    val diaryEntries = remember(epoch) { diaryStore.listEntries() }
                    val capabilities = remember { capReader.read() }
                    val lenses = remember { CameraInventory.enumerate(this@FieldLabActivity) }

                    LaunchedEffect(Unit) {
                        coordinator.addListener { s ->
                            snap = s
                            if (s.phase == CapturePhase.REVIEW && routeKey == AppScreen.CAPTURE.routeKey) {
                                routeKey = AppScreen.REVIEW.routeKey
                            }
                            if (s.committedVisitId != null && routeKey == AppScreen.REVIEW.routeKey) {
                                compareVisitId = s.committedVisitId
                                dataEpoch.intValue++
                                routeKey = AppScreen.COMPARE.routeKey
                            }
                        }
                        wifiSource.addListener { wifiState = it }
                        luxSource.addObserver { luxState = it }
                    }

                    val screen = AppScreen.entries.firstOrNull { it.routeKey == routeKey } ?: AppScreen.START
                    LaunchedEffect(screen) {
                        if (screen == AppScreen.WIFI) wifiSource.start() else wifiSource.stop()
                        if (screen == AppScreen.CONTEXT) luxSource.start() else luxSource.stop()
                    }

                    fun ensureActiveRoomAndPoint(label: String): Pair<String, String> {
                        val rm = activeRoom ?: visitStore.createRoom("Default Room", isGrid = true).also {
                            visitStore.ensureDefault3x3Grid(it.roomId, it.currentGeometryRev)
                            selectedRoomId = it.roomId
                            dataEpoch.intValue++
                        }
                        val existing = visitStore.listPoints(rm.roomId, rm.currentGeometryRev).firstOrNull { it.label == label }
                        val pt = existing ?: visitStore.upsertPoint(rm.roomId, rm.currentGeometryRev, label)
                        return rm.roomId to pt.pointId
                    }

                    Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                        when (screen) {
                            AppScreen.START -> StartScreen(
                                capabilities = capabilities,
                                nativeAvailable = analyzer.isAvailable(),
                                visitCount = allVisits.size,
                                onRepeatPoint = { routeMode = "single"; routeKey = AppScreen.SETUP.routeKey },
                                onSurveyRoom = { routeMode = "forward"; selectedPointLabel = "B2"; routeKey = AppScreen.SETUP.routeKey },
                                onQuickAba = { routeMode = "aba"; selectedPointLabel = "A"; routeKey = AppScreen.SETUP.routeKey },
                                onNavigate = { routeKey = it.routeKey }
                            )

                            AppScreen.SETUP -> SetupScreen(
                                rooms = rooms,
                                selectedRoom = activeRoom,
                                points = points,
                                selectedPointLabel = selectedPointLabel,
                                routeMode = routeMode,
                                onCreateRoom = { alias, isGrid ->
                                    val rm = visitStore.createRoom(alias, isGrid)
                                    if (isGrid) visitStore.ensureDefault3x3Grid(rm.roomId, rm.currentGeometryRev)
                                    selectedRoomId = rm.roomId
                                    dataEpoch.intValue++
                                },
                                onSelectRoom = { selectedRoomId = it },
                                onSelectPoint = { selectedPointLabel = it },
                                onSelectRouteMode = { routeMode = it },
                                onBeginCapture = { pose, marker, heightCm, retention, comfortRating, comfortNote ->
                                    val (rmId, ptId) = ensureActiveRoomAndPoint(selectedPointLabel)
                                    if (comfortRating != null) {
                                        diaryStore.addEntry(
                                            comfortRating = comfortRating,
                                            activity = "pre-capture",
                                            interruptions = "",
                                            willingToRepeat = true,
                                            note = comfortNote.ifBlank { null },
                                            consentAcknowledged = true,
                                            roomAliasOptional = activeRoom?.alias,
                                            pointLabelOptional = selectedPointLabel
                                        )
                                        dataEpoch.intValue++
                                    }
                                    val req = CaptureRequest(
                                        attemptId = UUID.randomUUID().toString().replace("-", "").take(16),
                                        sessionId = "sess_${rmId}_$routeMode",
                                        roomId = rmId,
                                        geometryRevision = activeRoom?.currentGeometryRev ?: 1,
                                        pointId = ptId,
                                        mode = CaptureMode.MAGNETIC_CALIBRATED,
                                        pose = PoseSpec(pose, marker, heightCm.toIntOrNull()),
                                        retention = retention,
                                        includeImu = true,
                                        operatingConditions = mapOf("pass" to routeMode)
                                    )
                                    if (coordinator.start(req)) {
                                        routeKey = AppScreen.CAPTURE.routeKey
                                    }
                                },
                                onBack = { routeKey = AppScreen.START.routeKey }
                            )

                            AppScreen.CAPTURE -> CaptureScreen(
                                pointLabel = selectedPointLabel,
                                snapshot = snap,
                                onCancel = { coordinator.cancelActive("Cancelled by user.") },
                                onBackIdle = { routeKey = AppScreen.SETUP.routeKey }
                            )

                            AppScreen.REVIEW -> {
                                val motion = remember(snap.frozenVisit) {
                                    snap.frozenVisit?.let { fv ->
                                        MagneticQuality.screenMotion(fv.imuSamples, fv.recordStartNs, fv.recordEndNs)
                                    }
                                }
                                ReviewScreen(
                                    pointLabel = selectedPointLabel,
                                    snapshot = snap,
                                    motion = motion,
                                    onSave = {
                                        val frozen = snap.frozenVisit
                                        val ar = snap.analysisResult
                                        if (frozen != null && ar != null) {
                                            val role = if (selectedPointLabel == "B2") "reference_start" else "point"
                                            ioExec.execute {
                                                val res = visitStore.commitVisit(
                                                    frozen = frozen,
                                                    analysis = ar,
                                                    visitId = "vt_${frozen.request.attemptId}",
                                                    profileId = "local_${android.os.Build.MODEL.replace(" ", "_")}",
                                                    buildVersion = BuildConfig.VERSION_NAME,
                                                    role = role,
                                                    decision = if (ar.failure.name == "NONE") "accepted" else "rejected",
                                                    passDirection = routeMode
                                                )
                                                uiHandler.post {
                                                    when (res) {
                                                        is SaveResult.Committed -> {
                                                            compareVisitId = res.visitId
                                                            coordinator.discard(snap.generation)
                                                            dataEpoch.intValue++
                                                            routeKey = AppScreen.COMPARE.routeKey
                                                        }
                                                        is SaveResult.Failed -> {
                                                            lastActionMessage.value = "Save failed: ${res.reason}"
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    onRetake = {
                                        coordinator.discard(snap.generation)
                                        routeKey = AppScreen.SETUP.routeKey
                                    },
                                    onDiscard = {
                                        coordinator.discard(snap.generation)
                                        routeKey = AppScreen.START.routeKey
                                    }
                                )
                            }

                            AppScreen.COMPARE -> {
                                val curVisit = allVisits.firstOrNull { it.visitId == compareVisitId } ?: allVisits.firstOrNull()
                                val curLabel = curVisit?.let { pointLabelMap[it.pointId] ?: it.pointId } ?: selectedPointLabel
                                val comparison = remember(curVisit, epoch) {
                                    if (curVisit == null) null else buildComparison(curVisit, allVisits)
                                }
                                val bins = remember(curVisit, epoch) {
                                    val st = curVisit?.let { visitStore.listStreamsForVisit(it.visitId).firstOrNull() }
                                    st?.let { visitStore.listRawBins(it.streamId) } ?: emptyList()
                                }
                                CompareScreen(
                                    currentVisit = curVisit,
                                    pointLabel = curLabel,
                                    comparison = comparison,
                                    bins = bins,
                                    onRepeatPoint = {
                                        selectedPointLabel = curLabel
                                        routeKey = AppScreen.SETUP.routeKey
                                    },
                                    onBack = { routeKey = AppScreen.START.routeKey }
                                )
                            }

                            AppScreen.MAP -> {
                                val rm = activeRoom
                                val gridPts = if (rm != null) visitStore.listPoints(rm.roomId, rm.currentGeometryRev) else emptyList()
                                val cols = listOf("A", "B", "C")
                                val cells = (0..2).flatMap { y ->
                                    (0..2).map { x ->
                                        val label = "${cols[x]}${y + 1}"
                                        val pt = gridPts.firstOrNull { it.label == label }
                                        val ptVisits = if (pt != null) allVisits.filter { it.pointId == pt.pointId } else emptyList()
                                        val vals = ptVisits.filter { it.decision == "accepted" }.mapNotNull { v ->
                                            visitStore.listReadingsForVisit(v.visitId)
                                                .firstOrNull { it.quantity == "magnetic_total_median" && it.value != null }?.value
                                        }
                                        MapCellUi(
                                            label = label,
                                            x = x,
                                            y = y,
                                            isReference = label == "B2",
                                            accessible = pt?.accessible ?: true,
                                            valueUt = if (vals.isNotEmpty()) MagneticQuality.median(vals) else null,
                                            visitCount = vals.size,
                                            rejectedOnly = vals.isEmpty() && ptVisits.any { it.decision == "rejected" }
                                        )
                                    }
                                }
                                val routeSeq = if (routeMode == "reverse") SurveyRoutes.REVERSE_11 else SurveyRoutes.FORWARD_11
                                val nextStop = routeSeq.firstOrNull { lbl ->
                                    val c = cells.firstOrNull { it.label == lbl }
                                    c != null && c.accessible && c.valueUt == null
                                }
                                SurveyMapScreen(
                                    roomAlias = rm?.alias ?: "New room",
                                    cells = cells,
                                    routeMode = if (routeMode == "reverse") "reverse" else "forward",
                                    nextRouteLabel = nextStop,
                                    onTapCell = { lbl ->
                                        selectedPointLabel = lbl
                                        routeKey = AppScreen.SETUP.routeKey
                                    },
                                    onMarkInaccessible = { lbl ->
                                        val (rmId, ptId) = ensureActiveRoomAndPoint(lbl)
                                        visitStore.upsertPoint(rmId, activeRoom?.currentGeometryRev ?: 1, lbl, accessible = false, inaccessibleReason = "blocked_by_user")
                                        visitStore.recordInaccessiblePointVisit("sess_${rmId}_$routeMode", rmId, activeRoom?.currentGeometryRev ?: 1, ptId, "blocked_by_user", System.nanoTime())
                                        dataEpoch.intValue++
                                    },
                                    onSwitchRoute = { routeMode = it },
                                    onBack = { routeKey = AppScreen.START.routeKey }
                                )
                            }

                            AppScreen.WIFI -> WifiScreen(wifiState = wifiState, onBack = { routeKey = AppScreen.START.routeKey })
                            AppScreen.CONTEXT -> ContextScreen(lux = luxState, onBack = { routeKey = AppScreen.START.routeKey })
                            AppScreen.DIARY -> DiaryScreen(
                                entries = diaryEntries,
                                onAdd = { r, act, intr, w, note ->
                                    diaryStore.addEntry(r, act, intr, w, note, consentAcknowledged = true)
                                    dataEpoch.intValue++
                                },
                                onDelete = { id -> diaryStore.deleteEntry(id); dataEpoch.intValue++ },
                                onEraseAll = { diaryStore.eraseAll(); dataEpoch.intValue++ },
                                onBack = { routeKey = AppScreen.START.routeKey }
                            )
                            AppScreen.OPTICS -> OpticsScreen(
                                lenses = lenses,
                                selfTestOutput = opticsSelfTest,
                                onRunSelfTest = {
                                    ioExec.execute {
                                        val w = 320; val h = 320
                                        fun img(amp: Double): FloatArray = FloatArray(w * h) { idx ->
                                            val x = idx % w; val y = idx / w
                                            val dx = x - 160.0; val dy = y - 160.0
                                            val g = if (amp > 0.0) exp(-(dx * dx + dy * dy) / (2.0 * 35.0 * 35.0)) else 0.0
                                            val sx = x + amp * g; val sy = y + amp * 0.6 * g
                                            (128.0 + 28.0 * sin(0.57 * sx + 0.19 * sy) + 24.0 * cos(0.41 * sy - 0.31 * sx) +
                                                18.0 * sin(0.93 * sx - 0.77 * sy) + 15.0 * cos(1.13 * sx + 0.89 * sy)).coerceIn(5.0, 250.0).toFloat()
                                        }
                                        val ref = img(0.0); val warp = img(0.9)
                                        val same = NativeBridge.analyseOptics(w, h, ref, ref, ref)
                                        val local = NativeBridge.analyseOptics(w, h, ref, ref, warp)
                                        val text = if (same == null || local == null) {
                                            "Native optics bridge unavailable."
                                        } else {
                                            "SYNTHETIC FIXTURE RESULT\nIdentical: status=${same[0].toInt()}, matched=${same[1].toInt()}, deltaP90=${"%.5f".format(Locale.US, same[4])} px\nLocal warp: status=${local[0].toInt()}, matched=${local[1].toInt()}, deltaP90=${"%.4f".format(Locale.US, local[4])} px"
                                        }
                                        uiHandler.post { opticsSelfTest = text }
                                    }
                                },
                                onBack = { routeKey = AppScreen.START.routeKey }
                            )
                            AppScreen.EVIDENCE -> {
                                val statuses = points.map { p ->
                                    val pv = allVisits.filter { it.pointId == p.pointId }
                                    PointSurveyStatus(
                                        pointId = p.pointId,
                                        label = p.label,
                                        accessible = p.accessible,
                                        isReference = p.role == "reference",
                                        hasRejectedAttempt = pv.any { it.decision == "rejected" } && pv.none { it.decision == "accepted" },
                                        measuredCount = pv.count { it.decision == "accepted" },
                                        lastVisitedNs = pv.maxOfOrNull { it.endNs } ?: 0L
                                    )
                                }
                                val rec = NextPoint.recommend(statuses, referenceDrifting = false)
                                val cards = Rules.evaluate(
                                    EvidenceContext(comfortChanged = diaryEntries.size >= 2)
                                )
                                EvidenceScreen(
                                    cards = cards,
                                    recommendation = rec,
                                    onJumpToPoint = { lbl ->
                                        selectedPointLabel = lbl
                                        routeKey = AppScreen.SETUP.routeKey
                                    },
                                    onBack = { routeKey = AppScreen.START.routeKey }
                                )
                            }
                            AppScreen.HISTORY -> HistoryAndSettingsScreen(
                                rooms = rooms,
                                visits = allVisits,
                                pointLabels = pointLabelMap,
                                statusMessage = lastMsg,
                                onRenameRoom = { id, alias -> visitStore.renameRoomAlias(id, alias); dataEpoch.intValue++ },
                                onDeleteRoom = { id -> visitStore.eraseRoom(id); dataEpoch.intValue++ },
                                onOpenVisitCompare = { id -> compareVisitId = id; routeKey = AppScreen.COMPARE.routeKey },
                                onDeleteVisit = { id -> visitStore.eraseVisit(id); dataEpoch.intValue++ },
                                onExportPackage = { raw, diary, deId ->
                                    pendingExportSelection = ExportSelection(
                                        visitIds = allVisits.map { it.visitId }.toSet(),
                                        includeRawCsv = raw,
                                        includeDiary = diary,
                                        deIdentify = deId,
                                        appVersion = BuildConfig.VERSION_NAME
                                    )
                                    exportLauncher.launch("fieldlab-survey.zip")
                                },
                                onImportPackage = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                                onReconcileStorage = {
                                    ioExec.execute {
                                        val r = visitStore.reconcileOnStartup()
                                        uiHandler.post {
                                            lastActionMessage.value = "Reconcile complete: cleared=${r.pendingDeletesCleared}, orphans=${r.orphansRemoved}, expired=${r.expiredMarked}, missing=${r.missingMarked}, corrupt=${r.corruptMarked}"
                                            dataEpoch.intValue++
                                        }
                                    }
                                },
                                onEraseAll = { visitStore.eraseAll(diaryStore); dataEpoch.intValue++ },
                                onOpenProbe = { startActivity(Intent(this@FieldLabActivity, ProbeActivity::class.java)) },
                                onBack = { routeKey = AppScreen.START.routeKey }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun buildComparison(curVisit: dev.fieldlab.probe.data.VisitRecord, allVisits: List<dev.fieldlab.probe.data.VisitRecord>) =
        run {
            val sessionsById = visitStore.listSessions().associateBy { it.sessionId }
            val roomsById = visitStore.listRooms().associateBy { it.roomId }
            fun toComp(v: dev.fieldlab.probe.data.VisitRecord): ComparableVisitReading? {
                val r = visitStore.listReadingsForVisit(v.visitId).firstOrNull { it.quantity == "magnetic_total_median" } ?: return null
                val s = sessionsById[v.sessionId]
                val rm = roomsById[v.roomId]
                return ComparableVisitReading(
                    readingId = r.readingId, visitId = v.visitId, roomId = v.roomId, geometryRev = v.geometryRev,
                    pointId = v.pointId, profileId = s?.profileId ?: "unknown_profile", mode = s?.mode ?: "magnetic_calibrated",
                    quantity = r.quantity, unit = r.unit, pose = s?.orientation ?: "unknown_pose",
                    heightConvention = rm?.heightConvention ?: "unknown_height", conditionsSignature = s?.conditionsJson ?: "{}",
                    processingRev = r.processingRev, fieldState = r.fieldState,
                    value = r.value, timestampNs = v.createdWallMs * 1_000_000L,
                    isReference = v.role.startsWith("reference"), referenceRole = v.role
                )
            }
            val curComp = toComp(curVisit) ?: return@run null
            val allComps = allVisits.mapNotNull(::toComp)
            val refs = allComps.filter { it.roomId == curVisit.roomId && it.isReference }
            ComparisonEngine.compare(curComp, allComps, refs, validatedRepeatabilityFloor = null)
        }

    override fun onPause() {
        coordinator.cancelActive("Visit cancelled when the screen lost focus.")
        super.onPause()
    }

    override fun onStop() {
        wifiSource.stop()
        luxSource.stop()
        super.onStop()
    }

    override fun onDestroy() {
        coordinator.cancelActive("Activity destroyed.")
        analysisExec.shutdown()
        ioExec.shutdown()
        captureThread.quitSafely()
        super.onDestroy()
    }
}
