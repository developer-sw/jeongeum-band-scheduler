package kr.jeongeum.scheduler.push.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Frees expired in-memory values even if the client disappears. No delivery or database work. */
@Component
@Profile("!bootstrap-admin")
@ConditionalOnProperty(name = "jeongeum.push.confirmation.enabled", havingValue = "true")
@EnableScheduling
class PushConfirmationCleanup {
    private final PushConfirmationService confirmations;

    PushConfirmationCleanup(PushConfirmationService confirmations) { this.confirmations = confirmations; }

    @Scheduled(fixedDelay = 15000)
    void sweep() { confirmations.sweep(); }
}
