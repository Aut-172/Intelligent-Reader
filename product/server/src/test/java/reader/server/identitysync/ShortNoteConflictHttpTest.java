package reader.server.identitysync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {
    "reader.sync.cursor-secret=short-note-http-test-cursor-secret-local-only", "reader.sync.enabled=true"
})
@AutoConfigureMockMvc
class ShortNoteConflictHttpTest {
    private static final String LOGIN = "/api/v1/session/login";
    private static final String PUSH = "/api/v1/sync/push";
    private static final String PULL = "/api/v1/sync/pull";
    private static final String PASSWORD = "synthetic-note-http-password";
    private static final String DOCUMENT_HASH = "a".repeat(64);
    private static EmbeddedPostgres postgres;

    @Autowired private MockMvc mvc;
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
    void twoAuthenticatedDevicesAcknowledgeAndPullV2ConflictWithoutDuplicatingReplay() throws Exception {
        UUID account = UUID.randomUUID();
        String login = "synthetic-" + account;
        jdbc.update("INSERT INTO identity_sync.account(id,login_name,password_hash) VALUES (?,?,?)",
                account, login, BCrypt.hashpw(PASSWORD, BCrypt.gensalt(4)));
        Device first = login(login);
        Device second = login(login);
        UUID note = UUID.randomUUID();

        String create = body(first, note, 0, 0, "original", Instant.parse("2026-01-01T00:00:00Z"));
        mvc.perform(push(first, "http-note-create", create))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedRevision").value(1));
        JsonNode initial = response(mvc.perform(pull(second, null))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changes[0].entityId").value(note.toString()))
                .andExpect(jsonPath("$.changes[0].payload.text").value("original"))
                .andReturn().getResponse().getContentAsString());
        String cursor = initial.path("nextCursor").asText();

        mvc.perform(push(first, "http-note-winner", body(first, note, 1, 1, "winner",
                Instant.parse("2026-01-01T00:01:00Z"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedRevision").value(2));
        Instant clientTime = Instant.parse("2026-01-01T00:02:00Z");
        String stale = body(second, note, 1, 1, "stale edit", clientTime);
        UUID conflictId = UUID.fromString(response(stale).path("operations").get(0).path("operationId").asText());
        mvc.perform(api(post(PUSH), PUSH, null).header("Idempotency-Key", "http-note-unauth")
                .contentType(MediaType.APPLICATION_JSON).content(stale))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        String acknowledged = mvc.perform(push(second, "http-note-conflict", stale))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmedRevision").value(3))
                .andExpect(jsonPath("$.operationResults[0].revision").value(3))
                .andExpect(jsonPath("$.operationResults[0].targetEntityType").value("SHORT_NOTE_CONFLICT"))
                .andExpect(jsonPath("$.operationResults[0].targetEntityId").value(conflictId.toString()))
                .andReturn().getResponse().getContentAsString();

        String pulled = mvc.perform(pull(second, cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serverRevision").value(3))
                .andExpect(jsonPath("$.changes.length()").value(2))
                .andExpect(jsonPath("$.changes[0].entityId").value(note.toString()))
                .andExpect(jsonPath("$.changes[0].payload.text").value("winner"))
                .andExpect(jsonPath("$.changes[0].payload.anchorProfile").value("TEXT_V1"))
                .andExpect(jsonPath("$.changes[0].payload.anchorOrdinal").value(3))
                .andExpect(jsonPath("$.changes[1].entityType").value("SHORT_NOTE_CONFLICT"))
                .andExpect(jsonPath("$.changes[1].entityId").value(conflictId.toString()))
                .andExpect(jsonPath("$.changes[1].payload.text").value("stale edit"))
                .andExpect(jsonPath("$.changes[1].payload.documentVersionHash").value(DOCUMENT_HASH))
                .andExpect(jsonPath("$.changes[1].payload.anchorProfile").value("TEXT_V1"))
                .andExpect(jsonPath("$.changes[1].payload.anchorOrdinal").value(3))
                .andExpect(jsonPath("$.changes[1].payload.originalNoteId").value(note.toString()))
                .andExpect(jsonPath("$.changes[1].payload.baseRevision").value(1))
                .andExpect(jsonPath("$.changes[1].payload.sourceDeviceId").value(second.id().toString()))
                .andExpect(jsonPath("$.changes[1].payload.clientCreatedAt").value(clientTime.toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(response(pulled).path("changes").get(1).path("payload").path("createdAt").asText()).isNotBlank();

        String replay = mvc.perform(push(second, "http-note-conflict", stale))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedRevision").value(3))
                .andReturn().getResponse().getContentAsString();
        assertThat(response(replay).path("operationResults")).isEqualTo(response(acknowledged).path("operationResults"));
        mvc.perform(push(second, "http-note-new-key", stale))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedRevision").value(3))
                .andExpect(jsonPath("$.operationResults[0].targetEntityId").value(conflictId.toString()));
        mvc.perform(pull(first, null))
                .andExpect(status().isOk()).andExpect(jsonPath("$.serverRevision").value(3))
                .andExpect(jsonPath("$.changes.length()").value(3))
                .andExpect(jsonPath("$.changes[1].payload.text").value("winner"))
                .andExpect(jsonPath("$.changes[2].entityId").value(conflictId.toString()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.account_change_log WHERE account_id=?",
                Long.class, account)).isEqualTo(3L);
        assertThat(jdbc.queryForObject("SELECT payload->>'text' FROM identity_sync.sync_state " +
                "WHERE account_id=? AND entity_type='SHORT_NOTE' AND entity_id=?", String.class, account, note))
                .isEqualTo("winner");
    }

    private Device login(String login) throws Exception {
        UUID device = UUID.randomUUID();
        String result = mvc.perform(api(post(LOGIN), LOGIN, null).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new SyncContract.Login(login, PASSWORD, device, "test"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return new Device(device, response(result).path("accessToken").asText());
    }

    private String body(Device device, UUID note, long accountRevision, long noteRevision, String text,
            Instant clientTime) throws Exception {
        var payload = mapper.createObjectNode().put("documentVersionHash", DOCUMENT_HASH)
                .put("text", text).put("anchorProfile", "TEXT_V1").put("anchorOrdinal", 3);
        var operation = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE", note, "UPSERT",
                noteRevision, 1L, 2, payload, clientTime);
        return mapper.writeValueAsString(new SyncContract.Push(device.id(), 1L, accountRevision, List.of(operation)));
    }

    private MockHttpServletRequestBuilder push(Device device, String key, String body) {
        return api(post(PUSH), PUSH, device).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder pull(Device device, String cursor) {
        var request = api(get(PULL), PULL, device);
        return cursor == null ? request : request.param("cursor", cursor);
    }

    private MockHttpServletRequestBuilder api(MockHttpServletRequestBuilder request, String path, Device device) {
        request.servletPath(path).header("X-Contract-Version", "1");
        if (device != null) request.header("Authorization", "Bearer " + device.accessToken());
        return request;
    }

    private JsonNode response(String json) throws IOException {
        return mapper.readTree(json);
    }

    private record Device(UUID id, String accessToken) {}
}
