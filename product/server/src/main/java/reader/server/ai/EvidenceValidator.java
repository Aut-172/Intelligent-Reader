package reader.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public final class EvidenceValidator {
    static final String LIVE_POLICY = "packy-document-v1";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private final Clock clock;

    public EvidenceValidator() {
        this(Clock.systemUTC());
    }

    EvidenceValidator(Clock clock) {
        this.clock = clock;
    }

    public ValidatedQuery validate(JsonNode root) {
        fields(root, "query", "taskType", "evidencePackage", "outputSchemaVersion", "clientRequestId");
        String query = text(root, "query", 1, 1000);
        if (!"question_answering".equals(text(root, "taskType", 1, 32))
                || !"1".equals(text(root, "outputSchemaVersion", 1, 8))) invalid("UNSUPPORTED_SCHEMA");
        String requestId = text(root, "clientRequestId", 1, 128);
        if (!ID.matcher(requestId).matches()) invalid("INVALID_REQUEST");
        JsonNode evidence = root.path("evidencePackage");
        fields(evidence, "schemaVersion", "policyVersion", "documentVersionRefs", "snippets", "consentProof");
        String policy = text(evidence, "policyVersion", 1, 32);
        boolean live = LIVE_POLICY.equals(policy);
        if (!"1".equals(text(evidence, "schemaVersion", 1, 8))
                || (!live && !"demo-v1".equals(policy))) invalid("UNSUPPORTED_POLICY");
        Set<String> versions = hashes(evidence.path("documentVersionRefs"));
        JsonNode snippets = evidence.path("snippets");
        if (!snippets.isArray() || snippets.isEmpty() || snippets.size() > 3) invalid("EVIDENCE_LIMIT");
        Set<String> ids = new HashSet<>();
        var excerpts = new ArrayList<SyntheticPilot.Excerpt>();
        int total = 0;
        for (JsonNode snippet : snippets) {
            fields(snippet, "evidenceId", "documentVersionRef", "text", "locatorRef");
            String id = text(snippet, "evidenceId", 1, 64);
            String version = text(snippet, "documentVersionRef", 64, 64);
            String locator = text(snippet, "locatorRef", 1, 64);
            String excerpt = text(snippet, "text", 1, 300);
            if (!ID.matcher(id).matches() || !ID.matcher(locator).matches()
                    || !ids.add(id) || !versions.contains(version)
                    || excerpt.contains("://") || excerpt.matches("(?s).*[A-Za-z]:[\\\\/].*")) {
                invalid("INVALID_EVIDENCE");
            }
            total += excerpt.length();
            if (live) excerpts.add(new SyntheticPilot.Excerpt(id, excerpt));
        }
        if (total > 600) invalid("EVIDENCE_LIMIT");
        JsonNode proof = evidence.path("consentProof");
        fields(proof, "granted", "revoked", "purpose", "provider", "policyVersion", "documentVersionRefs", "expiresAt");
        if (!proof.path("granted").isBoolean() || !proof.path("granted").booleanValue()
                || !proof.path("revoked").isBoolean() || proof.path("revoked").booleanValue()
                || !"ai_query".equals(text(proof, "purpose", 1, 32))
                || !(live ? "packy" : "demo").equals(text(proof, "provider", 1, 32))
                || !policy.equals(text(proof, "policyVersion", 1, 32))
                || !versions.equals(hashes(proof.path("documentVersionRefs")))) invalid("CONSENT_REQUIRED");
        Instant expiry;
        try {
            expiry = Instant.parse(text(proof, "expiresAt", 1, 40));
            if (!expiry.isAfter(clock.instant()) || expiry.isAfter(clock.instant().plusSeconds(900))) invalid("CONSENT_EXPIRED");
        } catch (java.time.format.DateTimeParseException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CONSENT_REQUIRED");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(root.toString().getBytes(StandardCharsets.UTF_8));
            return new ValidatedQuery(query, requestId, Set.copyOf(ids), digest, List.copyOf(excerpts), expiry);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private Set<String> hashes(JsonNode node) {
        if (!node.isArray() || node.isEmpty() || node.size() > 3) invalid("INVALID_EVIDENCE");
        Set<String> values = new HashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || !HASH.matcher(item.textValue()).matches() || !values.add(item.textValue())) invalid("INVALID_EVIDENCE");
        }
        return values;
    }

    private String text(JsonNode node, String name, int min, int max) {
        JsonNode value = node.path(name);
        if (!value.isTextual() || value.textValue().length() < min || value.textValue().length() > max
                || value.textValue().isBlank()) invalid("INVALID_REQUEST");
        return value.textValue();
    }

    private void fields(JsonNode node, String... allowed) {
        if (!node.isObject() || node.size() != allowed.length) invalid("INVALID_REQUEST");
        Set<String> names = Set.of(allowed);
        node.fieldNames().forEachRemaining(name -> {
            if (!names.contains(name)) invalid("INVALID_REQUEST");
        });
        for (String name : allowed) if (!node.has(name)) invalid("INVALID_REQUEST");
    }

    private void invalid(String code) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, code);
    }

    public record ValidatedQuery(String question, String clientRequestId, Set<String> evidenceIds,
                                 byte[] requestDigest, List<SyntheticPilot.Excerpt> liveExcerpts, Instant consentExpiry) {
        ValidatedQuery(String question, String clientRequestId, Set<String> evidenceIds, byte[] requestDigest) {
            this(question, clientRequestId, evidenceIds, requestDigest, List.of(), Instant.EPOCH);
        }

        boolean live() { return !liveExcerpts.isEmpty(); }
    }
}
