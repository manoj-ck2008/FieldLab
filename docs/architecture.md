# Architecture

FieldLab splits sensor collection, numerical math, durable storage, and UI state into strict boundaries so the Compose layer never touches SQLite, raw byte buffers, or sensor callbacks directly.

## Layers

1. **Scalar C++20 Core (`core/`)**
   - `core/fieldlab.hpp`: validates monotonic integer-nanosecond timestamps, computes robust slow totals (median, Q10/Q90, MAD), runs least-squares 50 Hz fits with explicit rate/duration/drop/jitter/alias gates, and caches QR solves safely by time-grid + frequency key.
   - `core/optics.hpp`: zero-allocation grayscale crop analysis using normalized cross-correlation, parabolic subpixel refinement, and IRLS affine residual removal. Verified bit-for-bit against `tests/optics_reference.py` (NumPy).
   - `core/map.hpp`: `ZoneMap` ordinary kriging over wall-partitioned cells with directional support checks, full support-ID tracking (`partition_support_ids[81]`), and stale/gradient/variance abstention. Tested on host only; excluded from production UI until real dense room holdouts pass.
   - Compiled with `-std=c++20 -ffp-contract=off` (no fast-math) and `-ffile-prefix-map` + `-Wl,--build-id=none` so both `arm64-v8a` and `x86_64` `libfieldlab.so` binaries build deterministically across clean directories.

2. **Capture & Lifecycle (`android/.../capture/`, `session/`)**
   - `CaptureCoordinator`: foreground-only state machine (`IDLE -> CHECKING -> SETTLING -> RECORDING -> FREEZING -> VALIDATING -> ANALYSING -> REVIEW -> SAVING`) with generation tokens, nullable progress throttling, backward-receipt diagnostics, defensive copies of requests and frozen buffers, and zero locks held across listener callbacks or lease teardown.
   - `OpticalSessionController` (`optics` flavor only): 10-state foreground Camera2 controller with `ImageReader(maxImages = 4)`, `FrameResultMatcher` for reversed image/metadata arrival and settings drift detection, mutual exclusion against magnetic capture, and immediate buffer purging on pause/cancel/completion.
   - `WifiSource` & `LuxTracker`: passive `ConnectivityManager` and ambient light observers with generation tokens and 1 s UI age refresh that never fabricates sensor events. Audio capture (`AudioSummaryEngine`) is off by default with zero microphone permission.

3. **Storage & Pass Model (`android/.../data/`, `survey/`)**
   - `FieldLabDatabase` (SQLite schema v3): non-destructive transactional upgrades (`v1 -> v2 -> v3`) with foreign keys, CHECK constraints, INSERT/UPDATE integrity triggers, `verifyIntegrity()`, and downgrade refusal.
   - `VisitStore`: single serialized writer committing reviewed visits, sessions, readings, `channel_decisions`, `motion_windows`, `stream_diagnostics`, `operation_receipts`, and atomic `.flch` raw chunks (24 h opt-in expiry with wall-clock rollback guard) in one transaction.
   - `PassReducer` & `PassStore`: durable routes (`Single`, `Forward 11`, `Reverse 11`, `Quick A-B-A`, `Landmarks`, `Dense 5x5`, `Dense 9x9`). Switching grid sizes creates a new geometry revision so incompatible coordinates never collide.

4. **Eligibility, Comparison & Evidence (`android/.../evidence/`)**
   - `EligibilityPolicy`: assigns per-channel `QUALIFIED`, `DIAGNOSTIC_ONLY`, `REJECTED`, or `UNAVAILABLE`. Keeps `validatedOnDevice = false` conservative until physical handset controls are collected.
   - `ComparisonEngine`: enforces full physical comparability (room, geometry, point, lineage, profile, pose, marker, height, mounting, surface, settings, processing rev) while ignoring pass direction so forward and reverse passes compare cleanly. Scopes reference checks (`AS_OF_CUTOFF` vs `RETROSPECTIVE_COMPLETE_PASS`), detects mid-pass reference excursions, and keeps `alertsEnabled = false`.
   - `EvidenceAssembler` & `NextPoint` (`evidence/Rules.kt`): builds deterministic evidence cards strictly from saved observations, comparisons, and explicit `diary_pairs` (never from raw diary counts), and separates coverage completion from stability validation.

5. **UI & Explicit Capture Intent (`android/.../ui/`, `FieldLabActivity.kt`)**
   - `FieldLabController`: single off-UI-thread `StateFlow` owner with monotonic `readSeq` discarding obsolete async queries.
   - `CaptureIntent` (`SinglePoint` vs `GuidedStop`): decouples what you are viewing on the Map from what you intend to capture next. Repeating a historical point locks `(roomId, geometryRev, pointId)` and cannot be hijacked by an unfinished guided pass; stale or deleted IDs are rejected without inventing a fallback point.
   - `FieldLabActivity`: guards executors and main-thread callbacks against `onDestroy()` during live theme/font configuration changes.
