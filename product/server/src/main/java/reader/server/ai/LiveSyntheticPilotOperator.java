package reader.server.ai;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

final class LiveSyntheticPilotOperator {
    static final String ACKNOWLEDGEMENT = "APPROVE ONE LIVE SYNTHETIC REQUEST";
    private static final Duration APPROVAL_WINDOW = Duration.ofMinutes(5);

    private final SyntheticPilot pilot;
    private final Clock clock;
    private Preview pending;

    private LiveSyntheticPilotOperator(SyntheticPilot pilot, VerifiedProviderConfig config, Clock clock) {
        this.pilot = pilot;
        this.clock = Objects.requireNonNull(clock);
        var sample = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);
        pending = new Preview(sample, config, clock.instant().plus(APPROVAL_WINDOW));
    }

    static LiveSyntheticPilotOperator stage(SyntheticPilotBudget budget,
            SyntheticPilot.InputTokenCounter verifiedExactCounter, PackyPilotTransport transport,
            VerifiedProviderConfig config) {
        return stage(budget, verifiedExactCounter, transport, config, Clock.systemUTC());
    }

    static LiveSyntheticPilotOperator stage(SyntheticPilotBudget budget,
            SyntheticPilot.InputTokenCounter verifiedExactCounter, PackyPilotTransport transport,
            VerifiedProviderConfig config, Clock clock) {
        return new LiveSyntheticPilotOperator(new SyntheticPilot(budget, verifiedExactCounter, transport),
                Objects.requireNonNull(config), clock);
    }

    synchronized Preview preview() {
        if (pending != null && !clock.instant().isBefore(pending.expiresAt())) pending = null;
        return pending;
    }

    SyntheticPilot.Result run(Preview preview, UUID confirmedAttempt, String acknowledgement) {
        synchronized (this) {
            if (preview() == null || preview != pending || !pending.attemptId().equals(confirmedAttempt)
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

    record Preview(SyntheticPilot.Preview sample, VerifiedProviderConfig config, Instant expiresAt) {
        UUID attemptId() { return sample.attemptId(); }
        SyntheticPilot.Request request() { return sample.request(); }
    }
}
