package dev.fieldlab.probe.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.fieldlab.probe.capture.CapabilityInfo
import java.util.UUID

/**
 * Anonymous local device profile identity (W02 / P03.01).
 * Reads actual Android SDK/model family and sensor fingerprint hash without ever storing
 * hardware serials or hard-coding API 37. Two same-model devices receive distinct lineages.
 */
data class DeviceProfileSpec(
    val profileId: String,
    val profileRev: Int,
    val lineageId: String,
    val buildFamily: String,
    val apiLevel: Int,
    val osFamily: String,
    val sensorFingerprint: String,
    val sensorsJson: String,
    val verified: Boolean
) {
    companion object {
        fun buildLocal(
            db: SQLiteDatabase,
            capabilities: List<CapabilityInfo>,
            apiLevel: Int,
            buildFamily: String,
            osFamily: String = "Android",
            verified: Boolean = false
        ): DeviceProfileSpec {
            val lineageId = db.rawQuery(
                "SELECT meta_value FROM schema_meta WHERE meta_key = 'local_device_lineage_id'",
                null
            ).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "lin_${UUID.randomUUID().toString().replace("-", "").take(16)}".also { generated ->
                db.insertWithOnConflict(
                    "schema_meta",
                    null,
                    ContentValues().apply {
                        put("meta_key", "local_device_lineage_id")
                        put("meta_value", generated)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }

            val sensorSummary = capabilities.sortedBy { it.id }.map { cap ->
                linkedMapOf<String, Any?>(
                    "id" to cap.id,
                    "status" to cap.status.name.lowercase(),
                    "vendor" to cap.vendor,
                    "name" to cap.name,
                    "version" to cap.version,
                    "min_delay_us" to cap.minDelayUs,
                    "max_range" to cap.maximumRange?.toDouble()
                )
            }
            val sensorsJson = StrictJson.encode(linkedMapOf("sensors" to sensorSummary))
            val fp = RawChunkStore.sha256Hex("$lineageId|$buildFamily|$apiLevel|$sensorsJson".toByteArray()).take(16)
            val profileId = "prof_${lineageId.takeLast(8)}_$fp"
            return DeviceProfileSpec(
                profileId = profileId,
                profileRev = 1,
                lineageId = lineageId,
                buildFamily = buildFamily,
                apiLevel = apiLevel,
                osFamily = osFamily,
                sensorFingerprint = fp,
                sensorsJson = sensorsJson,
                verified = verified
            )
        }
    }
}
