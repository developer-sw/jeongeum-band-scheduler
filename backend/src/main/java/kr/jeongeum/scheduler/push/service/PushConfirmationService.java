package kr.jeongeum.scheduler.push.service;

import static kr.jeongeum.scheduler.push.service.PushChallenges.require;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import kr.jeongeum.scheduler.common.api.ApiException;
import kr.jeongeum.scheduler.common.concurrency.DirectoryMutationGuard;
import kr.jeongeum.scheduler.common.security.MemberAccess;
import kr.jeongeum.scheduler.push.api.PushRequests.Confirmation;
import kr.jeongeum.scheduler.push.repository.PushSubscriptionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Receiving a challenge and agreeing to activate it are separate actions. Only confirm inserts a row. */
@Service
public class PushConfirmationService {
    private final boolean configured;
    private final PushConfirmationSender sender;
    private final PushChallenges challenges;
    private final PushSubscriptionRepository subscriptions;
    private final DirectoryMutationGuard guard;
    private final MemberAccess access;
    private final Clock clock;
    private final TransactionTemplate writes;

    public PushConfirmationService(@Value("${jeongeum.push.confirmation.enabled:false}") boolean configured,
            PushConfirmationSender sender, PushSubscriptionRepository subscriptions, DirectoryMutationGuard guard,
            MemberAccess access, Clock clock, PlatformTransactionManager transactions) {
        this.configured = configured;
        this.sender = sender;
        this.subscriptions = subscriptions;
        this.guard = guard;
        this.access = access;
        this.clock = clock;
        this.challenges = new PushChallenges(clock);
        this.writes = new TransactionTemplate(transactions);
        this.writes.setTimeout(10);
    }

    boolean blocksTransfer() { return configured; }
    public boolean enabled() { return configured && sender.enabled(); }

    public record Plan(String subscriptionId, String bindingVersion) {}

    public Object handle(String operation, long owner, String sessionId, Confirmation form) {
        Instant requestedAt = clock.instant();
        long started = System.nanoTime();
        require(enabled());
        if (form == null || form.flow() == null) throw ApiException.invalidInput();
        String digest = PushInputs.sessionDigest(sessionId);
        if (operation.equals("cancel")) {
            require(form.device() == null && form.receipt() == null && form.accept() == null && form.planned() == null);
            return guarded(owner, sessionId, () -> {
                challenges.cancel(owner, digest, form.flow());
                return "CLOSED";
            });
        }
        var device = PushInputs.validate(form.device());
        if (operation.equals("start")) {
            require(Boolean.TRUE.equals(form.accept()) && form.receipt() == null && form.planned() == null);
            // Never keep the directory guard or a DB connection while contacting the provider.
            require(!TransactionSynchronizationManager.isActualTransactionActive());
            var pending = guarded(owner, sessionId, () -> {
                requireNewAddress(owner, device);
                return challenges.begin(owner, digest, form.flow(), device, requestedAt, started);
            });
            send(owner, sessionId, form.flow(), device, pending);
            return "WAITING";
        }
        return guarded(owner, sessionId, () -> {
            if (operation.equals("recover")) return recover(owner, digest, form, device);
            requireNewAddress(owner, device);
            return switch (operation) {
                case "eligible" -> {
                    require(form.receipt() == null && form.accept() == null && form.planned() == null);
                    yield "AVAILABLE";
                }
                case "received" -> {
                    require(form.accept() == null && form.planned() == null);
                    challenges.received(owner, digest, form, device);
                    long planned = subscriptions.reserveSubscriptionId();
                    challenges.reserve(owner, digest, form.flow(), device, planned);
                    yield new Plan(Long.toString(planned), "0");
                }
                case "confirm" -> {
                    require(Boolean.TRUE.equals(form.accept()) && form.receipt() == null);
                    // Burn the reservation even on rollback. Never recycle an erased or retained row.
                    long planned = challenges.consume(owner, digest, form, device);
                    yield subscriptions.insertConfirmed(planned, owner, digest, device, clock.instant()).view(digest);
                }
                default -> throw ApiException.invalidInput();
            };
        });
    }

    private <T> T guarded(long owner, String sessionId, Supplier<T> action) {
        return writes.execute(status -> {
            guard.lock();
            access.activeForMutation(owner);
            challenges.sweep();
            require(enabled() && subscriptions.currentSession(owner, sessionId, clock.instant()));
            return action.get();
        });
    }

    private void requireNewAddress(long owner, PushInputs.Validated device) {
        require(subscriptions.lockEndpoint(device.endpoint()).isEmpty()
                && subscriptions.hasDisposedBindings() && subscriptions.activeCount(owner) < 20);
    }

    private void send(long owner, String sessionId, UUID flow, PushInputs.Validated device, PushChallenges.Pending pending) {
        boolean accepted = false;
        try {
            var notice = challenges.notice(flow, pending);
            boolean sent = sender.sendConfirmation(device, notice, pending.expiresAt, () ->
                    guarded(owner, sessionId, () -> {
                        requireNewAddress(owner, device);
                        return challenges.current(flow, pending);
                    }));
            if (!sent) throw new ApiException(503, "PROOF_UNAVAILABLE", "확인 알림을 보낼 수 없습니다.");
            challenges.accepted(flow, pending);
            accepted = true;
        } finally {
            if (!accepted) challenges.discard(flow, pending);
        }
    }

    private Plan recover(long owner, String digest, Confirmation form, PushInputs.Validated device) {
        require(form.receipt() == null && form.accept() == null);
        var row = subscriptions.lockEndpoint(device.endpoint()).orElseThrow(PushSubscriptionService::proofRequired);
        require(row.active() && row.owner() == owner && digest.equals(row.sessionDigest())
                && device.p256dh().equals(row.p256dh()) && device.auth().equals(row.auth())
                && Long.toString(row.id()).equals(form.planned()));
        return new Plan(Long.toString(row.id()), Long.toString(row.bindingVersion()));
    }

    public void revokeAfterWithdrawal(long owner) {
        if (!configured) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { challenges.revokeMember(owner); }
        });
    }

    void revokeSession(String digest) { challenges.revokeSession(digest); }
    void sweep() { challenges.sweep(); }
    public int pending() { return challenges.pending(); }
    @PreDestroy public void clear() { challenges.clear(); }
}
