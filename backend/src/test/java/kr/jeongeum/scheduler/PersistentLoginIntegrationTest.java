package kr.jeongeum.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import kr.jeongeum.scheduler.member.domain.Member;
import kr.jeongeum.scheduler.member.repository.MemberRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"jeongeum.privacy.enabled=true", "jeongeum.recurring.worker.enabled=false",
                "jeongeum.exchange.worker.enabled=false", "jeongeum.reminder.worker.enabled=false",
                "jeongeum.push.worker.enabled=false", "jeongeum.push.enabled=false"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(90)
class PersistentLoginIntegrationTest {
    private static final int PERSISTENT_SECONDS = 90 * 24 * 60 * 60;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            "postgres@sha256:3645570cccdfa447589da9f57dd740faa29b30938e861289a5574b6ca6b03826")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")
            .withDatabaseName("persistent_login_test").withUsername("persistent_login_test")
            .withPassword(UUID.randomUUID().toString()).withStartupTimeout(Duration.ofMinutes(2));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("APP_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("APP_DB_USERNAME", POSTGRES::getUsername);
        registry.add("APP_DB_PASSWORD", POSTGRES::getPassword);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired MemberRepository members;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcIndexedSessionRepository sessions;
    @Autowired ObjectMapper json;

    private String password;
    private Member member;

    @BeforeEach
    void setup() {
        // The shared application keeps its login limits by member ID across test methods.
        jdbc.execute("TRUNCATE invitation_codes, users, spring_session CONTINUE IDENTITY CASCADE");
        password = UUID.randomUUID().toString();
        member = members.insert("fixture-" + UUID.randomUUID().toString().substring(0, 16),
                passwords.encode(password), "합성 로그인 유지 회원", "MEMBER", Instant.now()).orElseThrow();
    }

    @Test
    void loginIssuesNinetyDayHttpOnlyCookieAndJdbcSessionAndRotatesAnonymousIdentity() throws Exception {
        Client client = new Client(port);
        JsonNode csrf = client.csrf();
        String anonymousCookie = client.cookie();
        String anonymousId = decodeCookie(anonymousCookie);
        var loggedIn = client.send("POST", "/api/v1/auth/login",
                Map.of("loginId", member.loginId(), "password", password), csrf);
        assertEquals(200, loggedIn.statusCode());
        String cookie = persistentCookie(loggedIn);
        assertFalse(anonymousCookie.equals(cookie), "Login must rotate the session identity");
        assertNull(sessions.findById(anonymousId));
        assertPersistentMetadata(decodeCookie(cookie));
        assertEquals(Long.toString(member.id()), data(loggedIn).get("id").asString());
        assertFalse(loggedIn.body().contains(password));
    }

    @Test
    void repeatedAnonymousCsrfAndUnauthorizedReadsDoNotContinuouslyRenewPersistentCookie() throws Exception {
        Client client = new Client(port);
        var firstCsrf = client.get("/api/v1/auth/csrf");
        assertEquals(200, firstCsrf.statusCode());
        // Cookie persistence alone does not extend the server-side anonymous session.
        persistentCookie(firstCsrf);
        for (int repeat = 0; repeat < 2; repeat++) {
            var csrf = client.get("/api/v1/auth/csrf");
            assertEquals(200, csrf.statusCode());
            assertNoPositiveSessionCookie(csrf);
            var anonymous = client.get("/api/v1/auth/me");
            assertError(anonymous, 401, "AUTHENTICATION_REQUIRED");
            assertNoPositiveSessionCookie(anonymous);
        }
    }

    @Test
    void restoresCookieInNewClientAfterFortyFiveIdleDaysAndSlidesSameSessionAndCookie() throws Exception {
        Client original = login(new Client(port));
        String originalCookie = original.cookie();
        String sessionId = decodeCookie(originalCookie);
        ageSession(sessionId, Duration.ofDays(45), PERSISTENT_SECONDS);
        assertTrue(jdbc.queryForObject("SELECT last_access_time FROM spring_session WHERE session_id = ?",
                Long.class, sessionId) < System.currentTimeMillis() - Duration.ofMinutes(30).toMillis());

        // A fresh transport/cookie store has only the persisted browser cookie, no previous client state.
        Client reopened = new Client(port, originalCookie);
        long before = System.currentTimeMillis();
        var restored = reopened.get("/api/v1/auth/me");
        long after = System.currentTimeMillis();
        assertEquals(200, restored.statusCode());
        String refreshedCookie = persistentCookie(restored);
        assertTrue(originalCookie.equals(refreshedCookie), "A refresh must keep the existing session identity");
        assertEquals(Long.toString(member.id()), data(restored).get("id").asString());
        assertPersistentMetadata(sessionId);
        long accessed = jdbc.queryForObject("SELECT last_access_time FROM spring_session WHERE session_id = ?",
                Long.class, sessionId);
        long expires = jdbc.queryForObject("SELECT expiry_time FROM spring_session WHERE session_id = ?",
                Long.class, sessionId);
        assertTrue(accessed >= before - 2000 && accessed <= after + 2000, "Successful use must refresh last access");
        assertTrue(expires >= before + Duration.ofDays(90).toMillis() - 2000
                && expires <= after + Duration.ofDays(90).toMillis() + 2000, "Successful use must slide the JDBC expiry");
    }

    @Test
    void exactlyNinetyDaysIdleCannotAuthenticateOrIssuePositivePersistentCookie() throws Exception {
        Client client = login(new Client(port));
        String cookie = client.cookie();
        ageSession(decodeCookie(cookie), Duration.ofDays(90), PERSISTENT_SECONDS);
        var expired = new Client(port, cookie).get("/api/v1/auth/me");
        assertError(expired, 401, "AUTHENTICATION_REQUIRED");
        assertNoPositiveSessionCookie(expired);
        assertNull(sessions.findById(decodeCookie(cookie)));
    }

    @Test
    void moreThanNinetyDaysIdleCannotAuthenticateOrExtendExpiredCookie() throws Exception {
        Client client = login(new Client(port));
        String cookie = client.cookie();
        ageSession(decodeCookie(cookie), Duration.ofDays(91), PERSISTENT_SECONDS);
        var expired = new Client(port, cookie).get("/api/v1/auth/me");
        assertError(expired, 401, "AUTHENTICATION_REQUIRED");
        assertNoPositiveSessionCookie(expired);
        assertNull(sessions.findById(decodeCookie(cookie)));
    }

    @Test
    void logoutDeletesPersistentCookieRejectsReplayAndPreservesOtherDeviceSession() throws Exception {
        Client first = login(new Client(port));
        Client otherDevice = login(new Client(port));
        String oldCookie = first.cookie();
        String otherCookie = otherDevice.cookie();
        var logout = first.mutate("POST", "/api/v1/auth/logout", Map.of());
        assertEquals(204, logout.statusCode());
        assertDeletionCookie(logout);
        assertNoPositiveSessionCookie(logout);
        assertNull(sessions.findById(decodeCookie(oldCookie)));
        var replayed = new Client(port, oldCookie).get("/api/v1/auth/me");
        assertError(replayed, 401, "AUTHENTICATION_REQUIRED");
        assertNoPositiveSessionCookie(replayed);
        var unaffected = otherDevice.get("/api/v1/auth/me");
        assertEquals(200, unaffected.statusCode());
        assertTrue(otherCookie.equals(persistentCookie(unaffected)), "Logout must preserve the other device session");
        assertNotNull(sessions.findById(decodeCookie(otherCookie)));
    }

    @Test
    void inactiveAndWithdrawnAccountsDeleteSessionWithoutRefreshingPersistentCookie() throws Exception {
        for (String status : List.of("INACTIVE", "WITHDRAWN")) {
            jdbc.update("UPDATE users SET status = 'ACTIVE', version = version + 1 WHERE id = ?", member.id());
            Client client = login(new Client(port));
            String cookie = client.cookie();
            AccountStatusFixture.close(jdbc, member.id(), status);
            var rejected = client.get("/api/v1/auth/me");
            assertError(rejected, 403, "INACTIVE_USER");
            assertDeletionCookie(rejected);
            assertNoPositiveSessionCookie(rejected);
            assertNull(sessions.findById(decodeCookie(cookie)));
            var replayed = new Client(port, cookie).get("/api/v1/auth/me");
            assertError(replayed, 401, "AUTHENTICATION_REQUIRED");
            assertNoPositiveSessionCookie(replayed);
        }
    }

    @Test
    void idleLoginScreenObtainsANewCsrfSessionAtSubmitAndPromotesIt() throws Exception {
        Client visitor = new Client(port);
        visitor.csrf();
        String expired = decodeCookie(visitor.cookie());
        ageSession(expired, Duration.ofMinutes(31), 1800);

        // The UI requests a fresh token on submit, even if a previous visit obtained one.
        JsonNode fresh = visitor.csrf();
        String replacement = decodeCookie(visitor.cookie());
        assertFalse(expired.equals(replacement));
        assertNull(sessions.findById(expired));
        var response = visitor.send("POST", "/api/v1/auth/login",
                Map.of("loginId", member.loginId(), "password", password), fresh);
        assertEquals(200, response.statusCode());
        String authenticated = decodeCookie(persistentCookie(response));
        assertFalse(authenticated.equals(replacement));
        assertNull(sessions.findById(replacement));
        assertPersistentMetadata(authenticated);
        assertEquals(200, visitor.get("/api/v1/auth/me").statusCode());
    }

    @Test
    void loginUpgradesShortLegacyAnonymousSessionToNinetyDays() throws Exception {
        Client client = new Client(port);
        JsonNode csrf = client.csrf();
        String oldCookie = client.cookie();
        ageSession(decodeCookie(oldCookie), Duration.ZERO, 1800);
        var loggedIn = client.send("POST", "/api/v1/auth/login",
                Map.of("loginId", member.loginId(), "password", password), csrf);
        assertEquals(200, loggedIn.statusCode());
        String upgraded = persistentCookie(loggedIn);
        assertFalse(oldCookie.equals(upgraded), "Legacy login must still rotate the session identity");
        assertNull(sessions.findById(decodeCookie(oldCookie)));
        assertPersistentMetadata(decodeCookie(upgraded));
    }

    @Test
    void successfulAuthenticatedRequestUpgradesStillLiveShortLegacySession() throws Exception {
        Client client = login(new Client(port));
        String oldCookie = client.cookie();
        String sessionId = decodeCookie(oldCookie);
        ageSession(sessionId, Duration.ZERO, 1800);
        var upgraded = new Client(port, oldCookie).get("/api/v1/auth/me");
        assertEquals(200, upgraded.statusCode());
        assertTrue(oldCookie.equals(persistentCookie(upgraded)), "Legacy renewal must keep the authenticated identity");
        assertPersistentMetadata(sessionId);
    }

    @Test
    void expiredThirtyMinuteLegacySessionCannotBeRevivedAsNinetyDaySession() throws Exception {
        Client client = login(new Client(port));
        String oldCookie = client.cookie();
        String sessionId = decodeCookie(oldCookie);
        ageSession(sessionId, Duration.ofMinutes(31), 1800);
        var expired = new Client(port, oldCookie).get("/api/v1/auth/me");
        assertError(expired, 401, "AUTHENTICATION_REQUIRED");
        assertNoPositiveSessionCookie(expired);
        assertNull(sessions.findById(sessionId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE session_id = ?",
                Integer.class, sessionId));
    }

    @Test
    @Timeout(240)
    void cookieRestoresAuthenticationAfterRestartingIndependentWebJvmAgainstSameDatabase() throws Exception {
        String persistedCookie;
        String persistedSessionId;
        String firstLogs;
        try (WebProcess first = startWebProcess()) {
            Client original = login(new Client(first.port));
            persistedCookie = original.cookie();
            persistedSessionId = decodeCookie(persistedCookie);
            ageSession(persistedSessionId, Duration.ofDays(45), PERSISTENT_SECONDS);
            firstLogs = first.stop();
        }
        assertPersistentMetadata(persistedSessionId);
        assertSafeProcessLogs(firstLogs, persistedCookie, persistedSessionId);

        String secondLogs;
        try (WebProcess restarted = startWebProcess()) {
            Client recovered = new Client(restarted.port, persistedCookie);
            var restored = recovered.get("/api/v1/auth/me");
            assertEquals(200, restored.statusCode());
            assertEquals(Long.toString(member.id()), data(restored).get("id").asString());
            assertTrue(persistedCookie.equals(persistentCookie(restored)), "Restart must restore the same JDBC session identity");
            assertPersistentMetadata(persistedSessionId);
            assertEquals(204, recovered.mutate("POST", "/api/v1/auth/logout", Map.of()).statusCode());
            assertNull(sessions.findById(persistedSessionId));
            assertError(new Client(port, persistedCookie).get("/api/v1/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            secondLogs = restarted.stop();
        }
        assertSafeProcessLogs(secondLogs, persistedCookie, persistedSessionId);
    }

    @Test
    void anonymousReadsTokenIssuanceAndCleanupHaveMeasuredJdbcCosts() throws Exception {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        var visitor = new Client(port);
        jdbc.execute("SELECT pg_stat_statements_reset()");
        assertEquals(200, visitor.get("/api/v1/health").statusCode());
        assertError(visitor.get("/api/v1/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        reportSessionSql("publicReads");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM spring_session", Integer.class));

        jdbc.execute("SELECT pg_stat_statements_reset()");
        visitor.csrf();
        reportSessionSql("firstCsrf");
        jdbc.execute("SELECT pg_stat_statements_reset()");
        visitor.csrf();
        reportSessionSql("repeatCsrf");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM spring_session", Integer.class));
        int lifetime = jdbc.queryForObject("SELECT max_inactive_interval FROM spring_session", Integer.class);
        System.out.println("SESSION_AUDIT anonymousSeconds=" + lifetime);
        assertEquals(Duration.ofMinutes(30).toSeconds(), lifetime);

        var signedIn = login(new Client(port));
        ageSession(decodeCookie(visitor.cookie()), Duration.ofSeconds(lifetime + 1L), lifetime);
        sessions.cleanUpExpiredSessions();
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM spring_session", Integer.class));
        assertNotNull(sessions.findById(decodeCookie(signedIn.cookie())));
        assertNull(sessions.findById(decodeCookie(visitor.cookie())));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM spring_session_attributes a LEFT JOIN spring_session s
                ON a.session_primary_id = s.primary_id WHERE s.primary_id IS NULL
                """, Integer.class));
    }

    @Test
    void anonymousExpiryCannotRemoveAnotherPrincipalsNinetyDaySessionOrLeaveAttributes() throws Exception {
        // Also exercisable on a PostgreSQL fixture without the optional statistics extension.
        var visitor = new Client(port);
        assertEquals(200, visitor.get("/api/v1/health").statusCode());
        assertError(visitor.get("/api/v1/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM spring_session", Integer.class));
        visitor.csrf();
        String guest = decodeCookie(visitor.cookie());
        visitor.csrf();
        assertEquals(guest, decodeCookie(visitor.cookie()));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM spring_session", Integer.class));
        org.springframework.session.Session guestSession = sessions.findById(guest);
        assertNotNull(guestSession);
        assertEquals(Duration.ofMinutes(30), guestSession.getMaxInactiveInterval());
        var signedIn = login(new Client(port));
        String memberSession = decodeCookie(signedIn.cookie());
        ageSession(guest, Duration.ofSeconds(1801), 1800);
        sessions.cleanUpExpiredSessions();
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM spring_session", Integer.class));
        assertNull(sessions.findById(guest));
        org.springframework.session.Session retained = sessions.findById(memberSession);
        assertNotNull(retained);
        assertEquals(Duration.ofDays(90), retained.getMaxInactiveInterval());
        assertEquals(200, signedIn.get("/api/v1/auth/me").statusCode());
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM spring_session_attributes a LEFT JOIN spring_session s
                ON a.session_primary_id = s.primary_id WHERE s.primary_id IS NULL
                """, Integer.class));
    }

    private void reportSessionSql(String scenario) {
        // Read counters before issuing test-side queries against the session tables.
        var counts = jdbc.queryForMap("""
                SELECT coalesce(sum(calls) FILTER (WHERE query ~* '^SELECT'), 0) AS reads,
                       coalesce(sum(calls) FILTER (WHERE query ~* '^(INSERT|UPDATE|DELETE)'), 0) AS writes
                FROM pg_stat_statements WHERE query ~* '\\mspring_session(_attributes)?\\M'
                  AND query NOT LIKE '%pg_stat_statements%'
                """);
        System.out.println("SESSION_AUDIT " + scenario + " reads=" + counts.get("reads") + " writes=" + counts.get("writes"));
    }

    @Test
    void loginOutcomesAndLatencyStayWithinTheFixedWindowContract() throws Exception {
        var visitor = new Client(port);
        JsonNode token = visitor.csrf();
        long started = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            assertError(visitor.send("POST", "/api/v1/auth/login",
                    Map.of("loginId", member.loginId(), "password", "synthetic-incorrect"), token), 401, "INVALID_CREDENTIALS");
        }
        long rejected = System.nanoTime();
        assertError(visitor.send("POST", "/api/v1/auth/login",
                Map.of("loginId", member.loginId(), "password", password), token), 429, "TOO_MANY_REQUESTS");
        long limited = System.nanoTime();
        Member other = members.insert("fixture-other", passwords.encode(password), "합성 회원", "MEMBER",
                Instant.now()).orElseThrow();
        long admitted = System.nanoTime();
        assertEquals(200, visitor.send("POST", "/api/v1/auth/login",
                Map.of("loginId", other.loginId(), "password", password), token).statusCode());
        long finished = System.nanoTime();
        System.out.printf(Locale.ROOT, "SESSION_AUDIT ok=1 invalid=10 limited=1 meanInvalidMs=%.2f limitedMs=%.2f okMs=%.2f%n",
                (rejected - started) / 10_000_000.0, (limited - rejected) / 1_000_000.0,
                (finished - admitted) / 1_000_000.0);
    }

    @Test
    @Timeout(240)
    void reusedLoginNeverReactivatesAStoredCookieAcrossWebRestarts() throws Exception {
        String oldCookie;
        JsonNode oldToken;
        try (WebProcess first = startWebProcess()) {
            Client original = login(new Client(first.port));
            oldToken = original.csrf();
            oldCookie = original.cookie();
            ageSession(decodeCookie(oldCookie), Duration.ofDays(45), PERSISTENT_SECONDS);
            assertSafeProcessLogs(first.stop(), oldCookie, decodeCookie(oldCookie));
        }
        var admin = members.insert("fixture-admin", passwords.encode(password), "합성 관리자", "GLOBAL_ADMIN",
                Instant.now()).orElseThrow();
        var manager = new Client(port);
        assertEquals(200, manager.mutate("POST", "/api/v1/auth/login",
                Map.of("loginId", admin.loginId(), "password", password)).statusCode());
        var closure = manager.mutate("POST", "/api/v1/users/" + member.id() + "/withdraw",
                Map.of("expectedVersion", member.version(), "reason", "ADMIN_DECISION"));
        assertEquals(200, closure.statusCode());
        assertNull(sessions.findById(decodeCookie(oldCookie)));
        var invitation = manager.mutate("POST", "/api/v1/invitations", Map.of("recipientName", "합성 새 명단"));
        assertEquals(201, invitation.statusCode());
        String token = data(invitation).get("token").asString();
        String newPassword = UUID.randomUUID().toString();
        var registered = new Client(port).mutate("POST", "/api/v1/auth/register",
                Map.of("loginId", member.loginId(), "password", newPassword,
                        "invitationToken", token, "displayName", "합성 새 계정"));
        assertEquals(201, registered.statusCode());
        String nextId = data(registered).get("id").asString();
        assertFalse(nextId.equals(Long.toString(member.id())));
        var signedIn = new Client(port);
        assertEquals(200, signedIn.mutate("POST", "/api/v1/auth/login",
                Map.of("loginId", member.loginId(), "password", newPassword)).statusCode());
        String newCookie = signedIn.cookie();
        assertFalse(oldCookie.equals(newCookie));
        try (WebProcess second = startWebProcess()) {
            var previous = new Client(second.port, oldCookie);
            assertError(previous.get("/api/v1/auth/me"), 401, "AUTHENTICATION_REQUIRED");
            assertError(new Client(second.port, oldCookie).send("POST", "/api/v1/auth/logout", Map.of(), oldToken),
                    403, "CSRF_INVALID");
            var switched = new Client(second.port, newCookie);
            switched.expectedActor = Long.toString(member.id());
            assertError(switched.get("/api/v1/auth/csrf"), 401, "SESSION_CHANGED");
            var recovered = new Client(second.port, newCookie);
            var me = recovered.get("/api/v1/auth/me");
            assertEquals(200, me.statusCode());
            assertEquals(nextId, data(me).get("id").asString());
            assertEquals("MEMBER", data(me).get("globalRole").asString());
            assertEquals(0, data(me).get("teamMemberships").size());
            assertTrue(newCookie.equals(persistentCookie(me)));
            assertPersistentMetadata(decodeCookie(newCookie));
            assertNull(sessions.findById(decodeCookie(oldCookie)));
            String output = second.stop();
            assertSafeProcessLogs(output, oldCookie, decodeCookie(oldCookie));
            assertSafeProcessLogs(output, newCookie, decodeCookie(newCookie));
            assertFalse(output.contains(newPassword) || output.contains(token) || output.contains(member.loginId()));
        }
    }

    private Client login(Client client) throws Exception {
        var response = client.mutate("POST", "/api/v1/auth/login", Map.of("loginId", member.loginId(), "password", password));
        assertEquals(200, response.statusCode());
        persistentCookie(response);
        return client;
    }

    private void ageSession(String sessionId, Duration elapsed, int seconds) {
        long accessed = System.currentTimeMillis() - elapsed.toMillis();
        assertEquals(1, jdbc.update("""
                UPDATE spring_session SET last_access_time = ?, max_inactive_interval = ?, expiry_time = ?
                WHERE session_id = ?
                """, accessed, seconds, accessed + seconds * 1000L, sessionId));
    }

    private void assertPersistentMetadata(String sessionId) {
        assertEquals(PERSISTENT_SECONDS, jdbc.queryForObject(
                "SELECT max_inactive_interval FROM spring_session WHERE session_id = ?", Integer.class, sessionId));
        Long accessed = jdbc.queryForObject("SELECT last_access_time FROM spring_session WHERE session_id = ?", Long.class, sessionId);
        Long expires = jdbc.queryForObject("SELECT expiry_time FROM spring_session WHERE session_id = ?", Long.class, sessionId);
        assertEquals(accessed + PERSISTENT_SECONDS * 1000L, expires.longValue());
    }

    private String persistentCookie(HttpResponse<String> response) {
        List<String> headers = response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("SESSION=")).toList();
        assertFalse(headers.isEmpty(), "A successful authentication/use must issue or renew the persistent cookie");
        String header = headers.getLast();
        assertTrue(header.contains("HttpOnly"), "Persistent cookie must remain HttpOnly");
        assertTrue(header.contains("SameSite=Lax"), "Persistent cookie must retain SameSite=Lax");
        assertTrue(header.contains("Path=/"), "Persistent cookie must use the application root path");
        assertTrue(header.contains("Expires="), "Persistent cookie must have a browser expiry");
        String expiryHeader = Arrays.stream(header.split(";")).map(String::strip)
                .filter(value -> value.startsWith("Expires=")).findFirst().orElseThrow().substring("Expires=".length());
        Instant expires = ZonedDateTime.parse(expiryHeader, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        long remaining = Duration.between(Instant.now(), expires).toSeconds();
        assertTrue(remaining >= PERSISTENT_SECONDS - 10 && remaining <= PERSISTENT_SECONDS + 2,
                "Issuing/renewing a cookie must set its actual expiry ninety days ahead");
        assertFalse(header.contains("Secure"), "Only the local HTTP profile disables Secure");
        HttpCookie cookie = HttpCookie.parse(header).getFirst();
        assertEquals(PERSISTENT_SECONDS, cookie.getMaxAge());
        assertFalse(cookie.getValue().isBlank(), "Persistent cookie must have a nonempty session identity");
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return cookie.getValue();
    }

    private void assertNoPositiveSessionCookie(HttpResponse<String> response) {
        for (String header : response.headers().allValues("Set-Cookie")) {
            if (header.startsWith("SESSION=")) {
                assertTrue(HttpCookie.parse(header).getFirst().getMaxAge() <= 0,
                        "Rejected/logged-out session must never receive a positive persistent lifetime");
            }
        }
    }

    private void assertDeletionCookie(HttpResponse<String> response) {
        assertTrue(response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("SESSION="))
                .map(value -> HttpCookie.parse(value).getFirst()).anyMatch(cookie -> cookie.getMaxAge() == 0),
                "Session termination must clear the browser cookie");
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertEquals(status, response.statusCode());
        assertEquals(code, json.readTree(response.body()).at("/error/code").asString());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertFalse(response.body().contains(password));
    }

    private JsonNode data(HttpResponse<String> response) { return json.readTree(response.body()).get("data"); }
    private String decodeCookie(String cookie) {
        return new String(Base64.getDecoder().decode(cookie), StandardCharsets.UTF_8);
    }

    private WebProcess startWebProcess() throws Exception {
        int childPort;
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) { childPort = socket.getLocalPort(); }
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows") ? "java.exe" : "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-jar",
                "build/libs/jeongeum-band-scheduler-backend-0.0.1-SNAPSHOT.jar", "--spring.profiles.active=local",
                "--jeongeum.push.enabled=false", "--jeongeum.push.worker.enabled=false",
                "--jeongeum.exchange.worker.enabled=false", "--jeongeum.recurring.worker.enabled=false",
                "--jeongeum.reminder.worker.enabled=false", "--jeongeum.privacy.enabled=false",
                "--server.address=127.0.0.1", "--server.port=" + childPort);
        builder.redirectErrorStream(true);
        builder.environment().put("APP_DB_URL", POSTGRES.getJdbcUrl());
        builder.environment().put("APP_DB_USERNAME", POSTGRES.getUsername());
        builder.environment().put("APP_DB_PASSWORD", POSTGRES.getPassword());
        WebProcess child = new WebProcess(builder.start(), childPort);
        try {
            HttpClient probe = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(75)).until(() -> {
                assertTrue(child.process.isAlive(), "Restart test child JVM exited before health was ready");
                try {
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + child.port + "/api/v1/health"))
                            .timeout(Duration.ofSeconds(2)).GET().build();
                    return probe.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
                } catch (java.io.IOException exception) { return false; }
            });
            return child;
        } catch (Throwable failure) {
            child.close();
            throw failure;
        }
    }

    private void assertSafeProcessLogs(String output, String cookie, String sessionId) {
        assertFalse(output.contains(password), "Web process must not log the synthetic account password");
        assertFalse(output.contains(POSTGRES.getPassword()), "Web process must not log its database password");
        assertFalse(output.contains(cookie), "Web process must not log the session cookie");
        assertFalse(output.contains(sessionId), "Web process must not log the session identifier");
    }

    private final class WebProcess implements AutoCloseable {
        private final Process process;
        private final int port;
        private final CompletableFuture<String> output;
        private String completedOutput;
        private volatile boolean stopping;

        WebProcess(Process process, int port) {
            this.process = process;
            this.port = port;
            output = CompletableFuture.supplyAsync(() -> {
                ByteArrayOutputStream captured = new ByteArrayOutputStream();
                try {
                    byte[] buffer = new byte[8192];
                    int length;
                    while ((length = process.getInputStream().read(buffer)) != -1) { captured.write(buffer, 0, length); }
                } catch (java.io.IOException exception) {
                    // Windows may close the pipe as an owned process is terminated.
                    if (!stopping && process.isAlive()) {
                        throw new RuntimeException("Could not capture restart test process output");
                    }
                }
                return captured.toString(StandardCharsets.UTF_8);
            });
        }

        String stop() throws Exception {
            if (completedOutput != null) { return completedOutput; }
            stopping = true;
            try {
                if (process.isAlive()) { process.destroy(); }
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Owned restart test process must terminate");
                }
                completedOutput = output.get(10, TimeUnit.SECONDS);
                return completedOutput;
            } catch (InterruptedException exception) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw exception;
            }
        }

        @Override public void close() throws Exception { stop(); }
    }

    private final class Client {
        private final int targetPort;
        private String expectedActor;
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies)
                .connectTimeout(Duration.ofSeconds(10)).build();

        Client(int port) { this.targetPort = port; }
        Client(int port, String restoredCookie) {
            this(port);
            HttpCookie cookie = new HttpCookie("SESSION", restoredCookie);
            cookie.setVersion(0);
            cookie.setPath("/");
            cookie.setHttpOnly(true);
            cookie.setMaxAge(PERSISTENT_SECONDS);
            cookies.getCookieStore().add(URI.create("http://127.0.0.1:" + targetPort), cookie);
        }

        HttpResponse<String> get(String path) throws Exception { return send("GET", path, null, null); }
        JsonNode csrf() throws Exception {
            var response = get("/api/v1/auth/csrf");
            assertEquals(200, response.statusCode());
            return data(response);
        }
        HttpResponse<String> mutate(String method, String path, Object body) throws Exception {
            return send(method, path, body, csrf());
        }
        HttpResponse<String> send(String method, String path, Object body, JsonNode csrf) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + targetPort + path)).timeout(Duration.ofSeconds(20));
            if (expectedActor != null) { builder.header("X-Jeongeum-Actor", expectedActor); }
            if (path.endsWith("/withdraw")) { builder.header("Idempotency-Key", UUID.randomUUID().toString()); }
            if (csrf != null) { builder.header(csrf.get("headerName").asString(), csrf.get("token").asString()); }
            if (body != null) { builder.header("Content-Type", "application/json"); }
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        String cookie() {
            return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("SESSION"))
                    .findFirst().orElseThrow().getValue();
        }
    }
}
