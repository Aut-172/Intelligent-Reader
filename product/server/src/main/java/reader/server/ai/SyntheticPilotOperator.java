package reader.server.ai;

import java.util.UUID;

final class SyntheticPilotOperator {
    static final String ACKNOWLEDGEMENT = "OFFLINE ONLY - NO LIVE AUTHORIZATION";

    enum Mode { OFFLINE_REHEARSAL }

    enum Decision { CONFIRMATION_REQUIRED, OFFLINE_REHEARSED }

    private Preview pending;

    private SyntheticPilotOperator() { }

    static SyntheticPilotOperator optIn(Mode mode) {
        if (mode != Mode.OFFLINE_REHEARSAL) throw new IllegalArgumentException("Offline rehearsal opt-in required");
        return new SyntheticPilotOperator();
    }

    Preview preview(SyntheticPilot.Sample sample) {
        if (sample == null) throw new IllegalArgumentException("Approved sample required");
        pending = new Preview(UUID.randomUUID(), SyntheticPilot.sampleRequest(sample));
        return pending;
    }

    Decision rehearse(Preview preview, UUID confirmedAttempt, String acknowledgement) {
        if (preview == null || preview != pending || !preview.attemptId().equals(confirmedAttempt)
                || !ACKNOWLEDGEMENT.equals(acknowledgement)) return Decision.CONFIRMATION_REQUIRED;
        pending = null;
        return Decision.OFFLINE_REHEARSED;
    }

    record Preview(UUID attemptId, SyntheticPilot.Request request) { }
}
