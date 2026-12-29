package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class PackyPilotTransportTest {
    private static final URI ENDPOINT = URI.create("https://cf.api.fan/v1/responses");
    private static final String TEST_CREDENTIAL = "test-only-not-a-real-key";
    private static final String COMPLETED = """
            {"object":"response","status":"completed","model":"gpt-6-sol","output":[
              {"type":"message","role":"assistant","status":"completed","content":[
                {"type":"output_text","text":"{\\"answer\\":\\"Five.\\",\\"citationRefs\\":[\\"e1\\"]}"}
              ]}
            ]}
            """;
    private final ObjectMapper mapper = new ObjectMapper();
    private final PilotResponsesCodec codec = new PilotResponsesCodec(mapper);
    private final SyntheticPilotBudget budget = mock(SyntheticPilotBudget.class);
    private final PackyPilotTransport.Exchange exchange = mock(PackyPilotTransport.Exchange.class);
    private final PackyPilotTransport transport = new PackyPilotTransport(codec, exchange, TEST_CREDENTIAL);
    private final SyntheticPilot pilot = new SyntheticPilot(budget, request -> 512, transport);
    private final SyntheticPilot.Preview preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);

    @Test
    void postsTheFixedSampleAfterReservationAndDecodesTheResult() throws Exception {
        when(budget.reserve(preview.attemptId())).thenReturn(true);
        var reply = response(ENDPOINT, 200, List.of("application/json; charset=utf-8"),
                new ByteArrayInputStream(COMPLETED.getBytes(StandardCharsets.UTF_8)));
        when(exchange.sendOnce(any())).thenReturn(reply);

        var result = pilot.run(preview, preview.attemptId());

        assertThat(result.status()).isEqualTo(SyntheticPilot.Status.COMPLETED);
        assertThat(result.answer()).isEqualTo("Five.");
        assertThat(result.citationRefs()).containsExactly("e1");
        var requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        var ordered = org.mockito.Mockito.inOrder(budget, exchange);
        ordered.verify(budget).reserve(preview.attemptId());
        ordered.verify(exchange).sendOnce(requestCaptor.capture());
        var outbound = requestCaptor.getValue();
        assertThat(outbound.uri()).isEqualTo(ENDPOINT);
        assertThat(outbound.method()).isEqualTo("POST");
        assertThat(outbound.timeout()).contains(Duration.ofSeconds(30));
        assertThat(outbound.headers().firstValue("Authorization")).contains("Bearer " + TEST_CREDENTIAL);
        assertThat(outbound.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(outbound.headers().firstValue("Accept")).contains("application/json");
        assertThat(outbound.headers().map()).hasSize(3);
        assertThat(publishedBody(outbound)).isEqualTo(codec.encode(preview.request()));
        verifyNoMoreInteractions(exchange);
    }

    @Test
    void doesNotSendWithoutConfirmationBudgetOrAnAllowlistedSample() throws Exception {
        assertThat(pilot.run(preview, null).status()).isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
        assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
        var allowed = preview.request();
        var arbitrary = new SyntheticPilot.Request(allowed.model(), allowed.instructions(), "arbitrary question",
                allowed.evidence(), allowed.answerSchema(), allowed.maxOutputTokens(), false, false, List.of());
        assertThatThrownBy(() -> transport.send(arbitrary)).isInstanceOf(IOException.class);
        verifyNoInteractions(exchange);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "test\r\nheader: value"})
    void rejectsMalformedCredentialsWithoutEchoingThem(String credential) {
        assertThatThrownBy(() -> new PackyPilotTransport(codec, exchange, credential))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Pilot credential is missing or invalid");
        verifyNoInteractions(exchange);
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 401, 429, 500})
    void doesNotReadErrorBodiesOrRetry(int status) throws Exception {
        InputStream body = mock(InputStream.class);
        var reply = response(ENDPOINT, status, List.of("application/json"), body);
        when(exchange.sendOnce(any())).thenReturn(reply);
        when(budget.reserve(preview.attemptId())).thenReturn(true);

        assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.MODEL_UNAVAILABLE);
        verify(exchange).sendOnce(any());
        verifyNoMoreInteractions(exchange);
        verify(body).close();
        verifyNoMoreInteractions(body);
    }

    @Test
    void rejectsAChangedOriginOrContentTypeWithoutReadingTheBody() throws Exception {
        InputStream changedOrigin = mock(InputStream.class);
        InputStream wrongType = mock(InputStream.class);
        var changedReply = response(URI.create("https://example.invalid/v1/responses"), 200, List.of("application/json"), changedOrigin);
        var wrongTypeReply = response(ENDPOINT, 200, List.of("text/html"), wrongType);
        when(exchange.sendOnce(any())).thenReturn(changedReply, wrongTypeReply);

        assertThatThrownBy(() -> transport.send(preview.request())).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> transport.send(preview.request())).isInstanceOf(IOException.class);
        verify(changedOrigin).close();
        verify(wrongType).close();
        verifyNoMoreInteractions(changedOrigin, wrongType);
    }

    @Test
    void capsBodyAtTheProtocolLimitAndClosesIt() throws Exception {
        InputStream body = mock(InputStream.class);
        int maxRead = PilotResponsesCodec.MAX_RESPONSE_BYTES + 1;
        when(body.readNBytes(maxRead)).thenReturn(new byte[maxRead]);
        var reply = response(ENDPOINT, 200, List.of("application/json"), body);
        when(exchange.sendOnce(any())).thenReturn(reply);

        assertThatThrownBy(() -> transport.send(preview.request())).isInstanceOf(IOException.class)
                .hasMessage("Pilot response too large");
        verify(body).readNBytes(maxRead);
        verify(body).close();
        verifyNoMoreInteractions(body);
    }

    private static HttpResponse<InputStream> response(URI uri, int status, List<String> contentTypes, InputStream body) {
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.uri()).thenReturn(uri);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", contentTypes), (name, value) -> true));
        when(response.body()).thenReturn(body);
        return response;
    }

    private static byte[] publishedBody(HttpRequest request) throws Exception {
        HttpResponse.BodySubscriber<byte[]> collector = HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { collector.onSubscribe(subscription); }
            public void onNext(ByteBuffer item) { collector.onNext(List.of(item)); }
            public void onError(Throwable error) { collector.onError(error); }
            public void onComplete() { collector.onComplete(); }
        });
        CompletableFuture<byte[]> result = collector.getBody().toCompletableFuture();
        return result.get(2, TimeUnit.SECONDS);
    }
}
