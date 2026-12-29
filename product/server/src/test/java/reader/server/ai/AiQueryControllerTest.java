package reader.server.ai;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AiQueryControllerTest {
    private final AiQueryService service = mock(AiQueryService.class);
    private final AiQueryController controller = new AiQueryController(
            service, new EvidenceValidator(), new ObjectMapper());
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

    @AfterEach
    void shutdown() {
        controller.stop();
    }

    @Test
    void requiresPrincipalBeforeQueryLookup() throws Exception {
        mvc.perform(get("/api/v1/ai/queries/" + UUID.randomUUID())).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsLargeBodyBeforeParsingOrPersistence() throws Exception {
        mvc.perform(post("/api/v1/ai/queries").principal(() -> "account-a")
                .contentType("application/json").content("x".repeat(8193)))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void requiresIdempotencyKeyForCancel() throws Exception {
        mvc.perform(post("/api/v1/ai/queries/" + UUID.randomUUID() + "/cancel")
                .principal(() -> "account-a")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsMalformedQueryIdBeforeServiceAccess() throws Exception {
        String base = "/api/v1/ai/queries/not-a-uuid";

        mvc.perform(get(base).principal(() -> "account-a"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(base + "/cancel").principal(() -> "account-a")
                        .header("Idempotency-Key", "cancel-1"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(base + "/events").principal(() -> "account-a")
                        .header("Last-Event-ID", "0").accept("text/event-stream"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsUnsupportedLastEventIdBeforeOpeningStream() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.get("account-a", id)).thenReturn(row(id, "pending", 1));

        mvc.perform(get("/api/v1/ai/queries/" + id + "/events").principal(() -> "account-a")
                        .header("Last-Event-ID", "4").accept("text/event-stream"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void exposesRetryAfterOnlyForPendingOrRunningPolls() throws Exception {
        UUID pendingId = UUID.randomUUID();
        AiResultRepository.QueryRow pending = row(pendingId, "pending", 1);
        when(service.get("account-a", pendingId)).thenReturn(pending);
        when(service.view(pending)).thenReturn(view(pending));

        mvc.perform(get("/api/v1/ai/queries/" + pendingId).principal(() -> "account-a"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"));

        UUID completedId = UUID.randomUUID();
        AiResultRepository.QueryRow completed = row(completedId, "completed", 3);
        when(service.get("account-a", completedId)).thenReturn(completed);
        when(service.view(completed)).thenReturn(view(completed));

        mvc.perform(get("/api/v1/ai/queries/" + completedId).principal(() -> "account-a"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void doesNotOpenSseForAnotherAccount() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.get("account-b", id))
                .thenThrow(new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "QUERY_NOT_FOUND"));

        mvc.perform(get("/api/v1/ai/queries/" + id + "/events").principal(() -> "account-b")
                        .accept("text/event-stream"))
                .andExpect(status().isNotFound());
    }

    private static AiResultRepository.QueryRow row(UUID id, String status, int version) {
        return new AiResultRepository.QueryRow(id, "account-a", "request-1", new byte[32], status,
                null, null, version, Instant.now().plusSeconds(60));
    }

    private static Map<String, Object> view(AiResultRepository.QueryRow row) {
        return Map.of("queryId", row.id(), "status", row.status(), "resultVersion", row.version(),
                "expiresAt", row.expiresAt());
    }
}
