package reader.server.identitysync;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
public class ApiAuthenticationFilter extends OncePerRequestFilter {
    private final IdentityService identities;
    private final ObjectMapper mapper;

    public ApiAuthenticationFilter(IdentityService identities, ObjectMapper mapper) {
        this.identities = identities;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!"1".equals(request.getHeader("X-Contract-Version"))) {
            error(request, response, "CONTRACT_VERSION_UNSUPPORTED", HttpStatus.BAD_REQUEST);
            return;
        }
        String path = request.getServletPath();
        if (request.getMethod().equals("POST") &&
                (path.equals("/api/v1/session/login") || path.equals("/api/v1/session/refresh"))) {
            chain.doFilter(request, response);
            return;
        }
        String header = request.getHeader("Authorization");
        UUID account = header != null && header.startsWith("Bearer ")
                ? identities.authenticatedSession(header.substring(7)) : null;
        if (account == null) {
            error(request, response, "AUTH_REQUIRED", HttpStatus.UNAUTHORIZED);
            return;
        }
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public Principal getUserPrincipal() { return () -> account.toString(); }
            @Override public String getRemoteUser() { return account.toString(); }
        }, response);
    }

    private void error(HttpServletRequest request, HttpServletResponse response, String code, HttpStatus status) throws IOException {
        response.setStatus(status.value());
        response.setContentType("application/json");
        mapper.writeValue(response.getWriter(), SyncErrors.response(code, status, request).getBody());
    }
}
