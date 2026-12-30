package reader.server.identitysync;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class SyncContract {
    private SyncContract() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Login(String loginName, String password, UUID deviceId, String clientVersion) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Refresh(UUID sessionId, UUID deviceId, String refreshToken) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Revoke(UUID targetDeviceId) {}
    public record Tokens(String accessToken, String refreshToken, UUID sessionId, Instant expiresAt) {}
    public record CurrentSession(UUID sessionId, UUID deviceId) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Operation(UUID operationId, String entityType, UUID entityId, String operationType,
                            Long baseRevision, Long syncEpoch, Integer payloadSchemaVersion,
                            JsonNode payload, Instant clientCreatedAt) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Push(UUID deviceId, Long syncEpoch, Long baseRevision, List<Operation> operations) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OperationResult(UUID operationId, long revision, String targetEntityType, UUID targetEntityId) {
        public OperationResult(UUID operationId, long revision) {
            this(operationId, revision, null, null);
        }
    }
    public record PushResult(List<OperationResult> operationResults, long confirmedRevision, String nextCursor) {}
    public record Change(long revision, String entityType, UUID entityId, JsonNode payload, boolean deleted) {}
    public record ChangeBatch(List<Change> changes, String nextCursor, long serverRevision, long syncEpoch) {}
    public record ErrorEnvelope(String code, String category, String messageKey, boolean retryable,
                                Integer retryAfterSeconds, String correlationId, int detailsSchemaVersion) {}
}
