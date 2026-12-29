package reader.server.identitysync;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(IdentitySyncController.class)
@Import(SyncService.class)
class SyncRecoveryGateTest {
    private final UUID account = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final UUID device = UUID.randomUUID();

    @Autowired private MockMvc mvc;
    @MockitoBean private IdentityService identities;
    @MockitoBean private SyncCursor cursors;
    @MockitoBean private JdbcTemplate jdbc;

    @BeforeEach
    void session() {
        when(identities.authenticatedSession("test-token")).thenReturn(account);
        when(identities.sessionId("test-token")).thenReturn(session);
        when(identities.deviceId("test-token")).thenReturn(device);
        when(identities.current("test-token")).thenReturn(new SyncContract.CurrentSession(session, device));
    }

    @Test
    void defaultConfigurationRejectsPullAndPushBeforeAccessingSyncData() throws Exception {
        String pull = "/api/v1/sync/pull";
        mvc.perform(get(pull).servletPath(pull).header("X-Contract-Version", "1")
                .header("Authorization", "Bearer test-token"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("SYNC_UNAVAILABLE"));
        String push = "/api/v1/sync/push";
        mvc.perform(post(push).servletPath(push).header("X-Contract-Version", "1")
                .header("Authorization", "Bearer test-token").header("Idempotency-Key", "synthetic-recovery-test")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"deviceId":"%s","syncEpoch":1,"baseRevision":0,"operations":[{
                      "operationId":"%s","entityType":"READING_PROGRESS","entityId":"%s","operationType":"DELETE",
                      "baseRevision":0,"syncEpoch":1,"payloadSchemaVersion":1}]}
                    """.formatted(device, UUID.randomUUID(), UUID.randomUUID())))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("SYNC_UNAVAILABLE"));
        verifyNoInteractions(jdbc, cursors);
    }

    @Test
    void leavesSessionLookupAvailable() throws Exception {
        String current = "/api/v1/session/current";
        mvc.perform(get(current).servletPath(current).header("X-Contract-Version", "1")
                .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sessionId").value(session.toString()));
    }
}
