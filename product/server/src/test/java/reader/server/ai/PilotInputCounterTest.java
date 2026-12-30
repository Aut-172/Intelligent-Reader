package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PilotInputCounterTest {
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void bindsExactCountToTheCompleteOutboundPayload() throws Exception {
        var mapper = new ObjectMapper();
        var request = SyntheticPilot.sampleRequest(SyntheticPilot.Sample.LANTERN_TEST);
        var calls = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/count", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                byte[] payload = exchange.getRequestBody().readAllBytes();
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
                assertThat(mapper.readTree(payload).path("text").path("format").path("schema").isObject()).isTrue();
                byte[] response = mapper.writeValueAsBytes(mapper.createObjectNode()
                        .put("sha256", digest).put("inputTokens", 137));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
        });
        server.start();
        var counter = new PilotInputCounter(URI.create("http://127.0.0.1:"
                + server.getAddress().getPort() + "/count"), mapper);

        assertThat(counter.count(request)).isEqualTo(137);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void deniesForeignCounterDestinationsAndUnboundReplies() throws Exception {
        var mapper = new ObjectMapper();
        assertThatThrownBy(() -> new PilotInputCounter(URI.create("https://example.com/count"), mapper))
                .isInstanceOf(IllegalArgumentException.class);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/count", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] response = "{\"sha256\":\"wrong\",\"inputTokens\":137}".getBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        var counter = new PilotInputCounter(URI.create("http://127.0.0.1:"
                + server.getAddress().getPort() + "/count"), mapper);
        assertThatThrownBy(() -> counter.count(SyntheticPilot.sampleRequest(SyntheticPilot.Sample.LANTERN_TEST)))
                .isInstanceOf(IllegalStateException.class).hasMessage("Input count unavailable");
    }

    @Test
    void rejectsDecimalCountsBeforeBudgetReservation() throws Exception {
        var mapper = new ObjectMapper();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/count", exchange -> {
            try (exchange) {
                byte[] payload = exchange.getRequestBody().readAllBytes();
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
                byte[] response = ("{\"sha256\":\"" + digest + "\",\"inputTokens\":137.0}").getBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
        });
        server.start();
        var counter = new PilotInputCounter(URI.create("http://127.0.0.1:"
                + server.getAddress().getPort() + "/count"), mapper);
        assertThatThrownBy(() -> counter.count(SyntheticPilot.sampleRequest(SyntheticPilot.Sample.LANTERN_TEST)))
                .isInstanceOf(IllegalStateException.class);
    }
}
