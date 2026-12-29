/**
 * C-SRV-01/02 development slice. Run from product/server with Maven and PostgreSQL.
 * Flyway creates only identity_sync tables in V1. Provision an account by inserting a
 * UUID, unique login_name and BCrypt password_hash into identity_sync.account, or set
 * READER_DEV_ACCOUNT_ID (UUID), READER_DEV_LOGIN and READER_DEV_PASSWORD_HASH (BCrypt)
 * together before startup. There are no default credentials. Set
 * reader.sync.cursor-secret (or READER_SYNC_CURSOR_SECRET through Spring environment
 * binding) to at least 32 unpredictable UTF-8 bytes, identically on
 * every instance; do not rotate it without explicitly rebasing clients. Database
 * configuration uses READER_DB_URL, READER_DB_USER and READER_DB_PASSWORD in the host
 * application. Default network binding is loopback only.
 * Sync push and pull default to disabled (503 SYNC_UNAVAILABLE); set
 * READER_SYNC_ENABLED=true only for an isolated fresh database or once the
 * operational recovery checks and approval are complete. Session routes are separate.
 *
 * All /api/v1/ requests require X-Contract-Version: 1. Only POST session/login and
 * POST session/refresh are bearer-exempt; the filter also protects the AI paths.
 * Login accepts {loginName,password,deviceId,clientVersion}; refresh accepts
 * {sessionId,deviceId,refreshToken}. Access tokens expire in 15 minutes and refresh
 * tokens in 30 days. Refresh rotates both; replay of the immediately prior refresh
 * token invalidates that device session, while unrelated tokens are rejected.
 * Device revocation is permanent until an administrator reprovisions the device.
 * Tokens are returned once, stored only as SHA-256 hashes and must be kept in client
 * secure storage. Principal.getName() is the stable account UUID.
 *
 * POST sync/push requires Idempotency-Key (8-128 URL-safe characters) and
 * {deviceId,syncEpoch,baseRevision,operations:[{operationId,entityType,entityId,
 * operationType,baseRevision,syncEpoch,payloadSchemaVersion,payload,clientCreatedAt}]}.
 * Entity types are READING_PROGRESS and SHORT_NOTE, operations UPSERT and DELETE.
 * Version 1 progress payload is {documentVersionHash:sha256,progressPercent:0..100};
 * note payload is {documentVersionHash:sha256,text:nonblank up to 500 code points}.
 * DELETE has no payload. No file paths, raw documents, OCR or indexes are accepted.
 * A batch commits atomically or returns REVISION_CONFLICT; clients must explicitly
 * resolve conflicts and preserve their pending operation queue. No note auto-merge.
 * GET sync/pull?cursor=&amp;limit= uses an account/session/epoch-bound HMAC cursor,
 * with limit 1..100 and default 100. The push nextCursor starts at zero to avoid
 * skipping other devices' unseen changes; clients should retain their prior pull
 * cursor for efficient incremental pulls. A missing cursor replays from revision 0.
 * No change-log/tombstone cleanup or retention window is implemented yet. Rebase
 * errors never discard client operations. Error bodies use ErrorEnvelope.
 *
 * This is a development slice, not a production security certification: no login
 * rate limiting, TLS termination, admin enrollment, refresh device cryptographic
 * proof, secret rotation, retention policy or operational recovery has been built.
 * Never expose it publicly without those controls. Real PostgreSQL concurrency,
 * migrations and crash/replay behavior require integration validation.
 */
package reader.server.identitysync;
