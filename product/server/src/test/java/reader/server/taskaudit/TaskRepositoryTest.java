package reader.server.taskaudit;

import com.fasterxml.jackson.databind.JsonNode;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "reader.sync.cursor-secret=worker-test-only-cursor-secret-change-in-production", "reader.sync.enabled=true",
    "reader.ai.demo-enabled=true"
})
class TaskRepositoryTest {
    private static EmbeddedPostgres postgres;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TaskRepository tasks;
    @Autowired private TestRestTemplate http;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        try {
            postgres = EmbeddedPostgres.builder().setLocaleConfig("locale", "C").start();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @AfterAll
    static void closeDatabase() throws IOException {
        if (postgres != null) postgres.close();
    }

    @Test
    void migratesDeduplicatesAndFencesAnExpiredWorker() {
        var cutoff = Instant.now().minus(1, ChronoUnit.DAYS);
        tasks.enqueuePurge(cutoff);
        tasks.enqueuePurge(cutoff);
        var first = tasks.claim().orElseThrow();
        assertThat(tasks.claim()).isEmpty();
        jdbc.update("UPDATE task_audit.task SET lease_until = clock_timestamp() WHERE id = ?", first.id());
        var recovered = tasks.claim().orElseThrow();
        assertThat(recovered.id()).isEqualTo(first.id());
        assertThat(recovered.token()).isNotEqualTo(first.token());
        assertThat(tasks.complete(first)).isFalse();
        assertThat(tasks.complete(recovered)).isTrue();
        assertThat(tasks.claim()).isEmpty();
        assertThat(jdbc.queryForList("SELECT action FROM task_audit.audit_event", String.class)).containsExactly("TASK_SUCCEEDED");
    }

    @Test
    void authenticatesSyncsAndReadsTheFinalAiResult() {
        UUID account = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_sync.account (id,login_name,password_hash) VALUES (?,?,?)",
                account, "integration-reader", BCrypt.hashpw("local-test-password", BCrypt.gensalt(4)));
        var login = json(HttpMethod.POST, "/api/v1/session/login", null, null, """
            {"loginName":"integration-reader","password":"local-test-password","deviceId":"%s","clientVersion":"0.1"}
            """.formatted(device));
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String bearer = login.getBody().path("accessToken").asText();
        assertThat(bearer).hasSize(43);
        var current = json(HttpMethod.GET, "/api/v1/session/current", bearer, null, null);
        assertThat(current.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(current.getBody().path("sessionId").asText()).isEqualTo(login.getBody().path("sessionId").asText());
        assertThat(current.getBody().path("deviceId").asText()).isEqualTo(device.toString());
        assertThat(json(HttpMethod.GET, "/api/v1/session/current", null, null, null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        String version = "a".repeat(64);
        String push = """
            {"deviceId":"%s","syncEpoch":1,"baseRevision":0,"operations":[{"operationId":"%s",
              "entityType":"READING_PROGRESS","entityId":"%s","operationType":"UPSERT","baseRevision":0,
              "syncEpoch":1,"payloadSchemaVersion":1,"payload":{"documentVersionHash":"%s","progressPercent":20},
              "clientCreatedAt":"%s"}]}
            """.formatted(device, UUID.randomUUID(), UUID.randomUUID(), version, Instant.now());
        var first = json(HttpMethod.POST, "/api/v1/sync/push", bearer, "sync-integration-v1", push);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().path("confirmedRevision").asInt()).isEqualTo(1);
        var duplicate = json(HttpMethod.POST, "/api/v1/sync/push", bearer, "sync-integration-v1", push);
        assertThat(duplicate.getBody().path("confirmedRevision").asInt()).isEqualTo(1);
        var pull = json(HttpMethod.GET, "/api/v1/sync/pull", bearer, null, null);
        assertThat(pull.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pull.getBody().path("changes").size()).isEqualTo(1);

        String requestId = UUID.randomUUID().toString();
        String query = """
            {"query":"Question?","taskType":"question_answering","outputSchemaVersion":"1","clientRequestId":"%s",
             "evidencePackage":{"schemaVersion":"1","policyVersion":"demo-v1","documentVersionRefs":["%s"],
              "snippets":[{"evidenceId":"test-ev","documentVersionRef":"%s","text":"Short excerpt.","locatorRef":"anchor"}],
              "consentProof":{"granted":true,"revoked":false,"purpose":"ai_query","provider":"demo",
              "policyVersion":"demo-v1","documentVersionRefs":["%s"],"expiresAt":"%s"}}}
            """.formatted(requestId, version, version, version, Instant.now().plusSeconds(60));
        String endpoint = "/api/v1/ai/queries";
        assertThat(json(HttpMethod.POST, endpoint, null, requestId, query).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        var created = json(HttpMethod.POST, endpoint, bearer, requestId, query);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String resultUrl = created.getBody().path("resultUrl").asText();
        HttpHeaders streamHeaders = headers(bearer, null);
        streamHeaders.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        var events = http.exchange(created.getBody().path("streamUrl").asText(), HttpMethod.GET,
                new HttpEntity<>(streamHeaders), String.class);
        assertThat(events.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(events.getBody()).contains("generation.completed").doesNotContain("Short excerpt.");
        var result = json(HttpMethod.GET, resultUrl, bearer, null, null);
        assertThat(result.getBody().path("status").asText()).isEqualTo("completed");
        assertThat(result.getBody().at("/answerSchema/citationRefs/0").asText()).isEqualTo("test-ev");
    }

    private ResponseEntity<JsonNode> json(HttpMethod method, String path, String bearer, String key, String body) {
        return http.exchange(path, method, new HttpEntity<>(body, headers(bearer, key)), JsonNode.class);
    }

    private static HttpHeaders headers(String bearer, String key) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Contract-Version", "1");
        if (bearer != null) headers.setBearerAuth(bearer);
        if (key != null) headers.set("Idempotency-Key", key);
        return headers;
    }
}
