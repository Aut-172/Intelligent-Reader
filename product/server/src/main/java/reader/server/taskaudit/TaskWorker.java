package reader.server.taskaudit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Component
public class TaskWorker {
    private final TaskRepository tasks;
    private final int auditRetentionDays;

    TaskWorker(TaskRepository tasks, @Value("${reader.worker.audit-retention-days:0}") int auditRetentionDays) {
        if (auditRetentionDays < 0 || auditRetentionDays > 3650) throw new IllegalArgumentException("Invalid audit retention");
        this.tasks = tasks;
        this.auditRetentionDays = auditRetentionDays;
    }

    @Scheduled(fixedDelayString = "${reader.worker.delay-ms:5000}")
    void tick() {
        if (auditRetentionDays == 0) return;
        tasks.enqueuePurge(Instant.now().truncatedTo(ChronoUnit.DAYS).minus(auditRetentionDays, ChronoUnit.DAYS));
        tasks.claim().ifPresent(lease -> {
            try {
                tasks.complete(lease);
            } catch (DataAccessException failure) {
                tasks.fail(lease);
            }
        });
    }
}
