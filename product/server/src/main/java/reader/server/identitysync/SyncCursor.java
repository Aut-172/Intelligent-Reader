package reader.server.identitysync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SyncCursor {
    private final byte[] key;

    public SyncCursor(@Value("${reader.sync.cursor-secret:}") String secret) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalStateException("READER_SYNC_CURSOR_SECRET must contain at least 32 UTF-8 bytes");
        key = secret.getBytes(StandardCharsets.UTF_8);
    }

    String encode(UUID account, UUID session, long epoch, long revision) {
        String content = account + ":" + session + ":" + epoch + ":" + revision;
        String body = Base64.getUrlEncoder().withoutPadding().encodeToString(content.getBytes(StandardCharsets.UTF_8));
        return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(body));
    }

    long decode(String cursor, UUID account, UUID session, long epoch) {
        if (cursor == null || cursor.length() > 256) invalid();
        try {
            String[] pieces = cursor.split("\\.", -1);
            if (pieces.length != 2 || !MessageDigest.isEqual(sign(pieces[0]), Base64.getUrlDecoder().decode(pieces[1]))) invalid();
            String[] values = new String(Base64.getUrlDecoder().decode(pieces[0]), StandardCharsets.UTF_8).split(":", -1);
            if (values.length != 4) invalid();
            if (!UUID.fromString(values[0]).equals(account) || !UUID.fromString(values[1]).equals(session))
                throw new SyncFailure("CURSOR_ACCOUNT_MISMATCH", HttpStatus.FORBIDDEN);
            if (Long.parseLong(values[2]) != epoch) throw new SyncFailure("REBASE_REQUIRED", HttpStatus.CONFLICT);
            long revision = Long.parseLong(values[3]);
            if (revision < 0) invalid();
            return revision;
        } catch (IllegalArgumentException exception) {
            throw new SyncFailure("CURSOR_INVALID", HttpStatus.BAD_REQUEST);
        }
    }

    private byte[] sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void invalid() { throw new SyncFailure("CURSOR_INVALID", HttpStatus.BAD_REQUEST); }
}
