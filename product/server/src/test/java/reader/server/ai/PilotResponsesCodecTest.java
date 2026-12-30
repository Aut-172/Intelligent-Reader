package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PilotResponsesCodecTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final PilotResponsesCodec codec = new PilotResponsesCodec(mapper);
    private final SyntheticPilotBudget budget = mock(SyntheticPilotBudget.class);
    private final SyntheticPilot pilot = new SyntheticPilot(budget, request -> 512,
            request -> codec.decode(mapper.writeValueAsBytes(completed("{\"answer\":\"Five.\",\"citationRefs\":[\"e1\"]}"))));
    private final SyntheticPilot.Preview preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);

    @Test
    void encodesOnlyThePinnedModelAndMinimalSyntheticRequest() throws Exception {
        var wire = mapper.readTree(codec.encode(preview.request()));
        assertThat(wire.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
                "model", "instructions", "input", "max_output_tokens", "store", "background", "stream", "tools", "text");
        assertThat(wire.path("model").asText()).isEqualTo("gpt-6-sol");
        assertThat(wire.path("instructions").asText()).isEqualTo(preview.request().instructions());
        var input = mapper.readTree(wire.path("input").asText());
        assertThat(input.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("question", "evidence");
        assertThat(input.path("question").asText()).isEqualTo(preview.request().question());
        assertThat(input.path("evidence")).isEqualTo(mapper.readTree("""
                [{"id":"e1","text":"The fictional test team counted five lanterns."}]
                """));
        assertThat(wire.path("max_output_tokens").intValue()).isEqualTo(512);
        assertThat(wire.path("store").isBoolean() && !wire.path("store").booleanValue()).isTrue();
        assertThat(wire.path("background").isBoolean() && !wire.path("background").booleanValue()).isTrue();
        assertThat(wire.path("stream").isBoolean() && !wire.path("stream").booleanValue()).isTrue();
        assertThat(wire.path("tools").isArray() && wire.path("tools").isEmpty()).isTrue();
        var format = wire.at("/text/format");
        assertThat(format.path("type").asText()).isEqualTo("json_schema");
        assertThat(format.path("strict").booleanValue()).isTrue();
        assertThat(format.path("schema")).isEqualTo(mapper.readTree(preview.request().answerSchema()));
    }

    @Test
    void rejectsSwitchingTheModelOrEnablingStorage() {
        var sample = preview.request();
        assertThatThrownBy(() -> codec.encode(new SyntheticPilot.Request("gpt-6.0-sol", sample.instructions(),
                sample.question(), sample.evidence(), sample.answerSchema(), 512, false, false, List.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new SyntheticPilot.Request("gpt-5.4-mini-2026-03-17", sample.instructions(),
                sample.question(), sample.evidence(), sample.answerSchema(), 512, false, false, List.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new SyntheticPilot.Request(sample.model(), sample.instructions(),
                sample.question(), sample.evidence(), sample.answerSchema(), 512, true, false, List.of())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decodesAnAssistantAnswerAfterReasoningAndLeavesReferenceChecksWithThePilot() {
        when(budget.reserve(preview.attemptId())).thenReturn(true);
        var result = pilot.run(preview, preview.attemptId());
        assertThat(result.status()).isEqualTo(SyntheticPilot.Status.COMPLETED);
        assertThat(result.answer()).isEqualTo("Five.");
        assertThat(result.citationRefs()).containsExactly("e1");
    }

    @Test
    void rejectsIncompleteWrongModelRefusalAndUnexpectedToolCalls() throws Exception {
        var reply = completed("{}");
        assertThat(codec.decode(mapper.writeValueAsBytes(reply.deepCopy().put("status", "incomplete")))).isNull();
        assertThat(codec.decode(mapper.writeValueAsBytes(reply.deepCopy().put("model", "gpt-6.0-sol")))).isNull();
        assertThat(codec.decode(mapper.writeValueAsBytes(reply.deepCopy().put("model", "gpt-5.4-mini-2026-03-17")))).isNull();
        var refusal = reply.deepCopy();
        ((ObjectNode) refusal.at("/output/1/content/0")).put("type", "refusal");
        assertThat(codec.decode(mapper.writeValueAsBytes(refusal))).isNull();
        var unexpectedTool = reply.deepCopy();
        ((ObjectNode) unexpectedTool.at("/output/0")).put("type", "function_call");
        assertThat(codec.decode(mapper.writeValueAsBytes(unexpectedTool))).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "{} {}", "{\"answer\":1,\"answer\":2}"})
    void rejectsNonObjectOrAmbiguousAnswerJson(String answer) throws Exception {
        assertThat(codec.decode(mapper.writeValueAsBytes(completed(answer)))).isNull();
    }

    @Test
    void rejectsOversizedOrNonJsonResponses() {
        assertThat(codec.decode(new byte[64 * 1024 + 1])).isNull();
        assertThat(codec.decode("not JSON".getBytes(StandardCharsets.UTF_8))).isNull();
    }

    private ObjectNode completed(String answer) {
        var response = mapper.createObjectNode().put("object", "response").put("status", "completed")
                .put("model", SyntheticPilot.MODEL);
        var output = response.putArray("output");
        output.addObject().put("type", "reasoning");
        output.addObject().put("type", "message").put("status", "completed").put("role", "assistant")
                .putArray("content").addObject().put("type", "output_text").put("text", answer);
        return response;
    }
}
