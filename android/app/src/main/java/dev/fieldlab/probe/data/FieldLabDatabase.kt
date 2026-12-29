package dev.fieldlab.probe.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * App-private SQLite database with explicit versioned migrations, WAL, foreign keys,
 * and strict CHECK/UNIQUE/TRIGGER invariants implementing P03.01-P03.03 and W02 schema v3.
 *
 * - Schema v1 -> v2 adds coarse downsampled `raw_bins` and `schema_meta`.
 * - Schema v2 -> v3 adds durable `passes`, `pass_stops`, `visit_context`, `channel_decisions`,
 *   `stream_diagnostics`, `motion_windows`, `comparison_inputs`, `comparison_meta`,
 *   `derived_inputs`, `evidence_cards`, `import_lineage`, `operation_receipts`,
 *   `diary_meta`, `diary_pairs`, `channel_observations`, `device_profile_revs`,
 *   `local_sequences`, and strict INSERT/UPDATE integrity triggers without losing any legacy row.
 */
class FieldLabDatabase(
    context: Context,
    name: String = DEFAULT_DB_NAME,
    version: Int = CURRENT_VERSION,
    private val migrationFault: MigrationFault = MigrationFault.NONE
) : SQLiteOpenHelper(context, name, null, version) {

    enum class MigrationFault {
        NONE,
        AFTER_SCHEMA,
        DURING_BACKFILL,
        BEFORE_SUCCESS
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        createV1Schema(db)
        migrateV1ToV2(db)
        migrateV2ToV3(db, migrationFault)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion > newVersion) {
            throw IllegalStateException("Refusing destructive database downgrade from $oldVersion to $newVersion")
        }
        if (oldVersion < 2 && newVersion >= 2) {
            migrateV1ToV2(db)
        }
        if (oldVersion < 3 && newVersion >= 3) {
            migrateV2ToV3(db, migrationFault)
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("Refusing destructive database downgrade from $oldVersion to $newVersion")
    }

    fun verifyIntegrity(): Pair<Boolean, List<String>> {
        val issues = mutableListOf<String>()
        val db = readableDatabase
        db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
            while (c.moveToNext()) {
                issues.add("fk_violation:${c.getString(0)}:row=${c.getLong(1)}:parent=${c.getString(2)}")
            }
        }
        db.rawQuery("PRAGMA integrity_check", null).use { c ->
            while (c.moveToNext()) {
                val msg = c.getString(0)
                if (msg != "ok") issues.add("integrity:$msg")
            }
        }
        return issues.isEmpty() to issues
    }

    companion object {
        const val DEFAULT_DB_NAME = "fieldlab.db"
        const val CURRENT_VERSION = 3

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

        fun migrateV2ToV3(db: SQLiteDatabase, fault: MigrationFault = MigrationFault.NONE) {
            // 1. Device profile revisions (anonymous acquisition lineage, never hard-coding API 37).
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS device_profile_revs (
                    profile_id TEXT NOT NULL,
                    profile_rev INTEGER NOT NULL CHECK(profile_rev >= 1),
                    lineage_id TEXT NOT NULL,
                    api_level INTEGER NOT NULL,
                    build_family TEXT NOT NULL,
                    sensor_fingerprint TEXT NOT NULL,
                    config_json TEXT NOT NULL,
                    verified INTEGER NOT NULL CHECK(verified IN (0, 1)),
                    created_wall_ms INTEGER NOT NULL,
                    PRIMARY KEY (profile_id, profile_rev),
                    FOREIGN KEY (profile_id) REFERENCES device_profiles(profile_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )

            // 2. Durable passes and ordered stop occurrences (W02 / W04).
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS passes (
                    pass_id TEXT PRIMARY KEY,
                    room_id TEXT NOT NULL,
                    geometry_rev INTEGER NOT NULL,
                    route_kind TEXT NOT NULL CHECK(route_kind IN ('single', 'forward', 'reverse', 'quick_aba', 'landmarks', 'dense_5x5', 'dense_9x9', 'legacy')),
                    route_rev INTEGER NOT NULL DEFAULT 1 CHECK(route_rev >= 1),
                    direction TEXT NOT NULL,
                    reference_point_id TEXT,
                    epoch INTEGER NOT NULL DEFAULT 1,
                    status TEXT NOT NULL CHECK(status IN ('draft', 'active', 'suspended', 'partial', 'complete', 'cancelled')),
                    started_seq INTEGER NOT NULL DEFAULT 0,
                    ended_seq INTEGER,
                    revision INTEGER NOT NULL DEFAULT 1 CHECK(revision >= 1),
                    exploration_step INTEGER NOT NULL DEFAULT 0 CHECK(exploration_step >= 0),
                    created_wall_ms INTEGER NOT NULL,
                    FOREIGN KEY (room_id, geometry_rev) REFERENCES geometry_revisions(room_id, rev) ON DELETE CASCADE,
                    FOREIGN KEY (reference_point_id) REFERENCES points(point_id) ON DELETE SET NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS pass_stops (
                    stop_id TEXT PRIMARY KEY,
                    pass_id TEXT NOT NULL,
                    ordinal INTEGER NOT NULL CHECK(ordinal >= 1),
                    point_id TEXT NOT NULL,
                    role TEXT NOT NULL CHECK(role IN ('point', 'reference_start', 'reference_mid', 'reference_end', 'control', 'aba_a1', 'aba_b', 'aba_a2', 'landmark')),
                    state TEXT NOT NULL CHECK(state IN ('pending', 'completed', 'blocked', 'skipped', 'rejected_only')),
                    selected_visit_id TEXT,
                    reason TEXT,
                    UNIQUE (pass_id, ordinal),
                    FOREIGN KEY (pass_id) REFERENCES passes(pass_id) ON DELETE CASCADE,
                    FOREIGN KEY (point_id) REFERENCES points(point_id) ON DELETE CASCADE,
                    FOREIGN KEY (selected_visit_id) REFERENCES visits(visit_id) ON DELETE SET NULL
                )
                """.trimIndent()
            )

            // 3. Immutable per-visit context, ordering sequence, and legacy ambiguity tracking.
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS visit_context (
                    visit_id TEXT PRIMARY KEY,
                    attempt_id TEXT NOT NULL UNIQUE,
                    stop_id TEXT,
                    pass_id TEXT,
                    lineage_id TEXT NOT NULL,
                    source_seq INTEGER,
                    local_commit_seq INTEGER NOT NULL UNIQUE,
                    orientation TEXT NOT NULL,
                    handset_marker TEXT NOT NULL,
                    height_mm INTEGER,
                    height_convention TEXT NOT NULL,
                    mounting TEXT NOT NULL,
                    surface_label TEXT NOT NULL,
                    conditions_json TEXT NOT NULL,
                    policy_rev TEXT NOT NULL,
                    settings_rev INTEGER NOT NULL,
                    context_known INTEGER NOT NULL CHECK(context_known IN (0, 1)),
                    legacy_ambiguous INTEGER NOT NULL DEFAULT 0 CHECK(legacy_ambiguous IN (0, 1)),
                    FOREIGN KEY (visit_id) REFERENCES visits(visit_id) ON DELETE CASCADE,
                    FOREIGN KEY (stop_id) REFERENCES pass_stops(stop_id) ON DELETE SET NULL,
                    FOREIGN KEY (pass_id) REFERENCES passes(pass_id) ON DELETE SET NULL
                )
                """.trimIndent()
            )

            // 4. Per-channel eligibility decisions, stream diagnostics, and motion windows (W03).
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS channel_decisions (
                    reading_id TEXT NOT NULL,
                    policy_rev TEXT NOT NULL,
                    qualification TEXT NOT NULL CHECK(qualification IN ('qualified', 'diagnostic_only', 'rejected', 'unavailable')),
                    map_ok INTEGER NOT NULL CHECK(map_ok IN (0, 1)),
                    baseline_ok INTEGER NOT NULL CHECK(baseline_ok IN (0, 1)),
                    reference_ok INTEGER NOT NULL CHECK(reference_ok IN (0, 1)),
                    fit_ok INTEGER NOT NULL CHECK(fit_ok IN (0, 1)),
                    reasons_json TEXT NOT NULL,
                    coverage_frac REAL,
                    motion_status TEXT NOT NULL,
                    support_provenance TEXT NOT NULL,
                    PRIMARY KEY (reading_id, policy_rev),
                    FOREIGN KEY (reading_id) REFERENCES readings(reading_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS stream_diagnostics (
                    stream_id TEXT PRIMARY KEY,
                    source_type TEXT NOT NULL,
                    max_range REAL,
                    min_accuracy INTEGER NOT NULL,
                    max_accuracy INTEGER NOT NULL,
                    dropped_count INTEGER NOT NULL CHECK(dropped_count >= 0),
                    clipped_count INTEGER NOT NULL CHECK(clipped_count >= 0),
                    late_count INTEGER NOT NULL CHECK(late_count >= 0),
                    backward_receipt_count INTEGER NOT NULL CHECK(backward_receipt_count >= 0),
                    first_event_ns INTEGER,
                    last_event_ns INTEGER,
                    clock_domain TEXT NOT NULL,
                    min_receipt_latency_ns INTEGER,
                    max_receipt_latency_ns INTEGER,
                    imu_overflowed INTEGER NOT NULL CHECK(imu_overflowed IN (0, 1)),
                    dropped_imu_count INTEGER NOT NULL CHECK(dropped_imu_count >= 0),
                    optional_failures_json TEXT NOT NULL,
                    FOREIGN KEY (stream_id) REFERENCES streams(stream_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS motion_windows (
                    visit_id TEXT NOT NULL,
                    window_idx INTEGER NOT NULL CHECK(window_idx >= 0),
                    start_ns INTEGER NOT NULL,
                    end_ns INTEGER NOT NULL,
                    accel_count INTEGER NOT NULL CHECK(accel_count >= 0),
                    gyro_count INTEGER NOT NULL CHECK(gyro_count >= 0),
                    accel_norm_spread REAL,
                    gravity_shift_deg REAL,
                    gyro_rms REAL,
                    gyro_peak REAL,
                    accel_residual_rms REAL,
                    status TEXT NOT NULL,
                    reasons_json TEXT NOT NULL,
                    PRIMARY KEY (visit_id, window_idx),
                    FOREIGN KEY (visit_id) REFERENCES visits(visit_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )

            // 5. Structured comparison and derived dependency edges (W02 / W05 / W14).
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS comparison_inputs (
                    comparison_id TEXT NOT NULL,
                    source_reading_id TEXT NOT NULL,
                    source_kind TEXT NOT NULL CHECK(source_kind IN ('current', 'baseline', 'reference_start', 'reference_mid', 'reference_end', 'reference_other')),
                    ordinal INTEGER NOT NULL DEFAULT 0,
                    processing_rev TEXT NOT NULL,
                    PRIMARY KEY (comparison_id, source_reading_id, source_kind),
                    FOREIGN KEY (comparison_id) REFERENCES comparisons(comparison_id) ON DELETE CASCADE,
                    FOREIGN KEY (source_reading_id) REFERENCES readings(reading_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS comparison_meta (
                    comparison_id TEXT PRIMARY KEY,
                    source_scope TEXT NOT NULL,
                    cutoff_seq INTEGER,
                    baseline_selection TEXT NOT NULL,
                    reference_scope TEXT NOT NULL,
                    policy_rev TEXT NOT NULL,
                    baseline_median REAL,
                    mad REAL,
                    index_withheld_reason TEXT,
                    reference_status TEXT NOT NULL,
                    reference_start_val REAL,
                    reference_mid_val REAL,
                    reference_end_val REAL,
                    reference_return_delta REAL,
                    auto_drift_subtracted INTEGER NOT NULL DEFAULT 0 CHECK(auto_drift_subtracted = 0),
                    mismatch_reasons_json TEXT NOT NULL,
                    attribution_note TEXT NOT NULL,
                    FOREIGN KEY (comparison_id) REFERENCES comparisons(comparison_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS evidence_cards (
                    card_id TEXT PRIMARY KEY,
                    pass_id TEXT,
                    rule_id TEXT NOT NULL,
                    rule_version TEXT NOT NULL,
                    cutoff_seq INTEGER,
                    unit TEXT NOT NULL,
                    reliability TEXT NOT NULL,
                    explanation TEXT NOT NULL,
                    alternatives_json TEXT NOT NULL,
                    unresolved_json TEXT NOT NULL,
                    next_action TEXT NOT NULL,
                    spoken_text TEXT NOT NULL,
                    invalidated INTEGER NOT NULL DEFAULT 0 CHECK(invalidated IN (0, 1)),
                    created_wall_ms INTEGER NOT NULL,
                    FOREIGN KEY (pass_id) REFERENCES passes(pass_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS derived_inputs (
                    derived_id TEXT NOT NULL,
                    derived_kind TEXT NOT NULL CHECK(derived_kind IN ('estimate', 'evidence_card')),
                    source_id TEXT NOT NULL,
                    source_kind TEXT NOT NULL,
                    role TEXT NOT NULL,
                    ordinal INTEGER NOT NULL DEFAULT 0,
                    processing_rev TEXT NOT NULL,
                    PRIMARY KEY (derived_id, source_id, role)
                )
                """.trimIndent()
            )

            // 6. Import lineage, operation receipts, diary metadata & pairs, and optional channels.
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS import_lineage (
                    lineage_id TEXT PRIMARY KEY,
                    package_sha256 TEXT NOT NULL,
                    schema_version INTEGER NOT NULL,
                    source_scope TEXT NOT NULL,
                    remapped_ids_json TEXT NOT NULL,
                    consent_mode TEXT NOT NULL,
                    operating_rev TEXT NOT NULL,
                    imported_wall_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS operation_receipts (
                    operation_id TEXT PRIMARY KEY,
                    operation_kind TEXT NOT NULL,
                    content_digest TEXT NOT NULL,
                    committed_id TEXT NOT NULL,
                    pass_revision INTEGER,
                    created_wall_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS diary_meta (
                    diary_id TEXT PRIMARY KEY,
                    willing_answered INTEGER NOT NULL DEFAULT 1 CHECK(willing_answered IN (0, 1)),
                    consent_confirmed INTEGER NOT NULL DEFAULT 1 CHECK(consent_confirmed IN (0, 1)),
                    FOREIGN KEY (diary_id) REFERENCES diary_entries(diary_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS diary_pairs (
                    pair_id TEXT PRIMARY KEY,
                    first_diary_id TEXT NOT NULL,
                    second_diary_id TEXT NOT NULL,
                    paired_order INTEGER NOT NULL DEFAULT 0,
                    created_wall_ms INTEGER NOT NULL,
                    CHECK(first_diary_id != second_diary_id),
                    FOREIGN KEY (first_diary_id) REFERENCES diary_entries(diary_id) ON DELETE CASCADE,
                    FOREIGN KEY (second_diary_id) REFERENCES diary_entries(diary_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS channel_observations (
                    observation_id TEXT PRIMARY KEY,
                    visit_id TEXT,
                    pass_id TEXT,
                    channel_kind TEXT NOT NULL CHECK(channel_kind IN ('wifi_leg', 'lux', 'vibration', 'optical_trial', 'audio_summary')),
                    label TEXT NOT NULL,
                    unit TEXT NOT NULL,
                    clock_domain TEXT NOT NULL,
                    event_ns INTEGER,
                    receipt_ns INTEGER,
                    value_primary REAL,
                    value_secondary REAL,
                    eligible INTEGER NOT NULL CHECK(eligible IN (0, 1)),
                    reason TEXT,
                    metadata_json TEXT NOT NULL,
                    created_wall_ms INTEGER NOT NULL,
                    FOREIGN KEY (visit_id) REFERENCES visits(visit_id) ON DELETE CASCADE,
                    FOREIGN KEY (pass_id) REFERENCES passes(pass_id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS local_sequences (
                    seq_key TEXT PRIMARY KEY,
                    next_val INTEGER NOT NULL CHECK(next_val >= 1)
                )
                """.trimIndent()
            )

            // 7. Strict INSERT/UPDATE integrity triggers.
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_visits_point_room_match_upd
                BEFORE UPDATE ON visits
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
                CREATE TRIGGER IF NOT EXISTS trg_visits_session_room_match_ins
                BEFORE INSERT ON visits
                BEGIN
                    SELECT CASE
                        WHEN NOT EXISTS (
                            SELECT 1 FROM sessions s
                            WHERE s.session_id = NEW.session_id
                              AND s.room_id = NEW.room_id
                              AND s.geometry_rev = NEW.geometry_rev
                        )
                        THEN RAISE(ABORT, 'visit_session_room_geometry_mismatch')
                    END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_visits_session_room_match_upd
                BEFORE UPDATE ON visits
                BEGIN
                    SELECT CASE
                        WHEN NOT EXISTS (
                            SELECT 1 FROM sessions s
                            WHERE s.session_id = NEW.session_id
                              AND s.room_id = NEW.room_id
                              AND s.geometry_rev = NEW.geometry_rev
                        )
                        THEN RAISE(ABORT, 'visit_session_room_geometry_mismatch')
                    END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_readings_stream_visit_match_ins
                BEFORE INSERT ON readings
                BEGIN
                    SELECT CASE
                        WHEN NEW.stream_id IS NOT NULL AND NOT EXISTS (
                            SELECT 1 FROM streams s
                            WHERE s.stream_id = NEW.stream_id
                              AND s.visit_id = NEW.visit_id
                        )
                        THEN RAISE(ABORT, 'reading_stream_visit_mismatch')
                        WHEN NEW.field_state = 'estimated' AND NEW.origin != 'spatial_estimate'
                        THEN RAISE(ABORT, 'estimated_state_requires_spatial_origin')
                        WHEN NEW.field_state IN ('observed', 'derived') AND NEW.value IS NULL
                        THEN RAISE(ABORT, 'observed_or_derived_requires_value')
                        WHEN NEW.field_state = 'observed' AND NEW.origin IN ('spatial_estimate', 'user_report', 'synthetic_fixture')
                        THEN RAISE(ABORT, 'non_measured_origin_cannot_be_observed')
                    END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_readings_stream_visit_match_upd
                BEFORE UPDATE ON readings
                BEGIN
                    SELECT CASE
                        WHEN NEW.stream_id IS NOT NULL AND NOT EXISTS (
                            SELECT 1 FROM streams s
                            WHERE s.stream_id = NEW.stream_id
                              AND s.visit_id = NEW.visit_id
                        )
                        THEN RAISE(ABORT, 'reading_stream_visit_mismatch')
                        WHEN NEW.field_state = 'estimated' AND NEW.origin != 'spatial_estimate'
                        THEN RAISE(ABORT, 'estimated_state_requires_spatial_origin')
                        WHEN NEW.field_state IN ('observed', 'derived') AND NEW.value IS NULL
                        THEN RAISE(ABORT, 'observed_or_derived_requires_value')
                        WHEN NEW.field_state = 'observed' AND NEW.origin IN ('spatial_estimate', 'user_report', 'synthetic_fixture')
                        THEN RAISE(ABORT, 'non_measured_origin_cannot_be_observed')
                    END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_pass_stops_integrity_ins
                BEFORE INSERT ON pass_stops
                BEGIN
                    SELECT CASE
                        WHEN NOT EXISTS (
                            SELECT 1 FROM passes pa
                            JOIN points pt ON pt.point_id = NEW.point_id
                            WHERE pa.pass_id = NEW.pass_id
                              AND pt.room_id = pa.room_id
                              AND pt.geometry_rev = pa.geometry_rev
                        )
                        THEN RAISE(ABORT, 'pass_stop_point_geometry_mismatch')
                        WHEN NEW.selected_visit_id IS NOT NULL AND NOT EXISTS (
                            SELECT 1 FROM visits v
                            WHERE v.visit_id = NEW.selected_visit_id
                              AND v.point_id = NEW.point_id
                        )
                        THEN RAISE(ABORT, 'pass_stop_selected_visit_point_mismatch')
                    END;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_pass_stops_integrity_upd
                BEFORE UPDATE ON pass_stops
                BEGIN
                    SELECT CASE
                        WHEN NOT EXISTS (
                            SELECT 1 FROM passes pa
                            JOIN points pt ON pt.point_id = NEW.point_id
                            WHERE pa.pass_id = NEW.pass_id
                              AND pt.room_id = pa.room_id
                              AND pt.geometry_rev = pa.geometry_rev
                        )
                        THEN RAISE(ABORT, 'pass_stop_point_geometry_mismatch')
                        WHEN NEW.selected_visit_id IS NOT NULL AND NOT EXISTS (
                            SELECT 1 FROM visits v
                            WHERE v.visit_id = NEW.selected_visit_id
                              AND v.point_id = NEW.point_id
                        )
                        THEN RAISE(ABORT, 'pass_stop_selected_visit_point_mismatch')
                    END;
                END
                """.trimIndent()
            )

            // 8. Query indexes required by W02.
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_passes_room_status ON passes(room_id, status)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_pass_stops_pass_ord ON pass_stops(pass_id, ordinal)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_vc_pass_stop ON visit_context(pass_id, stop_id)")
            db.execSQL(
                """
                CREATE UNIQUE INDEX IF NOT EXISTS idx_vc_lineage_seq
                ON visit_context(lineage_id, source_seq)
                WHERE source_seq IS NOT NULL
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_streams_visit ON streams(visit_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_readings_visit_qty_rev ON readings(visit_id, quantity, processing_rev)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_comp_inputs_source ON comparison_inputs(source_reading_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_derived_inputs_source ON derived_inputs(source_id, derived_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_channel_obs_visit ON channel_observations(visit_id, channel_kind)")

            if (fault == MigrationFault.AFTER_SCHEMA) {
                throw IllegalStateException("Injected migration fault: AFTER_SCHEMA")
            }

            // 9. Non-destructive backfill of legacy v1/v2 records (never inventing missing pose/height/roles!).
            db.execSQL(
                """
                INSERT OR IGNORE INTO device_profile_revs(
                    profile_id, profile_rev, lineage_id, api_level, build_family,
                    sensor_fingerprint, config_json, verified, created_wall_ms
                )
                SELECT
                    profile_id, 1, 'legacy_' || profile_id, api_level, build_family,
                    'legacy_unhashed', sensors_json, verified, 0
                FROM device_profiles
                """.trimIndent()
            )

            if (fault == MigrationFault.DURING_BACKFILL) {
                throw IllegalStateException("Injected migration fault: DURING_BACKFILL")
            }

            // Backfill legacy visits as context_known=0, legacy_ambiguous=1, source_seq=NULL.
            db.execSQL(
                """
                INSERT OR IGNORE INTO visit_context(
                    visit_id, attempt_id, stop_id, pass_id, lineage_id, source_seq,
                    local_commit_seq, orientation, handset_marker, height_mm,
                    height_convention, mounting, surface_label, conditions_json,
                    policy_rev, settings_rev, context_known, legacy_ambiguous
                )
                SELECT
                    v.visit_id,
                    'legacy_' || v.visit_id,
                    NULL,
                    NULL,
                    'legacy_local',
                    NULL,
                    v.rowid,
                    COALESCE((SELECT s.orientation FROM sessions s WHERE s.session_id = v.session_id), 'unknown'),
                    'unknown',
                    NULL,
                    'unknown',
                    'unknown',
                    'unknown',
                    COALESCE((SELECT s.conditions_json FROM sessions s WHERE s.session_id = v.session_id), '{}'),
                    'legacy-v2',
                    COALESCE((SELECT s.settings_rev FROM sessions s WHERE s.session_id = v.session_id), 1),
                    0,
                    1
                FROM visits v
                """.trimIndent()
            )

            // Mark historical diary willingness/consent metadata as unconfirmed (W11).
            db.execSQL(
                """
                INSERT OR IGNORE INTO diary_meta(diary_id, willing_answered, consent_confirmed)
                SELECT diary_id, 0, 0 FROM diary_entries
                """.trimIndent()
            )

            // Seed monotonic local sequence generator above any backfilled local_commit_seq.
            db.execSQL(
                """
                INSERT OR REPLACE INTO local_sequences(seq_key, next_val)
                VALUES('local_commit_seq', COALESCE((SELECT MAX(local_commit_seq) FROM visit_context), 0) + 1)
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT OR REPLACE INTO local_sequences(seq_key, next_val)
                VALUES('local_source_seq', COALESCE((SELECT MAX(local_commit_seq) FROM visit_context), 0) + 1)
                """.trimIndent()
            )
            db.execSQL(
                "INSERT OR REPLACE INTO schema_meta(meta_key, meta_value) VALUES('schema_version_rev', '3')"
            )

            // Verify FK integrity before committing migration.
            db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
                if (c.moveToFirst()) {
                    throw IllegalStateException("Migration v2->v3 failed foreign_key_check on table ${c.getString(0)}")
                }
            }

            if (fault == MigrationFault.BEFORE_SUCCESS) {
                throw IllegalStateException("Injected migration fault: BEFORE_SUCCESS")
            }
        }
    }
}
