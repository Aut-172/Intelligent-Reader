package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1", "reader.sync.enabled=false", "reader.ai.demo-enabled=true",
    "reader.pilot.enabled=false", "reader.worker.audit-retention-days=0",
    "reader.sync.cursor-secret=ai-loopback-fixture-local-only-cursor-secret"
})
@DirtiesContext
class AiGatewayLoopbackTest {
    private static EmbeddedPostgres postgres;

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        try {
            postgres = EmbeddedPostgres.builder().setLocaleConfig("locale", "C").start();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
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
    void logsInSubmitsSyntheticEvidenceAndReturnsSseAndFinalResult() throws Exception {
        UUID account = UUID.randomUUID();
        String login = "ai-loopback-" + account;
        String password = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO identity_sync.account(id,login_name,password_hash) VALUES (?,?,?)",
                account, login, BCrypt.hashpw(password, BCrypt.gensalt(4)));

        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            var denied = send(client, request("/api/v1/ai/queries/" + UUID.randomUUID()).GET());
            assertThat(denied.statusCode()).isEqualTo(401);
            var session = send(client, post("/api/v1/session/login", mapper.writeValueAsString(Map.of(
                    "loginName", login, "password", password, "deviceId", UUID.randomUUID(),
                    "clientVersion", "ai-loopback-fixture"))));
            assertThat(session.statusCode()).isEqualTo(200);
            String token = mapper.readTree(session.body()).path("accessToken").asText();
            assertThat(token).isNotBlank();

            String key = UUID.randomUUID().toString();
            String version = "a".repeat(64);
            String body = """
                    {"query":"What colour was the fixture lantern?","taskType":"question_answering",
                     "outputSchemaVersion":"1","clientRequestId":"%s",
                     "evidencePackage":{"schemaVersion":"1","policyVersion":"demo-v1",
                     "documentVersionRefs":["%s"],"snippets":[{"evidenceId":"ev-1","documentVersionRef":"%s",
                     "text":"The synthetic lantern was blue.","locatorRef":"page-1"}],
                     "consentProof":{"granted":true,"revoked":false,"purpose":"ai_query","provider":"demo",
                     "policyVersion":"demo-v1","documentVersionRefs":["%s"],"expiresAt":"%s"}}}
                    """.formatted(key, version, version, version, Instant.now().plusSeconds(600));
            var created = send(client, post("/api/v1/ai/queries", body)
                    .header("Authorization", "Bearer " + token).header("Idempotency-Key", key));
            assertThat(created.statusCode()).isEqualTo(202);
            String path = "/api/v1/ai/queries/" + UUID.fromString(mapper.readTree(created.body()).path("queryId").asText());

            var events = send(client, request(path + "/events").header("Authorization", "Bearer " + token)
                    .header("Accept", "text/event-stream").GET());
            assertThat(events.statusCode()).isEqualTo(200);
            assertThat(events.body()).contains("event:generation.completed");
            var result = send(client, request(path).header("Authorization", "Bearer " + token).GET());
            assertThat(result.statusCode()).isEqualTo(200);
            var answer = mapper.readTree(result.body());
            assertThat(answer.path("status").asText()).isEqualTo("completed");
            assertThat(answer.at("/answerSchema/modelProfileRef").asText()).isEqualTo("deterministic-demo-v1");
            assertThat(answer.at("/answerSchema/citationRefs/0").asText()).isEqualTo("ev-1");

            var pilot = send(client, request("/internal/pilot/readiness").GET());
            assertThat(pilot.statusCode()).isEqualTo(403);
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("X-Contract-Version", "1");
    }

    private HttpRequest.Builder post(String path, String body) {
        return request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request)
            throws IOException, InterruptedException {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
