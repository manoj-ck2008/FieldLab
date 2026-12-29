package dev.fieldlab.probe.data

import android.content.ContentValues
import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.capture.OriginKind
import dev.fieldlab.probe.evidence.EligibilityPolicy
import dev.fieldlab.probe.evidence.QualificationLevel
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.session.AnalysisResult
import dev.fieldlab.probe.session.FailureCategory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.floor

data class ExportSelection(
    val visitIds: Set<String>,
    val diaryIds: Set<String> = emptySet(),
    val includeRawCsv: Boolean = false,
    val includeDiary: Boolean = false,
    val deIdentify: Boolean = true,
    val appVersion: String = "0.3-local",
    val algorithmVersion: String = "fieldlab-core-2",
    val policyVersion: String = EligibilityPolicy.DEFAULT_POLICY_REV,
    val settingsRevision: Int = 1,
    val schemaVersion: Int = ExchangeCodec.SCHEMA_VERSION_V2
) {
    fun immutableCopy(): ExportSelection = copy(
        visitIds = java.util.Collections.unmodifiableSet(LinkedHashSet(visitIds)),
        diaryIds = java.util.Collections.unmodifiableSet(LinkedHashSet(diaryIds))
    )
}

data class ConfirmedExportPreview(
    val requestGeneration: Long,
    val dataRevision: Long,
    val selection: ExportSelection,
    val preview: ExportPlanPreview
)

data class ExportPlanPreview(
    val selectedVisitCount: Int,
    val roomCount: Int,
    val passCount: Int,
    val rawAvailableCount: Int,
    val rawUnavailableCount: Int,
    val diaryEntryCount: Int,
    val deIdentify: Boolean,
    val omissions: List<String>,
    val providerSyncWarning: String
)

data class ExportResult(
    val bytesWritten: Long,
    val packageSha256: String,
    val entryNames: List<String>,
    val omittedDependenciesNote: String?,
    val schemaVersion: Int = ExchangeCodec.SCHEMA_VERSION_V2
)

data class ImportOptions(
    val retainRawOptIn: Boolean = false,
    val allowReimportAfterDelete: Boolean = false
)

data class ImportPreview(
    val valid: Boolean,
    val error: String? = null,
    val packageSha256: String? = null,
    val schemaVersion: Int = 0,
    val roomCount: Int = 0,
    val passCount: Int = 0,
    val visitCount: Int = 0,
    val readingCount: Int = 0,
    val rawFileCount: Int = 0,
    val diaryCount: Int = 0,
    val alreadyImported: Boolean = false,
    val lineageNotice: String = "Imported records stay in a separate unverified lineage.",
    val omissions: List<String> = emptyList()
)

sealed interface ImportResult {
    data class Imported(
        val packageSha256: String,
        val roomsImported: Int,
        val visitsImported: Int,
        val readingsImported: Int,
        val rawFilesImported: Int,
        val diaryImported: Int,
        val rawFilesRetained: Int = 0,
        val passesImported: Int = 0,
        val lineageId: String = ""
    ) : ImportResult

    data class Duplicate(val packageSha256: String) : ImportResult
    data class Rejected(val reason: String) : ImportResult
}

data class ReplayComparisonReport(
    val visitId: String,
    val ok: Boolean,
    val error: String?,
    val storedTotalUt: Double?,
    val replayedTotalUt: Double?,
    val totalDiffUt: Double?,
    val storedFit50Ut: Double?,
    val replayedFit50Ut: Double?,
    val fitDiffUt: Double?,
    val storedEventCount: Int,
    val replayedEventCount: Int,
    val replayedGate: String?,
    val motionNote: String = "Magnetic-only CSV replay cannot reconstruct IMU motion windows.",
    val replayedAnalysis: AnalysisResult? = null
)

/**
 * Pure package validator + streaming encoder/decoder for Exchange Package v1 (compat) and v2 (W07).
 *
 * Limits enforced incrementally on both write and read (including manifest.json):
 * - max 512 entries per archive
 * - max 64 MiB total expanded bytes per package
 * - max 8 MiB per individual entry
 * Uses streaming SHA-256 without unbounded concatenation buffers.
 */
object ExchangeCodec {
    const val SCHEMA_VERSION = 1
    const val SCHEMA_VERSION_V2 = 2
    const val MAX_ENTRIES = 512
    const val MAX_PACKAGE_BYTES = 64L * 1024L * 1024L
    const val MAX_ENTRY_BYTES = 8L * 1024L * 1024L
    val ALLOWED_UNITS = setOf("uT", "uT_rms", "dBm", "dB", "Mbps", "MHz", "lx", "m_s2", "px", "luma", "dBFS", "unitless")
    val ALLOWED_STATES = setOf("observed", "derived", "estimated", "unavailable", "rejected")
    val ALLOWED_ORIGINS = setOf("direct_sensor", "derived_summary", "spatial_estimate", "user_report", "diagnostic_only", "synthetic_fixture")
    private val RAW_ENTRY_REGEX = Regex("^raw/[a-zA-Z0-9_-]{1,64}\\.csv$")

    fun isSafeEntryName(name: String): Boolean {
        if (name.isEmpty() || name.startsWith("/") || name.startsWith("\\") || name.contains(":")) return false
        if (name.contains("..") || name.contains("\\") || name.contains('\u0000')) return false
        val lower = name.lowercase()
        if (lower.endsWith(".zip") || lower.endsWith(".gz") || lower.endsWith(".tar") || lower.endsWith(".jar") || lower.endsWith(".7z")) return false
        return name == "manifest.json" || name == "survey.json" || name == "diary.json" || RAW_ENTRY_REGEX.matches(name)
    }

    fun formatRawCsv(payloadNativeEndian: ByteArray, sampleCount: Int): ByteArray {
        val sb = StringBuilder(sampleCount * 40 + 32)
        sb.append("t_ns,x_uT,y_uT,z_uT,accuracy\n")
        val buf = ByteBuffer.wrap(payloadNativeEndian).order(ByteOrder.nativeOrder())
        repeat(sampleCount) {
            val t = buf.long
            val x = buf.float
            val y = buf.float
            val z = buf.float
            val acc = buf.int
            require(x.isFinite() && y.isFinite() && z.isFinite()) { "Nonfinite raw sample rejected on export" }
            sb.append(t).append(',').append(x).append(',').append(y).append(',').append(z).append(',').append(acc).append('\n')
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun parseAndValidateRawCsv(csvBytes: ByteArray): Pair<Int, ByteArray> {
        val text = csvBytes.toString(StandardCharsets.UTF_8)
        val lines = text.split('\n')
        if (lines.isEmpty() || lines[0].trimEnd('\r') != "t_ns,x_uT,y_uT,z_uT,accuracy") {
            throw IllegalArgumentException("Invalid raw CSV header")
        }
        val rows = lines.drop(1).map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        if (rows.size < 5 || rows.size > 8192) throw IllegalArgumentException("Raw CSV row count ${rows.size} out of bounds")
        val out = ByteBuffer.allocate(rows.size * 24).order(ByteOrder.nativeOrder())
        var prev = -1L
        for (line in rows) {
            val parts = line.split(',')
            if (parts.size != 5) throw IllegalArgumentException("Raw CSV wrong column count")
            val t = parts[0].toLongOrNull() ?: throw IllegalArgumentException("Bad t_ns")
            val x = parts[1].toFloatOrNull() ?: throw IllegalArgumentException("Bad x_uT")
            val y = parts[2].toFloatOrNull() ?: throw IllegalArgumentException("Bad y_uT")
            val z = parts[3].toFloatOrNull() ?: throw IllegalArgumentException("Bad z_uT")
            val acc = parts[4].toIntOrNull() ?: throw IllegalArgumentException("Bad accuracy")
            if (t < 0 || t <= prev) throw IllegalArgumentException("Timestamps must be nonnegative and strictly increasing")
            if (!x.isFinite() || !y.isFinite() || !z.isFinite() || kotlin.math.abs(x) > 1e6f || kotlin.math.abs(y) > 1e6f || kotlin.math.abs(z) > 1e6f) {
                throw IllegalArgumentException("Out-of-range magnetic value")
            }
            if (acc !in -1..3) throw IllegalArgumentException("Bad accuracy enum")
            prev = t
            out.putLong(t).putFloat(x).putFloat(y).putFloat(z).putInt(acc)
        }
        return rows.size to out.array()
    }

    fun writeZipPackage(
        out: OutputStream,
        manifestMap: LinkedHashMap<String, Any?>,
        payloads: Map<String, ByteArray>
    ): String {
        val allEntries = LinkedHashMap<String, ByteArray>()
        val manifestBytes = StrictJson.encode(manifestMap).toByteArray(StandardCharsets.UTF_8)
        require(manifestBytes.size.toLong() <= MAX_ENTRY_BYTES) { "manifest.json exceeds 8 MiB limit" }
        allEntries["manifest.json"] = manifestBytes
        var totalBytes = manifestBytes.size.toLong()
        for ((name, bytes) in payloads) {
            require(isSafeEntryName(name) && name != "manifest.json") { "Disallowed export entry: $name" }
            require(bytes.size.toLong() <= MAX_ENTRY_BYTES) { "Entry exceeds 8 MiB limit: $name" }
            totalBytes += bytes.size.toLong()
            require(totalBytes <= MAX_PACKAGE_BYTES) { "Package exceeds 64 MiB limit" }
            allEntries[name] = bytes
        }
        require(allEntries.size <= MAX_ENTRIES) { "Too many entries: ${allEntries.size}" }

        val md = MessageDigest.getInstance("SHA-256")
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in allEntries) {
                val entry = ZipEntry(name).apply { time = 0L }
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
                md.update(name.toByteArray(StandardCharsets.UTF_8))
                md.update(0)
                md.update(bytes)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    data class ParsedPackage(
        val schemaVersion: Int,
        val packageSha256: String,
        val manifest: LinkedHashMap<String, Any?>,
        val survey: LinkedHashMap<String, Any?>,
        val diary: LinkedHashMap<String, Any?>?,
        val rawCsvByEntry: Map<String, ByteArray>,
        val rawParsedRowCounts: Map<String, Int>
    )

    private fun exactInt(v: Any?): Int? {
        val d = v as? Double ?: return null
        if (!d.isFinite() || floor(d) != d || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
        return d.toInt()
    }

    private fun exactLong(v: Any?): Long? {
        val d = v as? Double ?: return null
        if (!d.isFinite() || floor(d) != d || d < -9007199254740992.0 || d > 9007199254740992.0) return null
        return d.toLong()
    }

    fun readAndValidateZip(input: InputStream): Pair<ParsedPackage?, String?> {
        val entries = LinkedHashMap<String, ByteArray>()
        val md = MessageDigest.getInstance("SHA-256")
        var totalExpanded = 0L
        var entryCount = 0

        try {
            ZipInputStream(input).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRIES) return null to "too_many_entries"
                    val name = entry.name
                    if (entry.isDirectory || !isSafeEntryName(name)) return null to "unsafe_or_unexpected_entry:$name"
                    if (entries.containsKey(name)) return null to "duplicate_entry:$name"

                    val buf = ByteArrayOutputStream()
                    val tmp = ByteArray(8192)
                    var entryBytes = 0L
                    while (true) {
                        val read = zis.read(tmp)
                        if (read <= 0) break
                        entryBytes += read
                        totalExpanded += read
                        if (entryBytes > MAX_ENTRY_BYTES) return null to "entry_too_large:$name"
                        if (totalExpanded > MAX_PACKAGE_BYTES) return null to "package_too_large"
                        buf.write(tmp, 0, read)
                    }
                    val data = buf.toByteArray()
                    entries[name] = data
                    md.update(name.toByteArray(StandardCharsets.UTF_8))
                    md.update(0)
                    md.update(data)
                    zis.closeEntry()
                }
            }
        } catch (t: Throwable) {
            return null to "corrupt_zip:${t.message ?: "unknown"}"
        }

        val manifestBytes = entries["manifest.json"] ?: return null to "missing_manifest"
        val surveyBytes = entries["survey.json"] ?: return null to "missing_survey"

        val manifest = try { StrictJson.parseObject(manifestBytes.toString(StandardCharsets.UTF_8)) }
        catch (t: Throwable) { return null to "invalid_manifest_json:${t.message}" }

        val schemaNum = exactInt(manifest["schema"]) ?: return null to "non_integral_or_missing_schema"
        if (schemaNum != SCHEMA_VERSION && schemaNum != SCHEMA_VERSION_V2) {
            return null to "unsupported_schema:$schemaNum"
        }

        @Suppress("UNCHECKED_CAST")
        val payloadList = manifest["payloads"] as? List<LinkedHashMap<String, Any?>> ?: return null to "missing_payload_index"
        val declaredNames = mutableSetOf<String>()
        val declaredRowCounts = mutableMapOf<String, Int?>()
        for (p in payloadList) {
            val name = p["name"] as? String ?: return null to "payload_missing_name"
            if (!isSafeEntryName(name) || name == "manifest.json") return null to "bad_declared_payload:$name"
            if (!declaredNames.add(name)) return null to "duplicate_declared_payload:$name"
            val declaredLen = exactLong(p["bytes"]) ?: return null to "payload_missing_or_bad_bytes:$name"
            val declaredSha = p["sha256"] as? String ?: return null to "payload_missing_sha:$name"
            val declaredRows = p["rows"]?.let { exactInt(it) ?: return null to "payload_bad_rows:$name" }
            val actual = entries[name] ?: return null to "declared_payload_missing:$name"
            if (actual.size.toLong() != declaredLen) return null to "payload_length_mismatch:$name"
            if (RawChunkStore.sha256Hex(actual) != declaredSha) return null to "payload_sha_mismatch:$name"
            declaredRowCounts[name] = declaredRows
        }
        val undeclared = entries.keys.filter { it != "manifest.json" && it !in declaredNames }
        if (undeclared.isNotEmpty()) return null to "undeclared_entries:${undeclared.joinToString(",")}"

        val survey = try { StrictJson.parseObject(surveyBytes.toString(StandardCharsets.UTF_8)) }
        catch (t: Throwable) { return null to "invalid_survey_json:${t.message}" }

        val surveySchema = exactInt(survey["schema"]) ?: return null to "survey_missing_or_bad_schema"
        if (surveySchema != schemaNum) return null to "survey_manifest_schema_mismatch"

        val visitIds = mutableSetOf<String>()
        val visitDeclaredRaw = mutableMapOf<String, String?>()
        @Suppress("UNCHECKED_CAST")
        val visits = survey["visits"] as? List<LinkedHashMap<String, Any?>> ?: return null to "missing_visits_array"
        declaredRowCounts["survey.json"]?.let { declared ->
            if (declared != visits.size) return null to "survey_row_count_mismatch"
        }
        for (v in visits) {
            val vid = v["visit_id"] as? String ?: return null to "visit_missing_id"
            if (!visitIds.add(vid)) return null to "duplicate_visit_id:$vid"
            val startStr = v["start_ns"] as? String ?: return null to "start_ns_must_be_string"
            val endStr = v["end_ns"] as? String ?: return null to "end_ns_must_be_string"
            val startNs = startStr.toLongOrNull() ?: return null to "invalid_start_ns"
            val endNs = endStr.toLongOrNull() ?: return null to "invalid_end_ns"
            if (startNs < 0 || endNs < startNs) return null to "invalid_time_range"
            val rawInc = (v["raw_included"] as? Boolean) ?: false
            val rawPath = (v["raw_entry"] as? String) ?: if (rawInc) "raw/$vid.csv" else null
            if (rawInc && rawPath == null) return null to "raw_included_missing_entry:$vid"
            visitDeclaredRaw[vid] = rawPath
        }

        @Suppress("UNCHECKED_CAST")
        val readings = survey["readings"] as? List<LinkedHashMap<String, Any?>> ?: return null to "missing_readings_array"
        for (r in readings) {
            val vid = r["visit_id"] as? String ?: return null to "reading_missing_visit_id"
            if (vid !in visitIds) return null to "broken_visit_link:$vid"
            val unit = r["unit"] as? String ?: return null to "reading_missing_unit"
            if (unit !in ALLOWED_UNITS) return null to "unknown_unit:$unit"
            val state = r["state"] as? String ?: return null to "reading_missing_state"
            if (state !in ALLOWED_STATES) return null to "unknown_state:$state"
            val origin = (r["origin"] as? String) ?: "derived_summary"
            if (origin !in ALLOWED_ORIGINS) return null to "unknown_origin:$origin"
            if (state == "observed" && origin in setOf("spatial_estimate", "user_report", "synthetic_fixture")) {
                return null to "estimate_or_synthetic_posing_as_observation"
            }
            val valObj = r["value"]
            if (state == "unavailable" || state == "rejected") {
                if (valObj != null) return null to "unavailable_reading_has_value"
                if ((r["reason"] as? String).isNullOrBlank()) return null to "unavailable_reading_missing_reason"
            } else if (valObj != null && (valObj !is Double || !valObj.isFinite())) {
                return null to "non_numeric_reading_value"
            }
        }

        // Validate raw CSV files and strict 1-to-1 binding to declared visits.
        val rawMap = LinkedHashMap<String, ByteArray>()
        val rawCounts = LinkedHashMap<String, Int>()
        val expectedRawEntries = visitDeclaredRaw.values.filterNotNull().toSet()
        for ((name, data) in entries) {
            if (RAW_ENTRY_REGEX.matches(name)) {
                val (rowCount, _) = try { parseAndValidateRawCsv(data) }
                catch (t: Throwable) { return null to "invalid_raw_csv:$name:${t.message}" }
                declaredRowCounts[name]?.let { decl ->
                    if (decl != rowCount) return null to "raw_csv_row_count_mismatch:$name"
                }
                if (schemaNum >= SCHEMA_VERSION_V2 && name !in expectedRawEntries) {
                    return null to "unbound_raw_csv_entry:$name"
                }
                rawMap[name] = data
                rawCounts[name] = rowCount
            }
        }
        for ((vid, rawEntry) in visitDeclaredRaw) {
            if (rawEntry != null && rawEntry !in rawMap) {
                return null to "declared_raw_missing_for_visit:$vid:$rawEntry"
            }
        }

        val diary = entries["diary.json"]?.let {
            val parsed = try { StrictJson.parseObject(it.toString(StandardCharsets.UTF_8)) }
            catch (t: Throwable) { return null to "invalid_diary_json:${t.message}" }
            @Suppress("UNCHECKED_CAST")
            val dEntries = parsed["entries"] as? List<LinkedHashMap<String, Any?>> ?: return null to "diary_missing_entries"
            declaredRowCounts["diary.json"]?.let { decl ->
                if (decl != dEntries.size) return null to "diary_row_count_mismatch"
            }
            parsed
        }

        val pkgHash = md.digest().joinToString("") { "%02x".format(it) }
        return ParsedPackage(schemaNum, pkgHash, manifest, survey, diary, rawMap, rawCounts) to null
    }
}

/**
 * Coordinates Exchange v2 export, preview, atomic source-isolated import (with optional raw chunk persistence),
 * and destination-only replay (W07 / F10 / F16).
 */
class ExchangeService(
    private val store: VisitStore,
    private val diaryStore: DiaryStore,
    private val dbHelper: FieldLabDatabase,
    private val passStore: PassStore = PassStore(store),
    private val clockWallMs: () -> Long = { System.currentTimeMillis() }
) {
    fun planExport(selection: ExportSelection): ExportPlanPreview {
        require(selection.visitIds.isNotEmpty()) { "empty_export_selection" }
        val selectedVisits = store.listVisits().filter { it.visitId in selection.visitIds }
        require(selectedVisits.isNotEmpty()) { "selected_visits_not_found" }
        val rooms = selectedVisits.map { it.roomId }.distinct()
        val contexts = selectedVisits.mapNotNull { store.getVisitContext(it.visitId) }
        val passes = contexts.mapNotNull { it.passId }.distinct()
        var rawAvail = 0
        var rawUnavail = 0
        for (v in selectedVisits) {
            if (selection.includeRawCsv) {
                val (st, _) = store.loadRawForReplay(v.visitId)
                if (st == RawChunkStatus.AVAILABLE) rawAvail++ else rawUnavail++
            } else {
                rawUnavail++
            }
        }
        val diaryCount = if (selection.includeDiary && selection.diaryIds.isNotEmpty()) {
            diaryStore.listEntries().count { it.diaryId in selection.diaryIds }
        } else 0
        val omissions = buildList {
            if (!selection.includeRawCsv) add("Raw CSV omitted by selection; recomputation unavailable on destination.")
            else if (rawUnavail > 0) add("$rawUnavail selected visit(s) lack available raw chunks (expired or summary-only).")
            if (!selection.includeDiary || diaryCount == 0) add("Comfort diary excluded (explicit entry selection required).")
            if (selection.deIdentify) add("Aliases, local IDs, exact wall timestamps, free text, and diary text stripped.")
        }
        return ExportPlanPreview(
            selectedVisitCount = selectedVisits.size,
            roomCount = rooms.size,
            passCount = passes.size,
            rawAvailableCount = rawAvail,
            rawUnavailableCount = rawUnavail,
            diaryEntryCount = diaryCount,
            deIdentify = selection.deIdentify,
            omissions = omissions,
            providerSyncWarning = "External document providers may sync or retain copies independently."
        )
    }

    private class DeIdentifySanitizer {
        private val groupMaps = mutableMapOf<String, LinkedHashMap<String, String>>()

        private fun groupId(prefix: String, raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals("unknown", ignoreCase = true)) return "unknown"
            val map = groupMaps.getOrPut(prefix) { LinkedHashMap() }
            return map.getOrPut(clean) { "${prefix}_grp_${map.size + 1}" }
        }

        fun orientation(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return "unknown"
            return if (clean.lowercase() in ALLOWED_ORIENTATIONS) clean.lowercase() else groupId("pose", clean)
        }

        fun marker(raw: String?): String = groupId("marker", raw)

        fun surface(raw: String?): String = groupId("surface", raw)

        fun mounting(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return "unknown"
            return if (clean.lowercase() in ALLOWED_MOUNTINGS) clean.lowercase() else groupId("mount", clean)
        }

        fun heightConvention(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return "unknown"
            return if (clean.lowercase() in ALLOWED_HEIGHT_CONVENTIONS) clean.lowercase() else groupId("hc", clean)
        }

        fun stopReason(raw: String?): String? {
            val clean = raw?.trim() ?: return null
            if (clean.isEmpty()) return null
            return if (clean.lowercase() in ALLOWED_STOP_REASONS) clean.lowercase() else "redacted_reason"
        }

        fun decisionReason(raw: String?): String? {
            val clean = raw?.trim() ?: return null
            if (clean.isEmpty()) return null
            val lower = clean.lowercase()
            return if (lower in ALLOWED_VISIT_REASONS || lower in ALLOWED_DECISION_REASONS || lower in ALLOWED_STOP_REASONS) lower else "redacted_reason"
        }

        fun decisionReasons(rawList: List<String>): List<String> =
            rawList.mapNotNull { decisionReason(it) }

        fun provenance(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty()) return "unknown"
            return if (PROVENANCE_REGEX.matches(clean)) clean else "redacted_provenance"
        }

        fun conditionsJson(rawJson: String?): String {
            if (rawJson.isNullOrBlank()) return "{}"
            val parsed = runCatching { StrictJson.parseObject(rawJson) }.getOrNull() ?: return "{}"
            val safe = LinkedHashMap<String, Any?>()
            for ((k, v) in parsed) {
                val keyLower = k.trim().lowercase()
                if (keyLower !in ALLOWED_CONDITION_KEYS) continue
                if (v !is String) continue
                val valClean = v.trim()
                safe[keyLower] = when (keyLower) {
                    "mounting" -> mounting(valClean)
                    else -> if (valClean.lowercase() in ALLOWED_CONDITION_VALUES) valClean.lowercase() else groupId("cond_$keyLower", valClean)
                }
            }
            return StrictJson.encode(safe)
        }

        companion object {
            private val ALLOWED_ORIENTATIONS = setOf("flat-face-up-portrait", "flat-face-up", "upright-portrait", "upright", "flat", "unknown")
            private val ALLOWED_MOUNTINGS = setOf("resting-flat", "tripod", "handheld", "unknown")
            private val ALLOWED_HEIGHT_CONVENTIONS = setOf("table-height", "above-floor", "above-surface", "floor_mm", "surface_mm", "imported", "unknown")
            private val ALLOWED_STOP_REASONS = setOf("blocked_by_user", "inaccessible", "rejected", "completed", "pending", "skipped", "pass_ended_partial")
            private val ALLOWED_VISIT_REASONS = setOf(
                "none", "too_short", "too_few_samples", "sample_rate_low", "dropped_samples",
                "jitter_high", "motion_detected", "handling_detected", "unvalidated_device",
                "sensor_unavailable", "clock_unstable", "inaccessible", "blocked_by_user",
                "fit_withheld", "cancelled"
            )
            private val ALLOWED_DECISION_REASONS = setOf(
                "exploratory_alias_possible", "missing_gyroscope", "missing_accelerometer",
                "stillness_unverified", "motion_excessive", "motion_borderline",
                "unvalidated_device_profile", "fit_unavailable", "fit_withheld",
                "rate_below_minimum", "duration_too_short", "excessive_drops",
                "excessive_jitter", "clock_non_monotonic", "overflow",
                "sample_count_low", "user_inaccessible", "diagnostic_only",
                "qualified", "rejected", "unavailable", "none"
            )
            private val PROVENANCE_REGEX = Regex("^[a-zA-Z0-9_.:;/-]{1,128}$")
            private val ALLOWED_CONDITION_KEYS = setOf("mounting", "display_brightness", "charging_state", "radio_state", "thermal_state", "screen_state", "power_mode")
            private val ALLOWED_CONDITION_VALUES = setOf(
                "resting-flat", "tripod", "handheld", "low", "medium", "high", "auto",
                "charging", "battery", "airplane", "wifi_only", "normal", "cool", "warm", "hot",
                "on", "off", "unknown"
            )
        }
    }

    fun exportToStream(selection: ExportSelection, output: OutputStream): ExportResult {
        require(selection.visitIds.isNotEmpty()) { "empty_export_selection" }
        val selectedVisits = store.listVisits()
            .filter { it.visitId in selection.visitIds }
            .sortedBy { store.getVisitContext(it.visitId)?.localCommitSeq ?: it.createdWallMs }
        require(selectedVisits.isNotEmpty()) { "selected_visits_not_found" }
        val sanitizer = if (selection.deIdentify) DeIdentifySanitizer() else null

        val visitRemap = LinkedHashMap<String, String>()
        val pointRemap = LinkedHashMap<String, String>()
        val roomRemap = LinkedHashMap<String, String>()
        val passRemap = LinkedHashMap<String, String>()
        val stopRemap = LinkedHashMap<String, String>()
        val readingRemap = LinkedHashMap<String, String>()

        val contextsByVisit = selectedVisits.associate { it.visitId to store.getVisitContext(it.visitId) }
        selectedVisits.forEachIndexed { idx, v ->
            visitRemap[v.visitId] = "v${idx + 1}"
            roomRemap.putIfAbsent(v.roomId, "r${roomRemap.size + 1}")
            pointRemap.putIfAbsent(v.pointId, "p${pointRemap.size + 1}")
            contextsByVisit[v.visitId]?.passId?.let { pid ->
                passRemap.putIfAbsent(pid, "ps${passRemap.size + 1}")
            }
        }

        // Also include all points referenced by selected passes so pass stop topology is intact.
        val passesJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val stopsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val allRooms = store.listRooms().associateBy { it.roomId }
        val allPointsById = store.listAllPoints().associateBy { it.pointId }
        val sessionsById = store.listSessions().associateBy { it.sessionId }

        for ((origPassId, expPassId) in passRemap) {
            val pass = passStore.getPass(origPassId) ?: continue
            val expRoomId = roomRemap.getOrPut(pass.roomId) { "r${roomRemap.size + 1}" }
            val stops = passStore.listStops(origPassId)
            stops.forEach { st ->
                pointRemap.putIfAbsent(st.pointId, "p${pointRemap.size + 1}")
                stopRemap[st.stopId] = "st_${expPassId}_${st.ordinal}"
            }
            val expRefPt = pass.referencePointId?.let { pointRemap[it] }
            val selectedCountInPass = stops.count { it.selectedVisitId in visitRemap }
            val partialExport = selectedCountInPass < stops.count { it.selectedVisitId != null }
            passesJson.add(
                linkedMapOf(
                    "pass_id" to expPassId,
                    "room_id" to expRoomId,
                    "geometry_rev" to pass.geometryRev,
                    "route_kind" to pass.routeKind.wireName,
                    "route_rev" to pass.routeRev,
                    "direction" to pass.direction,
                    "reference_point_id" to expRefPt,
                    "epoch" to pass.epoch,
                    "status" to if (partialExport) "partial" else pass.status.wireName,
                    "partial_export" to partialExport,
                    "exploration_step" to pass.explorationStep
                )
            )
            for (st in stops) {
                val mappedSel = st.selectedVisitId?.let { visitRemap[it] }
                stopsJson.add(
                    linkedMapOf(
                        "stop_id" to stopRemap[st.stopId]!!,
                        "pass_id" to expPassId,
                        "ordinal" to st.ordinal,
                        "point_id" to pointRemap[st.pointId]!!,
                        "role" to st.role,
                        "state" to if (st.selectedVisitId != null && mappedSel == null) "pending" else st.state.wireName,
                        "selected_visit_id" to mappedSel,
                        "reason" to (sanitizer?.stopReason(st.reason) ?: st.reason)
                    )
                )
            }
        }

        val roomsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val pointsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        for ((origRoomId, expRoomId) in roomRemap) {
            val room = allRooms[origRoomId] ?: continue
            roomsJson.add(
                linkedMapOf(
                    "room_id" to expRoomId,
                    "alias" to if (selection.deIdentify) expRoomId else room.alias,
                    "is_grid" to room.isGrid,
                    "height_convention" to (sanitizer?.heightConvention(room.heightConvention) ?: room.heightConvention),
                    "geometry_rev" to room.currentGeometryRev
                )
            )
        }
        for ((origPtId, expPtId) in pointRemap) {
            val pt = allPointsById[origPtId] ?: continue
            val expRoomId = roomRemap[pt.roomId] ?: continue
            pointsJson.add(
                linkedMapOf(
                    "point_id" to expPtId,
                    "room_id" to expRoomId,
                    "geometry_rev" to pt.geometryRev,
                    "label" to if (selection.deIdentify) expPtId else pt.label,
                    "x" to pt.x, // Geometry coordinates always preserved separately from de-identified label!
                    "y" to pt.y,
                    "zone" to pt.zone,
                    "accessible" to pt.accessible,
                    "role" to pt.role
                )
            )
        }

        val visitsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val readingsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val decisionsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val binsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val payloads = LinkedHashMap<String, ByteArray>()
        val payloadManifest = mutableListOf<LinkedHashMap<String, Any?>>()

        // Compute package-relative time origin per clock domain (W07: strip raw boot timestamps).
        val domainOrigins = mutableMapOf<String, Long>()
        for (v in selectedVisits) {
            val cur = domainOrigins[v.clockDomain]
            if (cur == null || v.startNs < cur) domainOrigins[v.clockDomain] = v.startNs
        }

        var omittedRaw = false
        for ((orderIdx, v) in selectedVisits.withIndex()) {
            val evId = visitRemap[v.visitId]!!
            val vc = contextsByVisit[v.visitId]
            val sess = sessionsById[v.sessionId]
            val origin = domainOrigins[v.clockDomain] ?: 0L
            val relStart = (v.startNs - origin).coerceAtLeast(0L)
            val relEnd = (v.endNs - origin).coerceAtLeast(relStart)

            val rawOrientation = vc?.orientation ?: sess?.orientation ?: "unknown"
            val rawMarker = vc?.handsetMarker ?: "unknown"
            val rawHeightConv = vc?.heightConvention ?: "unknown"
            val rawMounting = vc?.mounting ?: "unknown"
            val rawSurface = vc?.surfaceLabel ?: "unknown"
            val rawConditions = vc?.conditionsJson ?: sess?.conditionsJson ?: "{}"
            val visitObj = linkedMapOf<String, Any?>(
                "visit_id" to evId,
                "room_id" to roomRemap[v.roomId]!!,
                "geometry_rev" to v.geometryRev,
                "point_id" to pointRemap[v.pointId]!!,
                "pass_id" to vc?.passId?.let { passRemap[it] },
                "stop_id" to vc?.stopId?.let { stopRemap[it] },
                "source_seq" to (vc?.sourceSeq ?: (orderIdx + 1).toLong()).toString(),
                "role" to v.role,
                "decision" to v.decision,
                "reason" to (sanitizer?.decisionReason(v.reason) ?: v.reason),
                "clock_domain" to v.clockDomain,
                "start_ns" to relStart.toString(),
                "end_ns" to relEnd.toString(),
                "orientation" to (sanitizer?.orientation(rawOrientation) ?: rawOrientation),
                "handset_marker" to (sanitizer?.marker(rawMarker) ?: rawMarker),
                "height_mm" to vc?.heightMm,
                "height_convention" to (sanitizer?.heightConvention(rawHeightConv) ?: rawHeightConv),
                "mounting" to (sanitizer?.mounting(rawMounting) ?: rawMounting),
                "surface_label" to (sanitizer?.surface(rawSurface) ?: rawSurface),
                "conditions_json" to (sanitizer?.conditionsJson(rawConditions) ?: rawConditions),
                "pass_direction" to (sess?.passDirection ?: "single"),
                "policy_rev" to (vc?.policyRev ?: selection.policyVersion),
                "settings_rev" to (vc?.settingsRev ?: selection.settingsRevision),
                "context_known" to (vc?.contextKnown ?: false),
                "raw_included" to false,
                "raw_entry" to null,
                "raw_expires_wall_ms" to if (selection.deIdentify) null else v.rawExpiresWallMs?.toString()
            )
            visitsJson.add(visitObj)

            val readings = store.listReadingsForVisit(v.visitId)
            val decisionsByReading = store.listChannelDecisionsForVisit(v.visitId).associateBy { it.readingId }
            for (r in readings) {
                val expRdId = "rd_${evId}_${readingRemap.size + 1}"
                readingRemap[r.readingId] = expRdId
                readingsJson.add(
                    linkedMapOf(
                        "reading_id" to expRdId,
                        "visit_id" to evId,
                        "quantity" to r.quantity,
                        "unit" to r.unit,
                        "state" to r.fieldState.name.lowercase(),
                        "origin" to r.origin.name.lowercase(),
                        "value" to r.value,
                        "reason" to (sanitizer?.decisionReason(r.reason) ?: r.reason),
                        "quality_flags" to r.qualityFlags,
                        "spread_q10" to r.spreadQ10,
                        "spread_q90" to r.spreadQ90,
                        "mad" to r.mad,
                        "sample_count" to r.sampleCount,
                        "usable_duration_ns" to r.usableDurationNs.toString(),
                        "processing_rev" to r.processingRev,
                        "support_points" to emptyList<String>(),
                        "interval" to null
                    )
                )
                decisionsByReading[r.readingId]?.let { cd ->
                    decisionsJson.add(
                        linkedMapOf(
                            "reading_id" to expRdId,
                            "policy_rev" to cd.policyRev,
                            "qualification" to cd.qualification.name.lowercase(),
                            "map_ok" to cd.mapOk,
                            "baseline_ok" to cd.baselineOk,
                            "reference_ok" to cd.referenceOk,
                            "fit_ok" to cd.fitOk,
                            "reasons" to (sanitizer?.decisionReasons(cd.reasons) ?: cd.reasons),
                            "coverage_frac" to cd.coverageFrac,
                            "motion_status" to (sanitizer?.decisionReason(cd.motionStatus) ?: cd.motionStatus),
                            "support_provenance" to (sanitizer?.provenance(cd.supportProvenance) ?: cd.supportProvenance)
                        )
                    )
                }
            }

            val stream = store.listStreamsForVisit(v.visitId).firstOrNull()
            if (stream != null) {
                for (b in store.listRawBins(stream.streamId)) {
                    binsJson.add(
                        linkedMapOf(
                            "visit_id" to evId,
                            "bin_idx" to b.binIdx,
                            "start_ns" to b.startNs.toString(),
                            "end_ns" to b.endNs.toString(),
                            "sample_count" to b.sampleCount,
                            "min_val" to b.minVal,
                            "median_val" to b.medianVal,
                            "max_val" to b.maxVal
                        )
                    )
                }
            }

            if (selection.includeRawCsv) {
                val (status, loaded) = store.loadRawForReplay(v.visitId)
                if (status == RawChunkStatus.AVAILABLE && loaded != null) {
                    val csvBytes = ExchangeCodec.formatRawCsv(loaded.payload, loaded.meta.recordCount)
                    val entryName = "raw/$evId.csv"
                    payloads[entryName] = csvBytes
                    visitObj["raw_included"] = true
                    visitObj["raw_entry"] = entryName
                    payloadManifest.add(
                        linkedMapOf(
                            "name" to entryName,
                            "bytes" to csvBytes.size.toLong(),
                            "rows" to loaded.meta.recordCount,
                            "sha256" to RawChunkStore.sha256Hex(csvBytes)
                        )
                    )
                } else {
                    omittedRaw = true
                }
            } else {
                omittedRaw = true
            }
        }

        // Export comparisons whose current & source readings are ALL inside the selected closure
        // and whose comparability can be reconstructed cleanly under de-identification.
        val readingToVisitId = HashMap<String, String>()
        for (v in selectedVisits) {
            for (r in store.listReadingsForVisit(v.visitId)) {
                readingToVisitId[r.readingId] = v.visitId
            }
        }
        val comparisonsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        var withheldComparisons = 0
        for (cmp in store.listComparisons(includeInvalidated = false)) {
            val expCur = readingRemap[cmp.currentReadingId] ?: continue
            val expBases = cmp.baselineReadingIds.mapNotNull { readingRemap[it] }
            val expRefs = cmp.referenceReadingIds.mapNotNull { readingRemap[it] }
            if (expBases.size != cmp.baselineReadingIds.size || expRefs.size != cmp.referenceReadingIds.size) continue
            if (selection.deIdentify) {
                val involvedVisits = (listOf(cmp.currentReadingId) + cmp.baselineReadingIds + cmp.referenceReadingIds)
                    .mapNotNull { readingToVisitId[it] }
                val allReconstructible = involvedVisits.all { vid -> contextsByVisit[vid]?.contextKnown == true }
                if (!allReconstructible) {
                    withheldComparisons++
                    continue
                }
            }
            comparisonsJson.add(
                linkedMapOf(
                    "comparison_id" to "cmp_${comparisonsJson.size + 1}",
                    "current_reading_id" to expCur,
                    "baseline_reading_ids" to expBases,
                    "reference_reading_ids" to expRefs,
                    "raw_delta" to cmp.rawDelta,
                    "robust_scale" to cmp.robustScale,
                    "change_index" to cmp.changeIndex,
                    "scale_rev" to cmp.scaleRev,
                    "unit" to cmp.unit
                )
            )
        }

        val surveyMap = linkedMapOf<String, Any?>(
            "schema" to selection.schemaVersion,
            "de_identified" to selection.deIdentify,
            "raw_recomputation_available" to (!omittedRaw && selection.includeRawCsv),
            "omitted_note" to if (omittedRaw) "Summary only; raw sensor recomputation is unavailable without retained raw CSV." else null,
            "rooms" to roomsJson,
            "points" to pointsJson,
            "passes" to passesJson,
            "pass_stops" to stopsJson,
            "visits" to visitsJson,
            "readings" to readingsJson,
            "channel_decisions" to decisionsJson,
            "raw_bins" to binsJson,
            "comparisons" to comparisonsJson
        )
        val surveyBytes = StrictJson.encode(surveyMap).toByteArray(StandardCharsets.UTF_8)
        payloads["survey.json"] = surveyBytes
        payloadManifest.add(
            0,
            linkedMapOf(
                "name" to "survey.json",
                "bytes" to surveyBytes.size.toLong(),
                "rows" to visitsJson.size,
                "sha256" to RawChunkStore.sha256Hex(surveyBytes)
            )
        )

        val selectedDiaries = if (selection.includeDiary && selection.diaryIds.isNotEmpty()) {
            diaryStore.listEntries().filter { it.diaryId in selection.diaryIds }
        } else {
            emptyList()
        }
        if (selectedDiaries.isNotEmpty()) {
            val diaryRemap = LinkedHashMap<String, String>()
            val entries = selectedDiaries.mapIndexed { idx, d ->
                val expId = "d${idx + 1}"
                diaryRemap[d.diaryId] = expId
                // W07/F16: Under de-identification remove alias, activity, interruptions, and private note!
                linkedMapOf<String, Any?>(
                    "diary_id" to expId,
                    "comfort_rating" to d.comfortRating,
                    "activity" to if (selection.deIdentify) "redacted" else d.activity,
                    "interruptions" to if (selection.deIdentify) "" else d.interruptions,
                    "willing_to_repeat" to d.willingToRepeatOrNull,
                    "note" to if (selection.deIdentify) null else d.note
                )
            }
            // Include a diary pair ONLY when BOTH endpoints are explicitly authorized in selection.diaryIds!
            val pairs = diaryStore.listPairs().mapNotNull { p ->
                val a = diaryRemap[p.firstDiaryId] ?: return@mapNotNull null
                val b = diaryRemap[p.secondDiaryId] ?: return@mapNotNull null
                linkedMapOf<String, Any?>(
                    "first_diary_id" to a,
                    "second_diary_id" to b,
                    "paired_order" to p.pairedOrder
                )
            }
            val diaryBytes = StrictJson.encode(linkedMapOf("entries" to entries, "pairs" to pairs)).toByteArray(StandardCharsets.UTF_8)
            payloads["diary.json"] = diaryBytes
            payloadManifest.add(
                linkedMapOf(
                    "name" to "diary.json",
                    "bytes" to diaryBytes.size.toLong(),
                    "rows" to entries.size,
                    "sha256" to RawChunkStore.sha256Hex(diaryBytes)
                )
            )
        }

        val redactions = buildList {
            if (selection.deIdentify) {
                add("local_ids_pseudonymized")
                add("room_and_point_aliases_redacted")
                add("exact_wall_timestamps_stripped")
                add("free_text_attributes_grouped")
                add("stop_and_visit_reasons_allowlisted")
                add("conditions_allowlisted")
                add("diary_free_text_redacted")
            }
        }
        val omissions = buildList {
            if (omittedRaw) add("raw_csv_omitted_or_expired")
            if (selectedDiaries.isEmpty()) add("diary_excluded")
            if (withheldComparisons > 0) add("comparisons_withheld_for_unreconstructible_context:$withheldComparisons")
        }

        val manifest = linkedMapOf<String, Any?>(
            "schema" to selection.schemaVersion,
            "package_id" to "pkg_${UUID.randomUUID().toString().replace("-", "").take(12)}",
            "sqlite_schema" to FieldLabDatabase.CURRENT_VERSION,
            "native_abi" to NativeAnalyzer.EXPECTED_ABI_V2,
            "flch_format" to 1,
            "app_version" to selection.appVersion,
            "algorithm_version" to selection.algorithmVersion,
            "policy_version" to selection.policyVersion,
            "settings_rev" to selection.settingsRevision,
            "profile_group" to if (selection.deIdentify) "deidentified-local" else "local-device",
            "de_identified" to selection.deIdentify,
            "includes_raw" to payloads.keys.any { it.startsWith("raw/") },
            "includes_diary" to payloads.containsKey("diary.json"),
            "redactions" to redactions,
            "omissions" to omissions,
            "provider_sync_warning" to "Destination document provider may sync exported copies independently.",
            "units" to ExchangeCodec.ALLOWED_UNITS.sorted(),
            "clocks" to domainOrigins.keys.sorted().ifEmpty { listOf("ELAPSED_REALTIME_NS") },
            "payloads" to payloadManifest
        )

        val pkgHash = ExchangeCodec.writeZipPackage(output, manifest, payloads)
        val total = payloads.values.sumOf { it.size.toLong() }
        return ExportResult(
            bytesWritten = total,
            packageSha256 = pkgHash,
            entryNames = listOf("manifest.json") + payloads.keys.toList(),
            omittedDependenciesNote = if (omittedRaw) "Raw CSV omitted; recomputation unavailable." else null,
            schemaVersion = selection.schemaVersion
        )
    }

    fun previewImport(input: InputStream): ImportPreview {
        val (parsed, err) = ExchangeCodec.readAndValidateZip(input)
        if (parsed == null) return ImportPreview(valid = false, error = err ?: "invalid_package")
        val already = dbHelper.readableDatabase.rawQuery(
            "SELECT 1 FROM imported_packages WHERE package_sha256 = ?",
            arrayOf(parsed.packageSha256)
        ).use { it.moveToFirst() }

        @Suppress("UNCHECKED_CAST")
        val rooms = parsed.survey["rooms"] as? List<Any?> ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val passes = parsed.survey["passes"] as? List<Any?> ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val visits = parsed.survey["visits"] as? List<Any?> ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val readings = parsed.survey["readings"] as? List<Any?> ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val diaryEntries = parsed.diary?.get("entries") as? List<Any?> ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val omissions = (parsed.manifest["omissions"] as? List<Any?>)?.filterIsInstance<String>() ?: emptyList()

        return ImportPreview(
            valid = true,
            packageSha256 = parsed.packageSha256,
            schemaVersion = parsed.schemaVersion,
            roomCount = rooms.size,
            passCount = passes.size,
            visitCount = visits.size,
            readingCount = readings.size,
            rawFileCount = parsed.rawCsvByEntry.size,
            diaryCount = diaryEntries.size,
            alreadyImported = already,
            omissions = omissions
        )
    }

    fun importFromStream(input: InputStream, options: ImportOptions = ImportOptions()): ImportResult =
        synchronized(store.writeLock) {
            val (parsed, err) = ExchangeCodec.readAndValidateZip(input)
            if (parsed == null) return@synchronized ImportResult.Rejected(err ?: "invalid_package")

            val db = dbHelper.writableDatabase
            val alreadyImported = db.rawQuery(
                "SELECT 1 FROM imported_packages WHERE package_sha256 = ?",
                arrayOf(parsed.packageSha256)
            ).use { it.moveToFirst() }
            if (alreadyImported && !options.allowReimportAfterDelete) {
                return@synchronized ImportResult.Duplicate(parsed.packageSha256)
            }

            val importTag = if (alreadyImported) UUID.randomUUID().toString().replace("-", "").take(6) else parsed.packageSha256.take(8)
            val importPrefix = "imp_$importTag"
            val lineageId = "lin_imp_$importTag"
            val now = clockWallMs()

            // Pre-stage and verify selected raw CSV chunks into destination RawChunkStore BEFORE DB commit (W07.4).
            val stagedChunksByOrigVisit = LinkedHashMap<String, Pair<ChunkMetadata, Int>>()
            if (options.retainRawOptIn) {
                for ((entryName, csvBytes) in parsed.rawCsvByEntry) {
                    val origV = entryName.removePrefix("raw/").removeSuffix(".csv")
                    try {
                        val (rowCount, nativeBytes) = ExchangeCodec.parseAndValidateRawCsv(csvBytes)
                        val meta = store.chunks.stageWriteAndRename(
                            chunkId = "ch_${importPrefix}_$origV",
                            streamType = "magnetic_calibrated",
                            unit = "uT",
                            clockDomain = "ELAPSED_REALTIME_NS",
                            originNs = 0L,
                            recordCount = rowCount,
                            recordBytes = 24,
                            payloadNativeEndian = nativeBytes
                        )
                        stagedChunksByOrigVisit[origV] = meta to rowCount
                    } catch (t: Throwable) {
                        store.reconcileOnStartup()
                        return@synchronized ImportResult.Rejected("raw_staging_failed:$entryName:${t.message}")
                    }
                }
            }

            var roomsImported = 0
            var passesImported = 0
            var visitsImported = 0
            var readingsImported = 0
            var rawFilesFound = 0
            var rawFilesRetained = 0
            var diaryImported = 0

            val roomIdMap = mutableMapOf<String, String>()
            val pointIdMap = mutableMapOf<String, String>()
            val passIdMap = mutableMapOf<String, String>()
            val stopIdMap = mutableMapOf<String, String>()
            val visitIdMap = mutableMapOf<String, String>()
            val streamIdMap = mutableMapOf<String, String>()
            val readingIdMap = mutableMapOf<String, String>()

            db.beginTransaction()
            try {
                val impProfile = DeviceProfileSpec(
                    profileId = "${importPrefix}_prof",
                    profileRev = 1,
                    lineageId = lineageId,
                    buildFamily = "imported-unverified",
                    apiLevel = 0,
                    osFamily = "Unknown",
                    sensorFingerprint = parsed.packageSha256.take(16),
                    sensorsJson = "{}",
                    verified = false
                )
                store.ensureDeviceProfileInTx(db, impProfile, now)

                @Suppress("UNCHECKED_CAST")
                val rooms = parsed.survey["rooms"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (rm in rooms) {
                    val orig = rm["room_id"] as String
                    val newId = "${importPrefix}_$orig"
                    roomIdMap[orig] = newId
                    val alias = (rm["alias"] as? String) ?: orig
                    val isGrid = (rm["is_grid"] as? Boolean) ?: false
                    val hc = (rm["height_convention"] as? String) ?: "imported"
                    val geomRev = (rm["geometry_rev"] as? Double)?.toInt()?.coerceAtLeast(1) ?: 1
                    db.insertOrThrow("rooms", null, ContentValues().apply {
                        put("room_id", newId)
                        put("alias", alias)
                        put("is_grid", if (isGrid) 1 else 0)
                        put("height_convention", hc)
                        put("current_geometry_rev", geomRev)
                        put("created_wall_ms", now)
                    })
                    for (rIdx in 1..geomRev) {
                        db.insertOrThrow("geometry_revisions", null, ContentValues().apply {
                            put("room_id", newId)
                            put("rev", rIdx)
                            put("note", "imported")
                            put("created_wall_ms", now)
                        })
                    }
                    roomsImported++
                }

                @Suppress("UNCHECKED_CAST")
                val points = parsed.survey["points"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (pt in points) {
                    val origPt = pt["point_id"] as String
                    val origRm = pt["room_id"] as String
                    val newRm = roomIdMap[origRm] ?: error("broken_room_ref:$origRm")
                    val newPt = "${importPrefix}_$origPt"
                    pointIdMap[origPt] = newPt
                    val geomRev = (pt["geometry_rev"] as? Double)?.toInt()?.coerceAtLeast(1) ?: 1
                    val x = (pt["x"] as? Double)?.toInt()
                    val y = (pt["y"] as? Double)?.toInt()
                    db.insertOrThrow("points", null, ContentValues().apply {
                        put("point_id", newPt)
                        put("room_id", newRm)
                        put("geometry_rev", geomRev)
                        put("label", (pt["label"] as? String) ?: origPt)
                        if (x != null && y != null) { put("x", x); put("y", y) } else { putNull("x"); putNull("y") }
                        put("zone", (pt["zone"] as? Double)?.toInt() ?: 0)
                        put("accessible", if ((pt["accessible"] as? Boolean) != false) 1 else 0)
                        put("role", (pt["role"] as? String) ?: "measured")
                        putNull("inaccessible_reason")
                    })
                }

                // Import passes (v2) before visits/stops.
                @Suppress("UNCHECKED_CAST")
                val passes = parsed.survey["passes"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (pa in passes) {
                    val origPa = pa["pass_id"] as String
                    val origRm = pa["room_id"] as String
                    val newRm = roomIdMap[origRm] ?: error("broken_pass_room_ref:$origRm")
                    val newPa = "${importPrefix}_$origPa"
                    passIdMap[origPa] = newPa
                    val geomRev = (pa["geometry_rev"] as? Double)?.toInt()?.coerceAtLeast(1) ?: 1
                    val refPt = (pa["reference_point_id"] as? String)?.let { pointIdMap[it] }
                    val seq = store.nextSequenceLocked(db, "local_commit_seq")
                    db.insertOrThrow("passes", null, ContentValues().apply {
                        put("pass_id", newPa)
                        put("room_id", newRm)
                        put("geometry_rev", geomRev)
                        put("route_kind", (pa["route_kind"] as? String) ?: "legacy")
                        put("route_rev", (pa["route_rev"] as? Double)?.toInt()?.coerceAtLeast(1) ?: 1)
                        put("direction", (pa["direction"] as? String) ?: "imported")
                        if (refPt != null) put("reference_point_id", refPt) else putNull("reference_point_id")
                        put("epoch", (pa["epoch"] as? Double)?.toInt() ?: 1)
                        put("status", (pa["status"] as? String) ?: "partial")
                        put("started_seq", seq)
                        putNull("ended_seq")
                        put("revision", 1)
                        put("exploration_step", (pa["exploration_step"] as? Double)?.toInt() ?: 0)
                        put("created_wall_ms", now)
                    })
                    passesImported++
                }

                // Import pass_stops initially without selected_visit_id (linked after visits insert).
                @Suppress("UNCHECKED_CAST")
                val passStops = parsed.survey["pass_stops"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                val deferredStopSelections = mutableListOf<Pair<String, String>>()
                for (st in passStops) {
                    val origSt = st["stop_id"] as String
                    val origPa = st["pass_id"] as String
                    val origPt = st["point_id"] as String
                    val newPa = passIdMap[origPa] ?: error("broken_stop_pass_ref:$origPa")
                    val newPt = pointIdMap[origPt] ?: error("broken_stop_point_ref:$origPt")
                    val newSt = "${importPrefix}_$origSt"
                    stopIdMap[origSt] = newSt
                    db.insertOrThrow("pass_stops", null, ContentValues().apply {
                        put("stop_id", newSt)
                        put("pass_id", newPa)
                        put("ordinal", (st["ordinal"] as? Double)?.toInt() ?: 1)
                        put("point_id", newPt)
                        put("role", (st["role"] as? String) ?: "point")
                        put("state", (st["state"] as? String) ?: "pending")
                        putNull("selected_visit_id")
                        val rsn = st["reason"] as? String
                        if (rsn != null) put("reason", rsn) else putNull("reason")
                    })
                    (st["selected_visit_id"] as? String)?.let { origSel ->
                        deferredStopSelections.add(newSt to origSel)
                    }
                }

                @Suppress("UNCHECKED_CAST")
                val visits = parsed.survey["visits"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                val isV2 = parsed.schemaVersion >= ExchangeCodec.SCHEMA_VERSION_V2
                for (v in visits) {
                    val origV = v["visit_id"] as String
                    val origRm = v["room_id"] as String
                    val origPt = v["point_id"] as String
                    val newRm = roomIdMap[origRm] ?: error("broken_room_ref:$origRm")
                    val newPt = pointIdMap[origPt] ?: error("broken_point_ref:$origPt")
                    val newV = "${importPrefix}_$origV"
                    visitIdMap[origV] = newV
                    val geomRev = (v["geometry_rev"] as? Double)?.toInt()?.coerceAtLeast(1) ?: 1
                    val sessionId = "${importPrefix}_sess_$origV"
                    val startNs = (v["start_ns"] as String).toLong()
                    val endNs = (v["end_ns"] as String).toLong()
                    val orientation = (v["orientation"] as? String) ?: "unknown"
                    val condJson = (v["conditions_json"] as? String) ?: "{}"
                    val passDir = (v["pass_direction"] as? String) ?: "imported"

                    store.insertSessionInTx(
                        db,
                        SessionRecord(
                            sessionId = sessionId, roomId = newRm, geometryRev = geomRev,
                            profileId = impProfile.profileId, buildVersion = "imported",
                            settingsRev = (v["settings_rev"] as? Double)?.toInt() ?: 1,
                            algorithmRev = (parsed.manifest["algorithm_version"] as? String) ?: "unknown",
                            mode = "magnetic_calibrated", startNs = startNs, endNs = endNs,
                            clockDomain = (v["clock_domain"] as? String) ?: "UNKNOWN",
                            orientation = orientation, conditionsJson = condJson,
                            passDirection = passDir, createdWallMs = now
                        )
                    )

                    val staged = stagedChunksByOrigVisit[origV]
                    if (parsed.rawCsvByEntry.containsKey("raw/$origV.csv")) rawFilesFound++
                    val declaredExpiry = (v["raw_expires_wall_ms"] as? String)?.toLongOrNull()
                    val cappedExpiry = if (staged != null) {
                        val defaultExp = now + VisitStore.RAW_RETENTION_MS
                        if (declaredExpiry != null && declaredExpiry < defaultExp) declaredExpiry else defaultExp
                    } else null

                    db.insertOrThrow("visits", null, ContentValues().apply {
                        put("visit_id", newV)
                        put("session_id", sessionId)
                        put("room_id", newRm)
                        put("geometry_rev", geomRev)
                        put("point_id", newPt)
                        put("attempt_num", 1)
                        put("role", (v["role"] as? String) ?: "point")
                        put("start_ns", startNs)
                        put("end_ns", endNs)
                        put("clock_domain", (v["clock_domain"] as? String) ?: "UNKNOWN")
                        put("decision", (v["decision"] as? String) ?: "accepted")
                        val reason = v["reason"] as? String
                        if (reason != null) put("reason", reason) else putNull("reason")
                        put("content_hash", staged?.first?.payloadSha256 ?: parsed.packageSha256)
                        put("retention_policy", if (staged != null) "raw_opt_in_24h" else "summary_only")
                        if (cappedExpiry != null) put("raw_expires_wall_ms", cappedExpiry) else putNull("raw_expires_wall_ms")
                        put("created_wall_ms", now)
                    })

                    val localSeq = store.nextSequenceLocked(db, "local_commit_seq")
                    val srcSeq = if (isV2) (v["source_seq"] as? String)?.toLongOrNull() else null
                    val mappedPass = (v["pass_id"] as? String)?.let { passIdMap[it] }
                    val mappedStop = (v["stop_id"] as? String)?.let { stopIdMap[it] }
                    val ctxKnown = isV2 && ((v["context_known"] as? Boolean) ?: false)
                    db.insertOrThrow("visit_context", null, ContentValues().apply {
                        put("visit_id", newV)
                        put("attempt_id", "imp_att_$newV")
                        if (mappedStop != null) put("stop_id", mappedStop) else putNull("stop_id")
                        if (mappedPass != null) put("pass_id", mappedPass) else putNull("pass_id")
                        put("lineage_id", lineageId)
                        if (srcSeq != null) put("source_seq", srcSeq) else putNull("source_seq")
                        put("local_commit_seq", localSeq)
                        put("orientation", orientation)
                        put("handset_marker", (v["handset_marker"] as? String) ?: "unknown")
                        val hMm = (v["height_mm"] as? Double)?.toInt()
                        if (hMm != null) put("height_mm", hMm) else putNull("height_mm")
                        put("height_convention", (v["height_convention"] as? String) ?: "unknown")
                        put("mounting", (v["mounting"] as? String) ?: "unknown")
                        put("surface_label", (v["surface_label"] as? String) ?: "unknown")
                        put("conditions_json", condJson)
                        put("policy_rev", (v["policy_rev"] as? String) ?: "imported-v${parsed.schemaVersion}")
                        put("settings_rev", (v["settings_rev"] as? Double)?.toInt() ?: 1)
                        put("context_known", if (ctxKnown) 1 else 0)
                        put("legacy_ambiguous", if (isV2) 0 else 1)
                    })

                    // Create destination stream row (with persisted .flch reference if retained!).
                    val stId = "st_${newV}_mag"
                    streamIdMap[origV] = stId
                    db.insertOrThrow("streams", null, ContentValues().apply {
                        put("stream_id", stId)
                        put("visit_id", newV)
                        put("stream_type", "magnetic_calibrated")
                        put("unit", "uT")
                        put("clock_domain", (v["clock_domain"] as? String) ?: "UNKNOWN")
                        put("byte_layout", "int64_ns,f32_xyz,i32_acc")
                        put("event_count", staged?.second ?: 0)
                        put("dropped_count", 0)
                        put("accuracy_summary_json", "{}")
                        if (staged != null) {
                            put("chunk_filename", staged.first.filename)
                            put("chunk_bytes", staged.first.totalFileBytes)
                            put("chunk_sha256", staged.first.payloadSha256)
                            put("raw_state", "available")
                            rawFilesRetained++
                        } else {
                            putNull("chunk_filename")
                            putNull("chunk_bytes")
                            putNull("chunk_sha256")
                            put("raw_state", "not_retained")
                        }
                    })
                    visitsImported++
                }

                // Link pass_stops.selected_visit_id now that visits exist.
                for ((newStId, origVisitId) in deferredStopSelections) {
                    val mappedV = visitIdMap[origVisitId] ?: error("broken_stop_selected_visit:$origVisitId")
                    db.update("pass_stops", ContentValues().apply { put("selected_visit_id", mappedV) }, "stop_id = ?", arrayOf(newStId))
                }

                @Suppress("UNCHECKED_CAST")
                val readings = parsed.survey["readings"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                readings.forEachIndexed { idx, r ->
                    val origV = r["visit_id"] as String
                    val newV = visitIdMap[origV] ?: error("broken_visit_ref:$origV")
                    val origRdId = r["reading_id"] as? String
                    val newRdId = "rd_${newV}_$idx"
                    if (origRdId != null) readingIdMap[origRdId] = newRdId
                    val stateStr = r["state"] as String
                    val originStr = (r["origin"] as? String) ?: "derived_summary"
                    val procRev = (r["processing_rev"] as? String) ?: "imported-1"
                    store.insertReading(
                        db,
                        ReadingRecord(
                            readingId = newRdId,
                            visitId = newV,
                            streamId = streamIdMap[origV],
                            quantity = r["quantity"] as String,
                            unit = r["unit"] as String,
                            value = r["value"] as? Double,
                            fieldState = FieldState.valueOf(stateStr.uppercase()),
                            origin = OriginKind.valueOf(originStr.uppercase()),
                            qualityFlags = (r["quality_flags"] as? Double)?.toInt() ?: 0,
                            spreadQ10 = r["spread_q10"] as? Double,
                            spreadQ90 = r["spread_q90"] as? Double,
                            mad = r["mad"] as? Double,
                            usableDurationNs = (r["usable_duration_ns"] as? String)?.toLongOrNull() ?: 0L,
                            sampleCount = (r["sample_count"] as? Double)?.toInt() ?: 0,
                            reason = r["reason"] as? String,
                            processingRev = procRev
                        )
                    )
                    readingsImported++
                }

                // Import channel decisions if present (keep imported data out of automatic local baselines!).
                @Suppress("UNCHECKED_CAST")
                val decisions = parsed.survey["channel_decisions"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (cd in decisions) {
                    val newRd = readingIdMap[cd["reading_id"] as? String] ?: continue
                    @Suppress("UNCHECKED_CAST")
                    val reasons = (cd["reasons"] as? List<Any?>)?.filterIsInstance<String>() ?: emptyList()
                    db.insertWithOnConflict(
                        "channel_decisions",
                        null,
                        ContentValues().apply {
                            put("reading_id", newRd)
                            put("policy_rev", (cd["policy_rev"] as? String) ?: "imported")
                            put("qualification", (cd["qualification"] as? String) ?: "diagnostic_only")
                            put("map_ok", if ((cd["map_ok"] as? Boolean) == true) 1 else 0)
                            put("baseline_ok", if ((cd["baseline_ok"] as? Boolean) == true) 1 else 0)
                            put("reference_ok", if ((cd["reference_ok"] as? Boolean) == true) 1 else 0)
                            put("fit_ok", if ((cd["fit_ok"] as? Boolean) == true) 1 else 0)
                            put("reasons_json", StrictJson.encode(reasons))
                            val cov = cd["coverage_frac"] as? Double
                            if (cov != null) put("coverage_frac", cov) else putNull("coverage_frac")
                            put("motion_status", (cd["motion_status"] as? String) ?: "stillness_unverified")
                            put("support_provenance", (cd["support_provenance"] as? String) ?: "imported")
                        },
                        android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
                    )
                }

                // Import coarse bins if present.
                @Suppress("UNCHECKED_CAST")
                val rawBins = parsed.survey["raw_bins"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (b in rawBins) {
                    val stId = streamIdMap[b["visit_id"] as? String] ?: continue
                    db.insertWithOnConflict(
                        "raw_bins",
                        null,
                        ContentValues().apply {
                            put("stream_id", stId)
                            put("bin_idx", (b["bin_idx"] as Double).toInt())
                            put("start_ns", (b["start_ns"] as String).toLong())
                            put("end_ns", (b["end_ns"] as String).toLong())
                            put("sample_count", (b["sample_count"] as Double).toInt())
                            put("min_val", b["min_val"] as Double)
                            put("median_val", b["median_val"] as Double)
                            put("max_val", b["max_val"] as Double)
                        },
                        android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE
                    )
                }

                // Import package-internal comparisons if present.
                @Suppress("UNCHECKED_CAST")
                val comparisons = parsed.survey["comparisons"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (cmp in comparisons) {
                    val newCur = readingIdMap[cmp["current_reading_id"] as? String] ?: continue
                    @Suppress("UNCHECKED_CAST")
                    val baseIds = ((cmp["baseline_reading_ids"] as? List<Any?>)?.filterIsInstance<String>() ?: emptyList()).mapNotNull { readingIdMap[it] }
                    @Suppress("UNCHECKED_CAST")
                    val refIds = ((cmp["reference_reading_ids"] as? List<Any?>)?.filterIsInstance<String>() ?: emptyList()).mapNotNull { readingIdMap[it] }
                    val newCmpId = "${importPrefix}_${cmp["comparison_id"]}"
                    db.insertOrThrow("comparisons", null, ContentValues().apply {
                        put("comparison_id", newCmpId)
                        put("current_reading_id", newCur)
                        put("baseline_reading_ids_json", StrictJson.encode(baseIds))
                        put("reference_reading_ids_json", StrictJson.encode(refIds))
                        val rd = cmp["raw_delta"] as? Double
                        if (rd != null) put("raw_delta", rd) else putNull("raw_delta")
                        val rs = cmp["robust_scale"] as? Double
                        if (rs != null) put("robust_scale", rs) else putNull("robust_scale")
                        val ci = cmp["change_index"] as? Double
                        if (ci != null) put("change_index", ci) else putNull("change_index")
                        put("scale_rev", (cmp["scale_rev"] as? String) ?: "imported")
                        put("unit", (cmp["unit"] as? String) ?: "uT")
                        put("invalidated", 0)
                        put("created_wall_ms", now)
                    })
                }

                if (parsed.diary != null) {
                    val diaryIdMap = mutableMapOf<String, String>()
                    @Suppress("UNCHECKED_CAST")
                    val entries = parsed.diary["entries"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                    for (d in entries) {
                        val rating = (d["comfort_rating"] as? Double)?.toInt() ?: continue
                        val origD = d["diary_id"] as? String
                        val created = diaryStore.addEntry(
                            comfortRating = rating,
                            activity = (d["activity"] as? String) ?: "imported",
                            interruptions = (d["interruptions"] as? String) ?: "",
                            willingToRepeat = d["willing_to_repeat"] as? Boolean,
                            note = d["note"] as? String,
                            consentAcknowledged = true
                        )
                        if (origD != null) diaryIdMap[origD] = created.diaryId
                        diaryImported++
                    }
                    @Suppress("UNCHECKED_CAST")
                    val pairs = parsed.diary["pairs"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                    for (p in pairs) {
                        val a = diaryIdMap[p["first_diary_id"] as? String] ?: continue
                        val b = diaryIdMap[p["second_diary_id"] as? String] ?: continue
                        if (a != b) diaryStore.createPair(a, b)
                    }
                }

                db.insertWithOnConflict(
                    "import_lineage",
                    null,
                    ContentValues().apply {
                        put("lineage_id", lineageId)
                        put("package_sha256", parsed.packageSha256)
                        put("schema_version", parsed.schemaVersion)
                        put("source_scope", "imported_package")
                        put("remapped_ids_json", StrictJson.encode(linkedMapOf("visits" to visitIdMap, "rooms" to roomIdMap)))
                        put("consent_mode", if (options.retainRawOptIn) "raw_retained_opt_in" else "summary_only")
                        put("operating_rev", (parsed.manifest["algorithm_version"] as? String) ?: "unknown")
                        put("imported_wall_ms", now)
                    },
                    android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
                )

                db.insertWithOnConflict(
                    "imported_packages",
                    null,
                    ContentValues().apply {
                        put("package_sha256", parsed.packageSha256)
                        put("schema_version", parsed.schemaVersion)
                        put("entry_count", 1 + parsed.rawCsvByEntry.size)
                        put("imported_wall_ms", now)
                    },
                    android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
                )
                db.setTransactionSuccessful()
            } catch (t: Throwable) {
                // Clean up any staged raw chunks if the DB transaction rolled back.
                store.reconcileOnStartup()
                return@synchronized ImportResult.Rejected("atomic_import_failed:${t.message}")
            } finally {
                db.endTransaction()
            }
            ImportResult.Imported(
                packageSha256 = parsed.packageSha256,
                roomsImported = roomsImported,
                visitsImported = visitsImported,
                readingsImported = readingsImported,
                rawFilesImported = rawFilesFound,
                diaryImported = diaryImported,
                rawFilesRetained = rawFilesRetained,
                passesImported = passesImported,
                lineageId = lineageId
            )
        }

    /**
     * Destination-only replay (W07.7 / F10):
     * Loads verified raw bytes ONLY from the destination database + private RawChunkStore (never the source ZIP),
     * runs native analysis, compares against stored readings, and optionally persists a recalculated revision.
     */
    fun replayImportedVisit(
        visitId: String,
        analyzer: NativeAnalyzer,
        saveRecalculationRev: String? = null
    ): ReplayComparisonReport {
        val readings = store.listReadingsForVisit(visitId)
        val storedTotal = readings.firstOrNull { it.quantity == "magnetic_total_median" }
        val storedFit = readings.firstOrNull { it.quantity == "magnetic_50hz_fit" }
        val (status, loaded) = store.loadRawForReplay(visitId)
        if (status != RawChunkStatus.AVAILABLE || loaded == null) {
            return ReplayComparisonReport(
                visitId = visitId, ok = false, error = "raw_unavailable:${status.name.lowercase()}",
                storedTotalUt = storedTotal?.value, replayedTotalUt = null, totalDiffUt = null,
                storedFit50Ut = storedFit?.value, replayedFit50Ut = null, fitDiffUt = null,
                storedEventCount = storedTotal?.sampleCount ?: 0, replayedEventCount = 0, replayedGate = null
            )
        }
        val direct = ByteBuffer.allocateDirect(loaded.payload.size).order(ByteOrder.nativeOrder()).apply {
            put(loaded.payload)
            flip()
        }
        val replayed = analyzer.analyseBufferV2(direct, loaded.meta.recordCount, reuse = true)
        if (replayed.failure != FailureCategory.NONE) {
            return ReplayComparisonReport(
                visitId = visitId, ok = false, error = "replay_analysis_failed:${replayed.failure.name.lowercase()}",
                storedTotalUt = storedTotal?.value, replayedTotalUt = null, totalDiffUt = null,
                storedFit50Ut = storedFit?.value, replayedFit50Ut = null, fitDiffUt = null,
                storedEventCount = storedTotal?.sampleCount ?: 0, replayedEventCount = loaded.meta.recordCount,
                replayedGate = replayed.gate.wireName, replayedAnalysis = replayed
            )
        }

        if (saveRecalculationRev != null) {
            val streamId = store.listStreamsForVisit(visitId).firstOrNull()?.streamId
            replayed.totalMedianUt?.let { tot ->
                store.addRecalculatedReading(
                    ReadingRecord(
                        readingId = "rd_${visitId}_recalc_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                        visitId = visitId,
                        streamId = streamId,
                        quantity = "magnetic_total_median",
                        unit = "uT",
                        value = tot,
                        fieldState = FieldState.DERIVED,
                        origin = OriginKind.DERIVED_SUMMARY,
                        qualityFlags = replayed.qualityFlags,
                        spreadQ10 = replayed.totalQ10Ut,
                        spreadQ90 = replayed.totalQ90Ut,
                        mad = replayed.totalMadUt,
                        usableDurationNs = replayed.spanNs,
                        sampleCount = replayed.eventCount,
                        reason = null,
                        processingRev = saveRecalculationRev
                    )
                )
            }
        }

        val totDiff = if (storedTotal?.value != null && replayed.totalMedianUt != null) {
            replayed.totalMedianUt - storedTotal.value
        } else null
        val fitDiff = if (storedFit?.value != null && replayed.fit50HzUt != null) {
            replayed.fit50HzUt - storedFit.value
        } else null
        return ReplayComparisonReport(
            visitId = visitId,
            ok = true,
            error = null,
            storedTotalUt = storedTotal?.value,
            replayedTotalUt = replayed.totalMedianUt,
            totalDiffUt = totDiff,
            storedFit50Ut = storedFit?.value,
            replayedFit50Ut = replayed.fit50HzUt,
            fitDiffUt = fitDiff,
            storedEventCount = storedTotal?.sampleCount ?: 0,
            replayedEventCount = replayed.eventCount,
            replayedGate = replayed.gate.wireName,
            replayedAnalysis = replayed
        )
    }
}
