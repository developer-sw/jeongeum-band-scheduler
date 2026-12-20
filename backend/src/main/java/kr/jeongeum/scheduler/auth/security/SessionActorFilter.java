package kr.jeongeum.scheduler.auth.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import kr.jeongeum.scheduler.common.security.SecurityErrorHandler;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.web.filter.OncePerRequestFilter;

/** Reject a stale tab before CSRF or authentication calls getSession and slides the JDBC expiry. */
public final class SessionActorFilter extends OncePerRequestFilter {
    static final String HEADER = "X-Jeongeum-Actor";
    private final SessionRepository<? extends Session> sessions;
    private final SecurityErrorHandler errors;

    public SessionActorFilter(SessionRepository<? extends Session> sessions, SecurityErrorHandler errors) {
        this.sessions = sessions;
        this.errors = errors;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        String expected = request.getHeader(HEADER);
        if (expected != null && !matches(request.getRequestedSessionId(), expected)) {
            reject(errors, request, response);
            return;
        }
        // Matching only permits the usual CSRF, authentication and current member checks to run.
        chain.doFilter(request, response);
    }

    private boolean matches(String sessionId, String expected) {
        Session session = sessionId == null ? null : sessions.findById(sessionId);
        if (session == null) return false;
        SecurityContext context = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        var authentication = context == null ? null : context.getAuthentication();
        return authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof MemberPrincipal principal
                && Long.toString(principal.memberId()).equals(expected);
    }

    static void reject(SecurityErrorHandler errors, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        errors.reject(request, response, 401, "SESSION_CHANGED", "로그인 계정이 변경되었습니다. 다시 확인해 주세요.");
    }
}
