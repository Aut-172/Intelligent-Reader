package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "reader.sync.cursor-secret=synthetic-pilot-budget-test-local-only"
})
class SyntheticPilotBudgetTest {
    private static EmbeddedPostgres postgres;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private SyntheticPilotBudget budget;
    @Autowired private PlatformTransactionManager transactionManager;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        try {
            postgres = EmbeddedPostgres.builder().setLocaleConfig("locale", "C").start();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @AfterAll
    static void closeDatabase() throws IOException {
        if (postgres != null) postgres.close();
    }

    @BeforeEach
    void resetTestBudget() {
        jdbc.update("DELETE FROM ai_request.synthetic_pilot_reservation");
        jdbc.update("""
                UPDATE ai_request.synthetic_pilot_budget
                SET enabled=false, input_microusd_per_million=NULL, output_microusd_per_million=NULL
                """);
    }

    @Test
    void deniesUnpricedOrDisabledBudgetsAndPreservesReservationsWhenStopped() {
        assertThat(budget.reserve(UUID.randomUUID())).isFalse();
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("UPDATE ai_request.synthetic_pilot_budget SET enabled=true"));
        enableWithRates(1, 1);
        assertThat(budget.reserve(UUID.randomUUID())).isTrue();
        jdbc.update("UPDATE ai_request.synthetic_pilot_budget SET enabled=false");
        assertThat(budget.reserve(UUID.randomUUID())).isFalse();
        assertThat(reservations()).containsExactly(1L);
    }

    @Test
    void inspectsBudgetWithoutReservingOrClaimingLiveReadiness() {
        assertThat(budget.inspect()).isEqualTo(new SyntheticPilotBudget.BudgetSnapshot(
                SyntheticPilotBudget.BudgetGate.DISABLED, 0, 0, null));
        enableWithRates(750_000, 4_500_000);
        assertThat(budget.inspect()).isEqualTo(new SyntheticPilotBudget.BudgetSnapshot(
                SyntheticPilotBudget.BudgetGate.BUDGET_CAPACITY_ONLY, 0, 0, 5376L));
        assertThat(reservations()).isEmpty();

        assertThat(budget.reserve(UUID.randomUUID())).isTrue();
        jdbc.update("UPDATE ai_request.synthetic_pilot_budget SET enabled=false");
        assertThat(budget.inspect()).isEqualTo(new SyntheticPilotBudget.BudgetSnapshot(
                SyntheticPilotBudget.BudgetGate.DISABLED, 1, 5376, null));
    }

    @Test
    void inspectionDistinguishesAttemptAndCostLimits() {
        enableWithRates(750_000, 4_500_000);
        for (int attempt = 0; attempt < 100; attempt++) {
            assertThat(budget.reserve(UUID.randomUUID())).isTrue();
        }
        assertThat(budget.inspect().gate()).isEqualTo(SyntheticPilotBudget.BudgetGate.ATTEMPT_LIMIT);
        assertThat(budget.inspect().attempts()).isEqualTo(100);

        jdbc.update("DELETE FROM ai_request.synthetic_pilot_reservation");
        enableWithRates(125_000_000, 1_929_687_500);
        assertThat(budget.reserve(UUID.randomUUID())).isTrue();
        assertThat(budget.inspect().gate()).isEqualTo(SyntheticPilotBudget.BudgetGate.COST_LIMIT);
        assertThat(budget.inspect().attempts()).isEqualTo(1);
    }

    @Test
    void inspectionFailsClosedWhenBudgetRowIsMissing() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.update("DELETE FROM ai_request.synthetic_pilot_budget");
            assertThat(budget.inspect().gate()).isEqualTo(SyntheticPilotBudget.BudgetGate.DATA_UNAVAILABLE);
            status.setRollbackOnly();
        });
    }

    @Test
    void commitsBeforeTheCallerOutcomeAndRejectsDuplicateAttempts() {
        enableWithRates(750_000, 4_500_000);
        UUID attempt = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(budget.reserve(attempt)).isTrue();
            status.setRollbackOnly();
        });
        assertThat(budget.reserve(attempt)).isFalse();
        assertThat(reservations()).containsExactly(5376L);
    }

    @Test
    void rejectsTheHundredAndFirstAttemptEvenWhenMoneyRemains() {
        enableWithRates(750_000, 4_500_000);
        for (int attempt = 0; attempt < 100; attempt++) {
            assertThat(budget.reserve(UUID.randomUUID())).isTrue();
        }
        assertThat(budget.reserve(UUID.randomUUID())).isFalse();
        assertThat(reservations()).hasSize(100).containsOnly(5376L);
    }

    @Test
    void concurrentAttemptsCannotOverbookTheMoneyLimit() throws Exception {
        enableWithRates(125_000_000, 1_929_687_500);
        var start = new CountDownLatch(1);
        try (var callers = Executors.newFixedThreadPool(2)) {
            var first = callers.submit(() -> { start.await(); return budget.reserve(UUID.randomUUID()); });
            var second = callers.submit(() -> { start.await(); return budget.reserve(UUID.randomUUID()); });
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(reservations()).containsExactly(1_500_000L);
    }

    @Test
    void rejectsAPriceAboveTheWholeBudgetWithoutOverflow() {
        enableWithRates(Long.MAX_VALUE, Long.MAX_VALUE);
        assertThat(budget.reserve(UUID.randomUUID())).isFalse();
        assertThat(reservations()).isEmpty();
    }

    @Test
    void commitsBeforeTheLoopbackPostAndReturnsTheCheckedCitation() throws IOException {
        enableWithRates(750_000, 4_500_000);
        try (var loopback = new Loopback(false)) {
            var pilot = loopback.pilot();
            var preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(pilot.run(preview, preview.attemptId())).isEqualTo(
                        new SyntheticPilot.Result(SyntheticPilot.Status.COMPLETED, "Five.", List.of("e1")));
                status.setRollbackOnly();
            });

            assertThat(loopback.posts.get()).isEqualTo(1);
            assertThat(loopback.reservedAtReceiver.get()).containsExactly(preview.attemptId());
            assertThat(reservations()).containsExactly(5376L);
        }
    }

    @Test
    void doesNotPostWithoutConfirmationOrAnEnabledBudget() throws IOException {
        try (var loopback = new Loopback(false)) {
            var pilot = loopback.pilot();
            var preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);
            assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
            enableWithRates(750_000, 4_500_000);
            assertThat(pilot.run(preview, null).status()).isEqualTo(SyntheticPilot.Status.CONFIRMATION_REQUIRED);
            assertThat(loopback.posts.get()).isZero();
            assertThat(reservations()).isEmpty();
        }
    }

    @Test
    void keepsTheReservationOnLoopbackBodyTimeoutAndRejectsPreviewReuse() throws IOException {
        enableWithRates(750_000, 4_500_000);
        try (var loopback = new Loopback(true)) {
            var pilot = loopback.pilot();
            var preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);

            assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.MODEL_UNAVAILABLE);
            assertThat(loopback.timeout.get()).isInstanceOf(HttpTimeoutException.class);
            assertThat(loopback.bodyStarted.getCount()).isZero();
            assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
            assertThat(loopback.posts.get()).isEqualTo(1);
            assertThat(reservations()).containsExactly(5376L);
        }
    }

    private final class Loopback implements AutoCloseable {
        private static final byte[] COMPLETED = """
                {"object":"response","status":"completed","model":"gpt-6-sol","output":[
                  {"type":"message","role":"assistant","status":"completed","content":[
                    {"type":"output_text","text":"{\\"answer\\":\\"Five.\\",\\"citationRefs\\":[\\"e1\\"]}"}
                  ]}
                ]}
                """.getBytes(StandardCharsets.UTF_8);
        private final AtomicInteger posts = new AtomicInteger();
        private final AtomicReference<List<UUID>> reservedAtReceiver = new AtomicReference<>();
        private final AtomicReference<HttpTimeoutException> timeout = new AtomicReference<>();
        private final CountDownLatch bodyStarted = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final HttpServer server;
        private final URI endpoint;
        private final PilotHttpExchange exchange;
        private final Duration deadline;

        Loopback(boolean stallBody) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PackyPilotTransport.ENDPOINT.getPath());
            exchange = new PilotHttpExchange(endpoint);
            deadline = Duration.ofSeconds(stallBody ? 2 : 5);
            server.createContext(endpoint.getPath(), request -> {
                try (request) {
                    posts.incrementAndGet();
                    request.getRequestBody().readAllBytes();
                    reservedAtReceiver.set(jdbc.query("SELECT attempt_id FROM ai_request.synthetic_pilot_reservation",
                            (row, index) -> row.getObject(1, UUID.class)));
                    request.getResponseHeaders().set("Content-Type", "application/json");
                    request.sendResponseHeaders(200, COMPLETED.length);
                    if (stallBody) {
                        request.getResponseBody().write(COMPLETED[0]);
                        request.getResponseBody().flush();
                        bodyStarted.countDown();
                        release.await(10, TimeUnit.SECONDS);
                    } else {
                        request.getResponseBody().write(COMPLETED);
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
        }

        SyntheticPilot pilot() {
            var transport = new PackyPilotTransport(new PilotResponsesCodec(new ObjectMapper()),
                    this::sendOverLoopback, "loopback-test-only");
            return new SyntheticPilot(budget, request -> 512, transport);
        }

        private HttpResponse<InputStream> sendOverLoopback(HttpRequest request) throws IOException, InterruptedException {
            assertThat(request.uri()).isEqualTo(PackyPilotTransport.ENDPOINT);
            assertThat(reservations()).containsExactly(5376L);
            var localRequest = HttpRequest.newBuilder(request, (name, value) -> true)
                    .uri(endpoint).timeout(deadline).build();
            try {
                return withSupplierUri(exchange.sendOnce(localRequest));
            } catch (HttpTimeoutException exception) {
                timeout.set(exception);
                throw exception;
            }
        }

        @Override
        public void close() {
            release.countDown();
            exchange.close();
            server.stop(0);
        }
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<InputStream> withSupplierUri(HttpResponse<InputStream> loopbackResponse) {
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.uri()).thenReturn(PackyPilotTransport.ENDPOINT);
        when(response.statusCode()).thenReturn(loopbackResponse.statusCode());
        when(response.headers()).thenReturn(loopbackResponse.headers());
        when(response.body()).thenReturn(loopbackResponse.body());
        return response;
    }

    private void enableWithRates(long input, long output) {
        jdbc.update("""
                UPDATE ai_request.synthetic_pilot_budget
                SET enabled=true, input_microusd_per_million=?, output_microusd_per_million=?
                """, input, output);
    }

    private List<Long> reservations() {
        return jdbc.queryForList("SELECT reserved_microusd FROM ai_request.synthetic_pilot_reservation", Long.class);
    }
}
