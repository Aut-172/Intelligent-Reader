package reader.server.identitysync;

import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class IdentityService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public IdentityService(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @PostConstruct
    void provisionDevelopmentAccount() {
        String id = System.getenv("READER_DEV_ACCOUNT_ID");
        String login = System.getenv("READER_DEV_LOGIN");
        String hash = System.getenv("READER_DEV_PASSWORD_HASH");
        if (id == null && login == null && hash == null) return;
        if (id == null || login == null || hash == null || !hash.matches("\\$2[aby]\\$[0-9]{2}\\$.{53}")) {
            throw new IllegalStateException("Development account requires ID, login and bcrypt hash");
        }
        jdbc.update("INSERT INTO identity_sync.account(id, login_name, password_hash) VALUES (?::uuid, ?, ?) " +
                "ON CONFLICT (id) DO NOTHING", UUID.fromString(id).toString(), login, hash);
        var provisioned = jdbc.query("SELECT login_name, password_hash FROM identity_sync.account WHERE id=?::uuid",
                (rs, row) -> new AccountCredentials(rs.getString(1), rs.getString(2)), id);
        if (provisioned.size() != 1 || !provisioned.getFirst().login().equals(login)
                || !provisioned.getFirst().hash().equals(hash))
            throw new IllegalStateException("Development account differs from provisioned database account");
    }

    public SyncContract.Tokens login(SyncContract.Login request) {
        if (request == null || request.loginName() == null || request.password() == null || request.deviceId() == null
                || request.clientVersion() == null || request.clientVersion().isBlank()) invalid();
        return transactions.execute(status -> {
            var accounts = jdbc.query("SELECT id, password_hash FROM identity_sync.account WHERE login_name=?",
                    (rs, row) -> new Account(rs.getObject(1, UUID.class), rs.getString(2)), request.loginName());
            if (accounts.size() != 1 || !BCrypt.checkpw(request.password(), accounts.getFirst().hash()))
                throw new SyncFailure("AUTH_FAILED", HttpStatus.UNAUTHORIZED);
            UUID account = accounts.getFirst().id();
            var existing = jdbc.query("SELECT revoked FROM identity_sync.device_session WHERE account_id=? AND device_id=? FOR UPDATE",
                    (rs, row) -> rs.getBoolean(1), account, request.deviceId());
            if (!existing.isEmpty() && existing.getFirst()) throw new SyncFailure("DEVICE_REVOKED", HttpStatus.FORBIDDEN);
            return issue(account, request.deviceId(), existing.isEmpty() ? UUID.randomUUID() : null);
        });
    }

    private SyncContract.Tokens issue(UUID account, UUID device, UUID newSession) {
        String access = Secrets.token();
        String refresh = Secrets.token();
        Instant accessExpiry = Instant.now().plus(15, ChronoUnit.MINUTES);
        Instant refreshExpiry = Instant.now().plus(30, ChronoUnit.DAYS);
        UUID session = newSession;
        if (session == null) {
            session = jdbc.queryForObject("SELECT id FROM identity_sync.device_session WHERE account_id=? AND device_id=?",
                    UUID.class, account, device);
            jdbc.update("UPDATE identity_sync.device_session SET access_hash=?, previous_refresh_hash=refresh_hash, " +
                            "refresh_hash=?, access_expires_at=?, refresh_expires_at=? WHERE id=?",
                    Secrets.hash(access), Secrets.hash(refresh), accessExpiry.atOffset(ZoneOffset.UTC),
                    refreshExpiry.atOffset(ZoneOffset.UTC), session);
        } else {
            jdbc.update("INSERT INTO identity_sync.device_session(id, account_id, device_id, access_hash, refresh_hash, " +
                            "access_expires_at, refresh_expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    session, account, device, Secrets.hash(access), Secrets.hash(refresh),
                    accessExpiry.atOffset(ZoneOffset.UTC), refreshExpiry.atOffset(ZoneOffset.UTC));
        }
        return new SyncContract.Tokens(access, refresh, session, accessExpiry);
    }

    public SyncContract.Tokens refresh(SyncContract.Refresh request) {
        if (request == null || request.sessionId() == null || request.deviceId() == null || request.refreshToken() == null) invalid();
        var outcome = transactions.execute(status -> {
            var sessions = jdbc.query("SELECT account_id, device_id, refresh_hash, previous_refresh_hash, refresh_expires_at, revoked " +
                    "FROM identity_sync.device_session WHERE id=? FOR UPDATE", (rs, row) -> new Session(
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                    rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getBoolean(6)), request.sessionId());
            if (sessions.isEmpty()) return new RefreshOutcome(null, "SESSION_EXPIRED");
            Session session = sessions.getFirst();
            if (session.revoked() || session.expires().isBefore(Instant.now())) return new RefreshOutcome(null, "SESSION_EXPIRED");
            if (!session.device().equals(request.deviceId())) return new RefreshOutcome(null, "AUTH_FAILED");
            String suppliedHash = Secrets.hash(request.refreshToken());
            if (session.previousHash() != null && session.previousHash().equals(suppliedHash)) {
                jdbc.update("UPDATE identity_sync.device_session SET revoked=true, " +
                        "revocation_revision=(SELECT revision FROM identity_sync.account WHERE id=?) WHERE id=?",
                        session.account(), request.sessionId());
                return new RefreshOutcome(null, "TOKEN_REPLAYED");
            }
            if (!session.hash().equals(suppliedHash)) return new RefreshOutcome(null, "AUTH_FAILED");
            return new RefreshOutcome(issue(session.account(), session.device(), null), null);
        });
        if (outcome.error() != null) throw new SyncFailure(outcome.error(), HttpStatus.UNAUTHORIZED);
        return outcome.tokens();
    }

    public UUID authenticatedSession(String bearer) {
        if (bearer == null || !bearer.matches("[A-Za-z0-9_-]{43}")) return null;
        var result = jdbc.query("SELECT account_id FROM identity_sync.device_session " +
                "WHERE access_hash=? AND NOT revoked AND access_expires_at > now()",
                (rs, row) -> rs.getObject(1, UUID.class), Secrets.hash(bearer));
        return result.isEmpty() ? null : result.getFirst();
    }

    public SyncContract.CurrentSession current(String bearer) {
        var sessions = jdbc.query("SELECT id,device_id FROM identity_sync.device_session " +
                        "WHERE access_hash=? AND NOT revoked AND access_expires_at > now()",
                (rows, index) -> new SyncContract.CurrentSession(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class)),
                Secrets.hash(bearer));
        return requireCurrent(sessions);
    }

    SyncContract.CurrentSession lockCurrent(UUID account, String bearer) {
        return requireCurrent(jdbc.query("SELECT id,device_id FROM identity_sync.device_session " +
                        "WHERE account_id=? AND access_hash=? AND NOT revoked AND access_expires_at > clock_timestamp() FOR UPDATE",
                (rows, index) -> new SyncContract.CurrentSession(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class)),
                account, Secrets.hash(bearer)));
    }

    private static SyncContract.CurrentSession requireCurrent(java.util.List<SyncContract.CurrentSession> sessions) {
        if (sessions.isEmpty()) throw new SyncFailure("AUTH_REQUIRED", HttpStatus.UNAUTHORIZED);
        return sessions.getFirst();
    }

    public long revoke(UUID account, UUID targetDevice, String key) {
        if (targetDevice == null) invalid();
        return transactions.execute(status -> {
            long revision = jdbc.queryForObject("SELECT revision FROM identity_sync.account WHERE id=? FOR UPDATE", Long.class, account);
            var previous = jdbc.query("SELECT target_device_id, revision FROM identity_sync.revocation_request_result " +
                            "WHERE account_id=? AND request_key=?", (rs, row) -> new RevocationRequest(
                            rs.getObject(1, UUID.class), rs.getLong(2)), account, key);
            if (!previous.isEmpty()) {
                if (!previous.getFirst().target().equals(targetDevice))
                    throw new SyncFailure("IDEMPOTENCY_KEY_REUSED", HttpStatus.CONFLICT);
                return previous.getFirst().revision();
            }
            var rows = jdbc.query("SELECT revoked, revocation_revision FROM identity_sync.device_session " +
                    "WHERE account_id=? AND device_id=? FOR UPDATE", (rs, row) -> new Revocation(rs.getBoolean(1),
                    rs.getObject(2, Long.class)), account, targetDevice);
            if (rows.isEmpty()) throw new SyncFailure("DEVICE_NOT_FOUND", HttpStatus.NOT_FOUND);
            long result = rows.getFirst().revoked() && rows.getFirst().revision() != null
                    ? rows.getFirst().revision() : revision;
            if (!rows.getFirst().revoked()) jdbc.update("UPDATE identity_sync.device_session SET revoked=true, " +
                    "revocation_revision=? WHERE account_id=? AND device_id=?", result, account, targetDevice);
            jdbc.update("INSERT INTO identity_sync.revocation_request_result VALUES (?, ?, ?, ?)",
                    account, key, targetDevice, result);
            return result;
        });
    }

    static void invalid() { throw new SyncFailure("INVALID_REQUEST", HttpStatus.BAD_REQUEST); }
    private record Account(UUID id, String hash) {}
    private record AccountCredentials(String login, String hash) {}
    private record Session(UUID account, UUID device, String hash, String previousHash, Instant expires, boolean revoked) {}
    private record RefreshOutcome(SyncContract.Tokens tokens, String error) {}
    private record Revocation(boolean revoked, Long revision) {}
    private record RevocationRequest(UUID target, long revision) {}
}
