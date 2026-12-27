package kr.jeongeum.scheduler;

import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import kr.jeongeum.scheduler.push.api.PushRequests;
import kr.jeongeum.scheduler.push.api.PushSubscriptionResponse;
import kr.jeongeum.scheduler.push.service.PushInputs;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import static org.junit.jupiter.api.Assertions.*;

@TestPropertySource(properties = "jeongeum.push.confirmation.enabled=true")
class PushConfirmationIntegrationTest extends PushConfirmationFixture {
    @Test void proofProviderAcceptedButNeverDelivered() throws Exception {
        var b=afterA();
        UUID f=open(b);
        assertEquals(1,mailbox.accepted());
        held(b.client(),"confirm",finalChoice(f,"1"));
        notification(b.member().id(),"local-inbox-only");
        assertEquals(1,inbox.unreadCount(b.member().id()));quiet(b);
        clock.set("2026-10-30T02:02:00Z");
        held(b.client(),"confirm",finalChoice(f,"1"));
        assertEquals(0,proof.pending());quiet(b);
    }
    @Test void proofReceiptAloneAndNoExplicitChoice() throws Exception {
        var b=afterA();UUID f=open(b);
        var form=delivered(f);
        var data=success(b.client().write("POST",PATH+"received",form),200);
        held(b.client(),"received",form);
        var unconfirmed=finalChoice(f,data.get("subscriptionId").asString());
        unconfirmed.remove("accept");
        held(b.client(),"confirm",unconfirmed);quiet(b);
        unconfirmed.put("accept",true);clock.set("2026-10-30T02:02:01Z");
        held(b.client(),"confirm",unconfirmed);quiet(b);
    }
    @Test void proofCancellationReissueAndLatePush() throws Exception {
        var b=afterA();var old=open(b);var late=delivered(old);
        success(b.client().write("POST",PATH+"cancel",Map.of("flow",old)),200);
        assertEquals(0,proof.pending());
        assertError(b.client().write("POST",PATH+"start",begin(UUID.randomUUID(),FRESH)),429,"PROOF_WAIT");
        clock.set("2026-10-30T02:01:00Z");
        var latest=open(b);
        held(b.client(),"received",late);quiet(b);
        var plan=received(b,latest);success(b.client().write("POST",PATH+"confirm",finalChoice(latest,plan)),201);
        assertEquals(1,activeB(b));retiredInvariant();
    }
    @Test void proofRateWindowAndExpiredDelivery() throws Exception {
        var b=afterA();var old=open(b);
        clock.set("2026-10-30T02:02:00Z");
        held(b.client(),"received",delivered(old));
        for(int i=2;i<=3;i++){
            clock.set("2026-10-30T02:0"+i+":00Z");
            var id=open(b);
            success(b.client().write("POST",PATH+"cancel",Map.of("flow",id)),200);
        }
        clock.set("2026-10-30T02:04:00Z");
        assertError(b.client().write("POST",PATH+"start",begin(UUID.randomUUID(),FRESH)),429,"PROOF_WAIT");
        quiet(b);
    }
    @Test void proofLogoutAfterReceiptEndsAttempt() throws Exception {
        var b=afterA();var flow=open(b);var choice=finalChoice(flow,received(b,flow));
        success(b.client().write("POST","/api/v1/auth/logout",null),204);
        assertEquals(0, proof.pending());
        assertEquals(401,b.client().write("POST",PATH+"confirm",choice).statusCode());
        held(login(b.member()),"confirm",choice);
        assertEquals(0,activeB(b));assertEquals(0,count("notification_jobs"));
    }
    @Test void proofAccountOrSessionChangeMustStartOver() throws Exception {
        var b=afterA();var c=person();var flow=open(b);var record=delivered(flow);
        held(c.client(),"received",record);held(login(b.member()),"received",record);
        var data=success(b.client().write("POST",PATH+"received",record),200);
        var form=finalChoice(flow,data.get("subscriptionId").asString());
        held(c.client(),"confirm",form);held(login(b.member()),"confirm",form);
        quiet(b);quiet(c);
    }
    @Test void proofWithdrawalBeforeFinalClick() throws Exception {
        var b=afterA();var flow=open(b);var plan=received(b,flow);
        long admin=jdbc.queryForObject("SELECT id FROM users WHERE global_role='GLOBAL_ADMIN' AND status='ACTIVE'",Long.class);
        lifecycle.withdraw(admin,b.member().id(),UUID.randomUUID().toString(),
            new kr.jeongeum.scheduler.lifecycle.api.LifecycleRequests.Close(0L,"ADMIN_DECISION"));
        assertEquals(0, proof.pending());
        assertEquals(401,b.client().write("POST",PATH+"confirm",finalChoice(flow,plan)).statusCode());
        assertEquals(0,activeB(b));assertEquals(1,count("push_subscriptions"));retiredInvariant();
    }
    @Test void proofRequiresMatchingSubscriptionAtBothSteps() throws Exception {
        var b=afterA();var flow=open(b);var record=delivered(flow);
        var other=new HashMap<>(record);other.put("device",body("changed"));
        held(b.client(),"received",other);
        var keys=new HashMap<>(body(FRESH));
        byte[] update=new byte[16];update[0]=1;
        keys.put("keys",Map.of("p256dh",PUBLIC_KEY,"auth",Base64.getUrlEncoder().withoutPadding().encodeToString(update)));
        other.put("device",keys);held(b.client(),"received",other);
        var result=success(b.client().write("POST",PATH+"received",record),200);
        var finish=finalChoice(flow,result.get("subscriptionId").asString());
        finish.put("device",keys);held(b.client(),"confirm",finish);
        quiet(b);
    }
    @Test void proofDoesNotTakeOtherActiveInactiveOrTransferredBindings() throws Exception {
        var b=person();var c=person();long admin=privacyAdministrator();
        var preserved=register(c.member().id(),"existing","kept");
        var inactive=register(c.member().id(),"second","disabled");
        subscriptions.delete(c.member().id(),Long.parseLong(inactive.id()));
        var first=register(owner.member().id(),"old","moved");
        // Simulate a legitimate transfer completed before confirmation was enabled.
        var repo = context.getBean(kr.jeongeum.scheduler.push.repository.PushSubscriptionRepository.class);
        var device = new PushRequests.Register(endpoint("moved"), new PushRequests.Keys(PUBLIC_KEY, AUTH), "합성 기기");
        seedSession(c.member().id(), "new");
        var digest = PushInputs.sessionDigest("new");
        var moved = repo.update(repo.lockEndpoint(endpoint("moved")).orElseThrow(), c.member().id(), digest,
                PushInputs.validate(device), clock.instant(), true).view(digest);
        assertEquals(first.id(),moved.id());
        register(owner.member().id(),"before","retired");
        closeOwner(admin);
        registerSnapshotCheck(c,preserved,moved);
        for (var suffix:List.of("kept","disabled","moved")){
            assertEquals(409, b.client().write("POST", SUBS, body(suffix)).statusCode());
            held(b.client(),"eligible",step(UUID.randomUUID(),suffix));
            held(b.client(),"start",begin(UUID.randomUUID(),suffix));
        }
        registerSnapshotCheck(c,preserved,moved);
        assertEquals(0,activeB(b));assertEquals(0,mailbox.accepted());
        assertEquals(4,count("push_subscriptions"));retiredInvariant();
    }
    private void registerSnapshotCheck(Person c, PushSubscriptionResponse kept, PushSubscriptionResponse moved) {
        var list=subscriptions.list(c.member().id(),"new");
        assertEquals(3,list.size());assertEquals(2,activeB(c));
        assertTrue(list.contains(moved));
        assertTrue(list.stream().anyMatch(x->x.id().equals(kept.id()) && x.active() && x.bindingVersion().equals(kept.bindingVersion())));
    }
    @Test void proofSecondClaimAndCapacityRechecked() throws Exception {
        var b=afterA();var c=person();var flow=open(b);
        held(c.client(),"start",begin(UUID.randomUUID(),FRESH));
        var plan=received(b,flow);
        // Synthetic capacity race injected through the real validated repository.
        var repo=context.getBean(kr.jeongeum.scheduler.push.repository.PushSubscriptionRepository.class);
        for(int i=0;i<20;i++){
            var req=new PushRequests.Register(endpoint("slot-"+i),new PushRequests.Keys(PUBLIC_KEY,AUTH),"합성 기기");
            repo.insert(b.member().id(),kr.jeongeum.scheduler.push.service.PushInputs.sessionDigest("local"),
                kr.jeongeum.scheduler.push.service.PushInputs.validate(req),clock.instant());
        }
        held(b.client(),"confirm",finalChoice(flow,plan));
        assertEquals(20,activeB(b));assertEquals(0,activeB(c));retiredInvariant();
    }
    @Test void proofConcurrentAndDuplicateConfirmExactlyOnce() throws Exception {
        var b=afterA();var flow=open(b);var plan=received(b,flow);
        var req=finalChoice(flow,plan);
        var csrf=success(b.client().get("/api/v1/auth/csrf"),200);
        try(var pool=Executors.newFixedThreadPool(2)){
            var ready=new CountDownLatch(2);
            java.util.concurrent.Callable<Integer> confirm=()->{
                ready.countDown();assertTrue(ready.await(5,TimeUnit.SECONDS));
                return b.client().send("POST",PATH+"confirm",req,csrf).statusCode();
            };
            var first=pool.submit(confirm);var second=pool.submit(confirm);
            assertEquals(List.of(201,409),java.util.stream.Stream.of(first.get(),second.get()).sorted().toList());
        }
        held(b.client(),"confirm",req);
        assertEquals(1,activeB(b));assertEquals(0,proof.pending());
        assertEquals(2,count("push_subscriptions"));retiredInvariant();
        req.remove("accept");
        var restored = success(b.client().write("POST", PATH+"recover", req), 200);
        assertEquals(plan, restored.get("subscriptionId").asString());
        assertEquals(1,activeB(b));
        held(login(b.member()),"recover",req);
        held(person().client(),"recover",req);
        req.put("device",body("changed"));held(b.client(),"recover",req);
    }
    @Test void proofActivationRollsBackAndRequiresFreshIntentOnInsertFailure() throws Exception {
        var b=afterA();var flow=open(b);var plan=received(b,flow);
        var req=finalChoice(flow,plan);
        jdbc.execute("ALTER TABLE push_subscriptions ADD CONSTRAINT fail_confirm_test CHECK (NOT active) NOT VALID");
        try {
            assertTrue(b.client().write("POST", PATH+"confirm", req).statusCode() >= 400);
        } finally {
            jdbc.execute("ALTER TABLE push_subscriptions DROP CONSTRAINT fail_confirm_test");
        }
        held(b.client(),"confirm",req);quiet(b);
    }
    @Test void proofOldJobsStayCanceledAndInboxIsNotBackfilled() throws Exception {
        var b=person();long admin=privacyAdministrator();
        register(owner.member().id(),"old","erased");
        notification(owner.member().id(),"local-a");
        assertEquals(1,jobs("PENDING"));closeOwner(admin);
        assertEquals(1,jobs("CANCELED"));
        var flow=open(b);var plan=received(b,flow);
        notification(b.member().id(),"local-b");
        success(b.client().write("POST",PATH+"confirm",finalChoice(flow,plan)),201);
        assertEquals(1,jobs("CANCELED"));assertEquals(1,count("notification_jobs"));
        assertEquals(1,inbox.unreadCount(b.member().id()));
        assertEquals(1,activeB(b));assertTrue(sender.deliveries.isEmpty());retiredInvariant();
        assertEquals("MEMBER",members.findById(b.member().id()).orElseThrow().globalRole());
    }
    @Test void proofIsOptInAndProtectedByExistingCsrf() throws Exception {
        var b=afterA();var flow=UUID.randomUUID();
        held(b.client(),"start",step(flow,FRESH));
        assertError(b.client().send("POST",PATH+"start",begin(flow,FRESH),null),403,"CSRF_INVALID");
        assertEquals(0,mailbox.accepted());assertEquals(0,proof.pending());quiet(b);
    }
    @Test void proofHeldDoesNotBreakExistingDeviceOrInbox() throws Exception {
        long admin=privacyAdministrator();
        var b=person();
        var existing=success(b.client().write("POST",SUBS,body("existing-B")),201);
        success(owner.client().write("POST",SUBS,body("a-retired")),201);
        closeOwner(admin);
        assertError(b.client().write("POST",SUBS,body(FRESH)),409,"PUSH_PROOF_REQUIRED");
        var flow=open(b);
        success(b.client().write("POST",PATH+"cancel",Map.of("flow",flow)),200);
        var current=success(b.client().get(SUBS),200).get("subscriptions");
        assertEquals(1,current.size());assertEquals(existing,current.get(0));
        assertEquals(200,b.client().get("/api/v1/notifications").statusCode());
        assertEquals(200,b.client().get("/api/v1/auth/me").statusCode());
        assertTrue(sender.deliveries.isEmpty());assertEquals(0,count("notification_jobs"));
        retiredInvariant();
    }
    @Test void proofRetainedLegacyEndpointNeverReceivesVerification() throws Exception {
        var b=afterA();var c=person();
        var repo=context.getBean(kr.jeongeum.scheduler.push.repository.PushSubscriptionRepository.class);
        var req=new PushRequests.Register(endpoint("legacy"),new PushRequests.Keys(PUBLIC_KEY,AUTH),"합성 기기");
        repo.insert(c.member().id(),kr.jeongeum.scheduler.push.service.PushInputs.sessionDigest("local"),
             kr.jeongeum.scheduler.push.service.PushInputs.validate(req),clock.instant());
        AccountStatusFixture.close(jdbc,c.member().id(),"WITHDRAWN");
        assertError(b.client().write("POST",SUBS,body("legacy")),409,"PUSH_PROOF_REQUIRED");
        held(b.client(),"eligible",step(UUID.randomUUID(),"legacy"));
        held(b.client(),"start",begin(UUID.randomUUID(),"legacy"));
        assertEquals(0,mailbox.accepted());assertEquals(1,activeB(c));quiet(b);
    }

    @Test void eligibleIsReadOnlyAndRequiresAnUnboundAddressAfterDisposal() throws Exception {
        var flow = UUID.randomUUID();
        held(owner.client(), "eligible", step(flow, FRESH));
        held(owner.client(), "start", begin(flow, FRESH));
        var b = afterA();
        assertTrue(success(b.client().get("/api/v1/push/public-key"), 200).get("confirmationEnabled").asBoolean());
        assertEquals("AVAILABLE", success(b.client().write("POST", PATH+"eligible", step(flow, FRESH)), 200).asString());
        assertEquals(0, mailbox.accepted());
        assertEquals(0, proof.pending());
        quiet(b);
    }

    @Test void logoutWhilePreparingStopsDispatchAtLastAuthorizationCheck() throws Exception {
        var b = afterA();
        mailbox.preparing = () -> {
            try { success(b.client().write("POST", "/api/v1/auth/logout", null), 204); }
            catch (Exception ex) { throw new AssertionError("local logout failed"); }
        };
        var response = b.client().write("POST", PATH+"start", begin(UUID.randomUUID(), FRESH));
        assertTrue(Set.of(401,409,503).contains(response.statusCode()));
        assertEquals(0, mailbox.accepted());
        assertEquals(0, proof.pending());
        assertEquals(0, activeB(b));
    }

    @Test void receiptMustBeOriginalAndCannotBecomeAnActivationByItself() throws Exception {
        var b = afterA();
        var id = open(b);
        var form = step(id, FRESH);
        form.put("receipt", "A".repeat(43));
        held(b.client(), "received", form);
        held(b.client(), "confirm", finalChoice(id, "1"));
        quiet(b);
    }

    @Test void cleanupReleasesAnExpiredRequestWithoutClientTraffic() throws Exception {
        var b = afterA();
        open(b);
        assertEquals(1, proof.pending());
        clock.set("2026-10-30T02:02:00Z");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(25))
                .until(() -> proof.pending() == 0);
        quiet(b);
    }

    @Test void loginSwitchInTheOriginalBrowserRevokesThePreviousPlanImmediately() throws Exception {
        var b = afterA();
        var c = person();
        var flow = open(b);
        var form = finalChoice(flow, received(b, flow));
        assertEquals(1, proof.pending());
        success(b.client().write("POST", "/api/v1/auth/login",
                Map.of("loginId", c.member().loginId(), "password", password)), 200);
        assertEquals(0, proof.pending());
        assertEquals(Long.toString(c.member().id()), success(b.client().get("/api/v1/auth/me"), 200).get("id").asString());
        held(b.client(), "confirm", form);
        assertEquals(0, activeB(b));
        quiet(c);
    }

    @Test void unavailableSenderDoesNotEnableConfirmationOrImplicitTransfer() throws Exception {
        var b = person();
        var c = person();
        var existing = success(c.client().write("POST", SUBS, body("other-device")), 201);
        long admin = privacyAdministrator();
        success(owner.client().write("POST", SUBS, body("retired")), 201);
        closeOwner(admin);
        mailbox.available = false;
        assertFalse(success(b.client().get("/api/v1/push/public-key"), 200).get("confirmationEnabled").asBoolean());
        held(b.client(), "start", begin(UUID.randomUUID(), FRESH));
        assertError(b.client().write("POST", SUBS, body("other-device")), 409, "PUSH_PROOF_REQUIRED");
        assertEquals(existing, success(c.client().get(SUBS), 200).get("subscriptions").get(0));
        assertEquals(0, mailbox.accepted());
        quiet(b);
    }

    @Test void receiptCannotBeConsumedTwiceAfterCancellationOrWithAnotherPlan() throws Exception {
        var b = afterA();
        var flow = open(b);
        var request = delivered(flow);
        String plan = success(b.client().write("POST", PATH+"received", request), 200).get("subscriptionId").asString();
        held(b.client(), "confirm", finalChoice(flow, "0"));
        success(b.client().write("POST", PATH+"cancel", Map.of("flow", flow)), 200);
        held(b.client(), "received", request);
        held(b.client(), "confirm", finalChoice(flow, plan));
        assertEquals(0, proof.pending());
        quiet(b);
    }
}
