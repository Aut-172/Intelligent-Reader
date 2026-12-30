package reader.server.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;

final class PilotResponsesCodec {
    static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    PilotResponsesCodec(ObjectMapper mapper) {
        this.mapper = mapper;
        this.reader = mapper.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    byte[] encode(SyntheticPilot.Request request) throws JsonProcessingException {
        if (!SyntheticPilot.MODEL.equals(request.model()) || request.store() || request.background()
                || !request.tools().isEmpty() || request.maxOutputTokens() != SyntheticPilotBudget.MAX_OUTPUT_TOKENS) {
            throw new IllegalArgumentException("Unsupported pilot request policy");
        }
        return encodeAnswerRequest(request, "reader_pilot_answer");
    }

    byte[] encodeAnswerRequest(SyntheticPilot.Request request, String schemaName) throws JsonProcessingException {
        var input = mapper.createObjectNode().put("question", request.question());
        var evidence = input.putArray("evidence");
        for (var excerpt : request.evidence()) {
            evidence.addObject().put("id", excerpt.id()).put("text", excerpt.text());
        }
        var wire = mapper.createObjectNode().put("model", request.model()).put("instructions", request.instructions())
                .put("input", mapper.writeValueAsString(input)).put("max_output_tokens", request.maxOutputTokens())
                .put("store", false).put("background", false).put("stream", false);
        wire.putArray("tools");
        wire.putObject("text").putObject("format").put("type", "json_schema").put("name", schemaName)
                .put("strict", true).set("schema", reader.readTree(request.answerSchema()));
        return mapper.writeValueAsBytes(wire);
    }

    JsonNode decode(byte[] body) {
        if (body == null || body.length == 0 || body.length > MAX_RESPONSE_BYTES) return null;
        try {
            JsonNode response = reader.readTree(body);
            if (response == null || !response.isObject() || !"response".equals(response.path("object").textValue())
                    || !"completed".equals(response.path("status").textValue())
                    || !SyntheticPilot.MODEL.equals(response.path("model").textValue())
                    || response.hasNonNull("error") || response.hasNonNull("incomplete_details")) return null;
            JsonNode output = response.path("output");
            if (!output.isArray()) return null;
            JsonNode answer = null;
            for (JsonNode item : output) {
                String type = item.path("type").textValue();
                if ("reasoning".equals(type)) continue;
                if (answer != null || !"message".equals(type) || !"assistant".equals(item.path("role").textValue())
                        || !"completed".equals(item.path("status").textValue())) return null;
                JsonNode parts = item.path("content");
                if (!parts.isArray() || parts.size() != 1) return null;
                JsonNode part = parts.get(0);
                String content = part.path("text").textValue();
                if (!"output_text".equals(part.path("type").textValue()) || content == null) return null;
                answer = reader.readTree(content);
                if (answer == null || !answer.isObject()) return null;
            }
            return answer;
        } catch (IOException exception) {
            return null;
        }
    }
}
