package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DocumentResponsesAdapterTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void sendsApprovedDocumentEvidenceAndRejectsUnknownCitations() throws Exception {
        var calls = new AtomicInteger();
        var adapter = new DocumentResponsesAdapter(mapper, "test-only-key", request -> {
            assertThat(request.uri()).isEqualTo(PackyPilotTransport.ENDPOINT);
            assertThat(request.method()).isEqualTo("POST");
            var payload = request.bodyPublisher().orElseThrow();
            assertThat(payload.contentLength()).isPositive();
            var answer = mapper.createObjectNode().put("answer", "用时 23 分钟。");
            answer.putArray("citationRefs").add(calls.incrementAndGet() == 1 ? "ev-1" : "not-submitted");
            var wire = mapper.createObjectNode().put("object", "response").put("status", "completed")
                    .put("model", SyntheticPilot.MODEL);
            wire.putArray("output").addObject().put("type", "message").put("role", "assistant")
                    .put("status", "completed").putArray("content").addObject().put("type", "output_text")
                    .put("text", mapper.writeValueAsString(answer));
            @SuppressWarnings("unchecked")
            HttpResponse<InputStream> response = mock(HttpResponse.class);
            when(response.uri()).thenReturn(request.uri());
            when(response.statusCode()).thenReturn(200);
            when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of("application/json")), (k, v) -> true));
            when(response.body()).thenReturn(new ByteArrayInputStream(mapper.writeValueAsBytes(wire)));
            return response;
        });
        var excerpts = List.of(new SyntheticPilot.Excerpt("ev-1", "模拟任务用时 23 分钟。"));
        var query = new EvidenceValidator.ValidatedQuery("任务用时多少？", "demo", Set.of("ev-1"), new byte[32],
                excerpts, Instant.now().plusSeconds(30));
        assertThat(adapter.generate(query)).containsEntry("citationRefs", List.of("ev-1"))
                .containsEntry("modelProfileRef", "gpt-6-sol");
        assertThrows(IOException.class, () -> adapter.generate(query));
        var expired = new EvidenceValidator.ValidatedQuery(query.question(), query.clientRequestId(), query.evidenceIds(),
                query.requestDigest(), excerpts, Instant.EPOCH);
        assertThrows(IOException.class, () -> adapter.generate(expired));
        assertThat(calls.get()).isEqualTo(2);
    }
}
