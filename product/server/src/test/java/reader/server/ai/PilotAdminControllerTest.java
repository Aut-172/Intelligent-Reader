package reader.server.ai;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.UUID;
import java.time.Instant;
import java.util.List;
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
        mvc.perform(get("/internal/pilot/readiness"))
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"));
        verify(service, never()).readiness();
    }

    @Test
    void returnsExplicitGateWithoutEchoingOperatorSecret() throws Exception {
        String secret = "local-operator-secret";
        var gate = new PilotAdminService.Gate("PILOT_BUDGET_BLOCKED", SyntheticPilotBudget.BudgetGate.DISABLED);
        when(service.authorized("127.0.0.1", secret)).thenReturn(true);
        when(service.readiness()).thenReturn(gate);
        when(service.preview()).thenReturn(new PilotAdminService.PreviewOutcome(gate, null));
        mvc.perform(get("/internal/pilot/readiness").header("X-Pilot-Operator-Secret", secret))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PILOT_BUDGET_BLOCKED"))
                .andExpect(jsonPath("$.budgetGate").value("DISABLED"))
                .andExpect(jsonPath("$.operatorSecret").doesNotExist());
        verify(service, never()).preview();
        mvc.perform(post("/internal/pilot/preview").header("X-Pilot-Operator-Secret", secret))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.budgetGate").value("DISABLED"));
        verify(service, never()).run(any(), any());
    }

    @Test
    void exposesFixedPreviewAndAnswerThroughTheDesktopContract() throws Exception {
        String secret = "local-operator-secret";
        when(service.authorized("127.0.0.1", secret)).thenReturn(true);
        var gate = new PilotAdminService.Gate("PILOT_PREVIEW_AVAILABLE",
                SyntheticPilotBudget.BudgetGate.BUDGET_CAPACITY_ONLY);
        var sample = new SyntheticPilot(mock(SyntheticPilotBudget.class),
                mock(SyntheticPilot.InputTokenCounter.class), mock(PackyPilotTransport.class))
                .preview(SyntheticPilot.Sample.LANTERN_TEST);
        var config = new LiveSyntheticPilotOperator.VerifiedProviderConfig(PackyPilotTransport.ENDPOINT,
                SyntheticPilot.MODEL, "verified-release-record", "verified-count-record");
        var preview = new LiveSyntheticPilotOperator.Preview(sample, config, Instant.MAX);
        when(service.readiness()).thenReturn(gate);
        when(service.preview()).thenReturn(new PilotAdminService.PreviewOutcome(gate, preview));
        when(service.run(sample.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT))
                .thenReturn(new SyntheticPilot.Result(SyntheticPilot.Status.COMPLETED, "Five lanterns.", List.of("e1")));

        mvc.perform(get("/internal/pilot/readiness").header("X-Pilot-Operator-Secret", secret))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("PILOT_PREVIEW_AVAILABLE"));
        mvc.perform(post("/internal/pilot/preview").header("X-Pilot-Operator-Secret", secret))
                .andExpect(status().isOk()).andExpect(jsonPath("$.attemptId").value(sample.attemptId().toString()))
                .andExpect(jsonPath("$.request.model").value(SyntheticPilot.MODEL))
                .andExpect(jsonPath("$.request.question").value(sample.request().question()))
                .andExpect(jsonPath("$.request.evidence[0].id").value("e1"));
        verify(service, never()).run(any(), any());
        mvc.perform(post("/internal/pilot/run").header("X-Pilot-Operator-Secret", secret)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"attemptId":"%s","acknowledgement":"%s"}
                                """.formatted(sample.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.answer").value("Five lanterns."))
                .andExpect(jsonPath("$.citationRefs[0]").value("e1"));
    }
}
