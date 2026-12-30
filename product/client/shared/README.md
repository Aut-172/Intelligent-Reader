# Reading progress interoperability

`reader.core.ReadingProgressContract` is a pure mapping for Windows/Android sync callers:

- `entityId(versionHash: String): String` accepts exactly 64 lowercase ASCII hex characters (a SHA-256 version hash). It returns the lowercase UUID string produced by Java `UUID.nameUUIDFromBytes("reader-progress-v1:$versionHash".encodeToByteArray())`. The prefix and hash are UTF-8 bytes; UUID v3 uses MD5 internally. The input is validated, not normalized or rehashed.
- `percent(ordinal: Int, total: Int): Int` uses zero-based `ordinal` and a positive block count `total`. It matches Windows' `((ordinal + 1L) * 100 / total).toInt()` integer truncation, including 0% for early blocks in a document with over 100 blocks.

Invalid hashes throw `IllegalArgumentException("INVALID_VERSION_HASH")`. `total <= 0`, `ordinal < 0`, and `ordinal >= total` throw `IllegalArgumentException("INVALID_READING_POSITION")`. No progress value is defined for an empty document or a missing/out-of-range position. The mapping does not write state, send sync requests, or wire itself into either client; callers opt in after integration.

The contract lives in `commonMain`; the UUID primitive uses the Java platform API in `jvmMain` and `androidMain`. Both shared build variants expose the same API.
