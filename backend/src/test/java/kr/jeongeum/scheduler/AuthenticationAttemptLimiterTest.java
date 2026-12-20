package kr.jeongeum.scheduler;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kr.jeongeum.scheduler.auth.security.AuthenticationAttemptLimiter;
import kr.jeongeum.scheduler.common.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class AuthenticationAttemptLimiterTest {
    @Test
    void loginFailuresExpireAndSuccessfulLoginResetsOnlyItsIdentifier() {
        MutableClock clock = new MutableClock();
        var limiter = new AuthenticationAttemptLimiter(clock);
        for (int attempt = 0; attempt < 10; attempt++) { reject(limiter, "member-one"); }
        ApiException blocked = assertThrows(ApiException.class, () -> limiter.loginAttempt("member-one", () -> true));
        assertEquals(429, blocked.status());
        assertDoesNotThrow(() -> limiter.loginAttempt("member-two", () -> true));
        clock.advance(Duration.ofMinutes(10));
        assertDoesNotThrow(() -> limiter.loginAttempt("member-one", () -> true));
        for (int attempt = 0; attempt < 9; attempt++) { reject(limiter, "member-one"); }
        limiter.loginAttempt("member-one", () -> true);
        reject(limiter, "member-one");
        assertDoesNotThrow(() -> limiter.loginAttempt("member-one", () -> true));
    }

    @Test
    void invitationAndGlobalBudgetsRecoverWithoutUsingProxyAddresses() {
        MutableClock clock = new MutableClock();
        var limiter = new AuthenticationAttemptLimiter(clock);
        for (int attempt = 0; attempt < 60; attempt++) { limiter.beforeInvitation("synthetic-token"); }
        assertThrows(ApiException.class, () -> limiter.beforeInvitation("synthetic-token"));
        assertDoesNotThrow(() -> limiter.beforeInvitation("different-synthetic-token"));
        clock.advance(Duration.ofMinutes(10));
        assertDoesNotThrow(() -> limiter.beforeInvitation("synthetic-token"));

        var globalLimiter = new AuthenticationAttemptLimiter(clock);
        for (int attempt = 0; attempt < 600; attempt++) { globalLimiter.loginAttempt("member-" + attempt, () -> true); }
        assertThrows(ApiException.class, () -> globalLimiter.loginAttempt("next-member", () -> true));
        clock.advance(Duration.ofMinutes(1));
        assertDoesNotThrow(() -> globalLimiter.loginAttempt("next-member", () -> true));
    }

    @Test
    void passwordHashWorkIsBoundedAndCapacityIsReturnedAfterCompletion() throws Exception {
        var limiter = new AuthenticationAttemptLimiter(new MutableClock());
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(4)) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int worker = 0; worker < 4; worker++) {
                futures.add(workers.submit(() -> limiter.passwordWork(() -> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted test computation");
                    }
                    return 1;
                })));
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(ApiException.class, () -> limiter.passwordWork(() -> 2));
            } finally { release.countDown(); }
            for (var future : futures) { assertEquals(1, future.get(5, TimeUnit.SECONDS)); }
            assertEquals(2, limiter.passwordWork(() -> 2));
        }
    }

    @Test
    void pendingVerificationReservesCapacityAndOperationalErrorsReturnIt() throws Exception {
        var limiter = new AuthenticationAttemptLimiter(new MutableClock());
        for (int i = 0; i < 9; i++) reject(limiter, "fixture");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> assertThrows(IllegalStateException.class,
                    () -> limiter.loginAttempt("fixture", () -> {
                        started.countDown();
                        try {
                            if (!finish.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timeout");
                        } catch (InterruptedException ex) {
                            throw new AssertionError(ex);
                        }
                        throw new IllegalStateException("synthetic dependency failure");
                    })));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertEquals(429, assertThrows(ApiException.class,
                        () -> limiter.loginAttempt("fixture", () -> true)).status());
                assertTrue(limiter.loginAttempt("another-member", () -> true));
            } finally {
                finish.countDown();
            }
            pending.get(5, TimeUnit.SECONDS);
        }
        assertTrue(limiter.loginAttempt("fixture", () -> true));
    }

    @Test
    void expiredEntriesAreReclaimedAndInstancesHaveIndependentBudgets() {
        var clock = new MutableClock();
        var limiter = new AuthenticationAttemptLimiter(clock);
        // Inspect entry count only. No identifiers or keys leave this synthetic fixture.
        var entries = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(limiter, "buckets");
        assertNotNull(entries);
        for (int i = 0; i < 20; i++) reject(limiter, "fixture-" + i);
        assertEquals(20, entries.size());
        for (int i = 1; i < 10; i++) reject(limiter, "fixture-0");
        assertEquals(429, assertThrows(ApiException.class,
                () -> limiter.loginAttempt("fixture-0", () -> true)).status());
        var freshInstance = new AuthenticationAttemptLimiter(clock);
        assertTrue(freshInstance.loginAttempt("fixture-0", () -> true));
        clock.advance(Duration.ofMinutes(10));
        assertTrue(limiter.loginAttempt("fixture-0", () -> true));
        assertTrue(entries.isEmpty());
    }

    @Test
    void lateSuccessCannotResetFailuresFromANewWindow() throws Exception {
        var clock = new MutableClock();
        var limiter = new AuthenticationAttemptLimiter(clock);
        CountDownLatch admitted = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> limiter.loginAttempt("fixture", () -> {
                admitted.countDown();
                try {
                    return finish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
            }));
            try {
                assertTrue(admitted.await(5, TimeUnit.SECONDS));
                clock.advance(Duration.ofMinutes(10));
                for (int i = 0; i < 10; i++) reject(limiter, "fixture");
            } finally {
                finish.countDown();
            }
            assertTrue(pending.get(5, TimeUnit.SECONDS));
        }
        assertEquals(429, assertThrows(ApiException.class,
                () -> limiter.loginAttempt("fixture", () -> true)).status());
    }

    @Test
    void sameLoginTextCannotSharePendingFailuresOrAResetAfterInternalIdChanges() {
        var limiter = new AuthenticationAttemptLimiter(new MutableClock());
        var owner = new AtomicReference<>("member:101");
        var denial = new ApiException(401, "INVALID_CREDENTIALS", "synthetic");
        // The original credential lookup has completed. Finish it after the second ID owns the text.
        assertEquals(401, assertThrows(ApiException.class, () -> limiter.loginAttempt(owner::get, id -> id, original -> {
            assertEquals("member:101", original);
            owner.set("member:202");
            for (int i = 0; i < 9; i++) { reject(limiter, owner.get()); }
            throw denial;
        })).status());
        assertTrue(limiter.loginAttempt(owner::get, id -> id, id -> Boolean.TRUE).booleanValue());
        assertTrue(limiter.loginAttempt(() -> "member:101", id -> id, id -> {
            for (int i = 0; i < 10; i++) { reject(limiter, owner.get()); }
            return Boolean.TRUE;
        }).booleanValue());
        assertEquals(429, assertThrows(ApiException.class,
                () -> limiter.loginAttempt(owner::get, id -> id, id -> Boolean.TRUE)).status());
    }

    private static void reject(AuthenticationAttemptLimiter limiter, String id) {
        ApiException failure = assertThrows(ApiException.class, () -> limiter.loginAttempt(id, () -> {
            throw new ApiException(401, "INVALID_CREDENTIALS", "synthetic");
        }));
        assertEquals(401, failure.status());
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-09T00:00:00Z"));
        void advance(Duration duration) { now.updateAndGet(value -> value.plus(duration)); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }
}
