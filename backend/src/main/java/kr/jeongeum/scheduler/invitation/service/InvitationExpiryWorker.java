package kr.jeongeum.scheduler.invitation.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Requires both automatic invitation disposal and explicit scheduling opt-in. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Profile("!bootstrap-admin")
@ConditionalOnProperty(name = {"jeongeum.privacy.enabled", "jeongeum.privacy.expiry-worker.enabled"}, havingValue = "true")
public class InvitationExpiryWorker {
    private static final Logger LOG = LoggerFactory.getLogger(InvitationExpiryWorker.class);
    private final InvitationService invitations;

    public InvitationExpiryWorker(InvitationService invitations) { this.invitations = invitations; }

    @Scheduled(fixedDelayString = "${jeongeum.privacy.expiry-worker.delay-ms:60000}")
    public void poll() {
        try { invitations.disposeExpiredInvitations(); }
        catch (RuntimeException unavailable) { LOG.warn("Invitation disposal deferred"); }
    }
}
