package kr.jeongeum.scheduler.auth.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;
import kr.jeongeum.scheduler.common.api.ApiException;
import kr.jeongeum.scheduler.invitation.service.InvitationTokens;
import org.springframework.stereotype.Component;

/** Single-process protection. Keys are digests; proxy IP addresses and forwarding headers are unused. */
@Component
public class AuthenticationAttemptLimiter {
    private static final Duration WINDOW = Duration.ofMinutes(10);
    private final Map<String, Bucket> buckets = new HashMap<>();
    private final Semaphore passwordComputations = new Semaphore(4);
    private final Clock clock;
    private Instant globalStart;
    private int globalAttempts;

    public AuthenticationAttemptLimiter(Clock clock) { this.clock = clock; }

    public <T> T loginAttempt(String loginId, Supplier<T> authenticate) {
        return loginAttempt(() -> loginId, Function.identity(), ignored -> authenticate.get());
    }

    /** Charge the global budget before lookup. A delayed result stays in the bucket for the original member ID. */
    public <C,T> T loginAttempt(Supplier<C> lookup, Function<C,String> identity, Function<C,T> authenticate) {
        synchronized (this) { globalLimit(); }
        C candidate = lookup.get();
        String key = "login:" + InvitationTokens.digest(identity.apply(candidate));
        Bucket attempt = reserveLogin(key);
        boolean success = false;
        boolean invalidCredentials = false;
        try {
            T result = authenticate.apply(candidate);
            success = true;
            return result;
        } catch (ApiException ex) {
            invalidCredentials = "INVALID_CREDENTIALS".equals(ex.code());
            throw ex;
        } finally {
            synchronized (this) {
                attempt.pending--;
                if (success) attempt.count = 0;
                if (invalidCredentials) attempt.count++;
                if (attempt.count == 0 && attempt.pending == 0) buckets.remove(key, attempt);
            }
        }
    }

    private synchronized Bucket reserveLogin(String key) {
        Bucket attempt = bucket(key);
        if (attempt.count + attempt.pending >= 10) throw limited();
        attempt.pending++;
        return attempt;
    }

    public synchronized void beforeInvitation(String token) {
        globalLimit();
        Bucket bucket = bucket("invitation:" + InvitationTokens.digest(token));
        if (bucket.count >= 60) { throw limited(); }
        bucket.count++;
    }

    public <T> T passwordWork(Supplier<T> operation) {
        if (!passwordComputations.tryAcquire()) { throw limited(); }
        try { return operation.get(); } finally { passwordComputations.release(); }
    }

    private void globalLimit() {
        Instant now = clock.instant();
        if (globalStart == null || !now.isBefore(globalStart.plusSeconds(60))) {
            globalStart = now;
            globalAttempts = 0;
        }
        if (++globalAttempts > 600) { throw limited(); }
    }

    private Bucket bucket(String key) {
        Instant now = clock.instant();
        buckets.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().start.plus(WINDOW)));
        Bucket existing = buckets.get(key);
        if (existing != null) { return existing; }
        if (buckets.size() >= 10_000) { throw limited(); }
        Bucket created = new Bucket(now);
        buckets.put(key, created);
        return created;
    }

    private static ApiException limited() {
        return new ApiException(429, "TOO_MANY_REQUESTS", "요청이 많습니다. 잠시 후 다시 시도해 주세요.");
    }

    private static final class Bucket {
        final Instant start;
        int count;
        int pending;
        Bucket(Instant start) { this.start = start; }
    }
}
