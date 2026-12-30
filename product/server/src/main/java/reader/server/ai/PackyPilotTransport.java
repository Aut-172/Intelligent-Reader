package reader.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

final class PackyPilotTransport implements SyntheticPilot.Transport {
    static final URI ENDPOINT = URI.create("https://cf.api.fan/v1/responses");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern BEARER = Pattern.compile("[A-Za-z0-9._~+/\\-]{1,1024}={0,4}");
    private final PilotResponsesCodec codec;
    private final Exchange exchange;
    private final String credential;

    PackyPilotTransport(PilotResponsesCodec codec, Exchange exchange, String credential) {
        if (!hasBearerSyntax(credential)) {
            throw new IllegalArgumentException("Pilot credential is missing or invalid");
        }
        this.codec = Objects.requireNonNull(codec);
        this.exchange = Objects.requireNonNull(exchange);
        this.credential = credential;
    }

    static boolean hasBearerSyntax(String credential) {
        return credential != null && BEARER.matcher(credential).matches();
    }

    @Override
    public JsonNode send(SyntheticPilot.Request request) throws IOException, InterruptedException {
        if (!SyntheticPilot.isApprovedSample(request)) throw new IOException("Pilot sample is not allowlisted");
        return sendEncoded(codec, exchange, credential, codec.encode(request), TIMEOUT);
    }

    static JsonNode sendEncoded(PilotResponsesCodec codec, Exchange exchange, String credential, byte[] payload,
                                Duration timeout) throws IOException, InterruptedException {
        if (!hasBearerSyntax(credential)) throw new IOException("Responses credential unavailable");
        var outbound = HttpRequest.newBuilder(ENDPOINT).timeout(timeout)
                .header("Authorization", "Bearer " + credential)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
        var response = exchange.sendOnce(outbound);
        try (var body = response.body()) {
            if (!ENDPOINT.equals(response.uri()) || response.statusCode() != 200) {
                throw new IOException("Pilot HTTP response rejected");
            }
            if (!isJson(response.headers())) {
                throw new IOException("Pilot response type rejected");
            }
            if (body == null) throw new IOException("Pilot response body missing");
            var bytes = body.readNBytes(PilotResponsesCodec.MAX_RESPONSE_BYTES + 1);
            if (bytes.length > PilotResponsesCodec.MAX_RESPONSE_BYTES) throw new IOException("Pilot response too large");
            return codec.decode(bytes);
        }
    }

    static boolean isJson(HttpHeaders headers) {
        var types = headers.allValues("Content-Type");
        return types.size() == 1 && "application/json".equalsIgnoreCase(types.getFirst().split(";", 2)[0].strip());
    }

    interface Exchange {
        HttpResponse<InputStream> sendOnce(HttpRequest request) throws IOException, InterruptedException;
    }
}
