package reader.server.ai;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PilotAdminControllerTest {
    private final PilotAdminService service = mock(PilotAdminService.class);
    private final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new PilotAdminController(service)).build();

    @Test
    void rejectsUnauthenticatedAndNonLocalRequestsBeforePreviewOrRun() throws Exception {
        mvc.perform(post("/internal/pilot/preview").with(request -> {
            request.setRemoteAddr("192.0.2.1"); return request;
        })).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("PILOT_CLOSED"));
        mvc.perform(post("/internal/pilot/run").contentType(MediaType.APPLICATION_JSON)
                .content("{\"attemptId\":\"" + UUID.randomUUID() + "\",\"acknowledgement\":\"yes\"}"))
                .andExpect(status().isForbidden());
        verify(service, never()).preview();
        verify(service, never()).run(any(), any());
        verify(service, never()).budget();
    }

    @Test
    void returnsOnlyTheFixedSampleAndExplicitGate() throws Exception {
        String secret = "local-operator-secret";
        when(service.authorized("127.0.0.1", secret)).thenReturn(true);
        when(service.budget()).thenReturn(new SyntheticPilotBudget.BudgetSnapshot(
                SyntheticPilotBudget.BudgetGate.DISABLED, 0, 0, null));
        mvc.perform(post("/internal/pilot/preview").header("X-Pilot-Operator-Secret", secret))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.budgetGate").value("DISABLED"));
        verify(service, never()).run(any(), any());
    }
}
