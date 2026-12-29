package reader.server.taskaudit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TaskRepository {
    private final JdbcTemplate jdbc;

    TaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void enqueuePurge(Instant cutoff) {
        jdbc.update("""
            INSERT INTO task_audit.task (id, kind, dedupe_key, purge_before) VALUES (?, 'PURGE_AUDIT', ?, ?)
            ON CONFLICT (dedupe_key) DO NOTHING
            """, UUID.randomUUID(), "audit:" + cutoff, cutoff.atOffset(ZoneOffset.UTC));
    }

    @Transactional
    public Optional<Lease> claim() {
        jdbc.update("""
            WITH exhausted AS (
                UPDATE task_audit.task SET status='FAILED', failure_code='LEASE_EXHAUSTED', lease_token=NULL, lease_until=NULL
                WHERE status='RUNNING' AND attempts=3 AND lease_until <= clock_timestamp() RETURNING id
            )
            INSERT INTO task_audit.audit_event (action, resource_id) SELECT 'TASK_FAILED', id FROM exhausted
            """);
        UUID token = UUID.randomUUID();
        return jdbc.query("""
            UPDATE task_audit.task SET status='RUNNING', attempts=attempts+1, lease_token=?,
                lease_until=clock_timestamp()+interval '60 seconds', failure_code=NULL
            WHERE id = (
                SELECT id FROM task_audit.task WHERE attempts < 3 AND
                    ((status='QUEUED' AND run_after <= clock_timestamp()) OR
                     (status='RUNNING' AND lease_until <= clock_timestamp()))
                ORDER BY run_after, id LIMIT 1 FOR UPDATE SKIP LOCKED
            ) RETURNING id, purge_before
            """, (rows, index) -> new Lease(rows.getObject(1, UUID.class), token, rows.getObject(2, OffsetDateTime.class)), token)
            .stream().findFirst();
    }

    @Transactional
    public boolean complete(Lease lease) {
        int updated = jdbc.update("""
            UPDATE task_audit.task SET status='SUCCEEDED', lease_token=NULL, lease_until=NULL
            WHERE id=? AND status='RUNNING' AND lease_token=? AND lease_until > clock_timestamp()
            """, lease.id(), lease.token());
        if (updated == 0) return false;
        jdbc.update("DELETE FROM task_audit.audit_event WHERE occurred_at < ?", lease.cutoff());
        audit("TASK_SUCCEEDED", lease.id());
        return true;
    }

    @Transactional
    public void fail(Lease lease) {
        var status = jdbc.queryForList("""
            UPDATE task_audit.task SET status=CASE WHEN attempts=3 THEN 'FAILED' ELSE 'QUEUED' END,
                lease_token=NULL, lease_until=NULL, run_after=clock_timestamp()+interval '30 seconds'*attempts,
                failure_code='TASK_EXECUTION_FAILED'
            WHERE id=? AND status='RUNNING' AND lease_token=? AND lease_until > clock_timestamp() RETURNING status
            """, String.class, lease.id(), lease.token());
        if (status.contains("FAILED")) audit("TASK_FAILED", lease.id());
    }

    private void audit(String action, UUID resourceId) {
        jdbc.update("INSERT INTO task_audit.audit_event (action, resource_id) VALUES (?, ?)", action, resourceId);
    }

    public record Lease(UUID id, UUID token, OffsetDateTime cutoff) {}
}
