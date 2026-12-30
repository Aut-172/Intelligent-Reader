package reader.server.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class EvidenceValidatorTest {
    private static final String HASH = "a".repeat(64);
    private final ObjectMapper mapper = new ObjectMapper();
    private final EvidenceValidator validator = new EvidenceValidator(
            Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC));

    private JsonNode request() throws Exception {
        return mapper.readTree("""
                {"query":"What is the claim?","taskType":"question_answering","outputSchemaVersion":"1",
                 "clientRequestId":"req-1","evidencePackage":{
                   "schemaVersion":"1","policyVersion":"demo-v1","documentVersionRefs":["%s"],
                   "snippets":[{"evidenceId":"ev-1","documentVersionRef":"%s","text":"short excerpt","locatorRef":"page-1"}],
                   "consentProof":{"granted":true,"revoked":false,"purpose":"ai_query","provider":"demo",
                     "policyVersion":"demo-v1","documentVersionRefs":["%s"],"expiresAt":"2026-12-29T00:10:00Z"}}}
                """.formatted(HASH, HASH, HASH));
    }

    @Test
    void acceptsBoundedExplicitDemoConsent() throws Exception {
        var demo = validator.validate(request());
        assertEquals("req-1", demo.clientRequestId());
        assertEquals(0, demo.liveExcerpts().size());
    }

    @Test
    void realDocumentPolicyRequiresMatchingProviderAndKeepsOnlyConfirmedExcerpts() throws Exception {
        var query = request();
        var evidence = (ObjectNode) query.path("evidencePackage");
        evidence.put("policyVersion", EvidenceValidator.LIVE_POLICY);
        var proof = (ObjectNode) evidence.path("consentProof");
        assertThrows(ResponseStatusException.class, () -> validator.validate(query));
        proof.put("policyVersion", EvidenceValidator.LIVE_POLICY).put("provider", "packy");
        var validated = validator.validate(query);
        assertEquals(java.util.List.of(new SyntheticPilot.Excerpt("ev-1", "short excerpt")), validated.liveExcerpts());
        proof.put("granted", false);
        assertThrows(ResponseStatusException.class, () -> validator.validate(query));
    }

    @Test
    void rejectsReplacingTheDemoConsentProviderWithACloudProvider() throws Exception {
        JsonNode query = request();
        ((ObjectNode) query.path("evidencePackage").path("consentProof")).put("provider", "openai");
        var failure = assertThrows(ResponseStatusException.class, () -> validator.validate(query));
        assertEquals("CONSENT_REQUIRED", failure.getReason());
    }

    @Test
    void rejectsUnknownFieldsAndRevokedConsent() throws Exception {
        JsonNode unknown = request();
        ((com.fasterxml.jackson.databind.node.ObjectNode) unknown).put("path", "secret");
        assertThrows(ResponseStatusException.class, () -> validator.validate(unknown));
        JsonNode revoked = request();
        ((com.fasterxml.jackson.databind.node.ObjectNode) revoked.path("evidencePackage").path("consentProof"))
                .put("revoked", true);
        assertThrows(ResponseStatusException.class, () -> validator.validate(revoked));
    }

    @Test
    void rejectsOversizedEvidenceAndUri() throws Exception {
        JsonNode large = request();
        ((com.fasterxml.jackson.databind.node.ObjectNode) large.path("evidencePackage").path("snippets").get(0))
                .put("text", "x".repeat(301));
        assertThrows(ResponseStatusException.class, () -> validator.validate(large));
        JsonNode uri = request();
        ((com.fasterxml.jackson.databind.node.ObjectNode) uri.path("evidencePackage").path("snippets").get(0))
                .put("text", "file://private");
        assertThrows(ResponseStatusException.class, () -> validator.validate(uri));
    }
}
