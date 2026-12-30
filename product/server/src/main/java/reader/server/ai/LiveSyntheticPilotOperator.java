package reader.server.ai;

import java.net.URI;
import java.util.Objects;
import java.util.UUID;

final class LiveSyntheticPilotOperator {
    static final String ACKNOWLEDGEMENT = "APPROVE ONE LIVE SYNTHETIC REQUEST";

    private final SyntheticPilot pilot;
    private Preview pending;

    private LiveSyntheticPilotOperator(SyntheticPilot pilot, VerifiedProviderConfig config) {
        this.pilot = pilot;
        var sample = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);
        pending = new Preview(sample, config);
    }

    static LiveSyntheticPilotOperator stage(SyntheticPilotBudget budget,
            SyntheticPilot.InputTokenCounter verifiedExactCounter, PackyPilotTransport transport,
            VerifiedProviderConfig config) {
        Objects.requireNonNull(config);
        return new LiveSyntheticPilotOperator(new SyntheticPilot(budget, verifiedExactCounter, transport), config);
    }

    synchronized Preview preview() {
        return pending;
    }

    SyntheticPilot.Result run(Preview preview, UUID confirmedAttempt, String acknowledgement) {
        synchronized (this) {
            if (pending == null || preview != pending || !pending.attemptId().equals(confirmedAttempt)
                    || !ACKNOWLEDGEMENT.equals(acknowledgement)) {
                return SyntheticPilot.Result.fallback(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
            }
            pending = null;
        }
        return pilot.run(preview.sample(), confirmedAttempt);
    }

    record VerifiedProviderConfig(URI endpoint, String model, String releaseReference, String tokenRuleReference) {
        VerifiedProviderConfig {
            if (!PackyPilotTransport.ENDPOINT.equals(endpoint) || !SyntheticPilot.MODEL.equals(model)
                    || releaseReference == null || releaseReference.isBlank()
                    || tokenRuleReference == null || tokenRuleReference.isBlank()) {
                throw new IllegalArgumentException("Verified fixed provider configuration required");
            }
        }
    }

    record Preview(SyntheticPilot.Preview sample, VerifiedProviderConfig config) {
        UUID attemptId() { return sample.attemptId(); }
        SyntheticPilot.Request request() { return sample.request(); }
    }
}
