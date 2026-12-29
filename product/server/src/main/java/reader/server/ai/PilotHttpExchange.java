package reader.server.ai;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class PilotHttpExchange implements PackyPilotTransport.Exchange, AutoCloseable {
    private final URI endpoint;
    private final HttpClient client;

    PilotHttpExchange(URI endpoint) {
        if (!PackyPilotTransport.ENDPOINT.equals(endpoint) && !isLoopback(endpoint)) {
            throw new IllegalArgumentException("Pilot endpoint must be the configured supplier or test loopback");
        }
        this.endpoint = endpoint;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1).build();
    }

    private static boolean isLoopback(URI endpoint) {
        return endpoint != null && "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort() > 0 && endpoint.getPort() <= 65535 && endpoint.getRawUserInfo() == null
                && PackyPilotTransport.ENDPOINT.getRawPath().equals(endpoint.getRawPath())
                && endpoint.getRawQuery() == null && endpoint.getRawFragment() == null;
    }

    @Override
    public HttpResponse<InputStream> sendOnce(HttpRequest request) throws IOException, InterruptedException {
        if (!endpoint.equals(request.uri()) || !"POST".equals(request.method())) throw new IOException("Pilot destination rejected");
        long budgetNanos = request.timeout().orElseThrow(() -> new IOException("Pilot timeout required")).toNanos();
        long started = System.nanoTime();
        var pending = client.sendAsync(request, info -> new BoundedBody(
                info.statusCode() == 200 && PackyPilotTransport.isJson(info.headers())));
        try {
            long remaining = budgetNanos - (System.nanoTime() - started);
            if (remaining <= 0) throw new TimeoutException();
            return pending.get(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException exception) {
            pending.cancel(true);
            throw exception;
        } catch (TimeoutException exception) {
            pending.cancel(true);
            throw new HttpTimeoutException("Pilot exchange deadline exceeded");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof HttpTimeoutException) {
                throw new HttpTimeoutException("Pilot exchange deadline exceeded");
            }
            throw new IOException("Pilot exchange failed");
        }
    }

    @Override
    public void close() {
        client.shutdownNow();
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<InputStream> {
        private final boolean readBody;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<InputStream> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedBody(boolean readBody) {
            this.readBody = readBody;
        }

        @Override public CompletionStage<InputStream> getBody() { return result; }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (readBody) {
                subscription.request(1);
            } else {
                result.complete(InputStream.nullInputStream());
                subscription.cancel();
            }
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > PilotResponsesCodec.MAX_RESPONSE_BYTES - bytes.size()) {
                    result.completeExceptionally(new IOException("Pilot response too large"));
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
        @Override public void onComplete() { result.complete(new ByteArrayInputStream(bytes.toByteArray())); }
    }
}
