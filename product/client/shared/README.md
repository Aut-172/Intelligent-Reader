# Reading progress interoperability

`reader.core.ReadingProgressContract` is a pure mapping for Windows/Android sync callers:

- `entityId(versionHash: String): String` accepts exactly 64 lowercase ASCII hex characters (a SHA-256 version hash). It returns the lowercase UUID string produced by Java `UUID.nameUUIDFromBytes("reader-progress-v1:$versionHash".encodeToByteArray())`. The prefix and hash are UTF-8 bytes; UUID v3 uses MD5 internally. The input is validated, not normalized or rehashed.
- `percent(ordinal: Int, total: Int): Int` uses zero-based `ordinal` and a positive block count `total`. It matches Windows' `((ordinal + 1L) * 100 / total).toInt()` integer truncation, including 0% for early blocks in a document with over 100 blocks.

Invalid hashes throw `IllegalArgumentException("INVALID_VERSION_HASH")`. `total <= 0`, `ordinal < 0`, and `ordinal >= total` throw `IllegalArgumentException("INVALID_READING_POSITION")`. No progress value is defined for an empty document or a missing/out-of-range position. The mapping does not write state, send sync requests, or wire itself into either client; callers opt in after integration.

The contract lives in `commonMain`; the UUID primitive uses the Java platform API in `jvmMain` and `androidMain`. Both shared build variants expose the same API.

## RD-09 short notes

`reader.core.ShortNoteContract` accepts only schema V2 upsert payloads with exactly `documentVersionHash`, `text`, `anchorProfile`, and `anchorOrdinal`. The profile is `TEXT_V1` or `MARKDOWN_V1`; the hash is 64 lowercase hex digits, the ordinal is nonnegative, and nonblank text has at most 500 Unicode code points. `ShortNoteUpsert.payload()` emits these four wire fields. `parseUpsert(2, payload)` returns null for malformed or legacy V1 payloads rather than inventing an anchor.

`parseConflict(2, payload)` additionally requires `originalNoteId`, `baseRevision`, `sourceDeviceId`, `clientCreatedAt`, and `createdAt`, preserving the rejected note and its provenance. `matchUpsertBlock` and `matchConflictBlock` parse the schema and payload before matching, so V1 cannot attach. `matchBlock(anchor, localVersionHash, localProfile, blocks)` returns a block only when the digest and profile match exactly and one existing block has that ordinal; otherwise the note remains unattached. Neither parser reads local paths or content, and neither mutates a document.

`ShortNoteChangeFeed.parse(revision, entityType, entityId, deleted, payload)` handles server pull records without a `schemaVersion` field. It returns `ShortNoteFeedChange` for exact anchored V2 `SHORT_NOTE` upserts, empty-payload note tombstones, and server-authored `SHORT_NOTE_CONFLICT` records (with `note` or `conflict` set as appropriate). It returns null for valid two-field legacy notes and non-note entity types, without inspecting non-note payloads. Malformed targeted records throw `IllegalArgumentException("INVALID_NOTE_CHANGE")` rather than disappearing from the feed. This is parsing only; callers choose how to retain or display changes.
