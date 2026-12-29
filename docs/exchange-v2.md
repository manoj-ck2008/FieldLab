# Exchange v2 Format & Privacy Guarantees

FieldLab exports and imports self-contained ZIP packages (`Exchange v2`; reads legacy `v1` archives for compatibility) without any server or account.

## Selection & Preview Contract

- **Empty means empty:** Clearing your visit selection disables **Preview export selection** and **Export ZIP** in the UI, blocks picker launch in `FieldLabController`, and throws `IllegalArgumentException("empty_export_selection")` in `ExchangeService`.
- **Confirmed preview binding:** Previewing locks an immutable snapshot of `(visitIds, diaryIds, includeRawCsv, includeDiary, deIdentify, dataRevision, requestGeneration)`.
- **Stale protection:** Any checkbox change, option toggle, or database mutation increments the generation/revision and invalidates the preview. Delayed preview workers are discarded on arrival; returning from the document picker after a source mutation closes the stream without writing bytes.
- **Explicit diary consent:** Diary entries use a separate per-entry selection list. A `diary_pair` exports only when both endpoints are explicitly selected.

## De-Identification (Enabled by Default)

When `deIdentify = true`, `DeIdentifySanitizer` applies a strict allowlist before writing JSON:

- Room aliases, point labels, and local IDs are pseudonymized (`r1`, `p1`, `v1`, `ps1`, `d1`) while preserving numeric grid coordinates (`x`, `y`).
- Exact wall timestamps and boot origins are stripped (visit intervals are shifted relative to package-domain zero).
- Arbitrary free text in pose, handset marker, mounting, surface, height convention, and allowed operating-condition keys is replaced by per-package opaque group IDs (`pose_grp_1`, `marker_grp_1`, `surface_grp_1`, ...) so cross-visit equivalence inside the package stays intact without leaking user text.
- Unrecognized keys in `conditions_json`, custom stop/visit/reading reasons, and all diary free text (`activity`, `interruptions`, `note`) are stripped or allowlist-mapped.
- Comparisons whose underlying visits lack reconstructible context are withheld and noted in `manifest.json`.

## Streaming Codec Limits & Destination-Only Replay

- Incremental write/read bounds enforced across all entries including `manifest.json`: max `512` entries, max `8 MiB` per entry, max `64 MiB` total expanded payload, strict entry-name allowlist (rejects path traversal and nested archives).
- `manifest.json` records per-entry byte counts, row counts, SHA-256 digests, schema/algorithm/policy revisions, redactions, omissions, and a provider-sync warning.
- Raw CSV files (`raw/v1.csv`, ...) are bound 1-to-1 to declared visits.
- On import with **Retain imported raw CSVs privately (24 h opt-in)** enabled, CSVs are validated and persisted as atomic `.flch` chunks inside the destination `RawChunkStore` before the SQLite transaction commits. Any validation error rolls back atomically with zero orphan rows or files.
- `replayImportedVisit()` reads strictly from destination storage, allowing full native recomputation even after the source database and export ZIP are deleted.
