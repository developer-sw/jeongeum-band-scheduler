package kr.jeongeum.scheduler.push.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Security;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import kr.jeongeum.scheduler.common.concurrency.DirectoryMutationGuard;
import kr.jeongeum.scheduler.push.api.PushRequests;
import kr.jeongeum.scheduler.push.domain.PushDelivery;
import kr.jeongeum.scheduler.push.repository.PushDeliveryRepository;
import kr.jeongeum.scheduler.push.repository.PushSubscriptionRepository;
import nl.martijndwars.webpush.Utils;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.interfaces.ECPrivateKey;
import org.bouncycastle.jce.interfaces.ECPublicKey;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.util.BigIntegers;
import org.jose4j.jwt.NumericDate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** Real encryption and JWT generation, stopping at the JDK request. No DNS or delivery. */
class AppleVapidAuthorizationTest {
    private static final String APPLE = "web.push.apple.com";
    private static final Instant START = Instant.parse("2030-01-01T00:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final JsonMapper json = new JsonMapper();
    private final SecureRandom random = new SecureRandom();
    private Instant now = START;
    private MockedStatic<NumericDate> dates;
    private KeyPair server;
    private VapidPushSender sender;
    private PushInputs.Validated first, second;

    @BeforeEach void setup() throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        when(clock.instant()).thenAnswer(call -> now);
        // web-push uses jose4j's wall clock separately from the application Clock.
        dates = mockStatic(NumericDate.class, CALLS_REAL_METHODS);
        dates.when(NumericDate::now).thenAnswer(call -> NumericDate.fromSeconds(now.getEpochSecond()));
        server = pair();
        sender = sender(server, "one");
        first = device(APPLE);
        second = device(APPLE);
    }

    @AfterEach void closeClock() {
        if (dates != null) dates.close();
    }

    private KeyPair pair() throws Exception {
        var generator = KeyPairGenerator.getInstance("ECDH", "BC");
        generator.initialize(ECNamedCurveTable.getParameterSpec("prime256v1"));
        return generator.generateKeyPair();
    }

    private String encoded(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String publicKey(KeyPair key) {
        return encoded(Utils.encode((ECPublicKey) key.getPublic()));
    }

    private VapidPushSender sender(KeyPair key, String contact) {
        var secret = BigIntegers.asUnsignedByteArray(32, ((ECPrivateKey) key.getPrivate()).getD());
        var settings = new PushSettings(true, publicKey(key), encoded(secret), "mailto:" + contact + "@example.invalid");
        Arrays.fill(secret, (byte) 0);
        assertTrue(settings.enabled());
        return new VapidPushSender(settings, json, clock);
    }

    private String sample(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return encoded(bytes);
    }

    private PushInputs.Validated device(String host) throws Exception {
        return PushInputs.validate(new PushRequests.Register("https://" + host + "/" + UUID.randomUUID(),
                new PushRequests.Keys(publicKey(pair()), sample(16)), "synthetic"));
    }

    private nl.martijndwars.webpush.HttpRequest prepare(VapidPushSender source, PushInputs.Validated target,
                                                       boolean confirmation) throws Exception {
        if (confirmation) {
            var notice = new PushConfirmationSender.Notice("VERIFY_PUSH_V1", UUID.randomUUID(), sample(32));
            return source.encryptedConfirmation(target, notice, now.plusSeconds(120));
        }
        var delivery = new PushDelivery(1, UUID.randomUUID(), 1, 22, 33, 4, target.endpoint(), target.p256dh(),
                target.auth(), sample(8), "synthetic", sample(8), "/notifications", now, "IMPORTANT_NOTICE");
        return source.encryptedRequest(delivery);
    }

    private String selected(VapidPushSender source, nl.martijndwars.webpush.HttpRequest packet) throws Exception {
        HttpRequest request = source.outbound(PushInputs.endpoint(packet.getUrl()), packet);
        var values = request.headers().allValues("Authorization");
        assertEquals(1, values.size());
        assertTrue(request.uri().toASCIIString().equals(packet.getUrl()));
        assertTrue(request.headers().allValues("TTL").equals(java.util.List.of(packet.getHeaders().get("TTL"))));
        return values.getFirst();
    }

    private String next(boolean confirmation) throws Exception {
        return selected(sender, prepare(sender, first, confirmation));
    }

    @Test void sameOriginSharesOnlyAuthenticationAcrossPathsAndSubscriptions() throws Exception {
        var a = prepare(sender, first, false);
        String initial = selected(sender, a);
        now = START.plusMillis(1800);
        var b = prepare(sender, first, true);
        assertFalse(initial.equals(b.getHeaders().get("Authorization")));
        assertTrue(initial.equals(selected(sender, b)));
        assertTrue(initial.equals(next(false)));
        var c = prepare(sender, second, true);
        assertTrue(initial.equals(selected(sender, c)));
        assertFalse(Arrays.equals(a.getBody(), b.getBody()));
        assertFalse(Arrays.equals(b.getBody(), c.getBody()));
        assertEquals("3600", a.getHeaders().get("TTL"));
        assertEquals("30", b.getHeaders().get("TTL"));
    }

    @Test void elapsedHourAloneDoesNotRefreshAndOldExpiryDoesNotTriggerSecondRefresh() throws Exception {
        String initial = next(false);
        for (long second : new long[]{3599, 3600, 3601, 43200 - 301}) {
            now = START.plusSeconds(second);
            assertTrue(initial.equals(next(true)));
        }
        now = START.plusSeconds(43200 - 300);
        String renewed = next(true);
        assertFalse(initial.equals(renewed));
        now = START.plusSeconds(43200);
        assertTrue(renewed.equals(next(false)));
    }

    private PushDelivery delivery(int attempt) {
        return new PushDelivery(1L, UUID.randomUUID(), attempt, 22, 33, 4, first.endpoint(), first.p256dh(),
                first.auth(), "synthetic", "notice", "test", "/notifications", null, "IMPORTANT_NOTICE");
    }

    private HttpClient offlineTransport() throws Exception {
        sender = spy(sender);
        var address = InetAddress.getByAddress(new byte[]{(byte) 192, 88, 99, 1});
        doReturn(CompletableFuture.completedFuture(new InetAddress[]{address})).when(sender).resolve(anyString());
        var http = mock(HttpClient.class);
        ReflectionTestUtils.setField(sender, "http", http);
        return http;
    }

    @Test void rotationDuringFinalCheckKeepsUnsentDeliveryRetryable() throws Exception {
        var http = offlineTransport();
        String initial = next(false);
        now = START.plusSeconds(43200 - 301);
        var repository = mock(PushDeliveryRepository.class);
        var processor = new PushDeliveryProcessor(repository, mock(PushSubscriptionRepository.class), sender,
                mock(DirectoryMutationGuard.class), clock, mock(PlatformTransactionManager.class));
        var delivery = delivery(1);
        when(repository.claim(any(), any(), any())).thenReturn(Optional.of(delivery.jobId()));
        when(repository.valid(eq(delivery.jobId()), any(), any()))
                .thenReturn(Optional.of(delivery))
                .thenAnswer(call -> {
                    // A is already on the business request. Interleave B exactly at the renewal boundary.
                    now = now.plusSeconds(1);
                    assertFalse(initial.equals(selected(sender, prepare(sender, second, true))));
                    return Optional.of(delivery);
                })
                .thenReturn(Optional.of(delivery));

        assertTrue(processor.runOnce());
        assertEquals(START.plusSeconds(43200 - 300), now);
        verifyNoInteractions(http);
        verify(repository, never()).cancel(anyLong(), any(), any(), any());
        verify(repository).finish(eq(delivery.jobId()), any(), eq("RETRY_WAIT"), eq("PUSH_AUTHORIZATION_CHANGED"),
                eq(now.plusSeconds(30)), eq(now));

        // Only a subsequent claim with fresh permission may reach the simulated transport.
        String refreshed = next(true);
        now = now.plusSeconds(30);
        when(repository.valid(eq(delivery.jobId()), any(), any())).thenReturn(Optional.of(delivery(2)));
        when(http.<Void>send(any(), any())).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            assertTrue(refreshed.equals(request.headers().firstValue("Authorization").orElseThrow()));
            assertFalse(Thread.holdsLock(sender));
            HttpResponse<?> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(201);
            when(response.headers()).thenReturn(HttpHeaders.of(java.util.Map.of(), (k, v) -> true));
            return response;
        });
        assertTrue(processor.runOnce());
        verify(http, times(1)).send(any(), any());
        verify(repository).finish(eq(delivery.jobId()), any(), eq("SENT"), isNull(), eq(now), eq(now));
    }

    @Test void rotationIsNotRevocationAndDoesNotRetryConfirmation() throws Exception {
        var http = offlineTransport();
        ReflectionTestUtils.setField(sender, "confirmationEnabled", true);
        next(false);
        now = START.plusSeconds(43200 - 301);
        var notice = new PushConfirmationSender.Notice("VERIFY_PUSH_V1", UUID.randomUUID(), sample(32));
        assertFalse(sender.sendConfirmation(first, notice, now.plusSeconds(120), () -> {
            now = now.plusSeconds(1);
            assertDoesNotThrow(() -> next(false));
            return true;
        }));
        assertEquals(START.plusSeconds(43200 - 300), now);
        assertEquals(-1, sender.send(delivery(1), () -> false).status());
        verifyNoInteractions(http);
    }

    @Test void expiredOrInvalidCandidateCannotReplaceExpiredEntry() throws Exception {
        var packet = prepare(sender, first, true);
        String original = selected(sender, packet);
        now = START.plusSeconds(43200);
        assertThrows(IllegalArgumentException.class, () -> selected(sender, packet));
        var headers = new HashMap<>(packet.getHeaders());
        headers.remove("Authorization");
        var broken = new nl.martijndwars.webpush.HttpRequest(packet.getUrl(), headers, packet.getBody());
        assertThrows(IllegalArgumentException.class, () -> selected(sender, broken));
        String recovered = next(true);
        assertFalse(original.equals(recovered));
        assertTrue(recovered.equals(next(false)));
    }

    @Test void rejectsShortLivedCandidateThatWouldForceEarlyRefresh() throws Exception {
        var old = prepare(sender, first, true);
        now = START.plusSeconds(43200 - 3899);
        assertThrows(IllegalArgumentException.class, () -> selected(sender, old));
        String valid = next(true);
        assertTrue(valid.equals(next(false)));
    }

    @Test void senderScopeIsolatesKeyContactAndRestartAndLeavesOtherProvidersUntouched() throws Exception {
        String initial = next(false);
        for (var other : new VapidPushSender[]{sender(pair(), "one"), sender(server, "two"), sender(server, "one")}) {
            var own = prepare(other, first, true);
            String chosen = selected(other, own);
            assertTrue(chosen.equals(own.getHeaders().get("Authorization")));
            assertFalse(initial.equals(chosen));
        }
        for (String host : new String[]{"fcm.googleapis.com", "updates.push.services.mozilla.com"}) {
            var target = device(host);
            for (boolean proof : new boolean[]{true, false}) {
                var other = prepare(sender, target, proof);
                assertTrue(selected(sender, other).equals(other.getHeaders().get("Authorization")));
            }
        }
        assertTrue(initial.equals(next(true)));
    }

    @Test void concurrentFirstUseAndRenewalSelectOneCredentialPerWave() throws Exception {
        String original = concurrentSelection();
        now = START.plusSeconds(43200 - 300);
        String refreshed = concurrentSelection();
        assertFalse(original.equals(refreshed));
        assertTrue(refreshed.equals(next(false)));
    }

    private String concurrentSelection() throws Exception {
        int count = 8;
        var ready = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<String>>();
        var generated = new HashSet<String>();
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < count; i++) {
                    // Prepare on the clock-controlled thread, race the actual final request builder.
                    var packet = prepare(sender, i % 2 == 0 ? first : second, i % 4 < 2);
                    generated.add(packet.getHeaders().get("Authorization"));
                    futures.add(tasks.submit(() -> {
                        ready.countDown();
                        assertTrue(start.await(10, TimeUnit.SECONDS));
                        return selected(sender, packet);
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            var used = new HashSet<String>();
            for (var future : futures) used.add(future.get(10, TimeUnit.SECONDS));
            assertEquals(count, generated.size());
            assertEquals(1, used.size());
            assertTrue(generated.containsAll(used));
            return used.iterator().next();
        }
    }
}
