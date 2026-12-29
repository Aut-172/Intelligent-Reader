package reader.server.identitysync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import org.springframework.http.HttpStatus;

final class PayloadPolicy {
    private PayloadPolicy() {}

    static JsonNode normalize(SyncContract.Operation operation, ObjectMapper mapper) {
        if (operation == null || operation.operationId() == null || operation.entityId() == null
                || operation.baseRevision() == null || operation.baseRevision() < 0
                || operation.syncEpoch() == null || operation.payloadSchemaVersion() == null
                || operation.payloadSchemaVersion() != 1 || operation.clientCreatedAt() == null) reject();
        if (operation.entityType() == null || operation.operationType() == null
                || !Set.of("READING_PROGRESS", "SHORT_NOTE").contains(operation.entityType())
                || !Set.of("UPSERT", "DELETE").contains(operation.operationType())) reject();
        JsonNode payload = operation.payload();
        if (operation.operationType().equals("DELETE")) {
            if (payload != null && !payload.isNull() && (!payload.isObject() || !payload.isEmpty())) reject();
            return mapper.createObjectNode();
        }
        if (payload == null || !payload.isObject()) reject();
        Set<String> fields = operation.entityType().equals("READING_PROGRESS")
                ? Set.of("documentVersionHash", "progressPercent")
                : Set.of("documentVersionHash", "text");
        if (payload.size() != fields.size() || !payload.properties().stream().map(java.util.Map.Entry::getKey).allMatch(fields::contains)) reject();
        JsonNode hash = payload.get("documentVersionHash");
        if (hash == null || !hash.isTextual() || !hash.textValue().matches("[a-fA-F0-9]{64}")) reject();
        ObjectNode normalized = mapper.createObjectNode();
        normalized.put("documentVersionHash", hash.textValue().toLowerCase(java.util.Locale.ROOT));
        if (operation.entityType().equals("READING_PROGRESS")) {
            JsonNode percent = payload.get("progressPercent");
            if (percent == null || !percent.isIntegralNumber() || !percent.canConvertToInt()
                    || percent.intValue() < 0 || percent.intValue() > 100) reject();
            normalized.put("progressPercent", percent.intValue());
        } else {
            JsonNode text = payload.get("text");
            if (text == null || !text.isTextual() || text.textValue().isBlank()
                    || text.textValue().codePointCount(0, text.textValue().length()) > 500) reject();
            normalized.put("text", text.textValue());
        }
        return normalized;
    }

    private static void reject() { throw new SyncFailure("PAYLOAD_NOT_ALLOWED", HttpStatus.BAD_REQUEST); }
}
