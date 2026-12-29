package reader.server.ai;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class AiResultRepository {
    private static final RowMapper<QueryRow> MAPPER = (result, index) -> row(result);
    private final JdbcTemplate jdbc;

    public AiResultRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insert(UUID id, String account, String key, String requestId, byte[] digest, Instant expiry) {
        return jdbc.update("""
                INSERT INTO ai_request.query_result
                    (query_id, account_id, idempotency_key, client_request_id, request_digest, status, expires_at)
                VALUES (?, ?, ?, ?, ?, 'pending', ?)
                ON CONFLICT (account_id, idempotency_key) DO NOTHING
                """, id, account, key, requestId, digest, java.sql.Timestamp.from(expiry)) == 1;
    }

    public QueryRow byKey(String account, String key) {
        return jdbc.query("SELECT * FROM ai_request.query_result WHERE account_id = ? AND idempotency_key = ?",
                MAPPER, account, key).stream().findFirst().orElse(null);
    }

    public QueryRow get(String account, UUID id) {
        return jdbc.query("SELECT * FROM ai_request.query_result WHERE account_id = ? AND query_id = ?",
                MAPPER, account, id).stream().findFirst().orElse(null);
    }

    public boolean start(UUID id) {
        return jdbc.update("UPDATE ai_request.query_result SET status = 'running', result_version = 2 "
                + "WHERE query_id = ? AND status = 'pending' AND expires_at > CURRENT_TIMESTAMP", id) == 1;
    }

    public void complete(UUID id, String answerJson) {
        jdbc.update("UPDATE ai_request.query_result SET status = 'completed', answer_json = CAST(? AS jsonb), "
                + "result_version = 3 WHERE query_id = ? AND status = 'running' "
                + "AND expires_at > CURRENT_TIMESTAMP", answerJson, id);
    }

    public void fail(UUID id, String errorClass) {
        jdbc.update("UPDATE ai_request.query_result SET status = 'failed', error_class = ?, result_version = 3 "
                + "WHERE query_id = ? AND status IN ('pending', 'running')", errorClass, id);
    }

    public void cancel(String account, UUID id) {
        jdbc.update("UPDATE ai_request.query_result SET status = 'cancelled', result_version = 3 "
                + "WHERE account_id = ? AND query_id = ? AND status IN ('pending', 'running')", account, id);
    }

    public void recoverInterrupted() {
        jdbc.update("UPDATE ai_request.query_result SET status = 'failed', error_class = 'INTERRUPTED', "
                + "result_version = 3 WHERE status IN ('pending', 'running')");
    }

    public void clearExpiredAnswers() {
        jdbc.update("UPDATE ai_request.query_result SET answer_json = NULL "
                + "WHERE expires_at <= CURRENT_TIMESTAMP AND answer_json IS NOT NULL");
    }

    private static QueryRow row(ResultSet result) throws SQLException {
        return new QueryRow((UUID) result.getObject("query_id"), result.getString("account_id"),
                result.getString("client_request_id"), result.getBytes("request_digest"), result.getString("status"),
                result.getString("answer_json"), result.getString("error_class"),
                result.getInt("result_version"), result.getTimestamp("expires_at").toInstant());
    }

    public record QueryRow(UUID id, String account, String clientRequestId, byte[] requestDigest, String status,
                           String answerJson, String errorClass, int version, Instant expiresAt) { }
}
