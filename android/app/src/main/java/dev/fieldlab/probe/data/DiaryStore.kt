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
    val createdWallMs: Long,
    val willingAnswered: Boolean = true,
    val consentConfirmed: Boolean = true
) {
    val willingToRepeatOrNull: Boolean?
        get() = if (willingAnswered) willingToRepeat else null
}

data class DiaryPairRecord(
    val pairId: String,
    val firstDiaryId: String,
    val secondDiaryId: String,
    val pairedOrder: Int,
    val createdWallMs: Long
)

/**
 * Isolated comfort self-report store (P07.03 / W11 / W14).
 * Never coupled to sensor tables or physical predictions; works with zero sensors present.
 * Distinguishes unanswered willingness from explicit yes/no and supports explicit user pairs
 * so C1 cards never fire on unrelated list counts.
 */
class DiaryStore(
    private val dbHelper: FieldLabDatabase,
    private val clockWallMs: () -> Long = { System.currentTimeMillis() }
) {
    fun addEntry(
        comfortRating: Int,
        activity: String,
        interruptions: String,
        willingToRepeat: Boolean?,
        note: String?,
        consentAcknowledged: Boolean,
        roomAliasOptional: String? = null,
        pointLabelOptional: String? = null,
        diaryId: String = "dy_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): DiaryEntry {
        require(consentAcknowledged) { "Explicit consent required before saving diary entry" }
        require(comfortRating in 1..5) { "Comfort rating must be 1..5 (skip creates no entry)" }
        val now = clockWallMs()
        val answered = willingToRepeat != null
        val storedWilling = willingToRepeat ?: false
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow("diary_entries", null, ContentValues().apply {
                put("diary_id", diaryId)
                if (roomAliasOptional != null) put("room_alias_optional", roomAliasOptional) else putNull("room_alias_optional")
                if (pointLabelOptional != null) put("point_label_optional", pointLabelOptional) else putNull("point_label_optional")
                put("comfort_rating", comfortRating)
                put("activity", activity)
                put("interruptions", interruptions)
                put("willing_to_repeat", if (storedWilling) 1 else 0)
                if (note != null) put("note", note) else putNull("note")
                put("consent_acknowledged", 1)
                put("created_wall_ms", now)
            })
            db.insertOrThrow("diary_meta", null, ContentValues().apply {
                put("diary_id", diaryId)
                put("willing_answered", if (answered) 1 else 0)
                put("consent_confirmed", 1)
            })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return DiaryEntry(
            diaryId = diaryId,
            roomAliasOptional = roomAliasOptional,
            pointLabelOptional = pointLabelOptional,
            comfortRating = comfortRating,
            activity = activity,
            interruptions = interruptions,
            willingToRepeat = storedWilling,
            note = note,
            consentAcknowledged = true,
            createdWallMs = now,
            willingAnswered = answered,
            consentConfirmed = true
        )
    }

    fun listEntries(): List<DiaryEntry> {
        val out = mutableListOf<DiaryEntry>()
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT d.diary_id, d.room_alias_optional, d.point_label_optional, d.comfort_rating,
                   d.activity, d.interruptions, d.willing_to_repeat, d.note, d.consent_acknowledged,
                   d.created_wall_ms, COALESCE(m.willing_answered, 0), COALESCE(m.consent_confirmed, 0)
            FROM diary_entries d
            LEFT JOIN diary_meta m ON m.diary_id = d.diary_id
            ORDER BY d.created_wall_ms DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    DiaryEntry(
                        diaryId = c.getString(0),
                        roomAliasOptional = if (c.isNull(1)) null else c.getString(1),
                        pointLabelOptional = if (c.isNull(2)) null else c.getString(2),
                        comfortRating = c.getInt(3),
                        activity = c.getString(4),
                        interruptions = c.getString(5),
                        willingToRepeat = c.getInt(6) == 1,
                        note = if (c.isNull(7)) null else c.getString(7),
                        consentAcknowledged = c.getInt(8) == 1,
                        createdWallMs = c.getLong(9),
                        willingAnswered = c.getInt(10) == 1,
                        consentConfirmed = c.getInt(11) == 1
                    )
                )
            }
        }
        return out
    }

    fun createPair(
        firstDiaryId: String,
        secondDiaryId: String,
        pairId: String = "dp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    ): DiaryPairRecord {
        require(firstDiaryId != secondDiaryId) { "Diary pair requires two distinct entries" }
        val now = clockWallMs()
        val db = dbHelper.writableDatabase
        val nextOrder = db.rawQuery("SELECT COALESCE(MAX(paired_order), 0) + 1 FROM diary_pairs", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 1
        }
        db.insertOrThrow("diary_pairs", null, ContentValues().apply {
            put("pair_id", pairId)
            put("first_diary_id", firstDiaryId)
            put("second_diary_id", secondDiaryId)
            put("paired_order", nextOrder)
            put("created_wall_ms", now)
        })
        return DiaryPairRecord(pairId, firstDiaryId, secondDiaryId, nextOrder, now)
    }

    fun listPairs(): List<DiaryPairRecord> {
        val out = mutableListOf<DiaryPairRecord>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT pair_id, first_diary_id, second_diary_id, paired_order, created_wall_ms FROM diary_pairs ORDER BY paired_order DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(DiaryPairRecord(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4)))
            }
        }
        return out
    }

    /** Returns paired entries whose ratings explicitly differ (for C1 rule in W14). */
    fun listChangedPairs(): List<Triple<DiaryPairRecord, DiaryEntry, DiaryEntry>> {
        val byId = listEntries().associateBy { it.diaryId }
        return listPairs().mapNotNull { p ->
            val a = byId[p.firstDiaryId]
            val b = byId[p.secondDiaryId]
            if (a != null && b != null && a.comfortRating != b.comfortRating) Triple(p, a, b) else null
        }
    }

    fun deletePair(pairId: String): Boolean =
        dbHelper.writableDatabase.delete("diary_pairs", "pair_id = ?", arrayOf(pairId)) > 0

    fun deleteEntry(diaryId: String): Boolean {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            // Invalidate any persisted evidence cards depending on this diary entry.
            db.execSQL(
                """
                UPDATE evidence_cards SET invalidated = 1
                WHERE card_id IN (
                    SELECT derived_id FROM derived_inputs
                    WHERE derived_kind = 'evidence_card' AND source_id = ?
                )
                """.trimIndent(),
                arrayOf(diaryId)
            )
            val deleted = db.delete("diary_entries", "diary_id = ?", arrayOf(diaryId)) > 0
            db.setTransactionSuccessful()
            return deleted
        } finally {
            db.endTransaction()
        }
    }

    fun eraseAll(): Int {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val count = eraseAllInTransaction(db)
            db.setTransactionSuccessful()
            return count
        } finally {
            db.endTransaction()
        }
    }

    internal fun eraseAllInTransaction(db: SQLiteDatabase): Int {
        db.execSQL(
            """
            UPDATE evidence_cards SET invalidated = 1
            WHERE card_id IN (
                SELECT derived_id FROM derived_inputs
                WHERE derived_kind = 'evidence_card' AND source_kind = 'diary'
            )
            """.trimIndent()
        )
        db.delete("diary_pairs", null, null)
        return db.delete("diary_entries", null, null)
    }
}
