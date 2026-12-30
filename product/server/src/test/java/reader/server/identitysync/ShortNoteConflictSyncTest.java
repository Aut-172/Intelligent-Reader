package reader.server.identitysync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

    @Test
    void staleV2EditCreatesServerAuthoredConflictAndReplaysWithoutRewritingOriginal() {
        UUID account = newAccount();
        UUID note = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID peer = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        var create = v2(peer, note, 0, 0, "original", "TEXT_V1", 3);
        sync.push(account, session, peer, "v2-create", create);
        var cursor = sync.pull(account, session, null, 10).nextCursor();
        sync.push(account, session, device, "v2-edit-note", v2(device, note, 1, 1, "winner", "TEXT_V1", 3));

        var stale = v2(peer, note, 1, 1, "loser", "TEXT_V1", 3);
        var result = sync.push(account, session, peer, "v2-conflict", stale);
        UUID conflictId = stale.operations().getFirst().operationId();
        assertThat(result.confirmedRevision()).isEqualTo(3);
        assertThat(result.operationResults()).singleElement().satisfies(ack -> {
            assertThat(ack.revision()).isEqualTo(3);
            assertThat(ack.targetEntityType()).isEqualTo("SHORT_NOTE_CONFLICT");
            assertThat(ack.targetEntityId()).isEqualTo(conflictId);
        });
        assertThat(noteText(account, note)).isEqualTo("winner");
        assertThat(sync.pull(account, session, cursor, 10).changes()).hasSize(2).last().satisfies(change -> {
            assertThat(change.entityType()).isEqualTo("SHORT_NOTE_CONFLICT");
            assertThat(change.entityId()).isEqualTo(conflictId);
            assertThat(change.payload().get("text").asText()).isEqualTo("loser");
            assertThat(change.payload().get("originalNoteId").asText()).isEqualTo(note.toString());
            assertThat(change.payload().get("baseRevision").asLong()).isEqualTo(1);
            assertThat(change.payload().get("sourceDeviceId").asText()).isEqualTo(peer.toString());
            assertThat(change.payload().get("clientCreatedAt").asText())
                    .isEqualTo(stale.operations().getFirst().clientCreatedAt().toString());
            assertThat(change.payload().get("createdAt").asText()).isNotBlank();
            assertThat(change.deleted()).isFalse();
        });
        assertThat(sync.push(account, UUID.randomUUID(), peer, "v2-conflict", stale).operationResults())
                .isEqualTo(result.operationResults());
        assertThat(sync.push(account, session, peer, "v2-conflict-replay", stale).operationResults())
                .isEqualTo(result.operationResults());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.account_change_log WHERE account_id=?",
                Long.class, account)).isEqualTo(3);
        var forged = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE_CONFLICT", UUID.randomUUID(),
                "UPSERT", 0L, 1L, 2, stale.operations().getFirst().payload(), Instant.now());
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, peer, "forged-conflict",
                new SyncContract.Push(peer, 1L, 3L, List.of(forged))));
    }

    @Test
    void v2RequiresRealPriorAnchoredBaselineAndImmutableAnchor() {
        UUID account = newAccount();
        UUID note = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        sync.push(account, session, device, "anchor-create", v2(device, note, 0, 0, "first", "TEXT_V1", 2));
        sync.push(account, session, device, "anchor-edit", v2(device, note, 1, 1, "second", "TEXT_V1", 2));
        assertFailure("REVISION_CONFLICT", () -> sync.push(account, session, device, "zero-baseline",
                v2(device, note, 2, 0, "rogue", "TEXT_V1", 2)));
        assertFailure("REVISION_CONFLICT", () -> sync.push(account, session, device, "other-baseline",
                v2(device, note, 2, 99, "rogue", "TEXT_V1", 2)));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "changed-anchor",
                v2(device, note, 2, 1, "rogue", "TEXT_V1", 4)));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "changed-profile",
                v2(device, note, 2, 2, "rogue", "MARKDOWN_V1", 2)));
        assertThat(noteText(account, note)).isEqualTo("second");
    }

    @Test
    void v1CannotBypassV2AnchorOrResurrectAnyNoteTombstone() {
        UUID account = newAccount();
        UUID note = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        UUID progress = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        sync.push(account, session, device, "guard-create", v2(device, note, 0, 0, "anchored", "TEXT_V1", 1));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "guard-v1-edit",
                upsert(device, note, 1, 1, "downgrade")));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "guard-v1-delete",
                delete(device, note, 1, 1, 1)));
        sync.push(account, session, device, "guard-delete", delete(device, note, 1, 1, 2));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "guard-v1-revive",
                upsert(device, note, 2, 2, "resurrect")));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "guard-v2-revive",
                v2(device, note, 2, 2, "resurrect", "TEXT_V1", 1)));

        sync.push(account, session, device, "legacy-create", upsert(device, legacy, 2, 0, "legacy"));
        sync.push(account, session, device, "legacy-delete", delete(device, legacy, 3, 3, 1));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "legacy-revive",
                upsert(device, legacy, 4, 4, "resurrect")));
        assertFailure("PAYLOAD_NOT_ALLOWED", () -> sync.push(account, session, device, "legacy-anchor",
                v2(device, legacy, 4, 4, "resurrect", "TEXT_V1", 1)));

        var initial = new SyncContract.Operation(UUID.randomUUID(), "READING_PROGRESS", progress, "UPSERT", 0L,
                1L, 1, mapper.createObjectNode().put("documentVersionHash", DOCUMENT_HASH).put("progressPercent", 20), Instant.now());
        sync.push(account, session, device, "progress-create", new SyncContract.Push(device, 1L, 4L, List.of(initial)));
        var removal = new SyncContract.Operation(UUID.randomUUID(), "READING_PROGRESS", progress, "DELETE", 5L,
                1L, 1, mapper.createObjectNode(), Instant.now());
        sync.push(account, session, device, "progress-delete", new SyncContract.Push(device, 1L, 5L, List.of(removal)));
        var revived = new SyncContract.Operation(UUID.randomUUID(), "READING_PROGRESS", progress, "UPSERT", 6L,
                1L, 1, mapper.createObjectNode().put("documentVersionHash", DOCUMENT_HASH).put("progressPercent", 40), Instant.now());
        assertThat(sync.push(account, session, device, "progress-revive",
                new SyncContract.Push(device, 1L, 6L, List.of(revived))).confirmedRevision()).isEqualTo(7);
    }

    private UUID newAccount() {
        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_sync.account (id,login_name,password_hash) VALUES (?,?,?)",
                account, account.toString(), "unused-service-test-password-hash");
        return account;
    }

    private void assertFailure(String code, Runnable action) {
        assertThat(assertThrows(SyncFailure.class, action::run).code()).isEqualTo(code);
    }

    private SyncContract.Push v2(UUID device, UUID entity, long accountRevision, long entityRevision,
            String text, String profile, int ordinal) {
        ObjectNode payload = mapper.createObjectNode().put("documentVersionHash", DOCUMENT_HASH)
                .put("text", text).put("anchorProfile", profile).put("anchorOrdinal", ordinal);
        var operation = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE", entity, "UPSERT",
                entityRevision, 1L, 2, payload, Instant.now());
        return new SyncContract.Push(device, 1L, accountRevision, List.of(operation));
    }

    private SyncContract.Push delete(UUID device, UUID entity, long accountRevision, long entityRevision, int version) {
        var operation = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE", entity, "DELETE",
                entityRevision, 1L, version, mapper.createObjectNode(), Instant.now());
        return new SyncContract.Push(device, 1L, accountRevision, List.of(operation));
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
