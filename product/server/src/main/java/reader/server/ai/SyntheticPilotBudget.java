package reader.server.ai;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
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

    private record Rates(long input, long output) {
        BigDecimal maxRequestCost() {
            return BigDecimal.valueOf(input).multiply(BigDecimal.valueOf(MAX_INPUT_TOKENS))
                    .add(BigDecimal.valueOf(output).multiply(BigDecimal.valueOf(MAX_OUTPUT_TOKENS)))
                    .movePointLeft(6).setScale(0, RoundingMode.CEILING);
        }
    }

    private record Usage(long attempts, long microusd) { }
}
