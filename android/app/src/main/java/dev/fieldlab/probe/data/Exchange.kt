package dev.fieldlab.probe.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class ExportSelection(
    val visitIds: Set<String>,
    val includeRawCsv: Boolean = false,
    val includeDiary: Boolean = false,
    val deIdentify: Boolean = true,
    val appVersion: String = "0.2-dev",
    val algorithmVersion: String = "fieldlab-core-2"
)

data class ExportResult(
    val bytesWritten: Long,
    val packageSha256: String,
    val entryNames: List<String>,
    val omittedDependenciesNote: String?
)

sealed interface ImportResult {
    data class Imported(
        val packageSha256: String,
        val roomsImported: Int,
        val visitsImported: Int,
        val readingsImported: Int,
        val rawFilesImported: Int,
        val diaryImported: Int
    ) : ImportResult

    data class Duplicate(val packageSha256: String) : ImportResult
    data class Rejected(val reason: String) : ImportResult
}

/**
 * Pure package validator + encoder/decoder for Exchange Package v1 (P03.08-P03.11).
 *
 * Limits (streamed):
 * - max 512 entries per archive
 * - max 64 MiB expanded per package
 * - max 8 MiB per entry
 * Rejects path traversal, absolute/parent/duplicate/unexpected entries, nested archives,
 * unknown schema/units, nonfinite numbers, broken links, invalid times, and length/SHA-256 mismatch.
 */
object ExchangeCodec {
    const val SCHEMA_VERSION = 1
    const val MAX_ENTRIES = 512
    const val MAX_PACKAGE_BYTES = 64L * 1024L * 1024L
    const val MAX_ENTRY_BYTES = 8L * 1024L * 1024L
    val ALLOWED_UNITS = setOf("uT", "uT_rms", "dBm", "dB", "Mbps", "MHz", "lx", "m_s2", "px", "luma", "dBFS", "unitless")
    val ALLOWED_STATES = setOf("observed", "derived", "estimated", "unavailable", "rejected")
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
        allEntries["manifest.json"] = manifestBytes
        for ((name, bytes) in payloads) {
            require(isSafeEntryName(name)) { "Disallowed export entry: $name" }
            require(bytes.size.toLong() <= MAX_ENTRY_BYTES) { "Entry exceeds 8 MiB limit: $name" }
            allEntries[name] = bytes
        }
        require(allEntries.size <= MAX_ENTRIES) { "Too many entries: ${allEntries.size}" }
        val totalBytes = allEntries.values.sumOf { it.size.toLong() }
        require(totalBytes <= MAX_PACKAGE_BYTES) { "Package exceeds 64 MiB limit" }

        val pkgHashStream = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in allEntries) {
                val entry = ZipEntry(name).apply { time = 0L } // deterministic zip timestamp
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
                pkgHashStream.write(name.toByteArray(StandardCharsets.UTF_8))
                pkgHashStream.write(bytes)
            }
        }
        return RawChunkStore.sha256Hex(pkgHashStream.toByteArray())
    }

    data class ParsedPackage(
        val packageSha256: String,
        val manifest: LinkedHashMap<String, Any?>,
        val survey: LinkedHashMap<String, Any?>,
        val diary: LinkedHashMap<String, Any?>?,
        val rawCsvByEntry: Map<String, ByteArray>
    )

    fun readAndValidateZip(input: InputStream): Pair<ParsedPackage?, String?> {
        val entries = LinkedHashMap<String, ByteArray>()
        val hashStream = ByteArrayOutputStream()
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
                    hashStream.write(name.toByteArray(StandardCharsets.UTF_8))
                    hashStream.write(data)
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

        val schemaNum = (manifest["schema"] as? Double)?.toInt() ?: return null to "missing_schema"
        if (schemaNum != SCHEMA_VERSION) return null to "unsupported_schema:$schemaNum"

        // Verify every payload declared in manifest matches exact byte length and SHA-256.
        @Suppress("UNCHECKED_CAST")
        val payloadList = manifest["payloads"] as? List<LinkedHashMap<String, Any?>> ?: return null to "missing_payload_index"
        val declaredNames = mutableSetOf<String>()
        for (p in payloadList) {
            val name = p["name"] as? String ?: return null to "payload_missing_name"
            if (!isSafeEntryName(name) || name == "manifest.json") return null to "bad_declared_payload:$name"
            val declaredLen = (p["bytes"] as? Double)?.toLong() ?: return null to "payload_missing_bytes:$name"
            val declaredSha = p["sha256"] as? String ?: return null to "payload_missing_sha:$name"
            val actual = entries[name] ?: return null to "declared_payload_missing:$name"
            if (actual.size.toLong() != declaredLen) return null to "payload_length_mismatch:$name"
            if (RawChunkStore.sha256Hex(actual) != declaredSha) return null to "payload_sha_mismatch:$name"
            declaredNames.add(name)
        }
        val undeclared = entries.keys.filter { it != "manifest.json" && it !in declaredNames }
        if (undeclared.isNotEmpty()) return null to "undeclared_entries:${undeclared.joinToString(",")}"

        val survey = try { StrictJson.parseObject(surveyBytes.toString(StandardCharsets.UTF_8)) }
        catch (t: Throwable) { return null to "invalid_survey_json:${t.message}" }

        // Validate visits, readings, units, states, string-encoded int64 ns, and link integrity.
        val visitIds = mutableSetOf<String>()
        @Suppress("UNCHECKED_CAST")
        val visits = survey["visits"] as? List<LinkedHashMap<String, Any?>> ?: return null to "missing_visits_array"
        for (v in visits) {
            val vid = v["visit_id"] as? String ?: return null to "visit_missing_id"
            if (!visitIds.add(vid)) return null to "duplicate_visit_id:$vid"
            val startStr = v["start_ns"] as? String ?: return null to "start_ns_must_be_string"
            val endStr = v["end_ns"] as? String ?: return null to "end_ns_must_be_string"
            val startNs = startStr.toLongOrNull() ?: return null to "invalid_start_ns"
            val endNs = endStr.toLongOrNull() ?: return null to "invalid_end_ns"
            if (startNs < 0 || endNs < startNs) return null to "invalid_time_range"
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
            val valObj = r["value"]
            if (state == "unavailable" || state == "rejected") {
                if (valObj != null) return null to "unavailable_reading_has_value"
                if ((r["reason"] as? String).isNullOrBlank()) return null to "unavailable_reading_missing_reason"
            } else if (valObj != null && valObj !is Double) {
                return null to "non_numeric_reading_value"
            }
        }

        val rawMap = LinkedHashMap<String, ByteArray>()
        for ((name, data) in entries) {
            if (RAW_ENTRY_REGEX.matches(name)) {
                try { parseAndValidateRawCsv(data) }
                catch (t: Throwable) { return null to "invalid_raw_csv:$name:${t.message}" }
                rawMap[name] = data
            }
        }

        val diary = entries["diary.json"]?.let {
            try { StrictJson.parseObject(it.toString(StandardCharsets.UTF_8)) }
            catch (t: Throwable) { return null to "invalid_diary_json:${t.message}" }
        }

        val pkgHash = RawChunkStore.sha256Hex(hashStream.toByteArray())
        return ParsedPackage(pkgHash, manifest, survey, diary, rawMap) to null
    }
}

/**
 * Coordinates de-identified Export and atomic all-or-none Import against VisitStore/DiaryStore.
 */
class ExchangeService(
    private val store: VisitStore,
    private val diaryStore: DiaryStore,
    private val dbHelper: FieldLabDatabase
) {
    fun exportToStream(selection: ExportSelection, output: OutputStream): ExportResult {
        val selectedVisits = store.listVisits().filter { it.visitId in selection.visitIds }
        val visitRemap = LinkedHashMap<String, String>()
        val pointRemap = LinkedHashMap<String, String>()
        val roomRemap = LinkedHashMap<String, String>()

        selectedVisits.forEachIndexed { idx, v ->
            visitRemap[v.visitId] = "v${idx + 1}"
            roomRemap.putIfAbsent(v.roomId, "r${roomRemap.size + 1}")
            pointRemap.putIfAbsent(v.pointId, "p${pointRemap.size + 1}")
        }

        val roomsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val pointsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val allRooms = store.listRooms().associateBy { it.roomId }
        for ((origRoomId, expRoomId) in roomRemap) {
            val room = allRooms[origRoomId] ?: continue
            roomsJson.add(linkedMapOf(
                "room_id" to expRoomId,
                "alias" to if (selection.deIdentify) expRoomId else room.alias,
                "is_grid" to room.isGrid,
                "height_convention" to room.heightConvention,
                "geometry_rev" to room.currentGeometryRev
            ))
            for (pt in store.listPoints(origRoomId, room.currentGeometryRev)) {
                val expPt = pointRemap[pt.pointId] ?: continue
                pointsJson.add(linkedMapOf(
                    "point_id" to expPt,
                    "room_id" to expRoomId,
                    "label" to if (selection.deIdentify) expPt else pt.label,
                    "x" to pt.x,
                    "y" to pt.y,
                    "zone" to pt.zone,
                    "accessible" to pt.accessible,
                    "role" to pt.role
                ))
            }
        }

        val visitsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val readingsJson = mutableListOf<LinkedHashMap<String, Any?>>()
        val payloads = LinkedHashMap<String, ByteArray>()
        val payloadManifest = mutableListOf<LinkedHashMap<String, Any?>>()

        var omittedRaw = false
        for (v in selectedVisits) {
            val evId = visitRemap[v.visitId]!!
            visitsJson.add(linkedMapOf(
                "visit_id" to evId,
                "room_id" to roomRemap[v.roomId]!!,
                "point_id" to pointRemap[v.pointId]!!,
                "role" to v.role,
                "decision" to v.decision,
                "reason" to v.reason,
                "clock_domain" to v.clockDomain,
                "start_ns" to v.startNs.toString(),
                "end_ns" to v.endNs.toString(),
                "raw_included" to false
            ))
            val readings = store.listReadingsForVisit(v.visitId)
            for (r in readings) {
                readingsJson.add(linkedMapOf(
                    "visit_id" to evId,
                    "quantity" to r.quantity,
                    "unit" to r.unit,
                    "state" to r.fieldState.name.lowercase(),
                    "origin" to r.origin.name.lowercase(),
                    "value" to r.value,
                    "reason" to r.reason,
                    "quality_flags" to r.qualityFlags,
                    "spread_q10" to r.spreadQ10,
                    "spread_q90" to r.spreadQ90,
                    "mad" to r.mad,
                    "sample_count" to r.sampleCount,
                    "usable_duration_ns" to r.usableDurationNs.toString(),
                    "processing_rev" to r.processingRev,
                    "support_points" to emptyList<String>(),
                    "interval" to null
                ))
            }
            if (selection.includeRawCsv) {
                val (status, loaded) = store.loadRawForReplay(v.visitId)
                if (status == RawChunkStatus.AVAILABLE && loaded != null) {
                    val csvBytes = ExchangeCodec.formatRawCsv(loaded.payload, loaded.meta.recordCount)
                    val entryName = "raw/$evId.csv"
                    payloads[entryName] = csvBytes
                    visitsJson.last()["raw_included"] = true
                    payloadManifest.add(linkedMapOf(
                        "name" to entryName,
                        "bytes" to csvBytes.size.toLong(),
                        "rows" to loaded.meta.recordCount,
                        "sha256" to RawChunkStore.sha256Hex(csvBytes)
                    ))
                } else {
                    omittedRaw = true
                }
            } else {
                omittedRaw = true
            }
        }

        val surveyMap = linkedMapOf<String, Any?>(
            "schema" to ExchangeCodec.SCHEMA_VERSION,
            "de_identified" to selection.deIdentify,
            "raw_recomputation_available" to (!omittedRaw && selection.includeRawCsv),
            "omitted_note" to if (omittedRaw) "Summary only; raw sensor recomputation is unavailable without retained raw CSV." else null,
            "rooms" to roomsJson,
            "points" to pointsJson,
            "visits" to visitsJson,
            "readings" to readingsJson
        )
        val surveyBytes = StrictJson.encode(surveyMap).toByteArray(StandardCharsets.UTF_8)
        payloads["survey.json"] = surveyBytes
        payloadManifest.add(0, linkedMapOf(
            "name" to "survey.json",
            "bytes" to surveyBytes.size.toLong(),
            "rows" to visitsJson.size,
            "sha256" to RawChunkStore.sha256Hex(surveyBytes)
        ))

        if (selection.includeDiary) {
            val entries = diaryStore.listEntries().map { d ->
                linkedMapOf<String, Any?>(
                    "comfort_rating" to d.comfortRating,
                    "activity" to d.activity,
                    "interruptions" to d.interruptions,
                    "willing_to_repeat" to d.willingToRepeat,
                    "note" to if (selection.deIdentify) null else d.note
                )
            }
            val diaryBytes = StrictJson.encode(linkedMapOf("entries" to entries)).toByteArray(StandardCharsets.UTF_8)
            payloads["diary.json"] = diaryBytes
            payloadManifest.add(linkedMapOf(
                "name" to "diary.json",
                "bytes" to diaryBytes.size.toLong(),
                "rows" to entries.size,
                "sha256" to RawChunkStore.sha256Hex(diaryBytes)
            ))
        }

        val manifest = linkedMapOf<String, Any?>(
            "schema" to ExchangeCodec.SCHEMA_VERSION,
            "app_version" to selection.appVersion,
            "algorithm_version" to selection.algorithmVersion,
            "profile_group" to if (selection.deIdentify) "deidentified-local" else "local-device",
            "de_identified" to selection.deIdentify,
            "includes_raw" to (payloads.keys.any { it.startsWith("raw/") }),
            "includes_diary" to selection.includeDiary,
            "provider_sync_warning" to "Destination document provider may sync exported copies independently.",
            "units" to ExchangeCodec.ALLOWED_UNITS.sorted(),
            "clocks" to listOf("ELAPSED_REALTIME_NS"),
            "payloads" to payloadManifest
        )

        val pkgHash = ExchangeCodec.writeZipPackage(output, manifest, payloads)
        val total = payloads.values.sumOf { it.size.toLong() }
        return ExportResult(
            bytesWritten = total,
            packageSha256 = pkgHash,
            entryNames = listOf("manifest.json") + payloads.keys.toList(),
            omittedDependenciesNote = if (omittedRaw) "Raw CSV omitted; recomputation unavailable." else null
        )
    }

    fun importFromStream(input: InputStream): ImportResult {
        val (parsed, err) = ExchangeCodec.readAndValidateZip(input)
        if (parsed == null) return ImportResult.Rejected(err ?: "invalid_package")

        val db = dbHelper.writableDatabase
        // Duplicate package detection before mutation.
        db.rawQuery("SELECT 1 FROM imported_packages WHERE package_sha256 = ?", arrayOf(parsed.packageSha256)).use { c ->
            if (c.moveToFirst()) return ImportResult.Duplicate(parsed.packageSha256)
        }

        var roomsImported = 0
        var visitsImported = 0
        var readingsImported = 0
        var rawFilesImported = 0
        var diaryImported = 0

        val roomIdMap = mutableMapOf<String, String>()
        val pointIdMap = mutableMapOf<String, String>()
        val visitIdMap = mutableMapOf<String, String>()
        val importPrefix = "imp_${parsed.packageSha256.take(8)}"

        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            // Mark imported device identity as unverified (P03.03).
            store.ensureDeviceProfile("${importPrefix}_prof", "imported-unverified", 0, "Unknown", "{}", verified = false)

            @Suppress("UNCHECKED_CAST")
            val rooms = parsed.survey["rooms"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
            for (rm in rooms) {
                val orig = rm["room_id"] as String
                val newId = "${importPrefix}_$orig"
                roomIdMap[orig] = newId
                val alias = (rm["alias"] as? String) ?: orig
                val isGrid = (rm["is_grid"] as? Boolean) ?: false
                val hc = (rm["height_convention"] as? String) ?: "imported"
                store.createRoom(alias, isGrid, hc, roomId = newId)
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
                val x = (pt["x"] as? Double)?.toInt()
                val y = (pt["y"] as? Double)?.toInt()
                store.upsertPoint(
                    roomId = newRm,
                    geometryRev = 1,
                    label = (pt["label"] as? String) ?: origPt,
                    x = x,
                    y = y,
                    zone = (pt["zone"] as? Double)?.toInt() ?: 0,
                    accessible = (pt["accessible"] as? Boolean) ?: true,
                    role = (pt["role"] as? String) ?: "measured",
                    pointId = newPt
                )
            }

            @Suppress("UNCHECKED_CAST")
            val visits = parsed.survey["visits"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
            for (v in visits) {
                val origV = v["visit_id"] as String
                val origRm = v["room_id"] as String
                val origPt = v["point_id"] as String
                val newRm = roomIdMap[origRm] ?: error("broken_room_ref:$origRm")
                val newPt = pointIdMap[origPt] ?: error("broken_point_ref:$origPt")
                val newV = "${importPrefix}_$origV"
                visitIdMap[origV] = newV
                val sessionId = "${importPrefix}_sess_$origRm"
                val startNs = (v["start_ns"] as String).toLong()
                val endNs = (v["end_ns"] as String).toLong()
                store.ensureSession(
                    SessionRecord(
                        sessionId = sessionId, roomId = newRm, geometryRev = 1,
                        profileId = "${importPrefix}_prof", buildVersion = "imported",
                        settingsRev = 1, algorithmRev = (parsed.manifest["algorithm_version"] as? String) ?: "unknown",
                        mode = "magnetic_calibrated", startNs = startNs, endNs = endNs,
                        clockDomain = (v["clock_domain"] as? String) ?: "UNKNOWN",
                        orientation = "imported", conditionsJson = "{}", passDirection = "imported",
                        createdWallMs = now
                    )
                )
                db.insertOrThrow("visits", null, android.content.ContentValues().apply {
                    put("visit_id", newV)
                    put("session_id", sessionId)
                    put("room_id", newRm)
                    put("geometry_rev", 1)
                    put("point_id", newPt)
                    put("attempt_num", 1)
                    put("role", (v["role"] as? String) ?: "point")
                    put("start_ns", startNs)
                    put("end_ns", endNs)
                    put("clock_domain", (v["clock_domain"] as? String) ?: "UNKNOWN")
                    put("decision", (v["decision"] as? String) ?: "accepted")
                    put("reason", v["reason"] as? String)
                    put("content_hash", parsed.packageSha256)
                    put("retention_policy", "summary_only")
                    putNull("raw_expires_wall_ms")
                    put("created_wall_ms", now)
                })
                visitsImported++
                if (parsed.rawCsvByEntry.containsKey("raw/$origV.csv")) rawFilesImported++
            }

            @Suppress("UNCHECKED_CAST")
            val readings = parsed.survey["readings"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
            readings.forEachIndexed { idx, r ->
                val newV = visitIdMap[r["visit_id"] as String] ?: error("broken_visit_ref")
                val stateStr = r["state"] as String
                val originStr = (r["origin"] as? String) ?: "derived_summary"
                val procRev = (r["processing_rev"] as? String) ?: "imported-1"
                store.insertReading(
                    db,
                    ReadingRecord(
                        readingId = "rd_${newV}_$idx",
                        visitId = newV,
                        streamId = null,
                        quantity = r["quantity"] as String,
                        unit = r["unit"] as String,
                        value = r["value"] as? Double,
                        fieldState = dev.fieldlab.probe.capture.FieldState.valueOf(stateStr.uppercase()),
                        origin = dev.fieldlab.probe.capture.OriginKind.valueOf(originStr.uppercase()),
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

            if (parsed.diary != null) {
                @Suppress("UNCHECKED_CAST")
                val entries = parsed.diary["entries"] as? List<LinkedHashMap<String, Any?>> ?: emptyList()
                for (d in entries) {
                    val rating = (d["comfort_rating"] as? Double)?.toInt() ?: continue
                    diaryStore.addEntry(
                        comfortRating = rating,
                        activity = (d["activity"] as? String) ?: "imported",
                        interruptions = (d["interruptions"] as? String) ?: "",
                        willingToRepeat = (d["willing_to_repeat"] as? Boolean) ?: true,
                        note = d["note"] as? String,
                        consentAcknowledged = true
                    )
                    diaryImported++
                }
            }

            db.insertOrThrow("imported_packages", null, android.content.ContentValues().apply {
                put("package_sha256", parsed.packageSha256)
                put("schema_version", ExchangeCodec.SCHEMA_VERSION)
                put("entry_count", 1 + parsed.rawCsvByEntry.size)
                put("imported_wall_ms", now)
            })
            db.setTransactionSuccessful()
        } catch (t: Throwable) {
            return ImportResult.Rejected("atomic_import_failed:${t.message}")
        } finally {
            db.endTransaction()
        }
        return ImportResult.Imported(
            parsed.packageSha256, roomsImported, visitsImported, readingsImported, rawFilesImported, diaryImported
        )
    }
}
