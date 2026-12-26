package kr.jeongeum.scheduler.push.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kr.jeongeum.scheduler.common.api.ApiException;
import kr.jeongeum.scheduler.push.api.PushRequests.Confirmation;

/** One process, no persistence. The sweeper and revocation callbacks take only this monitor, never DB locks. */
final class PushChallenges {
    private static final int LIFETIME_SECONDS = 120;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<UUID, Pending> active = new HashMap<>();
    private final List<Attempt> budget = new ArrayList<>();
    private final Clock clock;

    PushChallenges(Clock clock) { this.clock = clock; }

    // Never retain subscription data in the anti-replay / rate budget.
    private record Attempt(long owner, UUID flow, Instant at) {}

    static final class Pending {
        private final long owner;
        private final String digest;
        private final PushInputs.Validated device;
        private final long started;
        final Instant expiresAt;
        private final byte[] expected;
        private boolean accepted;
        private Long reserved;

        Pending(long owner, String digest, PushInputs.Validated device, Instant now, long started) {
            this.owner = owner;
            this.digest = digest;
            this.device = device;
            this.started = started;
            this.expiresAt = now.plusSeconds(LIFETIME_SECONDS);
            byte[] nonce = new byte[32];
            RANDOM.nextBytes(nonce);
            this.expected = Base64.getUrlEncoder().withoutPadding().encode(nonce);
            Arrays.fill(nonce, (byte) 0);
        }

        boolean expired(Instant now) {
            return !now.isBefore(expiresAt) || System.nanoTime() - started >= Duration.ofSeconds(LIFETIME_SECONDS).toNanos();
        }

        void erase() { Arrays.fill(expected, (byte) 0); }
    }

    synchronized Pending begin(long owner, String digest, UUID flow, PushInputs.Validated device,
                               Instant requestedAt, long started) {
        sweep();
        Instant now = clock.instant();
        if (budget.size() >= 20 || budget.stream().filter(a -> a.owner() == owner).count() >= 3
                || budget.stream().anyMatch(a -> a.owner() == owner && now.isBefore(a.at().plusSeconds(60)))) {
            throw new ApiException(429, "PROOF_WAIT", "잠시 후 다시 요청해 주세요.");
        }
        require(active.size() < 20 && budget.stream().noneMatch(a -> a.flow().equals(flow))
                && active.values().stream().noneMatch(p -> p.owner == owner || p.device.endpoint().equals(device.endpoint())));
        Pending next = new Pending(owner, digest, device, requestedAt, started);
        require(!next.expired(now));
        active.put(flow, next);
        budget.add(new Attempt(owner, flow, now));
        return next;
    }

    synchronized PushConfirmationSender.Notice notice(UUID flow, Pending pending) {
        require(current(flow, pending));
        return new PushConfirmationSender.Notice("VERIFY_PUSH_V1", flow,
                new String(pending.expected, StandardCharsets.US_ASCII));
    }

    synchronized boolean current(UUID flow, Pending pending) {
        sweep();
        return active.get(flow) == pending;
    }

    synchronized void accepted(UUID flow, Pending pending) {
        require(current(flow, pending));
        pending.accepted = true;
    }

    private Pending matching(long owner, String digest, UUID flow, PushInputs.Validated device) {
        sweep();
        Pending p = active.get(flow);
        require(p != null && p.accepted && p.owner == owner && p.digest.equals(digest) && p.device.equals(device));
        return p;
    }

    synchronized void received(long owner, String digest, Confirmation form, PushInputs.Validated device) {
        Pending p = matching(owner, digest, form.flow(), device);
        require(p.reserved == null && form.receipt() != null && form.receipt().matches("[A-Za-z0-9_-]{43}"));
        byte[] supplied = form.receipt().getBytes(StandardCharsets.US_ASCII);
        try {
            require(MessageDigest.isEqual(supplied, p.expected));
            p.erase();
        } finally {
            Arrays.fill(supplied, (byte) 0);
        }
    }

    synchronized void reserve(long owner, String digest, UUID flow, PushInputs.Validated device, long id) {
        matching(owner, digest, flow, device).reserved = id;
    }

    synchronized long consume(long owner, String digest, Confirmation form, PushInputs.Validated device) {
        Pending p = matching(owner, digest, form.flow(), device);
        require(p.reserved != null && p.reserved.toString().equals(form.planned()));
        discard(form.flow(), p);
        return p.reserved;
    }

    synchronized void cancel(long owner, String digest, UUID flow) {
        Pending p = active.get(flow);
        if (p != null && p.owner == owner && p.digest.equals(digest)) discard(flow, p);
    }

    synchronized void discard(UUID flow, Pending pending) {
        if (active.remove(flow, pending)) pending.erase();
    }

    synchronized void revokeMember(long owner) {
        removeIf(p -> p.owner == owner);
    }

    synchronized void revokeSession(String digest) {
        removeIf(p -> p.digest.equals(digest));
    }

    synchronized void sweep() {
        Instant now = clock.instant();
        removeIf(p -> p.expired(now));
        budget.removeIf(a -> !now.isBefore(a.at().plusSeconds(600)));
    }

    private void removeIf(java.util.function.Predicate<Pending> expired) {
        active.values().removeIf(p -> {
            if (!expired.test(p)) return false;
            p.erase();
            return true;
        });
    }

    synchronized void clear() {
        active.values().forEach(Pending::erase);
        active.clear();
        budget.clear();
    }

    synchronized int pending() { return active.size(); }

    static void require(boolean condition) {
        if (!condition) throw PushSubscriptionService.proofRequired();
    }
}
