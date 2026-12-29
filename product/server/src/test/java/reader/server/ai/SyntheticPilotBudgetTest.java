package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
    void keepsTheCommittedReservationWhenTransportTimesOutAndDoesNotSendThatPreviewAgain() {
        enableWithRates(750_000, 4_500_000);
        var sends = new AtomicInteger();
        var pilot = new SyntheticPilot(budget, request -> 512, request -> {
            assertThat(reservations()).containsExactly(5376L);
            sends.incrementAndGet();
            throw new SocketTimeoutException("simulated timeout");
        });
        var preview = pilot.preview(SyntheticPilot.Sample.LANTERN_TEST);

        assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.MODEL_UNAVAILABLE);
        assertThat(pilot.run(preview, preview.attemptId()).status()).isEqualTo(SyntheticPilot.Status.BUDGET_BLOCKED);
        assertThat(sends.get()).isEqualTo(1);
        assertThat(reservations()).containsExactly(5376L);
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
