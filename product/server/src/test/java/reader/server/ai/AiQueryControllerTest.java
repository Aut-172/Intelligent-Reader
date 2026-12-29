package reader.server.ai;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AiQueryControllerTest {
    private final AiQueryController controller = new AiQueryController(
            mock(AiQueryService.class), new EvidenceValidator(), new ObjectMapper());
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
}
