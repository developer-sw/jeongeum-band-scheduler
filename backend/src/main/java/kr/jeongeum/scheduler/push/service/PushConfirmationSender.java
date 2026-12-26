package kr.jeongeum.scheduler.push.service;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Direct, single-attempt verification transport. No inbox or business outbox entry. */
public interface PushConfirmationSender {
    boolean enabled();

    /** Return true only on provider acceptance. Call the guard immediately before sending. */
    boolean sendConfirmation(PushInputs.Validated device, Notice notice, Instant expiresAt,
                             BooleanSupplier stillAuthorized);

    record Notice(String type, UUID flow, String receipt) {
        @Override public String toString() { return "Push verification [redacted]"; }
    }
}
