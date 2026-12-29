package reader.server.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.Principal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import jakarta.annotation.PreDestroy;

@RestController
@RequestMapping("/api/v1/ai/queries")
public class AiQueryController {
    private final AiQueryService service;
    private final EvidenceValidator validator;
    private final ObjectMapper mapper;
    private final ScheduledExecutorService streams = Executors.newScheduledThreadPool(2);
    private final AtomicInteger activeStreams = new AtomicInteger();

    public AiQueryController(AiQueryService service, EvidenceValidator validator, ObjectMapper mapper) {
        this.service = service;
        this.validator = validator;
        this.mapper = mapper;
    }

    @PreDestroy
    public void stop() {
        streams.shutdownNow();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> create(HttpServletRequest request, Principal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        String account = account(principal);
        if (request.getContentLengthLong() > 8192) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        JsonNode body;
        try {
            byte[] bytes = request.getInputStream().readNBytes(8193);
            if (bytes.length > 8192) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            try (JsonParser parser = mapper.getFactory().createParser(bytes)) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                body = mapper.readTree(parser);
                if (parser.nextToken() != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
            }
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_JSON");
        }
        AiResultRepository.QueryRow row = service.create(account, key, validator.validate(body));
        String resultUrl = "/api/v1/ai/queries/" + row.id();
        return ResponseEntity.accepted().body(Map.of("queryId", row.id(), "status", row.status(),
                "streamUrl", resultUrl + "/events", "resultUrl", resultUrl, "expiresAt", row.expiresAt()));
    }

    @GetMapping("/{queryId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String queryId, Principal principal) {
        AiResultRepository.QueryRow row = service.get(account(principal), id(queryId));
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        if (row.status().equals("pending") || row.status().equals("running")) {
            response.header(HttpHeaders.RETRY_AFTER, "1");
        }
        return response.body(service.view(row));
    }

    @PostMapping("/{queryId}/cancel")
    public Map<String, Object> cancel(@PathVariable String queryId, Principal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        String account = account(principal);
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY");
        }
        return service.cancel(account, id(queryId));
    }

    @GetMapping(value = "/{queryId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String queryId, Principal principal,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        String account = account(principal);
        UUID id = id(queryId);
        service.get(account, id);
        int last = 0;
        if (lastEventId != null) {
            if (!lastEventId.matches("[0-3]")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_EVENT_ID");
            last = Integer.parseInt(lastEventId);
        }
        if (activeStreams.incrementAndGet() > 64) {
            activeStreams.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "STREAM_CAPACITY");
        }
        SseEmitter emitter = new SseEmitter(15000L);
        AtomicInteger cursor = new AtomicInteger(last);
        AtomicBoolean released = new AtomicBoolean();
        AtomicReference<ScheduledFuture<?>> task = new AtomicReference<>();
        Runnable close = () -> {
            if (released.compareAndSet(false, true)) activeStreams.decrementAndGet();
            ScheduledFuture<?> future = task.get();
            if (future != null) future.cancel(false);
        };
        emitter.onCompletion(close);
        emitter.onTimeout(() -> { close.run(); emitter.complete(); });
        emitter.onError(error -> close.run());
        task.set(streams.scheduleWithFixedDelay(() -> {
            if (released.get()) return;
            try {
                AiResultRepository.QueryRow row = service.get(account, id);
                if (row.version() > cursor.get()) {
                    String event = switch (row.status()) {
                        case "pending" -> "query.accepted";
                        case "running" -> "generation.status";
                        case "completed" -> "generation.completed";
                        default -> "generation.failed";
                    };
                    Map<String, Object> data = new java.util.LinkedHashMap<>();
                    data.put("queryId", id);
                    data.put("eventId", row.version());
                    data.put("status", row.status());
                    data.put("resultVersion", row.version());
                    if (row.errorClass() != null) {
                        data.put("errorClass", row.errorClass());
                        data.put("retryable", false);
                    }
                    emitter.send(SseEmitter.event().id(Integer.toString(row.version())).name(event).data(data));
                    cursor.set(row.version());
                }
                if (row.version() == 3) { close.run(); emitter.complete(); }
            } catch (Exception exception) {
                close.run();
                emitter.complete();
            }
        }, 0, 250, TimeUnit.MILLISECONDS));
        if (released.get()) close.run();
        return emitter;
    }

    private String account(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED");
        }
        return principal.getName();
    }

    private UUID id(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_QUERY_ID");
        }
    }
}
