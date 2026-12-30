package reader.server.identitysync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
    "reader.sync.cursor-secret=sync-revocation-test-cursor-secret-local-only", "reader.sync.enabled=true"
})
@AutoConfigureMockMvc
class SyncRevocationTest {
    private static final String PUSH = "/api/v1/sync/push";
    private static final String PULL = "/api/v1/sync/pull";
    private static final String REVOKE = "/api/v1/session/revoke-device";
    private static final String REFRESH = "/api/v1/session/refresh";
    private static final String LOGIN = "/api/v1/session/login";
    private static final String PASSWORD = "synthetic-device-revocation-password";
    private static EmbeddedPostgres postgres;

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private IdentityService identities;
    @Autowired private SyncService sync;
    @Autowired private ObjectMapper mapper;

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
    void completedRevocationRejectsOldCredentialsAndEvenPreviouslyAcknowledgedPushes() throws Exception {
        UUID account = UUID.randomUUID();
        String login = createAccount(account);
        Device writer = login(login);
        Device peer = login(login);
        Device foreign = login(createAccount(UUID.randomUUID()));
        UUID entity = UUID.randomUUID();
        String initial = pushBody(writer, entity, 0, 25);
        String accepted = mvc.perform(push(writer, "synthetic-progress", initial))
                .andExpect(status().isOk()).andExpect(jsonPath("$.confirmedRevision").value(1))
                .andReturn().getResponse().getContentAsString();
        String cursor = mapper.readTree(accepted).path("nextCursor").asText();

        mvc.perform(revoke(foreign, writer.id(), "foreign-revocation"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DEVICE_NOT_FOUND"));
        mvc.perform(push(writer, "synthetic-progress", initial))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nextCursor").value(cursor));

        String key = "synthetic-revocation";
        mvc.perform(revoke(peer, writer.id(), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revocationRevision").value(1));
        SyncFailure rejected = assertThrows(SyncFailure.class, () -> sync.pushFromSession(account,
                writer.tokens().accessToken(), "synthetic-progress", mapper.readValue(initial, SyncContract.Push.class)));
        assertThat(rejected.code()).isEqualTo("AUTH_REQUIRED");
        mvc.perform(push(writer, "synthetic-progress", initial))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        mvc.perform(push(writer, "synthetic-new-progress", pushBody(writer, entity, 1, 75)))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        mvc.perform(api(get(PULL).param("cursor", cursor), PULL, writer))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        mvc.perform(api(post(REFRESH), REFRESH, null).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new SyncContract.Refresh(
                        writer.tokens().sessionId(), writer.id(), writer.tokens().refreshToken()))))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
        mvc.perform(api(post(LOGIN), LOGIN, null).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new SyncContract.Login(login, PASSWORD, writer.id(), "test"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("DEVICE_REVOKED"));

        mvc.perform(revoke(peer, writer.id(), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revocationRevision").value(1));
        mvc.perform(revoke(peer, peer.id(), key))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mvc.perform(api(get(PULL), PULL, peer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.serverRevision").value(1)).andExpect(jsonPath("$.changes.length()").value(1))
                .andExpect(jsonPath("$.changes[0].entityId").value(entity.toString()))
                .andExpect(jsonPath("$.changes[0].payload.progressPercent").value(25));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.account_change_log WHERE account_id=?",
                Long.class, account)).isEqualTo(1L);
    }

    private String createAccount(UUID account) {
        String login = "synthetic-" + account;
        jdbc.update("INSERT INTO identity_sync.account(id,login_name,password_hash) VALUES (?,?,?)",
                account, login, BCrypt.hashpw(PASSWORD, BCrypt.gensalt(4)));
        return login;
    }

    private Device login(String login) {
        UUID device = UUID.randomUUID();
        return new Device(device, identities.login(new SyncContract.Login(login, PASSWORD, device, "test")));
    }

    private String pushBody(Device device, UUID entity, long revision, int percent) throws IOException {
        var payload = mapper.createObjectNode().put("documentVersionHash", "a".repeat(64))
                .put("progressPercent", percent);
        var update = new SyncContract.Operation(UUID.randomUUID(), "READING_PROGRESS", entity, "UPSERT",
                revision, 1L, 1, payload, Instant.now());
        return mapper.writeValueAsString(new SyncContract.Push(device.id(), 1L, revision, List.of(update)));
    }

    private MockHttpServletRequestBuilder push(Device device, String key, String body) {
        return api(post(PUSH), PUSH, device).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder revoke(Device actor, UUID target, String key) throws IOException {
        return api(post(REVOKE), REVOKE, actor).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(new SyncContract.Revoke(target)));
    }

    private static MockHttpServletRequestBuilder api(MockHttpServletRequestBuilder builder, String path, Device device) {
        builder.servletPath(path).header("X-Contract-Version", "1");
        if (device != null) builder.header("Authorization", "Bearer " + device.tokens().accessToken());
        return builder;
    }

    private record Device(UUID id, SyncContract.Tokens tokens) {}
}
