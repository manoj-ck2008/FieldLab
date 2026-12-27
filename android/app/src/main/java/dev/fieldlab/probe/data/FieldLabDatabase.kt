package dev.fieldlab.probe.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * App-private SQLite database with explicit versioned migrations, WAL, foreign keys,
 * and strict CHECK/UNIQUE/TRIGGER invariants implementing P03.01-P03.03.
 *
 * Schema v1 -> v2 adds coarse downsampled `raw_bins` and `schema_meta` without losing any row.
 */
class FieldLabDatabase(
    context: Context,
    name: String = DEFAULT_DB_NAME,
    version: Int = CURRENT_VERSION
) : SQLiteOpenHelper(context, name, null, version) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        createV1Schema(db)
        migrateV1ToV2(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2 && newVersion >= 2) {
            migrateV1ToV2(db)
        }
        if (oldVersion > newVersion) {
            throw IllegalStateException("Refusing destructive database downgrade from $oldVersion to $newVersion")
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("Refusing destructive database downgrade from $oldVersion to $newVersion")
    }

    companion object {
        const val DEFAULT_DB_NAME = "fieldlab.db"
        const val CURRENT_VERSION = 2

        fun createV1Schema(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE rooms (
                    room_id TEXT PRIMARY KEY,
                    alias TEXT NOT NULL,
                    is_grid INTEGER NOT NULL CHECK(is_grid IN (0, 1)),
                    height_convention TEXT NOT NULL,
                    current_geometry_rev INTEGER NOT NULL CHECK(current_geometry_rev >= 1),
                    created_wall_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE geometry_revisions (
                    room_id TEXT NOT NULL,
                    rev INTEGER NOT NULL CHECK(rev >= 1),
                    note TEXT NOT NULL,
                    created_wall_ms INTEGER NOT NULL,
                    PRIMARY KEY (room_id, rev),
                    FOREIGN KEY (room_id) REFERENCES rooms(room_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE points (
                    point_id TEXT PRIMARY KEY,
                    room_id TEXT NOT NULL,
                    geometry_rev INTEGER NOT NULL,
                    label TEXT NOT NULL,
                    x INTEGER,
                    y INTEGER,
                    zone INTEGER NOT NULL DEFAULT 0,
                    accessible INTEGER NOT NULL DEFAULT 1 CHECK(accessible IN (0, 1)),
                    role TEXT NOT NULL DEFAULT 'measured' CHECK(role IN ('measured', 'reference', 'landmark')),
                    inaccessible_reason TEXT,
                    UNIQUE (room_id, geometry_rev, label),
                    FOREIGN KEY (room_id, geometry_rev) REFERENCES geometry_revisions(room_id, rev) ON DELETE CASCADE,
                    CHECK((x IS NULL AND y IS NULL) OR (x IS NOT NULL AND y IS NOT NULL AND x >= 0 AND x <= 8 AND y >= 0 AND y <= 8))
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE UNIQUE INDEX idx_points_unique_coord
                ON points(room_id, geometry_rev, x, y)
                WHERE x IS NOT NULL AND y IS NOT NULL
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE device_profiles (
                    profile_id TEXT PRIMARY KEY,
                    build_family TEXT NOT NULL,
                    api_level INTEGER NOT NULL,
                    os_family TEXT NOT NULL,
                    sensors_json TEXT NOT NULL,
                    verified INTEGER NOT NULL CHECK(verified IN (0, 1))
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE sessions (
                    session_id TEXT PRIMARY KEY,
                    room_id TEXT NOT NULL,
                    geometry_rev INTEGER NOT NULL,
                    profile_id TEXT NOT NULL,
                    build_version TEXT NOT NULL,
                    settings_rev INTEGER NOT NULL,
                    algorithm_rev TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    start_ns INTEGER NOT NULL,
                    end_ns INTEGER NOT NULL,
                    clock_domain TEXT NOT NULL,
                    orientation TEXT NOT NULL,
                    conditions_json TEXT NOT NULL,
                    pass_direction TEXT NOT NULL DEFAULT 'single',
                    created_wall_ms INTEGER NOT NULL,
                    FOREIGN KEY (room_id, geometry_rev) REFERENCES geometry_revisions(room_id, rev) ON DELETE CASCADE,
                    FOREIGN KEY (profile_id) REFERENCES device_profiles(profile_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE visits (
                    visit_id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    room_id TEXT NOT NULL,
                    geometry_rev INTEGER NOT NULL,
                    point_id TEXT NOT NULL,
                    attempt_num INTEGER NOT NULL CHECK(attempt_num >= 1),
                    role TEXT NOT NULL CHECK(role IN ('point', 'reference_start', 'reference_mid', 'reference_end', 'control', 'inaccessible')),
                    start_ns INTEGER NOT NULL,
                    end_ns INTEGER NOT NULL,
                    clock_domain TEXT NOT NULL,
                    decision TEXT NOT NULL CHECK(decision IN ('accepted', 'rejected', 'unavailable', 'partial')),
                    reason TEXT,
                    content_hash TEXT NOT NULL,
                    retention_policy TEXT NOT NULL CHECK(retention_policy IN ('summary_only', 'raw_opt_in_24h')),
                    raw_expires_wall_ms INTEGER,
                    created_wall_ms INTEGER NOT NULL,
                    FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE,
                    FOREIGN KEY (room_id, geometry_rev) REFERENCES geometry_revisions(room_id, rev) ON DELETE CASCADE,
                    FOREIGN KEY (point_id) REFERENCES points(point_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            // Enforce no cross-room or mismatched-geometry point references.
            db.execSQL(
                """
                CREATE TRIGGER trg_visits_point_room_match
                BEFORE INSERT ON visits
                BEGIN
                    SELECT CASE
                        WHEN NOT EXISTS (
                            SELECT 1 FROM points p
                            WHERE p.point_id = NEW.point_id
                              AND p.room_id = NEW.room_id
                              AND p.geometry_rev = NEW.geometry_rev
                        )
                        THEN RAISE(ABORT, 'cross_room_or_geometry_mismatch')
                    END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE streams (
                    stream_id TEXT PRIMARY KEY,
                    visit_id TEXT NOT NULL,
                    stream_type TEXT NOT NULL,
                    unit TEXT NOT NULL,
                    clock_domain TEXT NOT NULL,
                    byte_layout TEXT NOT NULL,
                    event_count INTEGER NOT NULL CHECK(event_count >= 0),
                    dropped_count INTEGER NOT NULL CHECK(dropped_count >= 0),
                    accuracy_summary_json TEXT NOT NULL,
                    chunk_filename TEXT,
                    chunk_bytes INTEGER,
                    chunk_sha256 TEXT,
                    raw_state TEXT NOT NULL CHECK(raw_state IN ('not_retained', 'available', 'expired', 'missing', 'corrupt')),
                    FOREIGN KEY (visit_id) REFERENCES visits(visit_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE readings (
                    reading_id TEXT PRIMARY KEY,
                    visit_id TEXT NOT NULL,
                    stream_id TEXT,
                    quantity TEXT NOT NULL,
                    unit TEXT NOT NULL,
                    value REAL,
                    field_state TEXT NOT NULL CHECK(field_state IN ('observed', 'derived', 'estimated', 'unavailable', 'rejected')),
                    origin TEXT NOT NULL CHECK(origin IN ('direct_sensor', 'derived_summary', 'spatial_estimate', 'user_report', 'diagnostic_only', 'synthetic_fixture')),
                    quality_flags INTEGER NOT NULL DEFAULT 0,
                    spread_q10 REAL,
                    spread_q90 REAL,
                    mad REAL,
                    usable_duration_ns INTEGER NOT NULL DEFAULT 0,
                    sample_count INTEGER NOT NULL DEFAULT 0,
                    reason TEXT,
                    processing_rev TEXT NOT NULL,
                    UNIQUE (visit_id, quantity, processing_rev),
                    FOREIGN KEY (visit_id) REFERENCES visits(visit_id) ON DELETE CASCADE,
                    FOREIGN KEY (stream_id) REFERENCES streams(stream_id) ON DELETE SET NULL,
                    CHECK(field_state NOT IN ('unavailable', 'rejected') OR (value IS NULL AND reason IS NOT NULL AND length(trim(reason)) > 0))
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE comparisons (
                    comparison_id TEXT PRIMARY KEY,
                    current_reading_id TEXT NOT NULL,
                    baseline_reading_ids_json TEXT NOT NULL,
                    reference_reading_ids_json TEXT NOT NULL,
                    raw_delta REAL,
                    robust_scale REAL,
                    change_index REAL,
                    scale_rev TEXT NOT NULL,
                    unit TEXT NOT NULL,
                    invalidated INTEGER NOT NULL DEFAULT 0 CHECK(invalidated IN (0, 1)),
                    created_wall_ms INTEGER NOT NULL,
                    FOREIGN KEY (current_reading_id) REFERENCES readings(reading_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE estimates (
                    estimate_id TEXT PRIMARY KEY,
                    room_id TEXT NOT NULL,
                    geometry_rev INTEGER NOT NULL,
                    target_point_id TEXT NOT NULL,
                    quantity TEXT NOT NULL,
                    unit TEXT NOT NULL,
                    epoch INTEGER NOT NULL,
                    support_point_ids_json TEXT NOT NULL,
                    method TEXT NOT NULL,
                    params_json TEXT NOT NULL,
                    value REAL,
                    model_sd REAL,
                    interval_lo REAL,
                    interval_hi REAL,
                    abstention_reason TEXT,
                    invalidated INTEGER NOT NULL DEFAULT 0 CHECK(invalidated IN (0, 1)),
                    FOREIGN KEY (room_id, geometry_rev) REFERENCES geometry_revisions(room_id, rev) ON DELETE CASCADE,
                    FOREIGN KEY (target_point_id) REFERENCES points(point_id) ON DELETE CASCADE,
                    CHECK(value IS NULL OR (support_point_ids_json != '[]' AND length(trim(support_point_ids_json)) > 2))
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE experiment_labels (
                    trial_id TEXT PRIMARY KEY,
                    visit_id TEXT NOT NULL,
                    assigned_action TEXT NOT NULL,
                    actual_start_ns INTEGER NOT NULL,
                    actual_stop_ns INTEGER NOT NULL,
                    is_sham INTEGER NOT NULL CHECK(is_sham IN (0, 1)),
                    confounds TEXT,
                    exclusion_reason TEXT,
                    FOREIGN KEY (visit_id) REFERENCES visits(visit_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            // Comfort diary intentionally has NO FK to readings/predictions; independent deletion.
            db.execSQL(
                """
                CREATE TABLE diary_entries (
                    diary_id TEXT PRIMARY KEY,
                    room_alias_optional TEXT,
                    point_label_optional TEXT,
                    comfort_rating INTEGER NOT NULL CHECK(comfort_rating BETWEEN 1 AND 5),
                    activity TEXT NOT NULL,
                    interruptions TEXT NOT NULL,
                    willing_to_repeat INTEGER NOT NULL CHECK(willing_to_repeat IN (0, 1)),
                    note TEXT,
                    consent_acknowledged INTEGER NOT NULL CHECK(consent_acknowledged = 1),
                    created_wall_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE pending_file_deletes (
                    file_id TEXT PRIMARY KEY,
                    filename TEXT NOT NULL,
                    queued_wall_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE imported_packages (
                    package_sha256 TEXT PRIMARY KEY,
                    schema_version INTEGER NOT NULL,
                    entry_count INTEGER NOT NULL,
                    imported_wall_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_visits_session ON visits(session_id)")
            db.execSQL("CREATE INDEX idx_visits_point_time ON visits(point_id, created_wall_ms)")
            db.execSQL("CREATE INDEX idx_readings_visit_qty ON readings(visit_id, quantity)")
            db.execSQL("CREATE INDEX idx_estimates_room_qty ON estimates(room_id, geometry_rev, quantity)")
        }

        fun migrateV1ToV2(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS raw_bins (
                    stream_id TEXT NOT NULL,
                    bin_idx INTEGER NOT NULL,
                    start_ns INTEGER NOT NULL,
                    end_ns INTEGER NOT NULL,
                    sample_count INTEGER NOT NULL CHECK(sample_count > 0),
                    min_val REAL NOT NULL,
                    median_val REAL NOT NULL,
                    max_val REAL NOT NULL,
                    PRIMARY KEY (stream_id, bin_idx),
                    FOREIGN KEY (stream_id) REFERENCES streams(stream_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS schema_meta (
                    meta_key TEXT PRIMARY KEY,
                    meta_value TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT OR REPLACE INTO schema_meta(meta_key, meta_value) VALUES('bin_version', 'coarse-1s-v1')"
            )
        }
    }
}
