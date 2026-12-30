package reader.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class SyntheticPilot {
    static final String MODEL = "gpt-6-sol";
    private static final String INSTRUCTIONS = "Use only the supplied evidence. Return the answer and its supporting evidence IDs.";
    static final String ANSWER_SCHEMA = """
            {"type":"object","properties":{"answer":{"type":"string"},
            "citationRefs":{"type":"array","items":{"type":"string"}}},
            "required":["answer","citationRefs"],"additionalProperties":false}
            """;
    private static final Request LANTERN_REQUEST = new Request(MODEL, INSTRUCTIONS,
            "How many test lanterns were counted?", List.of(new Excerpt("e1", "The fictional test team counted five lanterns.")),
            ANSWER_SCHEMA, SyntheticPilotBudget.MAX_OUTPUT_TOKENS, false, false, List.of());

    private final SyntheticPilotBudget budget;
    private final InputTokenCounter counter;
    private final Transport transport;

    SyntheticPilot(SyntheticPilotBudget budget, InputTokenCounter counter, Transport transport) {
        this.budget = Objects.requireNonNull(budget);
        this.counter = Objects.requireNonNull(counter);
        this.transport = Objects.requireNonNull(transport);
    }

    Preview preview(Sample sample) {
        return new Preview(UUID.randomUUID(), sampleRequest(sample));
    }

    static Request sampleRequest(Sample sample) {
        return switch (sample) {
            case LANTERN_TEST -> LANTERN_REQUEST;
        };
    }

    static boolean isApprovedSample(Request request) {
        return LANTERN_REQUEST.equals(request);
    }

    Result run(Preview preview, UUID confirmedAttempt) {
        if (preview == null || !preview.attemptId().equals(confirmedAttempt)) {
            return Result.fallback(Status.CONFIRMATION_REQUIRED);
        }
        int tokens;
        try {
            tokens = counter.count(preview.request());
        } catch (RuntimeException exception) {
            return Result.fallback(Status.INPUT_UNVERIFIED);
        }
        if (tokens <= 0 || tokens > SyntheticPilotBudget.MAX_INPUT_TOKENS) {
            return Result.fallback(Status.INPUT_UNVERIFIED);
        }
        try {
            if (!budget.reserve(preview.attemptId())) return Result.fallback(Status.BUDGET_BLOCKED);
        } catch (RuntimeException exception) {
            return Result.fallback(Status.BUDGET_BLOCKED);
        }
        try {
            return checkedAnswer(transport.send(preview.request()), preview.request().evidence(), true);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return Result.fallback(Status.MODEL_UNAVAILABLE);
        } catch (IOException | RuntimeException exception) {
            return Result.fallback(Status.MODEL_UNAVAILABLE);
        }
    }

    static Result checkedAnswer(JsonNode output, List<Excerpt> evidence, boolean requireCitation) {
        if (output == null || !output.isObject() || output.size() != 2) return Result.fallback(Status.INVALID_OUTPUT);
        JsonNode answer = output.path("answer");
        JsonNode citations = output.path("citationRefs");
        if (!answer.isTextual() || answer.textValue().isBlank() || answer.textValue().length() > 4000
                || !citations.isArray() || (requireCitation && citations.isEmpty()) || citations.size() > evidence.size()) {
            return Result.fallback(Status.INVALID_OUTPUT);
        }
        var references = new LinkedHashSet<String>();
        for (JsonNode citation : citations) {
            if (!citation.isTextual() || evidence.stream().noneMatch(item -> item.id().equals(citation.textValue()))
                    || !references.add(citation.textValue())) return Result.fallback(Status.INVALID_OUTPUT);
        }
        return new Result(Status.COMPLETED, answer.textValue(), List.copyOf(references));
    }

    enum Sample { LANTERN_TEST }

    enum Status { COMPLETED, CONFIRMATION_REQUIRED, INPUT_UNVERIFIED, BUDGET_BLOCKED, MODEL_UNAVAILABLE, INVALID_OUTPUT }

    static final class Preview {
        private final UUID attemptId;
        private final Request request;

        private Preview(UUID attemptId, Request request) {
            this.attemptId = attemptId;
            this.request = request;
        }

        UUID attemptId() { return attemptId; }
        Request request() { return request; }
    }

    record Excerpt(String id, String text) { }

    record Request(String model, String instructions, String question, List<Excerpt> evidence, String answerSchema,
                   int maxOutputTokens, boolean store, boolean background, List<String> tools) { }

    record Result(Status status, String answer, List<String> citationRefs) {
        static Result fallback(Status status) { return new Result(status, null, List.of()); }
    }

    interface InputTokenCounter {
        int count(Request request);
    }

    interface Transport {
        JsonNode send(Request request) throws IOException, InterruptedException;
    }
}
