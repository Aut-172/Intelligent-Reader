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

    @Test
    void anchoredNoteRequiresExactV2FieldsAndEmptyDelete() throws Exception {
        String valid = "{\"documentVersionHash\":\"" + hash +
                "\",\"text\":\"note\",\"anchorProfile\":\"TEXT_V1\",\"anchorOrdinal\":0}";
        assertEquals(0, PayloadPolicy.normalize(operation("SHORT_NOTE", "DELETE", "{}", 2), mapper).size());
        assertEquals("TEXT_V1", PayloadPolicy.normalize(operation("SHORT_NOTE", "UPSERT", valid, 2), mapper)
                .get("anchorProfile").asText());
        reject("SHORT_NOTE", "UPSERT", valid, 1);
        reject("SHORT_NOTE", "UPSERT", valid.replace("TEXT_V1", "HTML_V1"), 2);
        reject("SHORT_NOTE", "UPSERT", valid.replace(":0}", ":-1}"), 2);
        reject("SHORT_NOTE", "UPSERT", valid.replace(":0}", ":1.0}"), 2);
        reject("SHORT_NOTE", "UPSERT", valid.replace("}", ",\"extra\":1}"), 2);
        reject("SHORT_NOTE", "DELETE", valid, 2);
        reject("READING_PROGRESS", "UPSERT", "{\"documentVersionHash\":\"" + hash +
                "\",\"progressPercent\":10}", 2);
        reject("SHORT_NOTE_CONFLICT", "UPSERT", valid, 2);
    }

    private SyncContract.Operation operation(String type, String action, String payload) throws Exception {
        return operation(type, action, payload, 1);
    }

    private SyncContract.Operation operation(String type, String action, String payload, int version) throws Exception {
        return new SyncContract.Operation(UUID.randomUUID(), type, UUID.randomUUID(), action, 0L, 1L, version,
                mapper.readTree(payload), Instant.now());
    }

    private void reject(String type, String action, String payload) throws Exception {
        reject(type, action, payload, 1);
    }

    private void reject(String type, String action, String payload, int version) throws Exception {
        assertThrows(SyncFailure.class, () -> PayloadPolicy.normalize(operation(type, action, payload, version), mapper));
    }
}
