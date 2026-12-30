package reader.server.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
final class PilotAdminService {
    private final SyntheticPilotBudget budget;
    private final ObjectMapper mapper;
    private final Settings settings;
    private LiveSyntheticPilotOperator operator;
    private PilotHttpExchange exchange;

    PilotAdminService(SyntheticPilotBudget budget, ObjectMapper mapper,
            @Value("${reader.pilot.enabled:false}") boolean enabled,
            @Value("${reader.pilot.operator-secret:}") String operatorSecret,
            @Value("${reader.pilot.release-reference:}") String releaseReference,
            @Value("${reader.pilot.token-rule-reference:}") String tokenRuleReference,
            @Value("${reader.pilot.counter-url:}") String counterUrl) {
        this.budget = budget;
        this.mapper = mapper;
        this.settings = new Settings(enabled, operatorSecret, releaseReference, tokenRuleReference, counterUrl);
    }

    boolean authorized(String remoteAddress, String suppliedSecret) {
        return ("127.0.0.1".equals(remoteAddress) || "0:0:0:0:0:0:0:1".equals(remoteAddress)
                || "::1".equals(remoteAddress)) && settings.enabled()
                && settings.operatorSecret() != null && settings.operatorSecret().length() >= 32
                && suppliedSecret != null && MessageDigest.isEqual(
                settings.operatorSecret().getBytes(StandardCharsets.UTF_8),
                suppliedSecret.getBytes(StandardCharsets.UTF_8));
    }

    SyntheticPilotBudget.BudgetSnapshot budget() {
        return budget.inspect();
    }

    synchronized LiveSyntheticPilotOperator.Preview preview() {
        closePending();
        if (!settings.enabled() || budget.inspect().gate() != SyntheticPilotBudget.BudgetGate.BUDGET_CAPACITY_ONLY) {
            return null;
        }
        try {
            var config = new LiveSyntheticPilotOperator.VerifiedProviderConfig(PackyPilotTransport.ENDPOINT,
                    SyntheticPilot.MODEL, settings.releaseReference(), settings.tokenRuleReference());
            var counter = new PilotInputCounter(URI.create(settings.counterUrl()), mapper);
            String credential = System.getenv("PACKY_AZURE_API_KEY");
            exchange = new PilotHttpExchange(PackyPilotTransport.ENDPOINT);
            var transport = new PackyPilotTransport(new PilotResponsesCodec(mapper), exchange, credential);
            operator = LiveSyntheticPilotOperator.stage(budget, counter, transport, config);
            return operator.preview();
        } catch (RuntimeException exception) {
            closePending();
            return null;
        }
    }

    synchronized SyntheticPilot.Result run(UUID attemptId, String acknowledgement) {
        if (!settings.enabled() || operator == null || attemptId == null) {
            closePending();
            return SyntheticPilot.Result.fallback(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        }
        var pending = operator.preview();
        if (pending == null || !pending.attemptId().equals(attemptId)
                || !LiveSyntheticPilotOperator.ACKNOWLEDGEMENT.equals(acknowledgement)) {
            return SyntheticPilot.Result.fallback(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        }
        try {
            return operator.run(pending, attemptId, acknowledgement);
        } finally {
            closePending();
        }
    }

    @PreDestroy
    synchronized void closePending() {
        operator = null;
        if (exchange != null) exchange.close();
        exchange = null;
    }

    private record Settings(boolean enabled, String operatorSecret, String releaseReference,
                            String tokenRuleReference, String counterUrl) { }
}
