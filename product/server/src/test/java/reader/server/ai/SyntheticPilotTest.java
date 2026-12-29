package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.TransientDataAccessResourceException;

class SyntheticPilotTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final SyntheticPilotBudget budget = mock(SyntheticPilotBudget.class);
    private final SyntheticPilot.InputTokenCounter counter = mock(SyntheticPilot.InputTokenCounter.class);
    private final SyntheticPilot.Transport transport = mock(SyntheticPilot.Transport.class);
    private final SyntheticPilot pilot = new SyntheticPilot(budget, counter, transport);
    private final SyntheticPilot.Preview preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);

    @Test
    void countsTheFullPreviewAndReservesBeforeSendingExactlyThatRequest() throws Exception {
        var request = preview.request();
        assertThat(request.model()).isEqualTo("gpt-5.4-mini-2026-03-17");
        assertThat(request.instructions()).isNotBlank();
        assertThat(request.answerSchema()).contains("citationRefs", "additionalProperties");
        assertThat(request.question()).isEqualTo("How many test lanterns were counted?");
        assertThat(request.evidence()).containsExactly(new SyntheticPilot.Excerpt("e1", "The fictional test team counted five lanterns."));
        assertThat(request.maxOutputTokens()).isEqualTo(512);
        assertThat(request.store()).isFalse();
        assertThat(request.background()).isFalse();
        assertThat(request.tools()).isEmpty();
        when(counter.count(request)).thenReturn(4096);
        when(budget.reserve(preview.attemptId())).thenReturn(true);
        when(transport.send(request)).thenReturn(mapper.readTree("""
                {"answer":"Five lanterns.","citationRefs":["e1"]}
                """));

        var result = pilot.run(preview, preview.attemptId());

        assertThat(result.status()).isEqualTo(SyntheticPilot.Status.COMPLETED);
        assertThat(result.answer()).isEqualTo("Five lanterns.");
        assertThat(result.citationRefs()).containsExactly("e1");
        var ordered = inOrder(counter, budget, transport);
        ordered.verify(counter).count(request);
        ordered.verify(budget).reserve(preview.attemptId());
        ordered.verify(transport).send(request);
        ordered.verifyNoMoreInteractions();
    }

    @Test
    void requiresConfirmationForTheSelectedPreview() {
        assertThat(pilot.run(preview, null).status()).isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        assertThat(pilot.run(preview, UUID.randomUUID()).status()).isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verifyNoInteractions(counter, budget, transport);
    }

    @Test
    void blocksUnknownOrExcessiveInputSizeBeforeReserving() {
        when(counter.count(preview.request())).thenReturn(0, 4097).thenThrow(new IllegalStateException());
        for (int call = 0; call < 3; call++) {
            assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.INPUT_UNVERIFIED);
        }
        verifyNoInteractions(budget, transport);
    }

    @Test
    void blocksSendOnBudgetRejectionOrFailure() {
        when(counter.count(preview.request())).thenReturn(512);
        when(budget.reserve(preview.attemptId())).thenReturn(false)
                .thenThrow(new TransientDataAccessResourceException("simulated outage"));
        assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
        assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
        verifyNoInteractions(transport);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"answer\":\"Five.\",\"citationRefs\":[\"unknown\"]}",
        "{\"answer\":\"Five.\",\"citationRefs\":[\"e1\",\"e1\"]}",
        "{\"answer\":\"Five.\",\"citationRefs\":[]}",
        "{\"answer\":\"Five.\",\"citationRefs\":[\"e1\"],\"extra\":true}",
        "{\"answer\":null,\"citationRefs\":[\"e1\"]}"
    })
    void rejectsMalformedOrUnboundAnswers(String response) throws Exception {
        when(counter.count(preview.request())).thenReturn(512);
        when(budget.reserve(preview.attemptId())).thenReturn(true);
        when(transport.send(preview.request())).thenReturn(mapper.readTree(response));

        var result = pilot.run(preview, preview.attemptId());

        assertThat(result.status()).isEqualTo(SyntheticPilot.Status.INVALID_OUTPUT);
        assertThat(result.answer()).isNull();
        assertThat(result.citationRefs()).isEmpty();
    }
}
