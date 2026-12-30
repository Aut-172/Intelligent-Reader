package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestController;

class LiveSyntheticPilotOperatorTest {
    private final SyntheticPilotBudget budget = mock(SyntheticPilotBudget.class);
    private final SyntheticPilot.InputTokenCounter counter = mock(SyntheticPilot.InputTokenCounter.class);
    private final PackyPilotTransport transport = mock(PackyPilotTransport.class);
    private final LiveSyntheticPilotOperator.VerifiedProviderConfig config =
            new LiveSyntheticPilotOperator.VerifiedProviderConfig(PackyPilotTransport.ENDPOINT,
                    SyntheticPilot.MODEL, "released-project-record", "exact-token-rule-record");

    private LiveSyntheticPilotOperator stage() {
        return LiveSyntheticPilotOperator.stage(budget, counter, transport, config);
    }

    @Test
    void requiresCallerVerifiedFixedConfigAndDependenciesWithoutRuntimeExposure() {
        assertThatThrownBy(() -> new LiveSyntheticPilotOperator.VerifiedProviderConfig(
                URI.create("https://example.invalid/v1/responses"), SyntheticPilot.MODEL, "release", "tokens"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LiveSyntheticPilotOperator.VerifiedProviderConfig(
                PackyPilotTransport.ENDPOINT, "other-model", "release", "tokens"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LiveSyntheticPilotOperator.VerifiedProviderConfig(
                PackyPilotTransport.ENDPOINT, SyntheticPilot.MODEL, " ", "tokens"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LiveSyntheticPilotOperator.VerifiedProviderConfig(
                PackyPilotTransport.ENDPOINT, SyntheticPilot.MODEL, "release", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LiveSyntheticPilotOperator.stage(budget, null, transport, config))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> LiveSyntheticPilotOperator.stage(budget, counter, null, config))
                .isInstanceOf(NullPointerException.class);
        assertThat(LiveSyntheticPilotOperator.class.isAnnotationPresent(Component.class)).isFalse();
        assertThat(LiveSyntheticPilotOperator.class.isAnnotationPresent(RestController.class)).isFalse();
        verifyNoInteractions(budget, counter, transport);
    }

    @Test
    void rejectsMissingStaleOrForgedConfirmationBeforeCounting() {
        var operator = stage();
        var preview = operator.preview();
        var foreign = stage().preview();
        var forged = new LiveSyntheticPilotOperator.Preview(preview.sample(), config, preview.expiresAt());
        assertThat(SyntheticPilot.isApprovedSample(preview.request())).isTrue();
        assertThat(preview.request().store()).isFalse();
        assertThat(preview.request().background()).isFalse();
        assertThat(preview.request().tools()).isEmpty();

        assertThat(operator.run(foreign, foreign.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        assertThat(operator.run(forged, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        assertThat(operator.run(preview, UUID.randomUUID(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        assertThat(operator.run(preview, preview.attemptId(), "OFFLINE ONLY - NO LIVE AUTHORIZATION").status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verifyNoInteractions(budget, counter, transport);
    }

    @Test
    void countsThenReservesThenSendsExactlyOnceAfterApproval() throws Exception {
        var operator = stage();
        var preview = operator.preview();
        when(counter.count(preview.request())).thenReturn(4096);
        when(budget.reserve(preview.attemptId())).thenReturn(true);
        when(transport.send(preview.request())).thenReturn(new ObjectMapper().readTree(
                """
                {"answer":"Five lanterns.","citationRefs":["e1"]}
                """));

        var result = operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT);

        assertThat(result.status()).isEqualTo(SyntheticPilot.Status.COMPLETED);
        assertThat(result.answer()).isEqualTo("Five lanterns.");
        assertThat(result.citationRefs()).containsExactly("e1");
        assertThat(operator.preview()).isNull();
        assertThat(operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        var ordered = inOrder(counter, budget, transport);
        ordered.verify(counter).count(preview.request());
        ordered.verify(budget).reserve(preview.attemptId());
        ordered.verify(transport).send(preview.request());
        ordered.verifyNoMoreInteractions();
    }

    @Test
    void expiredApprovalNeverCountsReservesOrSends() {
        Instant stagedAt = Instant.parse("2026-12-30T09:00:00Z");
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(stagedAt);
        var operator = LiveSyntheticPilotOperator.stage(budget, counter, transport, config, clock);
        var preview = operator.preview();
        when(clock.instant()).thenReturn(preview.expiresAt());

        assertThat(operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        assertThat(operator.preview()).isNull();
        verifyNoInteractions(counter, budget, transport);
    }

    @Test
    void unknownCountConsumesApprovalWithoutReservationOrExchange() {
        var operator = stage();
        var preview = operator.preview();
        when(counter.count(preview.request())).thenThrow(new IllegalStateException("unverified token rule"));

        assertThat(operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.INPUT_UNVERIFIED);
        assertThat(operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verifyNoInteractions(budget, transport);
    }

    @Test
    void budgetRejectionConsumesApprovalWithoutExchange() {
        var operator = stage();
        var preview = operator.preview();
        when(counter.count(preview.request())).thenReturn(512);
        when(budget.reserve(preview.attemptId())).thenReturn(false);

        assertThat(operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
        assertThat(operator.run(preview, preview.attemptId(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verifyNoInteractions(transport);
    }
}
