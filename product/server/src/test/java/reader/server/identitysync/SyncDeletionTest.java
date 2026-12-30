package reader.server.identitysync;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "reader.sync.cursor-secret=sync-deletion-test-cursor-secret-local-only", "reader.sync.enabled=true"
})
class SyncDeletionTest {
    private static EmbeddedPostgres postgres;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SyncService sync;
    @Autowired private SyncCursor cursors;
    @Autowired private IdentityService identities;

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
    void propagatesDeletionAndDoesNotReviveItOnReplayOrStaleEdit() {
        UUID account = newAccount(jdbc);
        UUID entity = UUID.randomUUID();
        var writer = peer();
        var offlinePeer = peer();
        var create = upsert(writer, entity, 0, 1);
        var created = sync.push(account, writer.session(), writer.device(), "create-note", create);
        var beforeDelete = sync.pull(account, offlinePeer.session(), null, 1);
        assertThat(beforeDelete.changes()).singleElement().satisfies(change -> {
            assertThat(change.entityId()).isEqualTo(entity);
            assertThat(change.revision()).isEqualTo(1);
            assertThat(change.deleted()).isFalse();
        });

        delete(sync, account, writer, entity);
        assertThat(sync.push(account, writer.session(), writer.device(), "create-note", create)).isEqualTo(created);
        assertConflict("REVISION_CONFLICT", () -> sync.push(account, offlinePeer.session(), offlinePeer.device(),
                "offline-edit", upsert(offlinePeer, entity, 1, 1)));

        var afterDelete = sync.pull(account, offlinePeer.session(), beforeDelete.nextCursor(), 1);
        assertDeletion(afterDelete, entity);
        assertThat(sync.pull(account, offlinePeer.session(), afterDelete.nextCursor(), 1).changes()).isEmpty();
        assertRetained(jdbc, account, entity);
    }

    @Test
    void replayInANewSessionKeepsAcknowledgementAndIssuesAUsableCursor() {
        UUID account = newAccount(jdbc);
        UUID entity = UUID.randomUUID();
        var writer = peer();
        var newSession = UUID.randomUUID();
        var request = upsert(writer, entity, 0, 1);
        var first = sync.push(account, writer.session(), writer.device(), "create-note", request);

        var oldCursorFailure = assertThrows(SyncFailure.class,
                () -> sync.pull(account, newSession, first.nextCursor(), 1));
        assertThat(oldCursorFailure.code()).isEqualTo("CURSOR_ACCOUNT_MISMATCH");
        assertThat(oldCursorFailure.status()).isEqualTo(HttpStatus.FORBIDDEN);

        var replay = sync.push(account, newSession, writer.device(), "create-note", request);
        assertThat(replay.operationResults()).isEqualTo(first.operationResults());
        assertThat(replay.confirmedRevision()).isEqualTo(first.confirmedRevision());
        assertThat(replay.nextCursor()).isNotEqualTo(first.nextCursor());
        assertThat(sync.push(account, newSession, writer.device(), "create-note", request)).isEqualTo(replay);

        var batch = sync.pull(account, newSession, replay.nextCursor(), 1);
        assertThat(batch.serverRevision()).isEqualTo(1);
        assertThat(batch.changes()).extracting(SyncContract.Change::entityId).containsExactly(entity);
        assertThat(sync.pull(account, newSession, batch.nextCursor(), 1).changes()).isEmpty();
    }

    @Test
    void concurrentSessionsReplayOneCommittedPush() throws Exception {
        UUID account = newAccount(jdbc);
        UUID entity = UUID.randomUUID();
        var writer = peer();
        var secondSession = UUID.randomUUID();
        var request = upsert(writer, entity, 0, 1);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var callers = Executors.newFixedThreadPool(2);
        SyncContract.PushResult first;
        SyncContract.PushResult second;
        try {
            var firstCall = callers.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("First push was not released");
                return sync.push(account, writer.session(), writer.device(), "concurrent-note", request);
            });
            var secondCall = callers.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Second push was not released");
                return sync.push(account, secondSession, writer.device(), "concurrent-note", request);
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            first = firstCall.get(10, TimeUnit.SECONDS);
            second = secondCall.get(10, TimeUnit.SECONDS);
        } finally {
            callers.shutdownNow();
        }

        assertThat(first.operationResults()).containsExactly(
                new SyncContract.OperationResult(request.operations().getFirst().operationId(), 1));
        assertThat(second.operationResults()).isEqualTo(first.operationResults());
        assertThat(first.confirmedRevision()).isEqualTo(1);
        assertThat(second.confirmedRevision()).isEqualTo(1);
        var firstPull = sync.pull(account, writer.session(), first.nextCursor(), 100);
        var secondPull = sync.pull(account, secondSession, second.nextCursor(), 100);
        assertThat(firstPull.serverRevision()).isEqualTo(1);
        assertThat(firstPull.changes()).extracting(SyncContract.Change::entityId).containsExactly(entity);
        assertThat(secondPull.changes()).isEqualTo(firstPull.changes());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.push_request_result WHERE account_id=?",
                Long.class, account)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.idempotency_result WHERE account_id=?",
                Long.class, account)).isEqualTo(1);
    }

    @Test
    void rollsBackDeletionWhenALaterOperationConflicts() {
        UUID account = newAccount(jdbc);
        UUID entity = UUID.randomUUID();
        var writer = peer();
        sync.push(account, writer.session(), writer.device(), "create-note", upsert(writer, entity, 0, 1));
        var beforeDelete = sync.pull(account, writer.session(), null, 1);
        var deletion = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE", entity, "DELETE", 1L, 1L,
                1, null, Instant.now());
        var conflictingEdit = upsert(writer, UUID.randomUUID(), 1, 1).operations().getFirst();
        var mixed = new SyncContract.Push(writer.device(), 1L, 1L, List.of(deletion, conflictingEdit));

        assertConflict("REVISION_CONFLICT", () -> sync.push(account, writer.session(), writer.device(),
                "mixed-delete", mixed));

        var unchanged = sync.pull(account, writer.session(), beforeDelete.nextCursor(), 1);
        assertThat(unchanged.serverRevision()).isEqualTo(1);
        assertThat(unchanged.changes()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT deleted FROM identity_sync.sync_state WHERE account_id=? AND entity_id=?",
                Boolean.class, account, entity)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.tombstone WHERE account_id=?",
                Long.class, account)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_sync.idempotency_result WHERE account_id=? AND operation_id=?",
                Long.class, account, deletion.operationId())).isZero();

        var corrected = new SyncContract.Push(writer.device(), 1L, 1L, List.of(deletion));
        var accepted = sync.push(account, writer.session(), writer.device(), "mixed-delete", corrected);
        assertThat(accepted.confirmedRevision()).isEqualTo(2);
        assertThat(sync.push(account, writer.session(), writer.device(), "mixed-delete", corrected)).isEqualTo(accepted);
        assertDeletion(sync.pull(account, writer.session(), beforeDelete.nextCursor(), 1), entity);
        assertRetained(jdbc, account, entity);
    }

    @Test
    void oldEpochRequiresRebaseAndReplayStillDeliversTheDeletion() {
        UUID account = newAccount(jdbc);
        UUID entity = UUID.randomUUID();
        var writer = peer();
        var offlinePeer = peer();
        sync.push(account, writer.session(), writer.device(), "create-note", upsert(writer, entity, 0, 1));
        var beforeDelete = sync.pull(account, offlinePeer.session(), null, 1);
        delete(sync, account, writer, entity);
        jdbc.update("UPDATE identity_sync.account SET sync_epoch=2 WHERE id=?", account);

        assertConflict("REBASE_REQUIRED", () -> sync.pull(account, offlinePeer.session(), beforeDelete.nextCursor(), 1));
        assertConflict("EPOCH_MISMATCH", () -> sync.push(account, offlinePeer.session(), offlinePeer.device(),
                "offline-edit", upsert(offlinePeer, entity, 1, 1)));
        var firstPage = sync.pull(account, offlinePeer.session(), null, 1);
        assertThat(firstPage.syncEpoch()).isEqualTo(2);
        assertThat(firstPage.changes()).extracting(SyncContract.Change::deleted).containsExactly(false);
        assertDeletion(sync.pull(account, offlinePeer.session(), firstPage.nextCursor(), 1), entity);
        assertConflict("REVISION_CONFLICT", () -> sync.push(account, offlinePeer.session(), offlinePeer.device(),
                "restamped-edit", upsert(offlinePeer, entity, 1, 2)));
        assertRetained(jdbc, account, entity);
    }

    @Test
    void advancingTheEpochAfterRestoreDoesNotRecoverMissingDeletions() throws IOException {
        String recoveryCheck = Files.readString(Path.of("ops", "sync-recovery-check.sql"));
        jdbc.execute("CREATE DATABASE sync_recovery_source TEMPLATE template0");
        var sourceData = recoveryDatabase("sync_recovery_source");
        Flyway.configure().dataSource(sourceData).load().migrate();
        var sourceJdbc = new JdbcTemplate(sourceData);
        var sourceTransactions = new TransactionTemplate(new DataSourceTransactionManager(sourceData));
        var source = new SyncService(sourceJdbc, mapper, cursors, new IdentityService(sourceJdbc, sourceTransactions), true);
        UUID account = newAccount(sourceJdbc);
        UUID entity = UUID.randomUUID();
        var writer = peer();
        var offlinePeer = peer();
        sourceTransactions.executeWithoutResult(status -> source.push(account, writer.session(), writer.device(),
                "create-note", upsert(writer, entity, 0, 1)));
        var oldCursor = source.pull(account, offlinePeer.session(), null, 1).nextCursor();
        jdbc.execute("CREATE DATABASE sync_recovery_before TEMPLATE sync_recovery_source");
        sourceTransactions.executeWithoutResult(status -> delete(source, account, writer, entity));
        jdbc.execute("CREATE DATABASE sync_recovery_after TEMPLATE sync_recovery_source");

        var beforeJdbc = new JdbcTemplate(recoveryDatabase("sync_recovery_before"));
        beforeJdbc.update("UPDATE identity_sync.account SET sync_epoch=2 WHERE id=?", account);
        var before = new SyncService(beforeJdbc, mapper, cursors, identities, true);
        assertConflict("REBASE_REQUIRED", () -> before.pull(account, offlinePeer.session(), oldCursor, 1));
        var incompleteHistory = before.pull(account, offlinePeer.session(), null, 100);
        assertThat(incompleteHistory.serverRevision()).isEqualTo(1);
        assertThat(incompleteHistory.changes()).singleElement().satisfies(change -> {
            assertThat(change.entityId()).isEqualTo(entity);
            assertThat(change.deleted()).isFalse();
        });
        assertThat(beforeJdbc.queryForObject("SELECT count(*) FROM identity_sync.tombstone WHERE account_id=? AND entity_id=?",
                Long.class, account, entity)).isZero();
        assertThat(beforeJdbc.queryForMap(recoveryCheck).values()).containsOnly(0L);

        var afterJdbc = new JdbcTemplate(recoveryDatabase("sync_recovery_after"));
        afterJdbc.update("UPDATE identity_sync.account SET sync_epoch=2 WHERE id=?", account);
        var after = new SyncService(afterJdbc, mapper, cursors, identities, true);
        assertConflict("REBASE_REQUIRED", () -> after.pull(account, offlinePeer.session(), oldCursor, 1));
        var firstPage = after.pull(account, offlinePeer.session(), null, 1);
        assertThat(firstPage.syncEpoch()).isEqualTo(2);
        assertDeletion(after.pull(account, offlinePeer.session(), firstPage.nextCursor(), 1), entity);
        assertRetained(afterJdbc, account, entity);
        assertThat(afterJdbc.queryForMap(recoveryCheck).values()).containsOnly(0L);

        afterJdbc.update("DELETE FROM identity_sync.account_change_log WHERE account_id=? AND revision=1", account);
        afterJdbc.update("DELETE FROM identity_sync.tombstone WHERE account_id=? AND entity_id=?", account, entity);
        assertThat(afterJdbc.queryForMap(recoveryCheck))
                .containsEntry("history_violations", 1L)
                .containsEntry("state_violations", 0L)
                .containsEntry("tombstone_violations", 1L)
                .containsEntry("deletion_payload_violations", 0L);
        afterJdbc.update("UPDATE identity_sync.account_change_log SET payload = ?::jsonb " +
                "WHERE account_id=? AND revision=2", mapper.createObjectNode().put("test", true).toString(), account);
        assertThat(afterJdbc.queryForMap(recoveryCheck))
                .containsEntry("state_violations", 1L).containsEntry("deletion_payload_violations", 1L);
    }

    private static DriverManagerDataSource recoveryDatabase(String database) {
        return new DriverManagerDataSource(postgres.getJdbcUrl("postgres", database), "postgres", "");
    }

    private static UUID newAccount(JdbcTemplate jdbc) {
        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_sync.account (id,login_name,password_hash) VALUES (?,?,?)",
                account, account.toString(), "unused-service-test-password-hash");
        return account;
    }

    private SyncContract.Push upsert(Peer peer, UUID entity, long revision, long epoch) {
        return new SyncContract.Push(peer.device(), epoch, revision, List.of(new SyncContract.Operation(
                UUID.randomUUID(), "SHORT_NOTE", entity, "UPSERT", revision, epoch, 1,
                mapper.createObjectNode().put("documentVersionHash", "a".repeat(64)).put("text", "Synthetic note"),
                Instant.now())));
    }

    private static void delete(SyncService sync, UUID account, Peer peer, UUID entity) {
        var operation = new SyncContract.Operation(UUID.randomUUID(), "SHORT_NOTE", entity, "DELETE", 1L, 1L,
                1, null, Instant.now());
        var result = sync.push(account, peer.session(), peer.device(), "delete-note",
                new SyncContract.Push(peer.device(), 1L, 1L, List.of(operation)));
        assertThat(result.confirmedRevision()).isEqualTo(2);
    }

    private static void assertDeletion(SyncContract.ChangeBatch batch, UUID entity) {
        assertThat(batch.serverRevision()).isEqualTo(2);
        assertThat(batch.changes()).singleElement().satisfies(change -> {
            assertThat(change.entityType()).isEqualTo("SHORT_NOTE");
            assertThat(change.entityId()).isEqualTo(entity);
            assertThat(change.revision()).isEqualTo(2);
            assertThat(change.deleted()).isTrue();
            assertThat(change.payload()).isEqualTo(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
        });
    }

    private static void assertRetained(JdbcTemplate jdbc, UUID account, UUID entity) {
        assertThat(jdbc.queryForObject("SELECT revision FROM identity_sync.tombstone WHERE account_id=? AND entity_id=?",
                Long.class, account, entity)).isEqualTo(2L);
    }

    private static void assertConflict(String code, Runnable action) {
        var failure = assertThrows(SyncFailure.class, action::run);
        assertThat(failure.code()).isEqualTo(code);
        assertThat(failure.status()).isEqualTo(HttpStatus.CONFLICT);
    }

    private static Peer peer() { return new Peer(UUID.randomUUID(), UUID.randomUUID()); }

    private record Peer(UUID session, UUID device) {}
}
