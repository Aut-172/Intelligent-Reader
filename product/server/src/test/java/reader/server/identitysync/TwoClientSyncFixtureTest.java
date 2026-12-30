package reader.server.identitysync;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "READER_SYNC_FIXTURE_DIR", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1", "reader.sync.enabled=true", "reader.ai.demo-enabled=false",
    "reader.worker.audit-retention-days=0",
    "reader.sync.cursor-secret=two-client-sync-fixture-local-only-cursor-secret"
})
@DirtiesContext
class TwoClientSyncFixtureTest {
    private static EmbeddedPostgres postgres;

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private IdentityService identities;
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
    void exposesTwoSyntheticSessionsUntilClientFinishes() throws Exception {
        Path directory = Path.of(System.getenv("READER_SYNC_FIXTURE_DIR"));
        Path ready = directory.resolve("ready.json");
        Path temporary = directory.resolve("ready.tmp");
        Path done = directory.resolve("done");
        Path epochRequest = directory.resolve("advance-epoch.request");
        Path epochResponse = directory.resolve("advance-epoch.response");
        assertThat(directory).isDirectory();
        assertThat(ready).doesNotExist();
        assertThat(done).doesNotExist();
        UUID account = UUID.randomUUID();
        String login = "synthetic-" + account;
        String password = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO identity_sync.account(id,login_name,password_hash) VALUES (?,?,?)",
                account, login, BCrypt.hashpw(password, BCrypt.gensalt(4)));
        var fixture = Map.of("origin", "http://127.0.0.1:" + port,
                "first", session(login, password), "second", session(login, password));

        Files.write(temporary, mapper.writeValueAsBytes(fixture), StandardOpenOption.CREATE_NEW);
        boolean published = false;
        try {
            Files.move(temporary, ready, StandardCopyOption.ATOMIC_MOVE);
            published = true;
            long started = System.nanoTime();
            boolean advanced = false;
            while (!Files.isRegularFile(done) && System.nanoTime() - started < Duration.ofMinutes(3).toNanos()) {
                if (!advanced && Files.isRegularFile(epochRequest)) {
                    assertThat(Files.readString(epochRequest)).isEqualTo("advance");
                    advanceEpochPreservingHistory(account);
                    Path response = directory.resolve("advance-epoch.response.tmp");
                    Files.writeString(response, "2", StandardOpenOption.CREATE_NEW);
                    Files.move(response, epochResponse, StandardCopyOption.ATOMIC_MOVE);
                    advanced = true;
                }
                Thread.sleep(100);
            }
            assertThat(done).as("Windows test did not signal completion").isRegularFile();
            assertThat(Files.readString(done)).as("Windows HTTP sync scenario").isEqualTo("passed");
            assertThat(advanced).as("Fixture epoch advance was requested and acknowledged").isTrue();
        } finally {
            if (published) Files.deleteIfExists(ready);
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(directory.resolve("advance-epoch.tmp"));
            Files.deleteIfExists(epochRequest);
            Files.deleteIfExists(directory.resolve("advance-epoch.response.tmp"));
            Files.deleteIfExists(epochResponse);
        }
    }

    private void advanceEpochPreservingHistory(UUID account) {
        assertThat(jdbc.queryForObject("SELECT sync_epoch FROM identity_sync.account WHERE id=?", Long.class, account))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT revision FROM identity_sync.account WHERE id=?", Long.class, account))
                .isEqualTo(4L);
        assertThat(count("identity_sync.account_change_log", account)).isEqualTo(4L);
        assertThat(count("identity_sync.sync_state", account)).isEqualTo(2L);
        assertThat(count("identity_sync.tombstone", account)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT revision FROM identity_sync.tombstone WHERE account_id=?", Long.class, account))
                .isEqualTo(3L);
        assertThat(jdbc.update("UPDATE identity_sync.account SET sync_epoch=sync_epoch+1 " +
                "WHERE id=? AND sync_epoch=1 AND revision=4", account)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sync_epoch FROM identity_sync.account WHERE id=?", Long.class, account))
                .isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT revision FROM identity_sync.account WHERE id=?", Long.class, account))
                .isEqualTo(4L);
        assertThat(count("identity_sync.account_change_log", account)).isEqualTo(4L);
        assertThat(count("identity_sync.sync_state", account)).isEqualTo(2L);
        assertThat(count("identity_sync.tombstone", account)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT revision FROM identity_sync.tombstone WHERE account_id=?", Long.class, account))
                .isEqualTo(3L);
    }

    private long count(String table, UUID account) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE account_id=?", Long.class, account);
    }

    private Map<String, String> session(String login, String password) {
        UUID device = UUID.randomUUID();
        var tokens = identities.login(new SyncContract.Login(login, password, device, "sync-fixture"));
        return Map.of("deviceId", device.toString(), "sessionId", tokens.sessionId().toString(),
                "accessToken", tokens.accessToken());
    }
}
