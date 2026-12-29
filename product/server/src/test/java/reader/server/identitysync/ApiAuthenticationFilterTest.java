package reader.server.identitysync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ApiAuthenticationFilterTest {
    private final IdentityService identities = mock(IdentityService.class);
    private final ApiAuthenticationFilter filter = new ApiAuthenticationFilter(identities, new ObjectMapper());

    @Test
    void protectsAiAsWellAsSync() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/ai/queries");
        request.setServletPath("/api/v1/ai/queries");
        request.addHeader("X-Contract-Version", "1");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (incoming, outgoing) -> { throw new AssertionError("unprotected"); });
        assertEquals(401, response.getStatus());
        assertEquals("AUTH_REQUIRED", new ObjectMapper().readTree(response.getContentAsString()).get("code").asText());
    }

    @Test
    void validBearerExposesStableAccountPrincipal() throws Exception {
        UUID account = UUID.randomUUID();
        when(identities.authenticatedSession("opaque")).thenReturn(account);
        var request = new MockHttpServletRequest("GET", "/api/v1/sync/pull");
        request.setServletPath("/api/v1/sync/pull");
        request.addHeader("X-Contract-Version", "1");
        request.addHeader("Authorization", "Bearer opaque");
        var observed = new AtomicReference<String>();
        filter.doFilter(request, new MockHttpServletResponse(),
                (incoming, outgoing) -> observed.set(((jakarta.servlet.http.HttpServletRequest) incoming).getUserPrincipal().getName()));
        assertEquals(account.toString(), observed.get());
        verify(identities).authenticatedSession("opaque");
    }

    @Test
    void loginIsOnlyExemptForPostAndSupportedContract() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/session/login");
        request.setServletPath("/api/v1/session/login");
        request.addHeader("X-Contract-Version", "1");
        var observed = new AtomicReference<String>();
        filter.doFilter(request, new MockHttpServletResponse(), (incoming, outgoing) -> observed.set("allowed"));
        assertEquals("allowed", observed.get());
        assertNull(request.getUserPrincipal());
    }
}
