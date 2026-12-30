package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PilotAdminServiceTest {
    private final SyntheticPilotBudget budget = mock(SyntheticPilotBudget.class);

    @Test
    void requiresExactLoopbackAndConfiguredOperatorSecret() {
        var service = service(true, "a".repeat(32));
        assertThat(service.authorized("127.0.0.1", "a".repeat(32))).isTrue();
        assertThat(service.authorized("::1", "a".repeat(32))).isTrue();
        assertThat(service.authorized("192.0.2.1", "a".repeat(32))).isFalse();
        assertThat(service.authorized("127.0.0.1", "a".repeat(31))).isFalse();
        assertThat(service(true, "short").authorized("127.0.0.1", "short")).isFalse();
        assertThat(service(false, "a".repeat(32)).authorized("127.0.0.1", "a".repeat(32))).isFalse();
        verifyNoInteractions(budget);
    }

    @Test
    void closedGateDoesNotStageOrRunWithoutCredentials() {
        var service = service(true, "a".repeat(32));
        var counter = mock(SyntheticPilot.InputTokenCounter.class);
        var transport = mock(PackyPilotTransport.class);
        var pending = LiveSyntheticPilotOperator.stage(budget, counter, transport,
                new LiveSyntheticPilotOperator.VerifiedProviderConfig(PackyPilotTransport.ENDPOINT,
                        SyntheticPilot.MODEL, "release-record", "token-rule-record"));
        UUID oldAttempt = pending.preview().attemptId();
        ReflectionTestUtils.setField(service, "operator", pending);
        when(budget.inspect()).thenReturn(new SyntheticPilotBudget.BudgetSnapshot(
                SyntheticPilotBudget.BudgetGate.PRICING_UNVERIFIED, 0, 0, null));

        var outcome = service.preview();
        assertThat(outcome.preview()).isNull();
        assertThat(outcome.gate()).isEqualTo(new PilotAdminService.Gate("PILOT_BUDGET_BLOCKED",
                SyntheticPilotBudget.BudgetGate.PRICING_UNVERIFIED));
        assertThat(service.run(oldAttempt, LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verify(budget).inspect();
        verify(budget, never()).reserve(any());
        verifyNoInteractions(counter, transport);
    }

    @Test
    void disabledServiceNeverInspectsBudgetOrStages() {
        var service = service(false, "a".repeat(32));
        assertThat(service.preview().gate().code()).isEqualTo("PILOT_CLOSED");
        assertThat(service.run(UUID.randomUUID(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verifyNoInteractions(budget);
    }

    @Test
    void reportsMissingVerificationAndBadCounterUrlWithoutStaging() {
        when(budget.inspect()).thenReturn(new SyntheticPilotBudget.BudgetSnapshot(
                SyntheticPilotBudget.BudgetGate.BUDGET_CAPACITY_ONLY, 0, 0, 1L));
        var missingVerification = new PilotAdminService(budget, new ObjectMapper(), true, "a".repeat(32),
                "", "token-rule-record", "http://127.0.0.1:8111/count");
        assertThat(missingVerification.readiness().code()).isEqualTo("PILOT_VERIFICATION_REFERENCES_MISSING");
        var invalidCounter = new PilotAdminService(budget, new ObjectMapper(), true, "a".repeat(32),
                "release-record", "token-rule-record", "http://127.0.0.1:65536/count");
        assertThat(invalidCounter.preview().gate().code()).isEqualTo("PILOT_COUNTER_URL_INVALID");
        assertThat(invalidCounter.run(UUID.randomUUID(), LiveSyntheticPilotOperator.ACKNOWLEDGEMENT).status())
                .isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        verify(budget, never()).reserve(any());
    }

    private PilotAdminService service(boolean enabled, String secret) {
        return new PilotAdminService(budget, new ObjectMapper(), enabled, secret,
                "release-record", "token-rule-record", "");
    }
}
