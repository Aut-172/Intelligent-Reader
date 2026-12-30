package reader.server.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.server.ResponseStatusException;
import jakarta.annotation.PreDestroy;

@Service
public class AiQueryService {
    private final AiResultRepository repository;
    private final ModelAdapter adapter;
    private final ObjectMapper mapper;
    private final boolean demoEnabled;
    private final DocumentResponsesAdapter liveAdapter;
    private final Clock clock = Clock.systemUTC();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.AbortPolicy());
    private final Map<UUID, FutureTask<Void>> tasks = new ConcurrentHashMap<>();

    @Autowired
    public AiQueryService(AiResultRepository repository, ModelAdapter adapter, ObjectMapper mapper,
                          @Value("${reader.ai.demo-enabled:false}") boolean demoEnabled,
                          DocumentResponsesAdapter liveAdapter) {
        this.repository = repository;
        this.adapter = adapter;
        this.mapper = mapper;
        this.demoEnabled = demoEnabled;
        this.liveAdapter = liveAdapter;
    }

    AiQueryService(AiResultRepository repository, ModelAdapter adapter, ObjectMapper mapper, boolean demoEnabled) {
        this(repository, adapter, mapper, demoEnabled, null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        repository.recoverInterrupted();
    }

    @Scheduled(fixedDelayString = "${reader.ai.cleanup-delay-ms:60000}")
    public void clearExpiredAnswers() {
        repository.clearExpiredAnswers();
    }

    @PreDestroy
    public void stop() {
        executor.shutdownNow().forEach(task -> ((FutureTask<?>) task).cancel(false));
    }

    public AiResultRepository.QueryRow create(String account, String key, EvidenceValidator.ValidatedQuery request) {
        if (request.live() ? liveAdapter == null || !liveAdapter.isReady() : !demoEnabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_NOT_CONFIGURED");
        }
        if (account.length() > 255 || key == null || key.isBlank() || key.length() > 128
                || !key.matches("[A-Za-z0-9_-]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY");
        }
        UUID id = UUID.randomUUID();
        Instant expiry = clock.instant().plusSeconds(3600);
        var task = new FutureTask<Void>(() -> generate(id, request), null) {
            @Override
            protected void done() {
                tasks.remove(id, this);
            }
        };
        tasks.put(id, task);
        try {
            if (repository.insert(id, account, key, request.clientRequestId(), request.requestDigest(), expiry)) {
                enqueue(id, task);
                return new AiResultRepository.QueryRow(id, account, request.clientRequestId(),
                        request.requestDigest(), "pending", null, null, 1, expiry);
            }
        } catch (RuntimeException exception) {
            task.cancel(false);
            throw exception;
        }
        task.cancel(false);
        AiResultRepository.QueryRow row = repository.byKey(account, key);
        if (row == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "RESULT_UNAVAILABLE");
        if (!row.expiresAt().isAfter(clock.instant())) {
            throw new ResponseStatusException(HttpStatus.GONE, "RESULT_EXPIRED");
        }
        if (!row.clientRequestId().equals(request.clientRequestId())
                || !MessageDigest.isEqual(row.requestDigest(), request.requestDigest())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        }
        return row;
    }

    private void enqueue(UUID id, FutureTask<Void> task) {
        if (task.isCancelled()) return;
        try {
            executor.execute(task);
            if (task.isCancelled()) executor.remove(task);
        } catch (java.util.concurrent.RejectedExecutionException exception) {
            task.cancel(false);
            repository.fail(id, "CAPACITY_EXCEEDED");
        }
    }

    private void generate(UUID id, EvidenceValidator.ValidatedQuery request) {
        if (!repository.start(id)) return;
        try {
            Map<String, Object> result = request.live() ? liveAdapter.generate(request) : adapter.generate(request);
            repository.complete(id, mapper.writeValueAsString(result));
        } catch (Exception exception) {
            repository.fail(id, "GENERATION_FAILED");
        }
    }

    public AiResultRepository.QueryRow get(String account, UUID id) {
        AiResultRepository.QueryRow row = repository.get(account, id);
        if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "QUERY_NOT_FOUND");
        if (!row.expiresAt().isAfter(clock.instant())) {
            throw new ResponseStatusException(HttpStatus.GONE, "RESULT_EXPIRED");
        }
        return row;
    }

    public Map<String, Object> view(AiResultRepository.QueryRow row) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("queryId", row.id());
        result.put("status", row.status());
        result.put("resultVersion", row.version());
        result.put("expiresAt", row.expiresAt());
        if (row.answerJson() != null) {
            try {
                result.put("answerSchema", mapper.readTree(row.answerJson()));
            } catch (JsonProcessingException exception) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "RESULT_CORRUPT");
            }
        }
        if (row.errorClass() != null) result.put("errorClass", row.errorClass());
        return result;
    }

    public Map<String, Object> cancel(String account, UUID id) {
        AiResultRepository.QueryRow before = get(account, id);
        repository.cancel(account, id);
        AiResultRepository.QueryRow after = get(account, id);
        if ("cancelled".equals(after.status())) {
            FutureTask<Void> task = tasks.get(id);
            if (task != null) {
                task.cancel(true);
                executor.remove(task);
            }
        }
        return Map.of("queryId", id, "status", after.status(),
                "cancelRequested", "cancelled".equals(after.status()),
                "finalAlreadyAvailable", "completed".equals(before.status()) || "completed".equals(after.status()));
    }
}
