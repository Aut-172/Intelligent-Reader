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
import org.springframework.http.HttpHeaders;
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
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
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
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (incoming, outgoing) -> observed.set(((jakarta.servlet.http.HttpServletRequest) incoming).getUserPrincipal().getName()));
        assertEquals(account.toString(), observed.get());
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
        verify(identities).authenticatedSession("opaque");
    }

    @Test
    void loginIsOnlyExemptForPostAndSupportedContract() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/session/login");
        request.setServletPath("/api/v1/session/login");
        request.addHeader("X-Contract-Version", "1");
        var observed = new AtomicReference<String>();
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (incoming, outgoing) -> observed.set("allowed"));
        assertEquals("allowed", observed.get());
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
        assertNull(request.getUserPrincipal());
    }

    @Test
    void unsupportedContractIsNotCached() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/session/login");
        request.setServletPath("/api/v1/session/login");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (incoming, outgoing) -> { throw new AssertionError("unsupported contract"); });
        assertEquals(400, response.getStatus());
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
        assertEquals("CONTRACT_VERSION_UNSUPPORTED", new ObjectMapper().readTree(response.getContentAsString()).get("code").asText());
    }

    @Test
    void publicRefreshAndAuthenticatedEventStreamAreNotCached() throws Exception {
        var refresh = new MockHttpServletRequest("POST", "/api/v1/session/refresh");
        refresh.setServletPath("/api/v1/session/refresh");
        refresh.addHeader("X-Contract-Version", "1");
        var refreshResponse = new MockHttpServletResponse();
        filter.doFilter(refresh, refreshResponse, (incoming, outgoing) -> outgoing.getWriter().write("token"));
        assertEquals("token", refreshResponse.getContentAsString());
        assertEquals("no-store", refreshResponse.getHeader(HttpHeaders.CACHE_CONTROL));

        UUID account = UUID.randomUUID();
        when(identities.authenticatedSession("opaque")).thenReturn(account);
        var events = new MockHttpServletRequest("GET", "/api/v1/ai/queries/id/events");
        events.setServletPath("/api/v1/ai/queries/id/events");
        events.addHeader("X-Contract-Version", "1");
        events.addHeader("Authorization", "Bearer opaque");
        var eventsResponse = new MockHttpServletResponse();
        filter.doFilter(events, eventsResponse, (incoming, outgoing) -> {
            outgoing.setContentType("text/event-stream");
            outgoing.getWriter().write("data: example\n\n");
        });
        assertEquals("text/event-stream", eventsResponse.getContentType());
        assertEquals("data: example\n\n", eventsResponse.getContentAsString());
        assertEquals("no-store", eventsResponse.getHeader(HttpHeaders.CACHE_CONTROL));
    }

    @Test
    void nonApiResponseIsUnchanged() throws Exception {
        var request = new MockHttpServletRequest("GET", "/health");
        request.setServletPath("/health");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (incoming, outgoing) -> outgoing.getWriter().write("ok"));
        assertEquals("ok", response.getContentAsString());
        assertNull(response.getHeader(HttpHeaders.CACHE_CONTROL));
    }
}
