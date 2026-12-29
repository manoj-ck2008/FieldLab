package dev.fieldlab.probe.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.fieldlab.probe.capture.CapabilityInfo
import dev.fieldlab.probe.capture.CapabilityStatus
import dev.fieldlab.probe.capture.RetentionChoice
import dev.fieldlab.probe.data.PassMapProjection
import dev.fieldlab.probe.data.PointRecord
import dev.fieldlab.probe.data.RawBinRecord
import dev.fieldlab.probe.data.ReplayComparisonReport
import dev.fieldlab.probe.data.RoomRecord
import dev.fieldlab.probe.data.VisitRecord
import dev.fieldlab.probe.evidence.AbaContrastSummary
import dev.fieldlab.probe.evidence.ComparisonOutcome
import dev.fieldlab.probe.evidence.MotionScreenResult
import dev.fieldlab.probe.evidence.ReferenceScope
import dev.fieldlab.probe.evidence.ReviewedVisitBundle
import dev.fieldlab.probe.session.CapturePhase
import dev.fieldlab.probe.session.CaptureSnapshot
import dev.fieldlab.probe.session.MagGate
import dev.fieldlab.probe.survey.PassRecord
import dev.fieldlab.probe.survey.PassStatus
import dev.fieldlab.probe.survey.RouteKind
import java.util.Locale

enum class AppScreen(val routeKey: String, val title: String) {
    START("start", "FieldLab"),
    SETUP("setup", "Capture setup"),
    CAPTURE("capture", "Recording visit"),
    REVIEW("review", "Review visit"),
    COMPARE("compare", "Compare visits"),
    MAP("map", "Room survey map"),
    WIFI("wifi", "Wi-Fi link"),
    CONTEXT("context", "Context & lux"),
    DIARY("diary", "Comfort diary"),
    OPTICS("optics", "Camera & optics"),
    EVIDENCE("evidence", "Evidence & next"),
    HISTORY("history", "History & data")
}

object SurveyRoutes {
    val FORWARD_11 = listOf("B2", "A1", "B1", "C1", "A2", "B2", "C2", "A3", "B3", "C3", "B2")
    val REVERSE_11 = listOf("B2", "C3", "B3", "A3", "C2", "B2", "A2", "C1", "B1", "A1", "B2")
    val QUICK_ABA = listOf("A", "B", "A")
}

@Composable
fun LabCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable () -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
            }
            content()
        }
    }
}

@Composable
fun ScreenScaffold(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() }
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (onBack != null) {
                TextButton(onClick = onBack) { Text("Back") }
            }
        }
        content()
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun StartScreen(
    capabilities: List<CapabilityInfo>,
    nativeAvailable: Boolean,
    visitCount: Int,
    activePass: PassRecord?,
    interruptedNotice: String?,
    onRepeatPoint: () -> Unit,
    onSurveyRoom: () -> Unit,
    onQuickAba: () -> Unit,
    onResumePass: (() -> Unit)?,
    onNavigate: (AppScreen) -> Unit
) {
    ScreenScaffold(
        title = "FieldLab",
        subtitle = "Offline room survey instrument. No account, server, or radiation/health claims."
    ) {
        if (interruptedNotice != null) {
            LabCard(title = "Previous capture interrupted") {
                Text(interruptedNotice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
        }
        val magOk = nativeAvailable && capabilities.any { it.id == "mag_calibrated" && it.status == CapabilityStatus.AVAILABLE }
        LabCard(title = "Primary workflows") {
            if (activePass != null && activePass.status == PassStatus.ACTIVE && onResumePass != null) {
                Button(onClick = onResumePass, modifier = Modifier.fillMaxWidth()) {
                    Text("Resume ${activePass.direction} pass (rev ${activePass.revision})")
                }
            }
            Button(
                onClick = onRepeatPoint,
                enabled = magOk,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Repeat a point")
            }
            OutlinedButton(
                onClick = onSurveyRoom,
                enabled = magOk,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Survey a room (3 x 3)")
            }
            OutlinedButton(
                onClick = onQuickAba,
                enabled = magOk,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Quick A-B-A contrast test")
            }
            if (!magOk) {
                Text(
                    text = if (!nativeAvailable) "Native engine unavailable. History and diary remain accessible."
                    else "Calibrated compass unavailable. Saved history, Wi-Fi, diary and camera inventory remain usable.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }

        LabCard(title = "Explore & manage ($visitCount saved visits)") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onNavigate(AppScreen.MAP) }, modifier = Modifier.weight(1f)) {
                    Text("Map", maxLines = 1)
                }
                OutlinedButton(onClick = { onNavigate(AppScreen.COMPARE) }, modifier = Modifier.weight(1f)) {
                    Text("Compare", maxLines = 1)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onNavigate(AppScreen.HISTORY) }, modifier = Modifier.weight(1f)) {
                    Text("History", maxLines = 1)
                }
                OutlinedButton(onClick = { onNavigate(AppScreen.WIFI) }, modifier = Modifier.weight(1f)) {
                    Text("Wi-Fi", maxLines = 1)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onNavigate(AppScreen.CONTEXT) }, modifier = Modifier.weight(1f)) {
                    Text("Lux", maxLines = 1)
                }
                OutlinedButton(onClick = { onNavigate(AppScreen.DIARY) }, modifier = Modifier.weight(1f)) {
                    Text("Diary", maxLines = 1)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onNavigate(AppScreen.OPTICS) }, modifier = Modifier.weight(1f)) {
                    Text("Camera", maxLines = 1)
                }
                OutlinedButton(onClick = { onNavigate(AppScreen.EVIDENCE) }, modifier = Modifier.weight(1f)) {
                    Text("Evidence", maxLines = 1)
                }
            }
        }

        LabCard(title = "Reported capabilities") {
            Text(
                text = "Native C++20 engine: " + if (nativeAvailable) "ready" else "unavailable (ABI mismatch)",
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace
            )
            for (c in capabilities) {
                val desc = if (c.status == CapabilityStatus.AVAILABLE) {
                    "${c.label}: available (${c.minDelayUs ?: "?"} us minDelay, range ${c.maximumRange ?: "?"})"
                } else {
                    "${c.label}: unavailable (${c.reason ?: c.status.name.lowercase()})"
                }
                Text(desc, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                text = "Optional camera and microphone permissions are not requested at launch.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun SetupScreen(
    rooms: List<RoomRecord>,
    selectedRoom: RoomRecord?,
    points: List<PointRecord>,
    selectedPointId: String?,
    selectedPointLabel: String,
    routeKind: RouteKind,
    captureIntent: CaptureIntent?,
    abaPointAId: String?,
    abaPointBId: String?,
    settleSeconds: Int,
    activePassProjection: PassMapProjection?,
    statusMessage: String?,
    onCreateRoom: (alias: String, isGrid: Boolean, gridSize: Int) -> Unit,
    onAddLandmark: (label: String, isRef: Boolean) -> Unit,
    onSelectRoom: (String) -> Unit,
    onSelectPoint: (String?, String) -> Unit,
    onSelectRouteKind: (RouteKind) -> Unit,
    onSelectAbaPoints: (String?, String?) -> Unit,
    onSelectSettleSeconds: (Int) -> Unit,
    onStartPass: (RouteKind) -> Unit,
    onResumePass: (String) -> Unit,
    onBeginCapture: (
        pose: String,
        marker: String,
        heightCm: String,
        mounting: String,
        surface: String,
        retention: RetentionChoice,
        comfortRating: Int?,
        comfortWilling: Boolean?,
        comfortNote: String
    ) -> Unit,
    onBack: () -> Unit
) {
    var roomSearch by rememberSaveable { mutableStateOf("") }
    var newRoomAlias by rememberSaveable { mutableStateOf("") }
    var newLandmark by rememberSaveable { mutableStateOf("") }
    var pose by rememberSaveable { mutableStateOf("flat-face-up-portrait") }
    var marker by rememberSaveable { mutableStateOf("bottom-centre-usb-port") }
    var heightCm by rememberSaveable { mutableStateOf("75") }
    var mounting by rememberSaveable { mutableStateOf("resting-flat") }
    var surface by rememberSaveable { mutableStateOf("table-or-tripod") }
    var retainRaw by rememberSaveable { mutableStateOf(false) }
    var comfortChoice by rememberSaveable { mutableStateOf<Int?>(null) }
    var comfortWillingChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var comfortNote by rememberSaveable { mutableStateOf("") }

    val filteredRooms = remember(rooms, roomSearch) {
        val q = roomSearch.trim().lowercase()
        if (q.isEmpty()) rooms else rooms.filter { it.alias.lowercase().contains(q) || it.roomId.lowercase().contains(q) }
    }

    ScreenScaffold(
        title = "Capture setup",
        subtitle = "Rest the phone cleanly before starting. $settleSeconds s settle + 12 s quiet recording.",
        onBack = onBack
    ) {
        if (statusMessage != null) {
            LabCard(title = "Status") {
                Text(statusMessage, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        LabCard(title = "Resolved capture target") {
            val targetRoomAlias = rooms.firstOrNull { it.roomId == captureIntent?.roomId }?.alias ?: selectedRoom?.alias ?: "No room"
            when (captureIntent) {
                is CaptureIntent.SinglePoint -> {
                    Text(
                        "Single-point capture: ${captureIntent.pointLabel} in $targetRoomAlias (rev ${captureIntent.geometryRev})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Pending guided passes will NOT redirect this capture.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is CaptureIntent.GuidedStop -> {
                    Text(
                        "Guided pass (${captureIntent.direction}) stop #${captureIntent.stopOrdinal}/${captureIntent.totalStops}: ${captureIntent.pointLabel} (${captureIntent.role}) in $targetRoomAlias (rev ${captureIntent.geometryRev})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                null -> {
                    Text(
                        "No explicit target locked yet. Tap a point below or create/resume a pass.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            val viewedPass = activePassProjection?.summary
            val viewedNext = viewedPass?.nextStop
            if (viewedPass != null && viewedNext != null && (captureIntent !is CaptureIntent.GuidedStop || captureIntent.passId != viewedPass.pass.passId)) {
                val viewedLbl = points.firstOrNull { it.pointId == viewedNext.pointId }?.label ?: viewedNext.pointId
                OutlinedButton(
                    onClick = { onResumePass(viewedPass.pass.passId) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Switch to viewed pass stop #${viewedNext.ordinal} ($viewedLbl)")
                }
            }
        }

        LabCard(title = "Room (${rooms.size} local)") {
            if (rooms.size > 4) {
                OutlinedTextField(
                    value = roomSearch,
                    onValueChange = { roomSearch = it },
                    label = { Text("Search rooms by alias or ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            filteredRooms.forEach { r ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectRoom(r.roomId) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = (if (r.roomId == selectedRoom?.roomId) "[x] " else "[ ] ") + "${r.alias} (rev ${r.currentGeometryRev}, ${if (r.isGrid) "grid" else "landmarks"})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (r.roomId == selectedRoom?.roomId) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }
            OutlinedTextField(
                value = newRoomAlias,
                onValueChange = { newRoomAlias = it },
                label = { Text("New room alias (e.g. Study)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val clean = newRoomAlias.trim()
                        if (clean.isNotEmpty()) { onCreateRoom(clean, true, 3); newRoomAlias = "" }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("New 3x3", maxLines = 1) }
                OutlinedButton(
                    onClick = {
                        val clean = newRoomAlias.trim()
                        if (clean.isNotEmpty()) { onCreateRoom(clean, true, 9); newRoomAlias = "" }
                    },
                    modifier = Modifier.weight(1f).testTag("create_dense_9x9_room")
                ) { Text("New 9x9", maxLines = 1) }
                OutlinedButton(
                    onClick = {
                        val clean = newRoomAlias.trim()
                        if (clean.isNotEmpty()) { onCreateRoom(clean, false, 0); newRoomAlias = "" }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Landmarks", maxLines = 1) }
            }
            if (selectedRoom != null && !selectedRoom.isGrid) {
                OutlinedTextField(
                    value = newLandmark,
                    onValueChange = { newLandmark = it },
                    label = { Text("Add named landmark point") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = {
                        if (newLandmark.isNotBlank()) { onAddLandmark(newLandmark.trim(), points.isEmpty()); newLandmark = "" }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Add landmark") }
            }
        }

        LabCard(title = "Pass mode & stop") {
            val modes = listOf(
                RouteKind.SINGLE to "Single",
                RouteKind.FORWARD to "Forward 11",
                RouteKind.REVERSE to "Reverse 11",
                RouteKind.QUICK_ABA to "A-B-A",
                RouteKind.LANDMARKS to "Landmarks"
            )
            modes.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { (kind, lbl) ->
                        val active = routeKind == kind
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.weight(1f).clickable { onSelectRouteKind(kind) }
                        ) {
                            Text(lbl, Modifier.padding(horizontal = 6.dp, vertical = 6.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
            }
            Text(
                "Engineering dense survey controls (measured-only; validates all coordinates & bumps geometry rev if grid size changes):",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(RouteKind.DENSE_5X5 to "Dense 5x5", RouteKind.DENSE_9X9 to "Dense 9x9").forEach { (kind, lbl) ->
                    val active = routeKind == kind
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .weight(1f)
                            .testTag(if (kind == RouteKind.DENSE_9X9) "route_dense_9x9" else "route_dense_5x5")
                            .clickable { onSelectRouteKind(kind) }
                    ) {
                        Text(lbl, Modifier.padding(horizontal = 6.dp, vertical = 6.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
            if (routeKind != RouteKind.SINGLE) {
                OutlinedButton(
                    onClick = { onStartPass(routeKind) },
                    modifier = Modifier.fillMaxWidth().testTag("create_pass_button")
                ) {
                    Text("Create new ${routeKind.wireName} pass")
                }
            }
            val nextStop = activePassProjection?.summary?.nextStop
            if (nextStop != null) {
                val lbl = points.firstOrNull { it.pointId == nextStop.pointId }?.label ?: nextStop.pointId
                Text(
                    "Active pass stop #${nextStop.ordinal}/${activePassProjection.summary.totalStops}: $lbl (${nextStop.role})",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (routeKind == RouteKind.QUICK_ABA && points.size >= 2) {
                Text("Choose distinct accessible points A and B:", style = MaterialTheme.typography.bodySmall)
                val acc = points.filter { it.accessible }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Point A", style = MaterialTheme.typography.labelSmall)
                        acc.take(4).forEach { p ->
                            TextButton(onClick = { onSelectAbaPoints(p.pointId, abaPointBId) }) {
                                Text((if (p.pointId == abaPointAId) "[A] " else "") + p.label)
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Point B", style = MaterialTheme.typography.labelSmall)
                        acc.take(4).forEach { p ->
                            TextButton(onClick = { onSelectAbaPoints(abaPointAId, p.pointId) }) {
                                Text((if (p.pointId == abaPointBId) "[B] " else "") + p.label)
                            }
                        }
                    }
                }
            } else if (points.size > 25) {
                Text(
                    "Dense grid active (${points.size} validated coordinates). Use guided pass stops above or pick a cell below:",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                points.take(18).chunked(6).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        row.forEach { pt ->
                            val sel = pt.pointId == selectedPointId
                            OutlinedButton(
                                onClick = { onSelectPoint(pt.pointId, pt.label) },
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                            ) { Text(pt.label, maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                }
            } else {
                val labels = if (points.isNotEmpty()) points.map { it.pointId to it.label }
                else listOf("A1", "B1", "C1", "A2", "B2", "C2", "A3", "B3", "C3").map { null to it }
                labels.chunked(3).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (pid, lbl) ->
                            val sel = (pid != null && pid == selectedPointId) || lbl == selectedPointLabel
                            OutlinedButton(
                                onClick = { onSelectPoint(pid, lbl) },
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                            ) {
                                Text(if (lbl == "B2") "B2*" else lbl, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        LabCard(title = "Pose, mounting & settle timing") {
            OutlinedTextField(value = pose, onValueChange = { pose = it }, label = { Text("Pose convention") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = marker, onValueChange = { marker = it }, label = { Text("Handset reference marker") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = heightCm, onValueChange = { heightCm = it }, label = { Text("Height (cm, blank = unknown)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("resting-flat", "tripod", "handheld").forEach { m ->
                    val active = mounting == m
                    OutlinedButton(
                        onClick = { mounting = m },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(if (active) 2.dp else 1.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                    ) { Text(m.substringBefore("-"), maxLines = 1) }
                }
            }
            OutlinedTextField(value = surface, onValueChange = { surface = it }, label = { Text("Surface") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Text("Settle delay (recording remains fixed at 12 s):", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(2, 5, 10).forEach { sec ->
                    val sel = settleSeconds == sec
                    OutlinedButton(
                        onClick = { onSelectSettleSeconds(sec) },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                    ) { Text("${sec}s", maxLines = 1) }
                }
            }
        }

        LabCard(title = "Optional comfort check (before readings)") {
            Text("Voluntary, stored separately, never used in sensor predictions. Skip creates no rating.", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (1..5).forEach { n ->
                    val sel = comfortChoice == n
                    OutlinedButton(
                        onClick = { comfortChoice = if (sel) null else n },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline)
                    ) { Text("$n") }
                }
            }
            if (comfortChoice != null) {
                Text("Willing to repeat? (optional, unanswered stays distinct from yes):", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(true to "Yes", false to "No", null to "Skip").forEach { (v, lbl) ->
                        OutlinedButton(
                            onClick = { comfortWillingChoice = v },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(if (comfortWillingChoice == v) 2.dp else 1.dp, if (comfortWillingChoice == v) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline)
                        ) { Text(lbl, maxLines = 1) }
                    }
                }
                OutlinedTextField(value = comfortNote, onValueChange = { comfortNote = it }, label = { Text("Optional private note") }, modifier = Modifier.fillMaxWidth())
            }
        }

        LabCard(title = "Data retention") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("Retain raw samples for 24 h", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = if (retainRaw) "Opt-in active: raw file expires 24 h after save. Summaries persist."
                        else "Default: compact summary and coarse 1 s bins only.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = retainRaw, onCheckedChange = { retainRaw = it })
            }
        }

        val startLabel = when (captureIntent) {
            is CaptureIntent.SinglePoint -> "Start single capture at ${captureIntent.pointLabel}"
            is CaptureIntent.GuidedStop -> "Start stop #${captureIntent.stopOrdinal}/${captureIntent.totalStops} at ${captureIntent.pointLabel}"
            null -> "Start quiet capture at $selectedPointLabel"
        }
        Button(
            onClick = {
                onBeginCapture(
                    pose,
                    marker,
                    heightCm,
                    mounting,
                    surface,
                    if (retainRaw) RetentionChoice.RAW_OPT_IN_24H else RetentionChoice.SUMMARY_ONLY,
                    comfortChoice,
                    comfortWillingChoice,
                    comfortNote
                )
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(startLabel)
        }
    }
}

@Composable
fun CaptureScreen(
    pointLabel: String,
    snapshot: CaptureSnapshot,
    onCancel: () -> Unit,
    onBackIdle: () -> Unit
) {
    val active = snapshot.phase in setOf(
        CapturePhase.CHECKING, CapturePhase.SETTLING, CapturePhase.RECORDING,
        CapturePhase.FREEZING, CapturePhase.VALIDATING, CapturePhase.ANALYSING
    )
    val progress = when (snapshot.phase) {
        CapturePhase.RECORDING -> (snapshot.elapsedInPhaseMs.toFloat() / 12_000f).coerceIn(0f, 1f)
        CapturePhase.FREEZING, CapturePhase.VALIDATING, CapturePhase.ANALYSING -> 1f
        else -> 0f
    }

    ScreenScaffold(
        title = "Point $pointLabel",
        subtitle = "Keep phone untouched. App sounds and haptics are suppressed during measurement."
    ) {
        LabCard(title = snapshot.phase.name.lowercase().replaceFirstChar { it.uppercase() }) {
            Text(snapshot.message, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(8.dp))
            Text(
                text = "Elapsed: ${snapshot.elapsedInPhaseMs} ms . Samples: ${snapshot.sampleCount} . IMU: ${snapshot.imuCount} . Dropped: ${snapshot.droppedCount}",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall
            )
            if (snapshot.backwardReceiptCount > 0) {
                Text("Clock diagnostic: ${snapshot.backwardReceiptCount} backward receipt timestamps ignored for throttle.", style = MaterialTheme.typography.bodySmall)
            }
            if (active) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text("Stop & cancel")
                }
            } else {
                Button(onClick = onBackIdle, modifier = Modifier.fillMaxWidth()) {
                    Text("Return to setup")
                }
            }
        }
    }
}

@Composable
fun ReviewScreen(
    pointLabel: String,
    snapshot: CaptureSnapshot,
    motion: MotionScreenResult?,
    bundle: ReviewedVisitBundle?,
    onSave: () -> Unit,
    onRetake: () -> Unit,
    onDiscard: () -> Unit
) {
    val res = snapshot.analysisResult
    val saving = snapshot.phase == CapturePhase.SAVING
    ScreenScaffold(
        title = "Review point $pointLabel",
        subtitle = "Inspect qualification, origin, and timing before saving."
    ) {
        if (res == null) {
            LabCard(title = "Capture failed") {
                Text(snapshot.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
                Text("Corrective action: rest phone firmly, avoid moving it during the 12 s window, then retake.", style = MaterialTheme.typography.bodySmall)
                Button(onClick = onRetake, enabled = !saving, modifier = Modifier.fillMaxWidth()) { Text("Retake") }
                OutlinedButton(onClick = onDiscard, enabled = !saving, modifier = Modifier.fillMaxWidth()) { Text("Discard") }
            }
            return@ScreenScaffold
        }

        val totalCh = bundle?.totalChannel
        val fitCh = bundle?.fitChannel
        val vibCh = bundle?.vibrationDecision

        LabCard(title = "Magnetic reading (${bundle?.visitDecision ?: "review"})") {
            val totalStr = totalCh?.value?.let { "%.3f %s".format(Locale.US, it, totalCh.unit) }
                ?: res.totalMedianUt?.let { "%.3f uT (diagnostic)".format(Locale.US, it) }
                ?: "unavailable"
            Text(
                text = totalStr,
                style = MaterialTheme.typography.headlineMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
            Text(
                "Qualification: ${totalCh?.qualification?.name ?: "DIAGNOSTIC_ONLY"} . State: ${totalCh?.fieldState?.name ?: "DERIVED"} . Origin: ${totalCh?.origin?.name ?: "DIAGNOSTIC_ONLY"}",
                style = MaterialTheme.typography.bodySmall
            )
            if (totalCh != null && totalCh.reasons.isNotEmpty()) {
                Text("Policy notes: ${totalCh.reasons.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
            if (res.totalQ10Ut != null && res.totalQ90Ut != null && res.totalMadUt != null) {
                Text(
                    "Spread Q10 ${"%.3f".format(Locale.US, res.totalQ10Ut)} .. Q90 ${"%.3f".format(Locale.US, res.totalQ90Ut)} uT . MAD ${"%.3f".format(Locale.US, res.totalMadUt)}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                "Count: ${res.eventCount} . Rate: ${"%.1f".format(Locale.US, res.rateHz)}/s . P99 jitter: ${"%.1f".format(Locale.US, res.jitterP99 * 100)}% . Max gap: ${"%.2f".format(Locale.US, res.maxGapRatio)}x",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            val fitLine = if (fitCh?.value != null && res.gate == MagGate.OK) {
                "50 Hz fit (exploratory, aliases possible): ${"%.4f".format(Locale.US, fitCh.value)} uT RMS"
            } else {
                "50 Hz fit withheld: ${fitCh?.primaryReason ?: res.gate.displayReason} (null, not zero)"
            }
            Text(fitLine, style = MaterialTheme.typography.bodyMedium)
            if (vibCh != null) {
                val vibLine = vibCh.value?.let { "Stationary vibration residual: ${"%.4f".format(Locale.US, it)} m/s^2" }
                    ?: "Stationary vibration withheld: ${vibCh.primaryReason}"
                Text(vibLine, style = MaterialTheme.typography.bodySmall)
            }
        }

        if (motion != null) {
            LabCard(title = "Motion check (${motion.policyRevision})") {
                Text("Status: ${motion.overallStatus.name.lowercase().replace('_', ' ')}", style = MaterialTheme.typography.bodyMedium)
                if (!motion.policyValidated) {
                    Text(
                        "Policy is not yet validated on CE4 controls; automatic stable-change claims are withheld.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (motion.reasons.isNotEmpty()) {
                    Text("Notes: ${motion.reasons.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (snapshot.saveError != null) {
            LabCard(title = "Save failed (data retained)") {
                Text("Error: ${snapshot.saveError}. Retry uses the exact same attempt ID without duplicating.", color = MaterialTheme.colorScheme.tertiary)
            }
        }

        Button(
            onClick = onSave,
            enabled = snapshot.phase == CapturePhase.REVIEW,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                when {
                    saving -> "Saving visit..."
                    snapshot.saveError != null -> "Retry save"
                    bundle?.visitDecision == "rejected" -> "Save rejected attempt (diagnostic)"
                    else -> "Save visit"
                }
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRetake, enabled = !saving, modifier = Modifier.weight(1f)) { Text("Retake") }
            OutlinedButton(onClick = onDiscard, enabled = !saving, modifier = Modifier.weight(1f)) { Text("Discard") }
        }
    }
}

@Composable
fun CompareScreen(
    currentVisit: VisitRecord?,
    visitUnavailable: Boolean,
    pointLabel: String,
    comparison: ComparisonOutcome?,
    referenceScope: ReferenceScope,
    abaSummary: AbaContrastSummary?,
    bins: List<RawBinRecord>,
    replayReport: ReplayComparisonReport?,
    onChangeReferenceScope: (ReferenceScope) -> Unit,
    onReplayRaw: () -> Unit,
    onRepeatPoint: () -> Unit,
    onOpenHistory: () -> Unit,
    onBack: () -> Unit
) {
    ScreenScaffold(
        title = "Compare visits ($pointLabel)",
        subtitle = "Raw delta shown separately from reference movement. Gaps are never filled.",
        onBack = onBack
    ) {
        if (visitUnavailable) {
            LabCard(title = "This visit is unavailable") {
                Text("The selected visit was deleted or is no longer present. FieldLab does not substitute another visit silently.")
                Button(onClick = onOpenHistory, modifier = Modifier.fillMaxWidth()) { Text("Open History") }
            }
            return@ScreenScaffold
        }
        if (currentVisit == null || comparison == null) {
            LabCard(title = "No comparison yet") {
                Text("Save at least two visits at the same point under matched pose to compare them.")
                Button(onClick = onRepeatPoint, modifier = Modifier.fillMaxWidth()) { Text("Capture a visit") }
            }
            return@ScreenScaffold
        }

        if (abaSummary != null) {
            LabCard(title = "Quick A-B-A contrast (${abaSummary.labelA} / ${abaSummary.labelB} / ${abaSummary.labelA})") {
                Text(
                    "${abaSummary.labelB} minus first ${abaSummary.labelA}: %+.3f %s".format(Locale.US, abaSummary.bMinusFirstA, abaSummary.unit),
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold
                )
                Text(
                    "Last ${abaSummary.labelA} minus first ${abaSummary.labelA}: %+.3f %s".format(Locale.US, abaSummary.lastAMinusFirstA, abaSummary.unit),
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        LabCard(title = if (comparison.matched) (if (comparison.descriptiveOnly) "Descriptive comparison (unvalidated)" else "Matched comparison") else "Side-by-side (unmatched)") {
            if (comparison.matched && comparison.rawDelta != null) {
                Text(
                    text = "%+.3f %s".format(Locale.US, comparison.rawDelta, comparison.unit),
                    style = MaterialTheme.typography.headlineMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Current: ${"%.3f".format(Locale.US, comparison.currentValue)} . Baseline median (${comparison.matchedBaselineCount}): ${"%.3f".format(Locale.US, comparison.baselineMedian)} ${comparison.unit}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                if (comparison.changeIndex != null) {
                    Text(
                        "Ranking index: ${"%.2f".format(Locale.US, comparison.changeIndex)} (scale ${"%.3f".format(Locale.US, comparison.robustScale)})",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text(
                        "Change index withheld: ${comparison.indexWithheldReason ?: "insufficient_evidence"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Text("No matched baseline available.", style = MaterialTheme.typography.bodyMedium)
            }
            if (comparison.mismatchReasons.isNotEmpty()) {
                Text("Exclusions/mismatches: ${comparison.mismatchReasons.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
            }
            Text(comparison.attributionNote, style = MaterialTheme.typography.bodySmall)
        }

        LabCard(title = "Reference trajectory (${comparison.reference.status.name.lowercase()})") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(ReferenceScope.AS_OF_CUTOFF to "As-of cutoff", ReferenceScope.RETROSPECTIVE_COMPLETE_PASS to "Retrospective pass").forEach { (sc, lbl) ->
                    OutlinedButton(
                        onClick = { onChangeReferenceScope(sc) },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(if (referenceScope == sc) 2.dp else 1.dp, if (referenceScope == sc) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                    ) { Text(lbl, maxLines = 1) }
                }
            }
            Text(comparison.reference.note, style = MaterialTheme.typography.bodyMedium)
            Text(
                "Count: ${comparison.reference.count} . Start: ${comparison.reference.startValue?.let { "%.3f".format(Locale.US, it) } ?: "-"} . Mid: ${comparison.reference.midValue?.let { "%.3f".format(Locale.US, it) } ?: "-"} . End: ${comparison.reference.endValue?.let { "%.3f".format(Locale.US, it) } ?: "-"}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text("Automatic drift subtraction is OFF.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        LabCard(title = "Coarse 1 s time plot (gaps stay empty)") {
            if (bins.isEmpty()) {
                Text("No time bins available (summary-only or unavailable visit).", style = MaterialTheme.typography.bodySmall)
            } else {
                val minV = bins.minOf { it.minVal }
                val maxV = bins.maxOf { it.maxVal }.let { if (it - minV < 1e-6) minV + 1.0 else it }
                val maxIdx = bins.maxOf { it.binIdx }.coerceAtLeast(1)
                val lineColor = MaterialTheme.colorScheme.primary
                val axisColor = MaterialTheme.colorScheme.outline
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .semantics { contentDescription = "Coarse 1 second magnetic time plot from ${"%.2f".format(Locale.US, minV)} to ${"%.2f".format(Locale.US, maxV)} microtesla with ${bins.size} occupied bins" }
                ) {
                    drawLine(axisColor, Offset(0f, size.height), Offset(size.width, size.height), 2f)
                    val byIdx = bins.associateBy { it.binIdx }
                    var prev: Offset? = null
                    for (i in 0..maxIdx) {
                        val b = byIdx[i]
                        if (b == null) {
                            prev = null
                            continue
                        }
                        val x = (i.toFloat() / maxIdx.toFloat()) * (size.width - 16f) + 8f
                        val y = size.height - (((b.medianVal - minV) / (maxV - minV)).toFloat() * (size.height - 20f) + 10f)
                        val pt = Offset(x, y)
                        drawCircle(lineColor, radius = 5f, center = pt)
                        prev?.let { drawLine(lineColor, it, pt, strokeWidth = 3f) }
                        prev = pt
                    }
                }
                Text("Range: ${"%.3f".format(Locale.US, minV)} to ${"%.3f".format(Locale.US, maxV)} uT . Occupied bins: ${bins.size}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        LabCard(title = "Destination raw replay") {
            OutlinedButton(onClick = onReplayRaw, modifier = Modifier.fillMaxWidth()) {
                Text("Replay verified local raw chunk")
            }
            if (replayReport != null) {
                val msg = if (replayReport.ok) {
                    "Replayed ${replayReport.replayedEventCount} samples (gate=${replayReport.replayedGate}): total diff=${"%.6f".format(Locale.US, replayReport.totalDiffUt ?: 0.0)} uT. ${replayReport.motionNote}"
                } else {
                    "Replay unavailable: ${replayReport.error}"
                }
                Text(msg, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        Button(onClick = onRepeatPoint, modifier = Modifier.fillMaxWidth()) { Text("Repeat $pointLabel (original room & point ID)") }
    }
}

@Composable
fun SurveyMapScreen(
    roomAlias: String,
    passes: List<PassRecord>,
    projection: PassMapProjection?,
    lockedScale: LockedMapScale?,
    onSelectPass: (String) -> Unit,
    onStartPass: (RouteKind) -> Unit,
    onEndPassPartial: () -> Unit,
    onToggleLockScale: (Boolean) -> Unit,
    onTapCell: (String?, String) -> Unit,
    onMarkStopBlocked: (stopId: String, pointId: String) -> Unit,
    onBack: () -> Unit
) {
    var tableView by rememberSaveable { mutableStateOf(false) }
    val cells = projection?.cells.orEmpty()
    val summary = projection?.summary
    val nextStop = summary?.nextStop
    val nextLabel = nextStop?.let { st -> cells.firstOrNull { it.pointId == st.pointId }?.label }

    val activeVals = cells.mapNotNull { it.qualifiedValueUt ?: it.diagnosticValueUt }
    val lo = lockedScale?.minVal ?: (activeVals.minOrNull() ?: 0.0)
    val hi = lockedScale?.maxVal ?: (activeVals.maxOrNull()?.takeIf { it > lo } ?: (lo + 1.0))

    ScreenScaffold(
        title = "Room survey: $roomAlias",
        subtitle = "Single-pass measured cells only (uT). No gradient through gaps. Reconstruction overlay disabled (P09).",
        onBack = onBack
    ) {
        LabCard(title = "Pass selection & progress") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onStartPass(RouteKind.FORWARD) }, modifier = Modifier.weight(1f)) {
                    Text("New Forward 11", maxLines = 1)
                }
                OutlinedButton(onClick = { onStartPass(RouteKind.REVERSE) }, modifier = Modifier.weight(1f)) {
                    Text("New Reverse 11", maxLines = 1)
                }
            }
            if (passes.isNotEmpty()) {
                passes.forEach { p ->
                    val active = p.passId == summary?.pass?.passId
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelectPass(p.passId) }.padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            (if (active) "[x] " else "[ ] ") + "${p.direction} (${p.status.wireName}, rev ${p.revision})",
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(p.passId.take(10), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (summary != null) {
                Text(
                    "Stops: ${summary.completedStops}/${summary.totalStops} (qualified=${summary.qualifiedStops}, diag=${summary.diagnosticStops}, blocked=${summary.blockedStops}, rejected=${summary.rejectedOnlyStops}, attempts=${summary.totalAttempts})",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text("Reference control status: ${summary.referenceControlStatus.name.lowercase().replace('_', ' ')}", style = MaterialTheme.typography.bodySmall)
                if (nextStop != null && nextLabel != null) {
                    Text("Next required stop #${nextStop.ordinal}: $nextLabel (${nextStop.role})", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    OutlinedButton(
                        onClick = { onMarkStopBlocked(nextStop.stopId, nextStop.pointId) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Mark stop #${nextStop.ordinal} ($nextLabel) blocked")
                    }
                }
                if (summary.pass.status == PassStatus.ACTIVE) {
                    TextButton(onClick = onEndPassPartial) { Text("End pass partial") }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(modifier = Modifier.clickable { tableView = !tableView }.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = tableView, onCheckedChange = { tableView = it })
                    Text("Table view", style = MaterialTheme.typography.bodySmall)
                }
                Row(modifier = Modifier.clickable { onToggleLockScale(lockedScale == null) }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = lockedScale != null, onCheckedChange = { onToggleLockScale(it) })
                    Text(if (lockedScale != null) "Scale locked" else "Lock scale", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (projection != null && projection.referenceStops.isNotEmpty()) {
            LabCard(title = "Reference stops (start / mid / end)") {
                projection.referenceStops.forEach { rs ->
                    val valTxt = rs.valueUt?.let { "%.3f uT (%s)".format(Locale.US, it, rs.qualification?.name?.lowercase() ?: "?") } ?: rs.state.wireName
                    Text("#${rs.ordinal} ${rs.role}: $valTxt", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (tableView || cells.none { it.x != null && it.y != null }) {
            LabCard(title = "Accessible data table (uT)") {
                if (cells.isEmpty()) {
                    val defaults = listOf("A1", "B1", "C1", "A2", "B2", "C2", "A3", "B3", "C3")
                    defaults.forEach { lbl ->
                        Row(Modifier.fillMaxWidth().clickable { onTapCell(null, lbl) }.padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(if (lbl == "B2") "B2 (ref)" else lbl, fontWeight = FontWeight.Medium)
                            Text("missing", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } else {
                    cells.sortedWith(compareBy({ it.y ?: 99 }, { it.x ?: 99 }, { it.label })).forEach { c ->
                        val status = when {
                            !c.accessible -> "blocked"
                            c.qualifiedValueUt != null -> "%.3f uT qualified (n=%d)".format(Locale.US, c.qualifiedValueUt, c.qualifiedCount)
                            c.diagnosticValueUt != null -> "%.3f uT diagnostic (n=%d)".format(Locale.US, c.diagnosticValueUt, c.diagnosticCount)
                            c.rejectedOnly -> "rejected (retake)"
                            else -> "missing"
                        }
                        Row(
                            Modifier.fillMaxWidth().clickable { onTapCell(c.pointId, c.label) }.padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("${c.label}${if (c.isReference) " (ref)" else ""}", fontWeight = FontWeight.Medium)
                            Text(status, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        } else {
            val gridDim = ((cells.mapNotNull { it.x }.maxOrNull() ?: 2) + 1).coerceIn(3, 5)
            LabCard(title = "$gridDim x $gridDim measured grid (${"%.1f".format(Locale.US, lo)} to ${"%.1f".format(Locale.US, hi)} uT${if (lockedScale != null) " LOCKED" else ""})") {
                for (row in 0 until gridDim) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (col in 0 until gridDim) {
                            val cell = cells.firstOrNull { it.x == col && it.y == row }
                            val label = cell?.label ?: "${('A'.code + col).toChar()}${row + 1}"
                            val shownVal = cell?.qualifiedValueUt ?: cell?.diagnosticValueUt
                            val outOfScale = lockedScale != null && shownVal != null && (shownVal < lockedScale.minVal || shownVal > lockedScale.maxVal)
                            val markerColor = if (cell?.isReference == true) LabPalette.BrassReference else LabPalette.TealMeasured
                            val stateDesc = when {
                                cell == null || (cell.accessible && shownVal == null && !cell.rejectedOnly) -> "missing"
                                !cell.accessible -> "inaccessible"
                                cell.rejectedOnly -> "rejected, retake needed"
                                cell.qualifiedValueUt != null -> "qualified ${"%.3f".format(Locale.US, cell.qualifiedValueUt)} microtesla"
                                else -> "diagnostic ${"%.3f".format(Locale.US, cell.diagnosticValueUt)} microtesla"
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(if (label == nextLabel) 2.5.dp else 1.dp, if (label == nextLabel) LabPalette.BrassReference else MaterialTheme.colorScheme.outline),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(92.dp)
                                    .clickable { onTapCell(cell?.pointId, label) }
                                    .semantics { contentDescription = "Cell $label, $stateDesc" }
                            ) {
                                Column(
                                    Modifier.padding(6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(if (cell?.isReference == true || label == "B2") "$label*" else label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                    Canvas(Modifier.size(24.dp)) {
                                        val r = size.minDimension * 0.4f
                                        val ctr = Offset(size.width / 2f, size.height / 2f)
                                        when {
                                            cell != null && !cell.accessible -> {
                                                drawLine(LabPalette.ClayRetake, Offset(ctr.x - r, ctr.y - r), Offset(ctr.x + r, ctr.y + r), 4f)
                                                drawLine(LabPalette.ClayRetake, Offset(ctr.x + r, ctr.y - r), Offset(ctr.x - r, ctr.y + r), 4f)
                                            }
                                            cell?.rejectedOnly == true -> {
                                                val p = Path().apply {
                                                    moveTo(ctr.x, ctr.y - r)
                                                    lineTo(ctr.x + r, ctr.y + r)
                                                    lineTo(ctr.x - r, ctr.y + r)
                                                    close()
                                                }
                                                drawPath(p, LabPalette.ClayRetake, style = Stroke(3.5f))
                                            }
                                            cell?.qualifiedValueUt != null -> {
                                                drawCircle(markerColor, radius = r, center = ctr)
                                            }
                                            cell?.diagnosticValueUt != null -> {
                                                drawCircle(markerColor, radius = r, center = ctr, style = Stroke(3.5f))
                                                drawCircle(markerColor, radius = r * 0.4f, center = ctr)
                                            }
                                            else -> {
                                                drawCircle(Color.Gray, radius = r, center = ctr, style = Stroke(3f))
                                            }
                                        }
                                    }
                                    Text(
                                        text = when {
                                            cell != null && !cell.accessible -> "blocked"
                                            shownVal != null -> "${"%.2f".format(Locale.US, shownVal)}${if (outOfScale) "!" else ""}"
                                            cell?.rejectedOnly == true -> "retake"
                                            else -> "empty"
                                        },
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }
                Text("Solid: qualified . Bullseye: diagnostic . Ring: missing . X: blocked . Triangle: rejected (* ref, ! outside locked scale)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
