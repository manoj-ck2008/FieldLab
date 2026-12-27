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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.fieldlab.probe.capture.AudioSummaryEngine
import dev.fieldlab.probe.capture.CameraLensInventory
import dev.fieldlab.probe.capture.LuxReading
import dev.fieldlab.probe.capture.WifiLiveState
import dev.fieldlab.probe.data.DiaryEntry
import dev.fieldlab.probe.data.RoomRecord
import dev.fieldlab.probe.data.VisitRecord
import dev.fieldlab.probe.evidence.EvidenceCard
import dev.fieldlab.probe.evidence.NextPointRecommendation
import java.util.Locale

@Composable
fun WifiScreen(
    wifiState: WifiLiveState,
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
                Text("Measurement age known: ${obs.measurementAgeKnown}", style = MaterialTheme.typography.bodySmall)
                if (!obs.measurementAgeKnown) {
                    Text(
                        "Trend classification withheld: Android callback receipt time does not prove a fresh radio measurement.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
                    "Reporting mode: ${lux.reportingMode ?: "?"} · Range: ${lux.maxRange ?: "?"} lx · Age: ${lux.receiptAgeMs?.let { "$it ms" } ?: "none"} · Saturated: ${lux.saturated}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text("Change-only sensors emit only when light changes. Kept separate from camera luma.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        LabCard(title = "Stationary vibration") {
            Text("Available inside magnetic visits when mounted on the same surface with equal pose. Rejected during handling or clipping. No frequency claim without validated bandwidth.", style = MaterialTheme.typography.bodySmall)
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
    onAdd: (rating: Int, activity: String, interruptions: String, willing: Boolean, note: String?) -> Unit,
    onDelete: (String) -> Unit,
    onEraseAll: () -> Unit,
    onBack: () -> Unit
) {
    var rating by remember { mutableStateOf<Int?>(null) }
    var activity by remember { mutableStateOf("") }
    var interruptions by remember { mutableStateOf("") }
    var willing by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }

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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = willing, onCheckedChange = { willing = it })
                Text("Willing to repeat check", style = MaterialTheme.typography.bodySmall)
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
                    rating = null; activity = ""; interruptions = ""; note = ""; consent = false
                },
                enabled = rating != null && consent,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Save diary entry") }
        }

        LabCard(title = "Saved entries (${entries.size})") {
            if (entries.isEmpty()) {
                Text("No diary entries saved.", style = MaterialTheme.typography.bodySmall)
            } else {
                entries.forEach { e ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Comfort ${e.comfortRating}/5 · ${e.activity}", fontWeight = FontWeight.Medium)
                            if (!e.note.isNullOrBlank()) Text(e.note, style = MaterialTheme.typography.bodySmall)
                        }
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
    selfTestOutput: String?,
    onRunSelfTest: () -> Unit,
    onBack: () -> Unit
) {
    ScreenScaffold(
        title = "Camera & optical control",
        subtitle = "No camera images saved to disk. CE4 live intervention vs sham trials pending P08.02/P08.08.",
        onBack = onBack
    ) {
        LabCard(title = "Camera2 capability inventory (${lenses.size} lenses)") {
            if (lenses.isEmpty()) {
                Text("No cameras reported or inventory unavailable.")
            } else {
                lenses.forEach { l ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text("Lens ${l.cameraId} (${l.lensFacing})", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Clock: ${l.timestampSource} · 1080p YUV: ${l.supports1080pYuv} · AE lock: ${l.supportsAeLock} · AWB lock: ${l.supportsAwbLock} · AF off: ${l.supportsAfOff} · OIS: ${l.supportsOis} · EIS: ${l.supportsEis}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
        LabCard(title = "Native displacement kernel self-test (SYNTHETIC FIXTURE)") {
            Text("Exercises the real C++20 NCC + subpixel + robust affine kernel inside libfieldlab.so using generated grayscale fixtures. Does not establish physical camera sensitivity.", style = MaterialTheme.typography.bodySmall)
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
    onJumpToPoint: (String) -> Unit,
    onBack: () -> Unit
) {
    ScreenScaffold(
        title = "Evidence & next check",
        subtitle = "Versioned deterministic rules. Unrelated channels are never summed.",
        onBack = onBack
    ) {
        LabCard(title = "Recommended next action") {
            Text(recommendation.reason, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (!recommendation.finished && recommendation.label != null) {
                Button(onClick = { onJumpToPoint(recommendation.label) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Go to ${recommendation.label}")
                }
            }
        }
        cards.forEach { card ->
            LabCard(title = "${card.ruleId} · ${card.reliability}") {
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
    pointLabels: Map<String, String>,
    statusMessage: String?,
    onRenameRoom: (String, String) -> Unit,
    onDeleteRoom: (String) -> Unit,
    onOpenVisitCompare: (String) -> Unit,
    onDeleteVisit: (String) -> Unit,
    onExportPackage: (includeRaw: Boolean, includeDiary: Boolean, deIdentify: Boolean) -> Unit,
    onImportPackage: () -> Unit,
    onReconcileStorage: () -> Unit,
    onEraseAll: () -> Unit,
    onOpenProbe: () -> Unit,
    onBack: () -> Unit
) {
    var includeRaw by remember { mutableStateOf(false) }
    var includeDiary by remember { mutableStateOf(false) }
    var deIdentify by remember { mutableStateOf(true) }
    var confirmEraseAll by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RoomRecord?>(null) }
    var renameDraft by remember { mutableStateOf("") }

    ScreenScaffold(
        title = "History, export & privacy",
        subtitle = "App-private storage, backups disabled, user-controlled exports.",
        onBack = onBack
    ) {
        if (statusMessage != null) {
            LabCard(title = "Last action") {
                Text(statusMessage, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        LabCard(title = "Export / import (package v1 ZIP)") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = deIdentify, onCheckedChange = { deIdentify = it })
                Text("De-identify aliases & IDs (recommended)", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeRaw, onCheckedChange = { includeRaw = it })
                Text("Include retained raw CSVs (opt-in)", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeDiary, onCheckedChange = { includeDiary = it })
                Text("Include separate diary entries (opt-in)", style = MaterialTheme.typography.bodySmall)
            }
            Text("Warning: destination document providers may sync exported files independently.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onExportPackage(includeRaw, includeDiary, deIdentify) }, enabled = visits.isNotEmpty(), modifier = Modifier.weight(1f)) {
                    Text("Export ZIP")
                }
                OutlinedButton(onClick = onImportPackage, modifier = Modifier.weight(1f)) {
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

        LabCard(title = "Saved visits (${visits.size})") {
            if (visits.isEmpty()) {
                Text("No saved visits yet.", style = MaterialTheme.typography.bodySmall)
            } else {
                visits.take(25).forEach { v ->
                    val pl = pointLabels[v.pointId] ?: v.pointId
                    Row(
                        Modifier.fillMaxWidth().clickable { onOpenVisitCompare(v.visitId) }.padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("$pl · ${v.decision} (${v.role})", fontWeight = FontWeight.Medium)
                            Text("id=${v.visitId.take(12)} · ${v.retentionPolicy}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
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
                Text("Deletes all rooms, visits, raw chunks, comparisons, and diary entries on this phone. External exports stay under their destination control.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onEraseAll(); confirmEraseAll = false }, modifier = Modifier.weight(1f)) { Text("Confirm delete all") }
                    OutlinedButton(onClick = { confirmEraseAll = false }, modifier = Modifier.weight(1f)) { Text("Cancel") }
                }
            }
        }
    }
}
