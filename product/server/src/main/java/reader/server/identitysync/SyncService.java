package reader.server.identitysync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SyncService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SyncCursor cursors;
    private final IdentityService identities;
    private final boolean enabled;

    public SyncService(JdbcTemplate jdbc, ObjectMapper mapper, SyncCursor cursors, IdentityService identities,
            @Value("${reader.sync.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.cursors = cursors;
        this.identities = identities;
        this.enabled = enabled;
    }

    @Transactional
    public SyncContract.PushResult pushFromSession(UUID account, String bearer, String requestKey, SyncContract.Push request) {
        requireEnabled();
        var accountState = account(account, true);
        var session = identities.lockCurrent(account, bearer);
        return pushLocked(account, accountState, session.sessionId(), session.deviceId(), requestKey, request);
    }

    @Transactional
    SyncContract.PushResult push(UUID account, UUID session, UUID device, String requestKey, SyncContract.Push request) {
        requireEnabled();
        return pushLocked(account, account(account, true), session, device, requestKey, request);
    }

    private SyncContract.PushResult pushLocked(UUID account, AccountState accountState, UUID session, UUID device,
            String requestKey, SyncContract.Push request) {
        if (requestKey == null || !requestKey.matches("[A-Za-z0-9_-]{8,128}") || request == null
                || request.deviceId() == null || !request.deviceId().equals(device) || request.syncEpoch() == null
                || request.baseRevision() == null || request.baseRevision() < 0 || request.operations() == null
                || request.operations().isEmpty() || request.operations().size() > 100) IdentityService.invalid();
        var seen = new HashSet<UUID>();
        List<JsonNode> payloads = new ArrayList<>();
        for (var operation : request.operations()) {
            JsonNode normalized = PayloadPolicy.normalize(operation, mapper);
            if (!seen.add(operation.operationId())) IdentityService.invalid();
            payloads.add(normalized);
        }
        String fingerprint = Secrets.hash(json(request));
        if (request.syncEpoch() != accountState.epoch()) throw new SyncFailure("EPOCH_MISMATCH", HttpStatus.CONFLICT);
        var priorBatch = jdbc.query("SELECT fingerprint, response::text FROM identity_sync.push_request_result WHERE account_id=? AND request_key=?",
                (rs, row) -> new Stored(rs.getString(1), rs.getString(2)), account, requestKey);
        if (!priorBatch.isEmpty()) {
            if (!priorBatch.getFirst().fingerprint().equals(fingerprint)) throw new SyncFailure("IDEMPOTENCY_KEY_REUSED", HttpStatus.CONFLICT);
            var acknowledged = parse(priorBatch.getFirst().result(), SyncContract.PushResult.class);
            return pushResult(acknowledged.operationResults(), acknowledged.confirmedRevision(), account, session, accountState.epoch());
        }
        if (request.baseRevision() > accountState.revision()) throw new SyncFailure("REVISION_CONFLICT", HttpStatus.CONFLICT);
        long revision = accountState.revision();
        List<SyncContract.OperationResult> results = new ArrayList<>();
        for (int index = 0; index < request.operations().size(); index++) {
            var operation = request.operations().get(index);
            JsonNode payload = payloads.get(index);
            if (!operation.syncEpoch().equals(accountState.epoch())) throw new SyncFailure("EPOCH_MISMATCH", HttpStatus.CONFLICT);
            String operationHash = Secrets.hash(operation.entityType() + ":" + operation.entityId() + ":"
                    + operation.operationType() + ":" + operation.baseRevision() + ":" + operation.syncEpoch()
                    + ":" + operation.payloadSchemaVersion() + ":" + operation.clientCreatedAt() + ":" + json(payload));
            var prior = jdbc.query("SELECT fingerprint, result::text FROM identity_sync.idempotency_result WHERE account_id=? AND operation_id=?",
                    (rs, row) -> new Stored(rs.getString(1), rs.getString(2)), account, operation.operationId());
            if (!prior.isEmpty()) {
                if (!prior.getFirst().fingerprint().equals(operationHash)) throw new SyncFailure("OPERATION_ID_REUSED", HttpStatus.CONFLICT);
                results.add(parse(prior.getFirst().result(), SyncContract.OperationResult.class));
                continue;
            }
            var existing = jdbc.query("SELECT revision, payload::text, deleted FROM identity_sync.sync_state " +
                            "WHERE account_id=? AND entity_type=? AND entity_id=?",
                    (rs, row) -> new EntityState(rs.getLong(1), parse(rs.getString(2), JsonNode.class), rs.getBoolean(3)),
                    account, operation.entityType(), operation.entityId());
            EntityState state = existing.isEmpty() ? null : existing.getFirst();
            long entityRevision = state == null ? 0 : state.revision();
            boolean v2Upsert = operation.entityType().equals("SHORT_NOTE")
                    && operation.payloadSchemaVersion() == 2 && operation.operationType().equals("UPSERT");
            if (operation.entityType().equals("SHORT_NOTE") && state != null) {
                if (operation.payloadSchemaVersion() == 1 && state.payload().has("anchorProfile") && !state.deleted())
                    throw new SyncFailure("PAYLOAD_NOT_ALLOWED", HttpStatus.BAD_REQUEST);
                if (operation.operationType().equals("UPSERT") && state.deleted()) {
                    if (operation.baseRevision() != entityRevision)
                        throw new SyncFailure("REVISION_CONFLICT", HttpStatus.CONFLICT);
                    throw new SyncFailure("PAYLOAD_NOT_ALLOWED", HttpStatus.BAD_REQUEST);
                }
                if (v2Upsert) {
                    if (!state.payload().has("anchorProfile")
                            || !state.payload().get("documentVersionHash").equals(payload.get("documentVersionHash"))
                            || !state.payload().get("anchorProfile").equals(payload.get("anchorProfile"))
                            || !state.payload().get("anchorOrdinal").equals(payload.get("anchorOrdinal")))
                        throw new SyncFailure("PAYLOAD_NOT_ALLOWED", HttpStatus.BAD_REQUEST);
                }
            }
            boolean conflict = v2Upsert && state != null && !state.deleted()
                    && operation.baseRevision() < entityRevision;
            if (conflict) {
                var baseline = jdbc.query("SELECT payload::text, deleted FROM identity_sync.account_change_log " +
                                "WHERE account_id=? AND revision=? AND entity_type=? AND entity_id=?",
                        (rs, row) -> new Baseline(parse(rs.getString(1), JsonNode.class), rs.getBoolean(2)),
                        account, operation.baseRevision(), operation.entityType(), operation.entityId());
                if (operation.baseRevision() == 0 || baseline.isEmpty() || baseline.getFirst().deleted()
                        || !baseline.getFirst().payload().has("anchorProfile")
                        || !baseline.getFirst().payload().get("documentVersionHash").equals(payload.get("documentVersionHash"))
                        || !baseline.getFirst().payload().get("anchorProfile").equals(payload.get("anchorProfile"))
                        || !baseline.getFirst().payload().get("anchorOrdinal").equals(payload.get("anchorOrdinal")))
                    throw new SyncFailure("REVISION_CONFLICT", HttpStatus.CONFLICT);
            }
            if (entityRevision != operation.baseRevision() && !conflict)
                throw new SyncFailure("REVISION_CONFLICT", HttpStatus.CONFLICT);
            String targetType = conflict ? "SHORT_NOTE_CONFLICT" : operation.entityType();
            UUID targetId = conflict ? operation.operationId() : operation.entityId();
            if (conflict) {
                if (targetId.equals(operation.entityId()) || !jdbc.query("SELECT 1 FROM identity_sync.sync_state " +
                        "WHERE account_id=? AND entity_type=? AND entity_id=?", (rs, row) -> 1,
                        account, targetType, targetId).isEmpty())
                    throw new SyncFailure("OPERATION_ID_REUSED", HttpStatus.CONFLICT);
                ObjectNode conflictPayload = ((ObjectNode) payload).deepCopy();
                conflictPayload.put("originalNoteId", operation.entityId().toString());
                conflictPayload.put("baseRevision", operation.baseRevision());
                conflictPayload.put("sourceDeviceId", device.toString());
                conflictPayload.put("clientCreatedAt", operation.clientCreatedAt().toString());
                conflictPayload.put("createdAt", Instant.now().toString());
                payload = conflictPayload;
            }
            revision++;
            boolean deleted = operation.operationType().equals("DELETE");
            jdbc.update("INSERT INTO identity_sync.sync_state VALUES (?, ?, ?, ?, ?::jsonb, ?) " +
                    "ON CONFLICT (account_id, entity_type, entity_id) DO UPDATE SET revision=EXCLUDED.revision, payload=EXCLUDED.payload, deleted=EXCLUDED.deleted",
                    account, targetType, targetId, revision, json(payload), deleted);
            jdbc.update("INSERT INTO identity_sync.account_change_log VALUES (?, ?, ?, ?, ?::jsonb, ?)",
                    account, revision, targetType, targetId, json(payload), deleted);
            if (deleted) {
                jdbc.update("INSERT INTO identity_sync.tombstone VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT (account_id, entity_type, entity_id) DO UPDATE SET revision=EXCLUDED.revision",
                        account, operation.entityType(), operation.entityId(), revision);
            } else {
                jdbc.update("DELETE FROM identity_sync.tombstone WHERE account_id=? AND entity_type=? AND entity_id=?",
                        account, targetType, targetId);
            }
            var result = conflict ? new SyncContract.OperationResult(operation.operationId(), revision, targetType, targetId)
                    : new SyncContract.OperationResult(operation.operationId(), revision);
            results.add(result);
            jdbc.update("INSERT INTO identity_sync.idempotency_result VALUES (?, ?, ?, ?::jsonb)",
                    account, operation.operationId(), operationHash, json(result));
        }
        jdbc.update("UPDATE identity_sync.account SET revision=? WHERE id=?", revision, account);
        var response = pushResult(results, revision, account, session, accountState.epoch());
        jdbc.update("INSERT INTO identity_sync.push_request_result VALUES (?, ?, ?, ?::jsonb)",
                account, requestKey, fingerprint, json(response));
        return response;
    }

    private SyncContract.PushResult pushResult(List<SyncContract.OperationResult> results, long revision,
            UUID account, UUID session, long epoch) {
        return new SyncContract.PushResult(results, revision, cursors.encode(account, session, epoch, 0));
    }

    @Transactional(readOnly = true)
    public SyncContract.ChangeBatch pull(UUID account, UUID session, String cursor, int limit) {
        requireEnabled();
        if (limit < 1 || limit > 100) IdentityService.invalid();
        AccountState state = account(account, false);
        long from = cursor == null || cursor.isBlank() ? 0 : cursors.decode(cursor, account, session, state.epoch());
        if (from > state.revision()) throw new SyncFailure("REBASE_REQUIRED", HttpStatus.CONFLICT);
        var changes = jdbc.query("SELECT revision, entity_type, entity_id, payload::text, deleted " +
                        "FROM identity_sync.account_change_log WHERE account_id=? AND revision>? AND revision<=? " +
                        "ORDER BY revision LIMIT ?", (rs, row) -> new SyncContract.Change(rs.getLong(1), rs.getString(2),
                        rs.getObject(3, UUID.class), parse(rs.getString(4), JsonNode.class), rs.getBoolean(5)),
                account, from, state.revision(), limit);
        long next = changes.isEmpty() ? from : changes.getLast().revision();
        return new SyncContract.ChangeBatch(changes, cursors.encode(account, session, state.epoch(), next),
                state.revision(), state.epoch());
    }

    private void requireEnabled() {
        if (!enabled) throw new SyncFailure("SYNC_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE);
    }

    private AccountState account(UUID account, boolean lock) {
        var states = jdbc.query("SELECT sync_epoch, revision FROM identity_sync.account WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> new AccountState(rs.getLong(1), rs.getLong(2)), account);
        if (states.isEmpty()) throw new SyncFailure("AUTH_REQUIRED", HttpStatus.UNAUTHORIZED);
        return states.getFirst();
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException exception) { throw new IllegalStateException(exception); }
    }

    private <T> T parse(String value, Class<T> type) {
        try { return mapper.readValue(value, type); }
        catch (JsonProcessingException exception) { throw new IllegalStateException(exception); }
    }

    private record AccountState(long epoch, long revision) {}
    private record EntityState(long revision, JsonNode payload, boolean deleted) {}
    private record Baseline(JsonNode payload, boolean deleted) {}
    private record Stored(String fingerprint, String result) {}
}
