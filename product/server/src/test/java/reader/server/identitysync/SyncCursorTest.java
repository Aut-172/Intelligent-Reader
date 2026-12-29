package reader.server.identitysync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class SyncCursorTest {
    private final SyncCursor cursors = new SyncCursor("test-secret-at-least-thirty-two-bytes-123");

    @Test
    void bindsAccountSessionAndEpoch() {
        UUID account = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        String cursor = cursors.encode(account, session, 3, 19);
        assertEquals(19, cursors.decode(cursor, account, session, 3));
        assertEquals("CURSOR_ACCOUNT_MISMATCH", assertThrows(SyncFailure.class,
                () -> cursors.decode(cursor, UUID.randomUUID(), session, 3)).code());
        assertEquals("CURSOR_ACCOUNT_MISMATCH", assertThrows(SyncFailure.class,
                () -> cursors.decode(cursor, account, UUID.randomUUID(), 3)).code());
        assertEquals("REBASE_REQUIRED", assertThrows(SyncFailure.class,
                () -> cursors.decode(cursor, account, session, 4)).code());
        assertEquals("CURSOR_INVALID", assertThrows(SyncFailure.class,
                () -> cursors.decode(cursor + "x", account, session, 3)).code());
    }
}
