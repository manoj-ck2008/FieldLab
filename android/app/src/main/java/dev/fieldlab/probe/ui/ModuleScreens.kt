package dev.fieldlab.probe.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.fieldlab.probe.capture.AudioSummaryEngine
import dev.fieldlab.probe.capture.CameraLensInventory
import dev.fieldlab.probe.capture.LuxReading
import dev.fieldlab.probe.capture.OpticalSessionSnapshot
import dev.fieldlab.probe.capture.OpticalSessionState
import dev.fieldlab.probe.capture.WifiLiveState
import dev.fieldlab.probe.data.ChannelObservationRecord
import dev.fieldlab.probe.data.ConfirmedExportPreview
import dev.fieldlab.probe.data.DiaryEntry
import dev.fieldlab.probe.data.DiaryPairRecord
import dev.fieldlab.probe.data.RoomRecord
import dev.fieldlab.probe.data.VisitRecord
import dev.fieldlab.probe.evidence.EvidenceCard
import dev.fieldlab.probe.evidence.NextPointRecommendation
import dev.fieldlab.probe.evidence.WifiLegRole
import java.util.Locale

@Composable
fun WifiScreen(
    wifiState: WifiLiveState,
    statusMessage: String?,
    onStartLeg: (WifiLegRole) -> Unit,
    onFinishLeg: () -> Unit,
    onResetLegs: () -> Unit,
    onBack: () -> Unit
) {
    ScreenScaffold(
        title = "Wi-Fi link (passive)",
        subtitle = "No SSID, BSSID, IP, sockets, or active scans stored. Link speed is not app throughput.",
        onBack = onBack
    ) {
        LabCard(title = "Current callback state") {
            Text(wifiState.statusText, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            val obs = wifiState.latest
            if (obs != null) {
                Text(
                    "Receipt age: ${wifiState.receiptAgeMs?.let { "$it ms" } ?: "unknown"} . Measurement age known: ${obs.measurementAgeKnown}",
                    style = MaterialTheme.typography.bodySmall
                )
                if (!obs.measurementAgeKnown) {
                    Text(
                        "Trend classification withheld: Android callback receipt time does not prove a fresh radio measurement.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        LabCard(title = "Three-leg comparison (Reference -> Candidate -> Return)") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { onStartLeg(WifiLegRole.REFERENCE) }, modifier = Modifier.weight(1f)) { Text("Ref", maxLines = 1) }
                OutlinedButton(onClick = { onStartLeg(WifiLegRole.CANDIDATE) }, modifier = Modifier.weight(1f)) { Text("Cand", maxLines = 1) }
                OutlinedButton(onClick = { onStartLeg(WifiLegRole.RETURN) }, modifier = Modifier.weight(1f)) { Text("Return", maxLines = 1) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onFinishLeg, modifier = Modifier.weight(1f)) { Text("Evaluate legs", maxLines = 1) }
                OutlinedButton(onClick = onResetLegs, modifier = Modifier.weight(1f)) { Text("Reset", maxLines = 1) }
            }
            if (!statusMessage.isNullOrBlank()) {
                Text(statusMessage, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
        LabCard(title = "Interpretation boundaries") {
            Text("A drop from -53 dBm to -70 dBm is -17 dB. Signal and rate falling together may reflect placement, body obstruction, or roaming. Steady signal with lower rate may reflect contention, interference, or adaptation. Weak Wi-Fi does not imply danger or RF exposure.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun ContextScreen(
    lux: LuxReading,
    vibrations: List<ChannelObservationRecord>,
    onBack: () -> Unit
) {
    ScreenScaffold(
        title = "Context & environment",
        subtitle = "Separate channels with explicit units and freshness.",
        onBack = onBack
    ) {
        LabCard(title = "Ambient light (lux)") {
            if (!lux.available) {
                Text("Unavailable: ${lux.reason ?: "sensor_absent"}")
            } else {
                val valStr = lux.lux?.let { "%.1f lx".format(Locale.US, it) } ?: "awaiting event"
                Text(valStr, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                Text(
                    "Reporting mode: ${lux.reportingMode ?: "?"} . Range: ${lux.maxRange ?: "?"} lx . Age: ${lux.receiptAgeMs?.let { "$it ms" } ?: "none"} . Saturated: ${lux.saturated}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text("Change-only sensors emit only when light changes. Kept separate from camera luma.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        LabCard(title = "Stationary vibration (${vibrations.size} recorded)") {
            if (vibrations.isEmpty()) {
                Text("No stationary vibration observation recorded yet. Captured inside mounted magnetic visits; withheld during handheld use, handling, or clipping.", style = MaterialTheme.typography.bodySmall)
            } else {
                vibrations.take(10).forEach { v ->
                    val line = v.valuePrimary?.let { "%.4f %s (eligible=%s)".format(Locale.US, it, v.unit, v.eligible) }
                        ?: "withheld: ${v.reason ?: "unavailable"}"
                    Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("No frequency claim without validated accelerometer bandwidth.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LabCard(title = "Optional audio summary") {
            Text(
                text = "Status: " + if (AudioSummaryEngine.AUDIO_FEATURE_ENABLED_BY_DEFAULT) "enabled" else "disabled by default (explicit opt-in, permission & matched gain validation required).",
                style = MaterialTheme.typography.bodyMedium
            )
            Text("No microphone permission is requested at launch and zero audio recordings are persisted.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun DiaryScreen(
    entries: List<DiaryEntry>,
    pairs: List<DiaryPairRecord>,
    onAdd: (rating: Int, activity: String, interruptions: String, willing: Boolean?, note: String?) -> Unit,
    onPair: (firstId: String, secondId: String) -> Unit,
    onDelete: (String) -> Unit,
    onEraseAll: () -> Unit,
    onBack: () -> Unit
) {
    var rating by rememberSaveable { mutableStateOf<Int?>(null) }
    var activity by rememberSaveable { mutableStateOf("") }
    var interruptions by rememberSaveable { mutableStateOf("") }
    var willing by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var note by rememberSaveable { mutableStateOf("") }
    var consent by rememberSaveable { mutableStateOf(false) }
    var pairFirstId by rememberSaveable { mutableStateOf<String?>(null) }

    ScreenScaffold(
        title = "Comfort diary",
        subtitle = "Voluntary, private, independent from sensors. Works even with zero sensors.",
        onBack = onBack
    ) {
        LabCard(title = "New optional entry") {
            Text("Select 1 to 5 (Skip creates no rating):", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (1..5).forEach { n ->
                    val sel = rating == n
                    OutlinedButton(
                        onClick = { rating = if (sel) null else n },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline)
                    ) { Text("$n") }
                }
            }
            OutlinedTextField(value = activity, onValueChange = { activity = it }, label = { Text("Activity") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = interruptions, onValueChange = { interruptions = it }, label = { Text("Interruptions") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("Private note (optional)") }, modifier = Modifier.fillMaxWidth())
            Text("Willing to repeat check (optional):", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(true to "Yes", false to "No", null to "Unanswered").forEach { (v, lbl) ->
                    OutlinedButton(
                        onClick = { willing = v },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(if (willing == v) 2.dp else 1.dp, if (willing == v) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline)
                    ) { Text(lbl, maxLines = 1) }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().clickable { consent = !consent },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = consent, onCheckedChange = { consent = it })
                Text("Save locally in isolated diary table", style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    val r = rating ?: return@Button
                    onAdd(r, activity.trim().ifEmpty { "unspecified" }, interruptions.trim(), willing, note.trim().ifEmpty { null })
                    rating = null; activity = ""; interruptions = ""; note = ""; willing = null; consent = false
                },
                enabled = rating != null && consent,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Save diary entry") }
        }

        LabCard(title = "Saved entries (${entries.size}) . Explicit pairs (${pairs.size})") {
            if (entries.isEmpty()) {
                Text("No diary entries saved.", style = MaterialTheme.typography.bodySmall)
            } else {
                entries.forEach { e ->
                    val isFirst = pairFirstId == e.diaryId
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Comfort ${e.comfortRating}/5 . ${e.activity}", fontWeight = FontWeight.Medium)
                            val wTxt = when {
                                !e.willingAnswered -> "willing: unanswered"
                                e.willingToRepeat -> "willing: yes"
                                else -> "willing: no"
                            }
                            Text(wTxt, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!e.note.isNullOrBlank()) Text(e.note, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = {
                            val first = pairFirstId
                            if (first == null) pairFirstId = e.diaryId
                            else if (first == e.diaryId) pairFirstId = null
                            else { onPair(first, e.diaryId); pairFirstId = null }
                        }) { Text(if (isFirst) "Cancel pair" else if (pairFirstId != null) "Pair here" else "Pair") }
                        TextButton(onClick = { onDelete(e.diaryId) }) { Text("Delete") }
                    }
                }
                OutlinedButton(onClick = onEraseAll, modifier = Modifier.fillMaxWidth()) { Text("Delete all diary entries") }
            }
        }
    }
}

@Composable
fun OpticsScreen(
    lenses: List<CameraLensInventory>,
    cameraCaptureVariantEnabled: Boolean,
    opticalSnapshot: OpticalSessionSnapshot?,
    selfTestOutput: String?,
    statusMessage: String?,
    onStartLiveOptics: (cameraId: String?) -> Unit,
    onCompleteLiveOptics: () -> Unit,
    onCancelLiveOptics: () -> Unit,
    onRunSelfTest: () -> Unit,
    onBack: () -> Unit
) {
    var selectedCameraId by rememberSaveable { mutableStateOf<String?>(null) }
    val activeCameraId = selectedCameraId ?: lenses.firstOrNull()?.cameraId
    val liveState = opticalSnapshot?.state ?: OpticalSessionState.IDLE
    val liveActive = liveState in setOf(
        OpticalSessionState.PERMISSION,
        OpticalSessionState.OPENING,
        OpticalSessionState.CONFIGURING,
        OpticalSessionState.STABILIZING,
        OpticalSessionState.LOCKED,
        OpticalSessionState.ACQUIRING,
        OpticalSessionState.PROCESSING
    )

    ScreenScaffold(
        title = "Camera & optical control",
        subtitle = "No camera images saved to disk. Live results are kept separate from synthetic checks; refraction interpretation remains withheld pending CE4 shams.",
        onBack = onBack
    ) {
        if (statusMessage != null) {
            LabCard(title = "Status") {
                Text(statusMessage, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        LabCard(title = "Live Camera2 optical session (LIVE HARDWARE)") {
            if (!cameraCaptureVariantEnabled) {
                Text(
                    "Core permission-minimal build: CAMERA permission is not declared. Install the optics variant to run live Camera2 acquisition.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("optics_core_disabled_notice")
                )
            } else {
                Text(
                    "Optics engineering variant: requests CAMERA permission only on explicit tap, runs foreground-only, and releases hardware on pause/cancel.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                "Session state: ${liveState.name} . Clock: ${opticalSnapshot?.clockDomain?.name ?: "UNKNOWN"} . IMU align allowed: ${opticalSnapshot?.imuAlignmentAllowed ?: false} . Frames purged: ${opticalSnapshot?.framesPurged ?: true}",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("optics_live_state")
            )
            opticalSnapshot?.failureReason?.let { r ->
                Text("Failure: $r", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            opticalSnapshot?.cancelReason?.let { r ->
                Text("Cancelled: $r", style = MaterialTheme.typography.bodySmall)
            }
            opticalSnapshot?.matcherDiagnostics?.let { d ->
                Text(
                    "Matched=${d.matchedCount}, gaps=${d.timestampGapCount}, drops=${d.processingDropCount}, missingMeta=${d.missingMetadataCount}, nonMono=${d.nonMonotonicCount}, settingsMismatch=${d.settingsMismatchCount}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            opticalSnapshot?.analysis?.let { a ->
                Text(
                    "LIVE CAMERA RESULT (interpretation withheld): ok=${a.ok}, status=${a.status}, reason=${a.reason ?: "none"}, matched=${a.matchedCentralCount ?: 0}, deltaP90=${a.deltaP90Px ?: "n/a"} px",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("optics_live_result")
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onStartLiveOptics(activeCameraId) },
                    enabled = cameraCaptureVariantEnabled && !liveActive,
                    modifier = Modifier.weight(1f).testTag("optics_start_live")
                ) { Text("Start live") }
                OutlinedButton(
                    onClick = onCompleteLiveOptics,
                    enabled = cameraCaptureVariantEnabled && (liveState == OpticalSessionState.ACQUIRING || liveState == OpticalSessionState.LOCKED),
                    modifier = Modifier.weight(1f).testTag("optics_complete_live")
                ) { Text("Analyse") }
                OutlinedButton(
                    onClick = onCancelLiveOptics,
                    enabled = cameraCaptureVariantEnabled && liveActive,
                    modifier = Modifier.weight(1f).testTag("optics_cancel_live")
                ) { Text("Cancel") }
            }
        }

        LabCard(title = "Camera2 capability inventory (${lenses.size} lenses)") {
            if (lenses.isEmpty()) {
                Text("No cameras reported or inventory unavailable.")
            } else {
                lenses.forEach { l ->
                    val chosen = l.cameraId == activeCameraId
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable { selectedCameraId = l.cameraId }
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            (if (chosen) "[x] " else "[ ] ") + "Lens ${l.cameraId} (${l.lensFacing})",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Clock: ${l.timestampSource} . 1080p YUV: ${l.supports1080pYuv} . AE lock: ${l.supportsAeLock} . AWB lock: ${l.supportsAwbLock} . AF off: ${l.supportsAfOff} . OIS: ${l.supportsOis} . EIS: ${l.supportsEis}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
        LabCard(title = "Native displacement kernel self-test (SYNTHETIC FIXTURE)") {
            Text("Exercises the real C++20 NCC + subpixel + robust affine kernel inside libfieldlab.so using generated grayscale fixtures. Strictly separate from live camera capture.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onRunSelfTest, modifier = Modifier.fillMaxWidth()) { Text("Run synthetic kernel check") }
            if (selfTestOutput != null) {
                Text(selfTestOutput, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun EvidenceScreen(
    cards: List<EvidenceCard>,
    recommendation: NextPointRecommendation,
    onJumpToPoint: () -> Unit,
    onBack: () -> Unit
) {
    ScreenScaffold(
        title = "Evidence & next check",
        subtitle = "Versioned deterministic rules grounded in saved facts. Unrelated channels are never summed.",
        onBack = onBack
    ) {
        LabCard(title = "Recommended next action") {
            Text(recommendation.reason, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (!recommendation.finished && recommendation.label != null) {
                Button(onClick = onJumpToPoint, modifier = Modifier.fillMaxWidth()) {
                    Text("Go to ${recommendation.label}")
                }
            }
        }
        cards.forEach { card ->
            LabCard(title = "${card.ruleId} . ${card.reliability}") {
                Text(card.explanation, style = MaterialTheme.typography.bodyMedium)
                Text("Alternatives: ${card.alternatives.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                Text("Unresolved: ${card.unresolvedFactors.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                Text("Next: ${card.nextAction}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                Text("Spoken: ${card.spokenText}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun HistoryAndSettingsScreen(
    rooms: List<RoomRecord>,
    visits: List<VisitRecord>,
    diaryEntries: List<DiaryEntry>,
    pointLabels: Map<String, String>,
    selectedExportVisitIds: Set<String>,
    selectedExportDiaryIds: Set<String>,
    exportIncludeRaw: Boolean,
    exportIncludeDiary: Boolean,
    exportDeIdentify: Boolean,
    exportPreview: ConfirmedExportPreview?,
    canPreviewExport: Boolean,
    canLaunchExport: Boolean,
    statusMessage: String?,
    onToggleExportVisit: (String) -> Unit,
    onSelectAllExportVisits: (Boolean) -> Unit,
    onToggleExportDiary: (String) -> Unit,
    onSelectAllExportDiary: (Boolean) -> Unit,
    onChangeExportOptions: (includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) -> Unit,
    onPreviewExport: (includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) -> Unit,
    onExportPackage: (includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) -> Unit,
    onImportPackage: (retainRawOptIn: Boolean) -> Unit,
    onRenameRoom: (String, String) -> Unit,
    onDeleteRoom: (String) -> Unit,
    onOpenVisitCompare: (String) -> Unit,
    onDeleteVisit: (String) -> Unit,
    onReconcileStorage: () -> Unit,
    onEraseAll: () -> Unit,
    onOpenProbe: () -> Unit,
    onBack: () -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var retainRawOnImport by rememberSaveable { mutableStateOf(false) }
    var confirmEraseAll by rememberSaveable { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RoomRecord?>(null) }
    var renameDraft by rememberSaveable { mutableStateOf("") }

    val filteredVisits = remember(visits, pointLabels, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) visits else visits.filter { v ->
            val pl = (pointLabels[v.pointId] ?: v.pointId).lowercase()
            pl.contains(q) || v.visitId.lowercase().contains(q) || v.decision.lowercase().contains(q) || v.role.lowercase().contains(q)
        }
    }

    ScreenScaffold(
        title = "History, export & privacy",
        subtitle = "App-private storage, backups disabled, explicit user-selected Exchange v2 exports.",
        onBack = onBack
    ) {
        if (statusMessage != null) {
            LabCard(title = "Last action") {
                Text(statusMessage, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        LabCard(title = "Export / import (Exchange v2 ZIP)") {
            Text(
                "Selected visits: ${selectedExportVisitIds.size} of ${visits.size} (empty selection exports nothing).",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("export_selected_count")
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onSelectAllExportVisits(true) },
                    modifier = Modifier.weight(1f).testTag("export_select_all")
                ) { Text("Select all", maxLines = 1) }
                OutlinedButton(
                    onClick = { onSelectAllExportVisits(false) },
                    modifier = Modifier.weight(1f).testTag("export_clear")
                ) { Text("Clear", maxLines = 1) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = exportDeIdentify,
                    onCheckedChange = { onChangeExportOptions(exportIncludeRaw, exportIncludeDiary, it) }
                )
                Text("De-identify aliases, IDs, timestamps, free text & diary text", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = exportIncludeRaw,
                    onCheckedChange = { onChangeExportOptions(it, exportIncludeDiary, exportDeIdentify) }
                )
                Text("Include retained raw CSVs (opt-in)", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = exportIncludeDiary,
                    onCheckedChange = { onChangeExportOptions(exportIncludeRaw, it, exportDeIdentify) }
                )
                Text("Include explicitly selected diary entries (opt-in)", style = MaterialTheme.typography.bodySmall)
            }
            if (exportIncludeDiary) {
                Text(
                    "Selected diary entries: ${selectedExportDiaryIds.size} of ${diaryEntries.size} (pairs export only when both entries are selected).",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.testTag("export_selected_diary_count")
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onSelectAllExportDiary(true) }, modifier = Modifier.weight(1f)) { Text("Select all diary", maxLines = 1) }
                    OutlinedButton(onClick = { onSelectAllExportDiary(false) }, modifier = Modifier.weight(1f)) { Text("Clear diary", maxLines = 1) }
                }
                diaryEntries.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Checkbox(
                            checked = d.diaryId in selectedExportDiaryIds,
                            onCheckedChange = { onToggleExportDiary(d.diaryId) }
                        )
                        Text(
                            "Comfort ${d.comfortRating}/5 . id=${d.diaryId.take(8)}",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = retainRawOnImport, onCheckedChange = { retainRawOnImport = it })
                Text("Retain imported raw CSVs privately (24 h opt-in)", style = MaterialTheme.typography.bodySmall)
            }
            Text("Warning: destination document providers may sync exported files independently.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(
                onClick = { onPreviewExport(exportIncludeRaw, exportIncludeDiary, exportDeIdentify) },
                enabled = canPreviewExport,
                modifier = Modifier.fillMaxWidth().testTag("export_preview_button")
            ) { Text("Preview export selection") }
            if (exportPreview != null) {
                val p = exportPreview.preview
                Text(
                    "Preview: ${p.selectedVisitCount} visits, ${p.roomCount} rooms, ${p.passCount} passes, ${p.rawAvailableCount} raw CSVs, ${p.diaryEntryCount} diary.",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                p.omissions.forEach { om ->
                    Text("- $om", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onExportPackage(exportIncludeRaw, exportIncludeDiary, exportDeIdentify) },
                    enabled = canLaunchExport,
                    modifier = Modifier.weight(1f).testTag("export_zip_button")
                ) {
                    Text("Export ZIP")
                }
                OutlinedButton(onClick = { onImportPackage(retainRawOnImport) }, modifier = Modifier.weight(1f)) {
                    Text("Import ZIP")
                }
            }
        }

        LabCard(title = "Rooms (${rooms.size})") {
            rooms.forEach { rm ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("${rm.alias} (rev ${rm.currentGeometryRev})", modifier = Modifier.weight(1f))
                    TextButton(onClick = { renameTarget = rm; renameDraft = rm.alias }) { Text("Rename") }
                    TextButton(onClick = { onDeleteRoom(rm.roomId) }) { Text("Delete") }
                }
            }
            if (renameTarget != null) {
                OutlinedTextField(value = renameDraft, onValueChange = { renameDraft = it }, label = { Text("New alias") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = {
                    if (renameDraft.isNotBlank()) onRenameRoom(renameTarget!!.roomId, renameDraft.trim())
                    renameTarget = null
                }, modifier = Modifier.fillMaxWidth()) { Text("Save alias (keeps ID)") }
            }
        }

        LabCard(title = "Saved visits (${filteredVisits.size}/${visits.size})") {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Filter visits by point, ID, decision, role") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (filteredVisits.isEmpty()) {
                Text("No saved visits match.", style = MaterialTheme.typography.bodySmall)
            } else {
                filteredVisits.forEach { v ->
                    val pl = pointLabels[v.pointId] ?: v.pointId
                    val checked = v.visitId in selectedExportVisitIds
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { onToggleExportVisit(v.visitId) })
                        Column(Modifier.weight(1f).clickable { onOpenVisitCompare(v.visitId) }) {
                            Text("$pl . ${v.decision} (${v.role})", fontWeight = FontWeight.Medium)
                            Text("id=${v.visitId.take(12)} . ${v.retentionPolicy}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { onDeleteVisit(v.visitId) }) { Text("Delete") }
                    }
                }
            }
        }

        LabCard(title = "Maintenance & recovery") {
            OutlinedButton(onClick = onReconcileStorage, modifier = Modifier.fillMaxWidth()) {
                Text("Run storage reconciliation & expiry cleanup")
            }
            OutlinedButton(onClick = onOpenProbe, modifier = Modifier.fillMaxWidth()) {
                Text("Open engineering probe")
            }
            if (!confirmEraseAll) {
                OutlinedButton(onClick = { confirmEraseAll = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Delete all local data")
                }
            } else {
                Text("Deletes all rooms, visits, passes, raw chunks, comparisons, and diary entries on this phone. External exports stay under their destination control.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onEraseAll(); confirmEraseAll = false }, modifier = Modifier.weight(1f)) { Text("Confirm delete all") }
                    OutlinedButton(onClick = { confirmEraseAll = false }, modifier = Modifier.weight(1f)) { Text("Cancel") }
                }
            }
        }
    }
}
