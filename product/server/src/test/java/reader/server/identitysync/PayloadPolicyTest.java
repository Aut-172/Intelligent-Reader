package reader.server.identitysync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PayloadPolicyTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final String hash = "a".repeat(64);

    @Test
    void progressContainsOnlyStructuredFields() throws Exception {
        var payload = PayloadPolicy.normalize(operation("READING_PROGRESS", "UPSERT",
                "{\"documentVersionHash\":\"" + hash + "\",\"progressPercent\":42}"), mapper);
        assertEquals(42, payload.get("progressPercent").intValue());
        reject("READING_PROGRESS", "UPSERT", "{\"documentVersionHash\":\"" + hash +
                "\",\"progressPercent\":42,\"text\":\"leak\"}");
        reject("READING_PROGRESS", "UPSERT", "{\"documentVersionHash\":\"" + hash +
                "\",\"progressPercent\":101}");
    }

    @Test
    void shortNoteHasBoundedTextAndDeleteHasNoPayload() throws Exception {
        PayloadPolicy.normalize(operation("SHORT_NOTE", "UPSERT", "{\"documentVersionHash\":\"" + hash +
                "\",\"text\":\"note\"}"), mapper);
        reject("SHORT_NOTE", "UPSERT", "{\"documentVersionHash\":\"" + hash +
                "\",\"text\":\"" + "a".repeat(501) + "\"}");
        reject("SHORT_NOTE", "DELETE", "{\"text\":\"hidden\"}");
        assertEquals(0, PayloadPolicy.normalize(operation("SHORT_NOTE", "DELETE", "{}"), mapper).size());
    }

    private SyncContract.Operation operation(String type, String action, String payload) throws Exception {
        return new SyncContract.Operation(UUID.randomUUID(), type, UUID.randomUUID(), action, 0L, 1L, 1,
                mapper.readTree(payload), Instant.now());
    }

    private void reject(String type, String action, String payload) throws Exception {
        assertThrows(SyncFailure.class, () -> PayloadPolicy.normalize(operation(type, action, payload), mapper));
    }
}
