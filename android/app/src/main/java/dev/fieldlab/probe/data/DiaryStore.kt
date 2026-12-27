package dev.fieldlab.probe.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

data class DiaryEntry(
    val diaryId: String,
    val roomAliasOptional: String?,
    val pointLabelOptional: String?,
    val comfortRating: Int, // 1..5, never defaulted
    val activity: String,
    val interruptions: String,
    val willingToRepeat: Boolean,
    val note: String?,
    val consentAcknowledged: Boolean,
    val createdWallMs: Long
)

/**
 * Isolated comfort self-report store (P07.03).
 * Never coupled to sensor tables or physical predictions; works with zero sensors present.
 */
class DiaryStore(
    private val dbHelper: FieldLabDatabase,
    private val clockWallMs: () -> Long = { System.currentTimeMillis() }
) {
    fun addEntry(
        comfortRating: Int,
        activity: String,
        interruptions: String,
        willingToRepeat: Boolean,
        note: String?,
        consentAcknowledged: Boolean,
        roomAliasOptional: String? = null,
        pointLabelOptional: String? = null,
        diaryId: String = "dy_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): DiaryEntry {
        require(consentAcknowledged) { "Explicit consent required before saving diary entry" }
        require(comfortRating in 1..5) { "Comfort rating must be 1..5 (skip creates no entry)" }
        val now = clockWallMs()
        dbHelper.writableDatabase.insertOrThrow("diary_entries", null, ContentValues().apply {
            put("diary_id", diaryId)
            if (roomAliasOptional != null) put("room_alias_optional", roomAliasOptional) else putNull("room_alias_optional")
            if (pointLabelOptional != null) put("point_label_optional", pointLabelOptional) else putNull("point_label_optional")
            put("comfort_rating", comfortRating)
            put("activity", activity)
            put("interruptions", interruptions)
            put("willing_to_repeat", if (willingToRepeat) 1 else 0)
            if (note != null) put("note", note) else putNull("note")
            put("consent_acknowledged", 1)
            put("created_wall_ms", now)
        })
        return DiaryEntry(diaryId, roomAliasOptional, pointLabelOptional, comfortRating, activity, interruptions, willingToRepeat, note, true, now)
    }

    fun listEntries(): List<DiaryEntry> {
        val out = mutableListOf<DiaryEntry>()
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT diary_id, room_alias_optional, point_label_optional, comfort_rating,
                   activity, interruptions, willing_to_repeat, note, consent_acknowledged, created_wall_ms
            FROM diary_entries ORDER BY created_wall_ms DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    DiaryEntry(
                        c.getString(0),
                        if (c.isNull(1)) null else c.getString(1),
                        if (c.isNull(2)) null else c.getString(2),
                        c.getInt(3), c.getString(4), c.getString(5),
                        c.getInt(6) == 1,
                        if (c.isNull(7)) null else c.getString(7),
                        c.getInt(8) == 1, c.getLong(9)
                    )
                )
            }
        }
        return out
    }

    fun deleteEntry(diaryId: String): Boolean =
        dbHelper.writableDatabase.delete("diary_entries", "diary_id = ?", arrayOf(diaryId)) > 0

    fun eraseAll(): Int =
        dbHelper.writableDatabase.delete("diary_entries", null, null)

    internal fun eraseAllInTransaction(db: SQLiteDatabase): Int =
        db.delete("diary_entries", null, null)
}
