package kr.jeongeum.scheduler.push.service;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import kr.jeongeum.scheduler.push.domain.PushDelivery;
import nl.martijndwars.webpush.AbstractPushService;
import nl.martijndwars.webpush.Encoding;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.Utils;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jws.JsonWebSignature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class VapidPushSender implements PushSender, PushConfirmationSender {
    private static final ThreadPoolExecutor DNS=new ThreadPoolExecutor(0,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),
            task -> { Thread t=new Thread(task,"push-dns"); t.setDaemon(true); return t; });
    @Value("${jeongeum.push.confirmation.enabled:false}")
    private boolean confirmationEnabled;
    private final PushSettings settings;
    private final ObjectMapper json;
    private final Clock clock;

    // One Apple origin and one immutable PushSettings per singleton. No subscription data.
    private static final String APPLE_HOST = "web.push.apple.com";
    private static final Duration RENEW_BEFORE = Duration.ofMinutes(5);
    private volatile AppleAuthorization apple;

    private record AppleAuthorization(String value, Instant expiresAt) {
        boolean usableAt(Instant now) {
            return expiresAt.isAfter(now) && !expiresAt.isAfter(now.plus(Duration.ofDays(1)));
        }
        @Override public String toString() { return "AppleAuthorization [redacted]"; }
    }

    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    public VapidPushSender(PushSettings settings,ObjectMapper json,Clock clock) { this.settings=settings; this.json=json; this.clock=clock; }
    @Override public boolean enabled() { return settings.enabled(); }
    @Override public Result send(PushDelivery delivery, java.util.function.BooleanSupplier stillAuthorized) {
        return transmit(delivery.endpoint(), () -> encryptedRequest(delivery), stillAuthorized);
    }

    @Override
    public boolean sendConfirmation(PushInputs.Validated device, Notice notice, Instant expiresAt,
                                    java.util.function.BooleanSupplier stillAuthorized) {
        if (!confirmationEnabled) return false;
        Result result = transmit(device.endpoint(), () -> encryptedConfirmation(device, notice, expiresAt),
                () -> stillAuthorized.getAsBoolean() && clock.instant().isBefore(expiresAt));
        return result.status() >= 200 && result.status() < 300;
    }

    java.util.concurrent.Future<InetAddress[]> resolve(String host) {
        return DNS.submit(() -> InetAddress.getAllByName(host));
    }

    private Result transmit(String destination, java.util.concurrent.Callable<nl.martijndwars.webpush.HttpRequest> prepare,
                            java.util.function.BooleanSupplier stillAuthorized) {
        if (!enabled()) { return Result.transientFailure("PUSH_DISABLED"); }
        URI endpoint;
        try { endpoint=PushInputs.endpoint(destination); }
        catch (RuntimeException invalid) { return new Result(400,"ENDPOINT_INVALID",null); }
        try {
            var resolved=resolve(endpoint.getHost());
            InetAddress[] addresses;
            try { addresses=resolved.get(3,TimeUnit.SECONDS); }
            finally { resolved.cancel(true); }
            if (addresses.length==0 || java.util.Arrays.stream(addresses).anyMatch(address -> !PushInputs.publicAddress(address))) {
                return new Result(400,"ENDPOINT_ADDRESS_BLOCKED",null);
            }
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return Result.transientFailure("PUSH_INTERRUPTED"); }
        catch (Exception unavailable) { return Result.transientFailure("PUSH_DNS_UNAVAILABLE"); }
        try {
            nl.martijndwars.webpush.HttpRequest prepared=prepare.call();
            // Never accept a library rewrite that escapes the exact browser provider allowlist.
            URI sendUri=PushInputs.endpoint(prepared.getUrl());
            if (!endpoint.getHost().equals(sendUri.getHost())) { return new Result(400,"ENDPOINT_INVALID",null); }
            var outbound = outbound(sendUri, prepared);
            try {
                if (!stillAuthorized.getAsBoolean()) { return Result.canceled(); }
            } catch (RuntimeException unavailable) {
                return Result.transientFailure("PUSH_CHECK_UNAVAILABLE");
            }
            // A slow authorization check must not let an expired or superseded token through.
            if (APPLE_HOST.equals(sendUri.getHost())) {
                var current = apple;
                if (!current.usableAt(clock.instant())
                        || !current.value().equals(outbound.headers().firstValue("Authorization").orElseThrow())) {
                    // No HTTP attempt yet. Only the business queue can retry, with a fresh permission check.
                    return Result.transientFailure("PUSH_AUTHORIZATION_CHANGED");
                }
            }
            HttpResponse<Void> result=http.send(outbound,HttpResponse.BodyHandlers.discarding());
            return Result.response(result.statusCode(),retryAfter(result.headers().firstValue("Retry-After").orElse(null),clock.instant()));
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return Result.transientFailure("PUSH_INTERRUPTED"); }
        catch (java.io.IOException unavailable) { return Result.transientFailure("PUSH_NETWORK_UNAVAILABLE"); }
        catch (Exception invalid) { return new Result(400,"PUSH_ENCRYPTION_FAILED",null); }
    }
    HttpRequest outbound(URI sendUri, nl.martijndwars.webpush.HttpRequest prepared) throws Exception {
        var request = HttpRequest.newBuilder(sendUri).timeout(Duration.ofSeconds(10));
        prepared.getHeaders().forEach(request::header);
        // PushInputs.endpoint has restricted this URI to HTTPS and the default port.
        if (APPLE_HOST.equals(sendUri.getHost())) {
            request.setHeader("Authorization", appleAuthorization(prepared.getHeaders().get("Authorization")));
        }
        return request.POST(HttpRequest.BodyPublishers.ofByteArray(prepared.getBody())).build();
    }

    // web-push signs on every preparation. Only the selected credential goes to the transport.
    private synchronized String appleAuthorization(String generated) throws Exception {
        Instant now = clock.instant();
        var current = apple;
        if (current != null && current.expiresAt().isAfter(now.plus(RENEW_BEFORE))) {
            if (!current.usableAt(now)) throw new IllegalStateException();
            return current.value();
        }

        String prefix = "vapid t=";
        String suffix = ", k=" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(PushInputs.decode(settings.publicKey(), 65, 120));
        if (generated == null || !generated.startsWith(prefix) || !generated.endsWith(suffix)) {
            throw new IllegalArgumentException();
        }
        var signature = new JsonWebSignature();
        signature.setCompactSerialization(generated.substring(prefix.length(), generated.length() - suffix.length()));
        signature.setKey(Utils.loadPublicKey(settings.publicKey()));
        if (!AlgorithmIdentifiers.ECDSA_USING_P256_CURVE_AND_SHA256.equals(signature.getAlgorithmHeaderValue())
                || !signature.verifySignature()) throw new IllegalArgumentException();
        var claims = json.readTree(signature.getPayload());
        if (!("https://" + APPLE_HOST).equals(claims.path("aud").asString())
                || !settings.subject().equals(claims.path("sub").asString())
                || !claims.path("exp").isIntegralNumber()) throw new IllegalArgumentException();
        Instant expiry = Instant.ofEpochSecond(claims.path("exp").asLong());
        // With this minimum lifetime, renewal cannot fall inside the first hour.
        if (expiry.isBefore(now.plus(Duration.ofHours(1)).plus(RENEW_BEFORE))
                || expiry.isAfter(now.plus(Duration.ofDays(1)))) throw new IllegalArgumentException();
        apple = new AppleAuthorization(generated, expiry);
        return generated;
    }

    /** Crypto-only seam: verifies the actual VAPID/AES128GCM output without contacting an external provider. */
    nl.martijndwars.webpush.HttpRequest encryptedRequest(PushDelivery delivery) throws Exception {
        if (!enabled()) { throw new IllegalStateException("Push delivery is disabled"); }
        int ttl=3600;
        if ("START_REMINDER".equals(delivery.eventType()) && delivery.actualStartAt()!=null) {
            ttl=(int)Math.max(1,Math.min(3600,Duration.between(clock.instant(),delivery.actualStartAt()).toSeconds()));
        }
        byte[] payload=json.writeValueAsBytes(Map.of("subscriptionId",Long.toString(delivery.subscriptionId()),
                "bindingVersion",Long.toString(delivery.bindingVersion()),"eventKey",delivery.eventKey(),
                "title",truncate(delivery.title(),80),"body",truncate(delivery.body(),240),"targetPath",delivery.targetPath(),
                "tag","jeongeum-notification:"+delivery.notificationId()));
        Notification notification=new Notification(delivery.endpoint(),delivery.p256dh(),delivery.auth(),payload,ttl);
        return new PreparedPush(settings.publicKey(),settings.privateKey(),settings.subject()).prepare(notification);
    }
    nl.martijndwars.webpush.HttpRequest encryptedConfirmation(PushInputs.Validated device, Notice notice,
                                                             Instant expiresAt) throws Exception {
        long remaining = Duration.between(clock.instant(), expiresAt).toSeconds();
        if (!enabled() || remaining < 1 || !"VERIFY_PUSH_V1".equals(notice.type())
                || notice.flow() == null || notice.receipt() == null || !notice.receipt().matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalStateException("Confirmation unavailable");
        }
        // The worker supplies fixed, neutral display text. Never send names, click data or business identifiers.
        byte[] payload = json.writeValueAsBytes(Map.of("type", notice.type(), "flow", notice.flow().toString(),
                "receipt", notice.receipt()));
        try {
            var notification = new Notification(device.endpoint(), device.p256dh(), device.auth(), payload,
                    (int) Math.min(30, remaining));
            return new PreparedPush(settings.publicKey(), settings.privateKey(), settings.subject()).prepare(notification);
        } finally {
            java.util.Arrays.fill(payload, (byte) 0);
        }
    }

    private static String truncate(String input,int count) {
        return input.codePointCount(0,input.length())<=count?input:input.substring(0,input.offsetByCodePoints(0,count-1))+"…";
    }
    public static Duration retryAfter(String input,Instant now) {
        if (input==null) { return null; }
        try {
            long seconds=input.matches("[0-9]{1,8}")?Long.parseLong(input):Duration.between(now,ZonedDateTime.parse(input,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toSeconds();
            return Duration.ofSeconds(Math.max(1,Math.min(3600,seconds)));
        } catch (RuntimeException invalid) { return null; }
    }
    private static final class PreparedPush extends AbstractPushService<PreparedPush> {
        PreparedPush(String publicKey,String privateKey,String subject) throws java.security.GeneralSecurityException { super(publicKey,privateKey,subject); }
        nl.martijndwars.webpush.HttpRequest prepare(Notification notification) throws Exception { return prepareRequest(notification,Encoding.AES128GCM); }
    }
}
