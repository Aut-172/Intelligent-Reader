package reader.server.identitysync;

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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "reader.sync.cursor-secret=short-note-conflict-test-cursor-secret-local-only", "reader.sync.enabled=true"
})
class ShortNoteConflictSyncTest {
    private static EmbeddedPostgres postgres;
    private static final String DOCUMENT_HASH = "a".repeat(64);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SyncService sync;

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
    void stalePeerCannotOverwriteNoteButCanExplicitlySaveItsEditAsAnotherEntity() {
        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_sync.account (id,login_name,password_hash) VALUES (?,?,?)",
                account, account.toString(), "unused-service-test-password-hash");
        UUID note = UUID.randomUUID();
        UUID copy = UUID.randomUUID();
        UUID firstSession = UUID.randomUUID();
        UUID firstDevice = UUID.randomUUID();
        UUID secondSession = UUID.randomUUID();
        UUID secondDevice = UUID.randomUUID();

        assertThat(sync.push(account, firstSession, firstDevice, "create-note",
                upsert(firstDevice, note, 0, 0, "Synthetic original")).confirmedRevision()).isEqualTo(1);
        var firstView = sync.pull(account, firstSession, null, 10);
        var secondView = sync.pull(account, secondSession, null, 10);
        assertThat(firstView.changes()).singleElement().satisfies(change -> {
            assertThat(change.entityId()).isEqualTo(note);
            assertThat(change.payload().get("text").asText()).isEqualTo("Synthetic original");
        });
        assertThat(secondView.changes()).isEqualTo(firstView.changes());

        assertThat(sync.push(account, firstSession, firstDevice, "first-edit",
                upsert(firstDevice, note, 1, 1, "Synthetic first edit")).confirmedRevision()).isEqualTo(2);
        var staleEdit = upsert(secondDevice, note, 1, 1, "Synthetic second edit");
        var failure = assertThrows(SyncFailure.class, () -> sync.push(account, secondSession, secondDevice,
                "second-edit", staleEdit));
        assertThat(failure.code()).isEqualTo("REVISION_CONFLICT");
        assertThat(failure.status()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(jdbc.queryForObject("SELECT revision FROM identity_sync.account WHERE id=?", Long.class, account))
                .isEqualTo(2L);
        assertThat(noteText(account, note)).isEqualTo("Synthetic first edit");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.account_change_log WHERE account_id=?",
                Long.class, account)).isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.sync_state " +
                "WHERE account_id=? AND entity_type='SHORT_NOTE'", Long.class, account)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.idempotency_result " +
                "WHERE account_id=? AND operation_id=?", Long.class, account, staleEdit.operations().getFirst().operationId()))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.push_request_result " +
                "WHERE account_id=? AND request_key=?", Long.class, account, "second-edit")).isZero();

        assertThat(sync.pull(account, secondSession, secondView.nextCursor(), 10).changes())
                .singleElement().satisfies(change -> {
                    assertThat(change.entityId()).isEqualTo(note);
                    assertThat(change.revision()).isEqualTo(2);
                    assertThat(change.payload().get("text").asText()).isEqualTo("Synthetic first edit");
                });

        assertThat(sync.push(account, secondSession, secondDevice, "explicit-copy",
                upsert(secondDevice, copy, 2, 0, "Synthetic second edit")).confirmedRevision()).isEqualTo(3);
        assertThat(sync.pull(account, firstSession, firstView.nextCursor(), 10).changes())
                .extracting(SyncContract.Change::entityId).containsExactly(note, copy);
        assertThat(noteText(account, note)).isEqualTo("Synthetic first edit");
        assertThat(noteText(account, copy)).isEqualTo("Synthetic second edit");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.sync_state " +
                "WHERE account_id=? AND entity_type='SHORT_NOTE'", Long.class, account)).isEqualTo(2L);
    }

    private String noteText(UUID account, UUID entity) {
        return jdbc.queryForObject("SELECT payload->>'text' FROM identity_sync.sync_state " +
                "WHERE account_id=? AND entity_type='SHORT_NOTE' AND entity_id=?", String.class, account, entity);
    }

    private SyncContract.Push upsert(UUID device, UUID entity, long accountRevision, long entityRevision, String text) {
        var operation = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE", entity, "UPSERT",
                entityRevision, 1L, 1, mapper.createObjectNode().put("documentVersionHash", DOCUMENT_HASH)
                        .put("text", text), Instant.now());
        return new SyncContract.Push(device, 1L, accountRevision, List.of(operation));
    }
}
