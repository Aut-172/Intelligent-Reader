package reader.server.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

final class PilotInputCounter implements SyntheticPilot.InputTokenCounter, AutoCloseable {
    private final URI endpoint;
    private final PilotResponsesCodec codec;
    private final ObjectMapper mapper;
    private final HttpClient client;

    PilotInputCounter(URI endpoint, ObjectMapper mapper) {
        if (!isCounterEndpoint(endpoint)) {
            throw new IllegalArgumentException("Verified loopback counter endpoint required");
        }
        this.endpoint = endpoint;
        this.codec = new PilotResponsesCodec(mapper);
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static boolean isCounterEndpoint(URI endpoint) {
        return endpoint != null && "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort() > 0 && endpoint.getPort() <= 65535 && endpoint.getRawUserInfo() == null
                && endpoint.getRawQuery() == null && endpoint.getRawFragment() == null
                && "/count".equals(endpoint.getRawPath());
    }

    @Override
    public void close() {
        client.shutdownNow();
    }

    @Override
    public int count(SyntheticPilot.Request request) {
        try {
            byte[] payload = codec.encode(request);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
            var outbound = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
            var response = client.sendAsync(outbound, info -> new BoundedBody())
                    .orTimeout(5, TimeUnit.SECONDS).join();
            if (response.statusCode() != 200 || !endpoint.equals(response.uri())
                    || !PackyPilotTransport.isJson(response.headers()) || response.body().length > 256) {
                throw new IllegalStateException("Input count unavailable");
            }
            var result = mapper.readTree(response.body());
            if (!result.isObject() || result.size() != 2 || !digest.equals(result.path("sha256").textValue())
                    || !result.path("inputTokens").isIntegralNumber()
                    || !result.path("inputTokens").canConvertToInt()) {
                throw new IllegalStateException("Input count unverified");
            }
            return result.path("inputTokens").intValue();
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Input count unavailable");
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return result; }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > 256 - bytes.size()) {
                    result.completeExceptionally(new IllegalStateException("Input count response too large"));
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
