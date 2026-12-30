package reader.server.ai;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class SyntheticPilotBudget {
    static final int MAX_INPUT_TOKENS = 4096;
    static final int MAX_OUTPUT_TOKENS = 512;
    private static final long MAX_ATTEMPTS = 100;
    private static final long MAX_MICRO_USD = 2_000_000;
    private final JdbcTemplate jdbc;

    public SyntheticPilotBudget(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean reserve(UUID attemptId) {
        if (attemptId == null) return false;
        var rates = jdbc.query("""
                SELECT input_microusd_per_million, output_microusd_per_million
                FROM ai_request.synthetic_pilot_budget WHERE singleton AND enabled FOR UPDATE
                """, (row, index) -> new Rates(row.getLong(1), row.getLong(2)));
        if (rates.isEmpty()) return false;
        BigDecimal cost = rates.getFirst().maxRequestCost();
        if (cost.compareTo(BigDecimal.valueOf(MAX_MICRO_USD)) > 0) return false;
        long reserved = cost.longValueExact();
        var usage = jdbc.queryForObject("""
                SELECT count(*), coalesce(sum(reserved_microusd), 0)
                FROM ai_request.synthetic_pilot_reservation
                """, (row, index) -> new Usage(row.getLong(1), row.getLong(2)));
        if (usage.attempts() >= MAX_ATTEMPTS || usage.microusd() > MAX_MICRO_USD - reserved) return false;
        return jdbc.update("""
                INSERT INTO ai_request.synthetic_pilot_reservation (attempt_id, reserved_microusd)
                VALUES (?, ?) ON CONFLICT (attempt_id) DO NOTHING
                """, attemptId, reserved) == 1;
    }

    BudgetSnapshot inspect() {
        try {
            var configuration = jdbc.query("""
                    SELECT enabled, input_microusd_per_million, output_microusd_per_million
                    FROM ai_request.synthetic_pilot_budget WHERE singleton
                    """, (row, index) -> new Configuration(row.getBoolean(1),
                    (Long) row.getObject(2), (Long) row.getObject(3)));
            if (configuration.size() != 1) return new BudgetSnapshot(BudgetGate.DATA_UNAVAILABLE, 0, 0, null);
            var usage = jdbc.queryForObject("""
                    SELECT count(*), coalesce(sum(reserved_microusd), 0)
                    FROM ai_request.synthetic_pilot_reservation
                    """, (row, index) -> new Usage(row.getLong(1), row.getLong(2)));
            var settings = configuration.getFirst();
            if (!settings.enabled()) {
                return new BudgetSnapshot(BudgetGate.DISABLED, usage.attempts(), usage.microusd(), null);
            }
            if (settings.input() == null || settings.output() == null
                    || settings.input() <= 0 || settings.output() <= 0) {
                return new BudgetSnapshot(BudgetGate.PRICING_UNVERIFIED, usage.attempts(), usage.microusd(), null);
            }
            BigDecimal cost = new Rates(settings.input(), settings.output()).maxRequestCost();
            if (cost.compareTo(BigDecimal.valueOf(MAX_MICRO_USD)) > 0) {
                return new BudgetSnapshot(BudgetGate.COST_LIMIT, usage.attempts(), usage.microusd(), null);
            }
            long next = cost.longValueExact();
            BudgetGate gate = usage.attempts() >= MAX_ATTEMPTS ? BudgetGate.ATTEMPT_LIMIT
                    : usage.microusd() > MAX_MICRO_USD - next ? BudgetGate.COST_LIMIT
                    : BudgetGate.BUDGET_CAPACITY_ONLY;
            return new BudgetSnapshot(gate, usage.attempts(), usage.microusd(), next);
        } catch (DataAccessException exception) {
            return new BudgetSnapshot(BudgetGate.DATA_UNAVAILABLE, 0, 0, null);
        }
    }

    enum BudgetGate { DATA_UNAVAILABLE, DISABLED, PRICING_UNVERIFIED, ATTEMPT_LIMIT, COST_LIMIT, BUDGET_CAPACITY_ONLY }

    record BudgetSnapshot(BudgetGate gate, long attempts, long reservedMicrousd, Long nextAttemptMicrousd) { }

    private record Configuration(boolean enabled, Long input, Long output) { }

    private record Rates(long input, long output) {
        BigDecimal maxRequestCost() {
            return BigDecimal.valueOf(input).multiply(BigDecimal.valueOf(MAX_INPUT_TOKENS))
                    .add(BigDecimal.valueOf(output).multiply(BigDecimal.valueOf(MAX_OUTPUT_TOKENS)))
                    .movePointLeft(6).setScale(0, RoundingMode.CEILING);
        }
    }

    private record Usage(long attempts, long microusd) { }
}
