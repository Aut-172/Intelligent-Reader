package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PilotHttpExchangeTest {
    private HttpServer server;
    private URI endpoint;
    private PilotHttpExchange exchange;

    @BeforeEach
    void startLoopback() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
        exchange = new PilotHttpExchange(endpoint);
        server.start();
    }

    @AfterEach
    void stopLoopback() {
        exchange.close();
        server.stop(0);
    }

    @Test
    void readsAnEntireResponseWithinTheDeadline() throws Exception {
        byte[] expected = "{\"result\":\"synthetic\"}".getBytes(StandardCharsets.UTF_8);
        server.createContext(endpoint.getPath(), request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, expected.length);
                request.getResponseBody().write(expected);
            }
        });

        var response = exchange.sendOnce(request(endpoint, Duration.ofSeconds(5)));
        assertThat(response.statusCode()).isEqualTo(200);
        try (var body = response.body()) {
            assertThat(body.readAllBytes()).isEqualTo(expected);
        }
    }

    @Test
    void doesNotFollowARedirectOrContactAnAlternateEndpoint() throws Exception {
        var redirected = new AtomicInteger();
        URI alternate = endpoint.resolve("/other");
        server.createContext(alternate.getPath(), request -> {
            try (request) {
                redirected.incrementAndGet();
                request.sendResponseHeaders(200, -1);
            }
        });
        server.createContext(endpoint.getPath(), request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                request.getResponseHeaders().set("Location", alternate.toString());
                request.sendResponseHeaders(307, -1);
            }
        });

        var response = exchange.sendOnce(request(endpoint, Duration.ofSeconds(5)));
        assertThat(response.statusCode()).isEqualTo(307);
        assertThat(response.uri()).isEqualTo(endpoint);
        response.body().close();
        assertThatThrownBy(() -> exchange.sendOnce(request(alternate, Duration.ofSeconds(5))))
                .isInstanceOf(IOException.class).hasMessage("Pilot destination rejected");
        assertThat(redirected.get()).isZero();
    }

    @Test
    void timesOutWhileReadingTheBodyAndDoesNotResendThePost() {
        var posts = new AtomicInteger();
        var firstByte = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext(endpoint.getPath(), request -> {
            try (request) {
                posts.incrementAndGet();
                request.getRequestBody().readAllBytes();
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, 2);
                request.getResponseBody().write('{');
                request.getResponseBody().flush();
                firstByte.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        try {
            assertThatThrownBy(() -> exchange.sendOnce(request(endpoint, Duration.ofSeconds(2))))
                    .isInstanceOf(HttpTimeoutException.class).hasMessage("Pilot exchange deadline exceeded");
            assertThat(firstByte.getCount()).isZero();
            assertThat(posts.get()).isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void rejectsAnOversizedBodyOnTheWire() {
        byte[] oversized = new byte[PilotResponsesCodec.MAX_RESPONSE_BYTES + 1];
        server.createContext(endpoint.getPath(), request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, oversized.length);
                request.getResponseBody().write(oversized);
            }
        });

        assertThatThrownBy(() -> exchange.sendOnce(request(endpoint, Duration.ofSeconds(5))))
                .isInstanceOf(IOException.class).hasMessage("Pilot exchange failed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://cf.api.fan/v1/responses", "https://example.invalid/v1/responses",
        "http://127.0.0.1:1234/v1/responses?extra=1", "http://127.0.0.1:1234/other"})
    void rejectsUnapprovedEndpointsBeforeCreatingAClient(String address) {
        assertThatThrownBy(() -> new PilotHttpExchange(URI.create(address))).isInstanceOf(IllegalArgumentException.class);
    }

    private static HttpRequest request(URI endpoint, Duration timeout) {
        return HttpRequest.newBuilder(endpoint).timeout(timeout).header("Authorization", "Bearer loopback-only-test")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
    }
}
