package kr.jeongeum.scheduler;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import kr.jeongeum.scheduler.PushIntegrationTest.FakeSender;
import kr.jeongeum.scheduler.PushIntegrationTest.TestClock;
import kr.jeongeum.scheduler.member.domain.Member;
import kr.jeongeum.scheduler.member.repository.MemberRepository;
import kr.jeongeum.scheduler.notification.repository.NotificationRepository;
import kr.jeongeum.scheduler.push.api.PushRequests;
import kr.jeongeum.scheduler.push.api.PushSubscriptionResponse;
import kr.jeongeum.scheduler.push.service.PushConfirmationSender;
import kr.jeongeum.scheduler.push.service.PushConfirmationService;
import kr.jeongeum.scheduler.push.service.PushInputs;
import kr.jeongeum.scheduler.push.service.PushSettings;
import kr.jeongeum.scheduler.push.service.PushSubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@ActiveProfiles("local")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "jeongeum.privacy.enabled=true", "jeongeum.recurring.worker.enabled=false","jeongeum.exchange.worker.enabled=false",
        "jeongeum.push.worker.enabled=false","jeongeum.reminder.worker.enabled=false"})
@Import({PushIntegrationTest.Fakes.class, PushConfirmationFixture.Transport.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(90)
abstract class PushConfirmationFixture {
    static final String SUBS="/api/v1/push-subscriptions";
    static final String PUBLIC_KEY=Base64.getUrlEncoder().withoutPadding().encodeToString(HexFormat.of().parseHex(
            "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c2964fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"));
    static final String AUTH=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
    @Container static final PostgreSQLContainer POSTGRES=new PostgreSQLContainer(
            "postgres@sha256:3645570cccdfa447589da9f57dd740faa29b30938e861289a5574b6ca6b03826")
            .withDatabaseName("push_test").withUsername("push_test").withPassword(UUID.randomUUID().toString())
            .withStartupTimeout(Duration.ofMinutes(2));
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("APP_DB_URL",POSTGRES::getJdbcUrl); registry.add("APP_DB_USERNAME",POSTGRES::getUsername); registry.add("APP_DB_PASSWORD",POSTGRES::getPassword);
    }
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired MemberRepository members;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired TestClock clock;
    @Autowired FakeSender sender;
    @Autowired kr.jeongeum.scheduler.lifecycle.service.LifecycleService lifecycle;
    @Autowired PushSubscriptionService subscriptions;

    @Autowired NotificationRepository inbox;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @Autowired PushConfirmationService proof;
    @Autowired Mailbox mailbox;
    @Autowired org.springframework.context.ConfigurableApplicationContext context;
    Person owner;
    String password,passwordHash;

    @BeforeEach void setup() throws Exception {
        proof.clear();
        mailbox.reset();
        jdbc.execute("TRUNCATE booking_days,teams,roster_entries,invitation_codes,users,spring_session RESTART IDENTITY CASCADE");
        clock.set("2026-10-30T02:00:00Z"); sender.reset(); password=UUID.randomUUID().toString(); passwordHash=encoder.encode(password); owner=person();
    }

    // Only the provider boundary is replaced. No confirmation handler or active row is mocked.
    @TestConfiguration(proxyBeanMethods=false)
    static class Transport {
        @Bean @Primary Mailbox mailbox() { return new Mailbox(); }
        @Bean @Primary PushSettings publicSettings() {
            return new PushSettings(false, "", "", "") {
                @Override public boolean enabled() { return true; }
                @Override public String publicKey() { return PUBLIC_KEY; }
            };
        }
    }

    static final class Mailbox implements PushConfirmationSender {
        final Map<UUID, Notice> wire = new java.util.concurrent.ConcurrentHashMap<>();
        volatile Runnable preparing = () -> {};
        volatile boolean available = true;
        void reset() { wire.clear(); preparing = () -> {}; available = true; }
        @Override public boolean enabled() { return available; }
        @Override public boolean sendConfirmation(PushInputs.Validated device, Notice notice, Instant expiresAt,
                                                 java.util.function.BooleanSupplier stillAuthorized) {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            preparing.run();
            if (!stillAuthorized.getAsBoolean()) return false;
            assertEquals("VERIFY_PUSH_V1", notice.type());
            assertFalse(notice.toString().contains(notice.receipt()));
            assertNull(wire.putIfAbsent(notice.flow(), notice));
            return true;
        }
        int accepted() { return wire.size(); }
        Notice deliver(UUID f) { return java.util.Objects.requireNonNull(wire.remove(f)); }
    }

    long privacyAdministrator() {
        return members.insert("synthetic-admin", passwordHash, "합성 관리자", "GLOBAL_ADMIN", clock.instant()).orElseThrow().id();
    }
    void closeOwner(long admin) {
        lifecycle.withdraw(admin, owner.member().id(), UUID.randomUUID().toString(),
                new kr.jeongeum.scheduler.lifecycle.api.LifecycleRequests.Close(0L, "ADMIN_DECISION"));
    }

    PushSubscriptionResponse register(long user,String session,String suffix) {
        seedSession(user,session); return subscriptions.register(user,session,new PushRequests.Register(endpoint(suffix),new PushRequests.Keys(PUBLIC_KEY,AUTH),"합성 기기"));
    }
    void seedSession(long user,String session) {
        jdbc.update("INSERT INTO spring_session(primary_id,session_id,creation_time,last_access_time,max_inactive_interval,expiry_time,principal_name) VALUES (?,?,?,?,?,?,?) ON CONFLICT(session_id) DO NOTHING",
                UUID.randomUUID().toString(),session,clock.instant().toEpochMilli(),clock.instant().toEpochMilli(),7776000,clock.instant().plus(Duration.ofDays(90)).toEpochMilli(),
                new kr.jeongeum.scheduler.auth.security.MemberPrincipal(user).toString());
    }
    String endpoint(String suffix) { return "https://fcm.googleapis.com/wpush/v2/synthetic-"+suffix; }
    Map<String,Object> body(String suffix) { return Map.of("endpoint",endpoint(suffix),"keys",Map.of("p256dh",PUBLIC_KEY,"auth",AUTH),"deviceName","합성 기기"); }
    long notification(long user,String event) {
        new TransactionTemplate(manager).executeWithoutResult(status -> inbox.insert(user,event,"IMPORTANT_NOTICE",null,null,null,null,"합성 알림","합성 본문","/notifications",clock.instant()));
        return jdbc.queryForObject("SELECT id FROM notifications WHERE user_id=? AND event_key=?",Long.class,user,event);
    }
    int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class); }
    int jobs(String state) { return jdbc.queryForObject("SELECT count(*) FROM notification_jobs WHERE status=?",Integer.class,state); }
    Person person() throws Exception {
        Member member=members.insert("push-"+UUID.randomUUID().toString().substring(0,16),passwordHash,"합성 Push 회원","MEMBER",clock.instant()).orElseThrow(); return new Person(member,login(member));
    }
    Client login(Member member) throws Exception { Client client=new Client(); success(client.write("POST","/api/v1/auth/login",Map.of("loginId",member.loginId(),"password",password)),200); return client; }
    record Person(Member member,Client client) {}
    JsonNode success(HttpResponse<String> response,int expected) {
        assertEquals(expected,response.statusCode(),() -> json.readTree(response.body()).path("error").path("code").asString()); safe(response);
        return expected==204?null:json.readTree(response.body()).get("data");
    }
    void assertError(HttpResponse<String> response,int expected,String code) { assertEquals(expected,response.statusCode()); assertEquals(code,json.readTree(response.body()).at("/error/code").asString()); safe(response); }
    void safe(HttpResponse<String> response) {
        if (!response.body().isEmpty()) { assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store")); }
        assertFalse(response.body().contains(password));
        if (response.uri().getPath().startsWith(SUBS)) { for(String secret:List.of("p256dh","endpoint","sessionDigest","session_digest",AUTH,PUBLIC_KEY)) { assertFalse(response.body().contains(secret)); } }
    }
    final class Client {
        final CookieManager cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);
        final HttpClient http=HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> get(String path) throws Exception { return send("GET",path,null,null); }
        HttpResponse<String> write(String method,String path,Object body) throws Exception { return send(method,path,body,success(get("/api/v1/auth/csrf"),200)); }
        HttpResponse<String> send(String method,String path,Object body,JsonNode csrf) throws Exception {
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(20));
            if (csrf!=null) { request.header(csrf.get("headerName").asString(),csrf.get("token").asString()); }
            if (body!=null) { request.header("Content-Type","application/json"); }
            request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            return http.send(request.build(),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }

    static final String PATH = SUBS + "/proof/";
    static final String FRESH = "first-on-B";
    Person afterA() throws Exception {
        assertEquals("170011", jdbc.queryForObject("SHOW server_version_num", String.class));
        assertEquals(14,jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL",Integer.class));
        long admin=privacyAdministrator();
        Person b=person();
        success(owner.client().write("POST",SUBS,body("a-retired")),201);
        closeOwner(admin);
        assertEquals(1,count("push_subscriptions"));
        retiredInvariant();
        assertError(b.client().write("POST",SUBS,body(FRESH)),409,"PUSH_PROOF_REQUIRED");
        assertEquals(0,activeB(b));
        return b;
    }
    void retiredInvariant() {
        assertEquals(1,jdbc.queryForObject("""
            SELECT count(*) FROM push_subscriptions WHERE user_id=? AND NOT active AND endpoint IS NULL
            AND p256dh IS NULL AND auth IS NULL AND device_name IS NULL AND session_digest IS NULL
            """, Integer.class,owner.member().id()));
    }
    int activeB(Person b) {
        return jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id=? AND active",Integer.class,b.member().id());
    }
    Map<String,Object> step(UUID f,String name) {
        return new HashMap<>(Map.of("flow",f,"device",body(name)));
    }
    Map<String,Object> begin(UUID f,String name) {
        var form=step(f,name); form.put("accept",true);return form;
    }
    UUID open(Person b) throws Exception {
        UUID f=UUID.randomUUID();
        var r=b.client().write("POST",PATH+"start",begin(f,FRESH));
        assertEquals("WAITING",success(r,202).asString());
        assertFalse(r.body().contains(f.toString()));
        return f;
    }
    Map<String,Object> delivered(UUID f) {
        var form=step(f,FRESH);form.put("receipt",mailbox.deliver(f).receipt());return form;
    }
    String received(Person b,UUID f) throws Exception {
        var req=delivered(f);
        var r=b.client().write("POST",PATH+"received",req);
        JsonNode data=success(r,200);
        assertFalse(r.body().contains(req.get("receipt").toString()));
        assertEquals(Set.of("subscriptionId","bindingVersion"),Set.copyOf(data.propertyNames()));
        assertEquals("0",data.get("bindingVersion").asString());
        return data.get("subscriptionId").asString();
    }
    Map<String,Object> finalChoice(UUID f,String plan) {
        var form=begin(f,FRESH);form.put("planned",plan);return form;
    }
    void held(Client c,String op,Map<String,Object> form) throws Exception {
        assertError(c.write("POST",PATH+op,form),409,"PUSH_PROOF_REQUIRED");
    }
    void quiet(Person b) throws Exception {
        assertEquals(0,activeB(b));assertEquals(0,count("notification_jobs"));assertTrue(sender.deliveries.isEmpty());
        assertEquals(Long.toString(b.member().id()),success(b.client().get("/api/v1/auth/me"),200).get("id").asString());
        assertEquals(0,success(b.client().get(SUBS),200).get("subscriptions").size());
        retiredInvariant();
    }


}
