package kr.jeongeum.scheduler;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import static org.junit.jupiter.api.Assertions.*;

/** An available mock sender does not imply consent to enable confirmation. */
class PushConfirmationDefaultIntegrationTest extends PushConfirmationFixture {
    @Test void disabledDoesNotSendOrBreakExistingRegistrations() throws Exception {
        var b = person();
        long admin = privacyAdministrator();
        var first = success(b.client().write("POST", SUBS, body("known")), 201);
        success(owner.client().write("POST", SUBS, body("a-retired")), 201);
        closeOwner(admin);
        var key = success(b.client().get("/api/v1/push/public-key"), 200);
        assertTrue(key.get("enabled").asBoolean());
        assertFalse(key.get("confirmationEnabled").asBoolean());
        assertError(b.client().write("POST", SUBS, body(FRESH)), 409, "PUSH_PROOF_REQUIRED");
        UUID id = UUID.randomUUID();
        held(b.client(), "eligible", step(id, FRESH));
        held(b.client(), "start", begin(id, FRESH));
        assertEquals(0, mailbox.accepted());
        assertEquals(0, proof.pending());
        assertEquals(first.get("id"), success(b.client().write("POST", SUBS, body("known")), 201).get("id"));
        assertEquals(1, activeB(b));
        retiredInvariant();
    }
}

@TestPropertySource(properties = "jeongeum.push.confirmation.enabled=false")
class PushConfirmationOffIntegrationTest extends PushConfirmationDefaultIntegrationTest {}
