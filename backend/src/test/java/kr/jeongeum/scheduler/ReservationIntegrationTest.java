package kr.jeongeum.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kr.jeongeum.scheduler.invitation.service.InvitationTokens;
import kr.jeongeum.scheduler.common.concurrency.DirectoryMutationGuard;
import kr.jeongeum.scheduler.common.security.MemberAccess;
import kr.jeongeum.scheduler.recurring.service.RecurringOpeningService;
import kr.jeongeum.scheduler.reservation.repository.ReservationRepository;
import kr.jeongeum.scheduler.reservation.service.ReservationViews;
import kr.jeongeum.scheduler.reservation.service.ScheduleService;
import kr.jeongeum.scheduler.member.domain.Member;
import kr.jeongeum.scheduler.member.repository.MemberRepository;
import kr.jeongeum.scheduler.team.repository.TeamRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@ActiveProfiles("local")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ReservationIntegrationTest.TestTime.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(90)
class ReservationIntegrationTest {
    private static final int RACE_ROUNDS = 20;
    private static final int MAX_RACE_REQUESTS = 30;
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 30);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Set<String> INSTRUMENTS = Set.of(
            "VOCAL", "KEYBOARD", "ELECTRIC_GUITAR", "BASS", "DRUMS", "ACOUSTIC_GUITAR");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            "postgres@sha256:3645570cccdfa447589da9f57dd740faa29b30938e861289a5574b6ca6b03826")
            .withDatabaseName("reservation_test").withUsername("reservation_test")
            .withPassword(UUID.randomUUID().toString()).withStartupTimeout(Duration.ofMinutes(2));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("APP_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("APP_DB_USERNAME", POSTGRES::getUsername);
        registry.add("APP_DB_PASSWORD", POSTGRES::getPassword);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired MemberRepository members;
    @Autowired PasswordEncoder passwords;
    @Autowired ObjectMapper json;
    @Autowired TestClock clock;
    @Autowired PlatformTransactionManager transactions;
    @Autowired RecurringOpeningService opening;
    @Autowired TeamRepository teams;

    private String password;
    private Person administrator;

    @BeforeEach
    void setup() throws Exception {
        // Every connection in this class uses only this disposable Testcontainers database.
        jdbc.execute("TRUNCATE booking_days, teams, roster_entries, invitation_codes, users, spring_session RESTART IDENTITY CASCADE");
        jdbc.update("UPDATE assets SET status = 'NORMAL', version = 0");
        clock.set(TODAY + "T11:00:00+09:00");
        password = UUID.randomUUID().toString();
        administrator = person("GLOBAL_ADMIN");
    }

    @Test
    void aRangePrecheckCannotOverrideTheLockedDayOrCurrentMembership() throws Exception {
        Person member = person("MEMBER");
        long group = team("REGULAR");
        join(group, member, false);
        String path = "/api/v1/schedule?from=" + TODAY + "&to=" + TODAY;
        JsonNode before = success(member.client().get(path), 200).at("/days/0");
        assertEquals("OPEN", before.get("openingStatus").asString());
        assertEquals(1, before.get("teamQuotas").size());
        try (Connection guard = lock("SELECT id FROM directory_mutation_guard WHERE id=1 FOR UPDATE");
                var executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> member.client().get(path));
            awaitWaiter("directory_mutation_guard");
            try (var day = guard.prepareStatement("UPDATE booking_days SET recurring_prepared=false WHERE reservation_date=?");
                    var membership = guard.prepareStatement("UPDATE team_memberships SET status='REMOVED' WHERE team_id=? AND roster_entry_id=?")) {
                day.setObject(1, TODAY);
                assertEquals(1, day.executeUpdate());
                membership.setLong(1, group);
                membership.setLong(2, member.rosterId());
                assertEquals(1, membership.executeUpdate());
            }
            guard.commit();
            JsonNode observed = success(waiting.get(20, TimeUnit.SECONDS), 200).at("/days/0");
            assertEquals("PREPARING", observed.get("openingStatus").asString());
            assertTrue(observed.get("teamQuotas").isEmpty());
            assertFalse(block(observed, "B07").get("canReservePersonal").asBoolean());
        }
        assertEquals("OPEN", success(member.client().get(path), 200).at("/days/0/openingStatus").asString());
    }

    @Test
    void readyReadersOverlapAndAQueuedDemotionCannotSplitEitherResponse() throws Exception {
        Person owner = person("MEMBER");
        Person otherAdmin = person("GLOBAL_ADMIN");
        success(create(owner.client(), personal(TODAY, "B07", "DRUMS")), 201);
        String path = "/api/v1/schedule?from=" + TODAY + "&to=" + TODAY;
        JsonNode before = success(administrator.client().get(path), 200);
        assertTrue(block(before.at("/days/0"), "B07").at("/reservations/0/canCancel").asBoolean());
        try (var pool = Executors.newFixedThreadPool(3); Connection barrier = fixtureConnection(null)) {
            barrier.setAutoCommit(false);
            try (var statement = barrier.createStatement()) {
                statement.execute("LOCK TABLE quota_entries IN ACCESS EXCLUSIVE MODE");
            }
            var first = pool.submit(() -> administrator.client().get(path));
            var second = pool.submit(() -> otherAdmin.client().get(path));
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(7)).until(() ->
                    jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                            + "AND wait_event_type='Lock' AND query LIKE '%FROM quota_entries WHERE quota_date BETWEEN%'", Integer.class) == 2);
            var demotion = pool.submit(() -> {
                try (Connection writer = lock("SELECT id FROM directory_mutation_guard WHERE id=1 FOR UPDATE");
                        var change = writer.prepareStatement("UPDATE users SET global_role='MEMBER' WHERE id=?")) {
                    change.setLong(1, administrator.member().id());
                    assertEquals(1, change.executeUpdate());
                    writer.commit();
                }
                return true;
            });
            awaitWaiter("directory_mutation_guard");
            barrier.commit();
            assertEquals(before, success(first.get(15, TimeUnit.SECONDS), 200));
            assertEquals(before, success(second.get(15, TimeUnit.SECONDS), 200));
            assertTrue(demotion.get(15, TimeUnit.SECONDS));
        }
        JsonNode after = success(administrator.client().get(path), 200);
        assertFalse(block(after.at("/days/0"), "B07").at("/reservations/0/canCancel").asBoolean());
        assertFalse(block(after.at("/days/0"), "B07").at("/reservations/0/canChange").asBoolean());
    }

    @Test
    void inactiveAccountCannotFinishAQueuedReadOrStartAnotherRead() throws Exception {
        Person member = person("MEMBER");
        String path = "/api/v1/schedule?from=" + TODAY + "&to=" + TODAY;
        success(member.client().get(path), 200);
        try (var executor = Executors.newSingleThreadExecutor();
                Connection writer = lock("SELECT id FROM directory_mutation_guard WHERE id=1 FOR UPDATE")) {
            var pending = executor.submit(() -> member.client().get(path));
            awaitWaiter("directory_mutation_guard");
            try (var change = writer.prepareStatement("UPDATE users SET status='INACTIVE' WHERE id=?")) {
                change.setLong(1, member.member().id());
                assertEquals(1, change.executeUpdate());
            }
            writer.commit();
            assertError(pending.get(15, TimeUnit.SECONDS), 403, "INACTIVE_USER");
            assertError(member.client().get(path), 403, "INACTIVE_USER");
        }
    }

    @Test
    void aLockFreeRepeatableReadSnapshotRetainsMembershipAfterAnEarlierWriterCommits() throws Exception {
        Person member = person("MEMBER");
        long group = team("REGULAR");
        join(group, member, false);
        try (Connection writer = lock("SELECT id FROM directory_mutation_guard WHERE id=1 FOR UPDATE");
                Connection snapshot = fixtureConnection(null);
                var change = writer.prepareStatement("UPDATE team_memberships SET status='REMOVED' WHERE team_id=?")) {
            change.setLong(1, group);
            assertEquals(1, change.executeUpdate());
            snapshot.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            snapshot.setReadOnly(true);
            snapshot.setAutoCommit(false);
            String membershipCount = "SELECT count(*) FROM team_memberships WHERE status='ACTIVE'";
            assertEquals(1, scalar(snapshot, membershipCount));
            writer.commit();
            assertEquals(1, scalar(snapshot, membershipCount));
            snapshot.commit();
            assertEquals(0, scalar(snapshot, membershipCount));
        }
    }

    @Test
    void scheduleTeamMetadataPreservesNamesAndSeparateAuthoritiesAfterAQueuedRename() throws Exception {
        Person creator = person("MEMBER");
        Person leader = person("MEMBER");
        Person outsider = person("MEMBER");
        long regular = team("REGULAR");
        long additional = team("ADDITIONAL");
        join(regular, creator, false);
        join(regular, leader, true);
        join(additional, creator, false);
        LocalDate tomorrow = TODAY.plusDays(1);
        success(create(creator.client(), teamBody(TODAY, "B07", regular)), 201);
        success(create(creator.client(), teamBody(tomorrow, "B07", regular)), 201);
        success(create(creator.client(), teamBody(tomorrow, "B08", additional)), 201);
        success(create(outsider.client(), personal(tomorrow, "B09", "DRUMS")), 201);
        String path = "/api/v1/schedule?from=" + TODAY + "&to=" + TODAY.plusDays(30);
        JsonNode before = success(leader.client().get(path), 200);
        assertEquals(31, before.get("days").size());
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(before)));
        System.out.println("SYNTHETIC_TEAM_SCHEDULE_SHA256=" + digest);
        assertTrue(block(before.at("/days/0"), "B07").at("/reservations/0/canChange").asBoolean());
        try (var executor = Executors.newSingleThreadExecutor();
                Connection writer = lock("SELECT id FROM directory_mutation_guard WHERE id=1 FOR UPDATE")) {
            var waiting = executor.submit(() -> leader.client().get(path));
            awaitWaiter("directory_mutation_guard");
            try (var rename = writer.prepareStatement("UPDATE teams SET name='새 합성 조 이름' WHERE id=?");
                    var demote = writer.prepareStatement("UPDATE team_memberships SET role='MEMBER' WHERE team_id=? AND roster_entry_id=?")) {
                rename.setLong(1, regular);
                assertEquals(1, rename.executeUpdate());
                demote.setLong(1, regular);
                demote.setLong(2, leader.rosterId());
                assertEquals(1, demote.executeUpdate());
            }
            writer.commit();
            JsonNode after = success(waiting.get(15, TimeUnit.SECONDS), 200);
            for (int day : List.of(0, 1)) {
                JsonNode entry = block(after.get("days").get(day), "B07").at("/reservations/0");
                assertEquals("새 합성 조 이름", entry.get("teamName").asString());
                assertTrue(entry.get("isMine").asBoolean());
                assertFalse(entry.get("canCancel").asBoolean());
                assertFalse(entry.get("canChange").asBoolean());
            }
        }
        JsonNode outside = block(success(outsider.client().get(path), 200).at("/days/0"), "B07").at("/reservations/0");
        assertEquals("새 합성 조 이름", outside.get("teamName").asString());
        assertFalse(outside.get("isMine").asBoolean());
        assertFalse(outside.get("canCancel").asBoolean());
        assertFalse(outside.get("canChange").asBoolean());

        // The lifecycle service normally cancels future bookings during disbanding.
        // This fixture isolates the summary's handling of a still-confirmed booking.
        assertEquals(1, jdbc.update("UPDATE teams SET status='DISBANDED' WHERE id=?", additional));
        assertEquals(1, jdbc.update("UPDATE users SET status='INACTIVE' WHERE id=?", outsider.member().id()));
        JsonNode day = success(administrator.client().get("/api/v1/schedule?from=" + tomorrow + "&to=" + tomorrow), 200).at("/days/0");
        JsonNode disbanded = block(day, "B08").at("/reservations/0");
        assertEquals("합성 예약 조", disbanded.get("teamName").asString());
        assertTrue(disbanded.get("canCancel").asBoolean());
        assertFalse(disbanded.get("canChange").asBoolean());
        JsonNode personal = block(day, "B09").at("/reservations/0");
        assertTrue(personal.get("canCancel").asBoolean());
        assertFalse(personal.get("canChange").asBoolean());
        assertEquals(Map.of(), teams.scheduleMetadata(Set.of()));
        assertEquals(Set.of(regular, additional), teams.scheduleMetadata(Set.of(regular, additional, Long.MAX_VALUE)).keySet());
    }

    @Test
    void sharedGuardAndFinalReadsUseOnePhysicalReadCommittedTransaction() throws Exception {
        opening.openDate(TODAY);
        long team = team("REGULAR");
        join(team, administrator, true);
        success(create(administrator.client(), teamBody(TODAY, "B07", team)), 201);
        success(create(administrator.client(), teamBody(TODAY, "B08", team)), 201);
        var observations = new ArrayList<Map<String,Object>>();
        Runnable observe = () -> observations.add(jdbc.queryForMap("""
                SELECT pg_backend_pid() AS pid, pg_current_xact_id()::text AS xid,
                       current_setting('transaction_isolation') AS isolation, current_setting('transaction_read_only') AS read_only
                """));
        var guard = new DirectoryMutationGuard(jdbc) {
            @Override public void lockForScheduleRead() { super.lockForScheduleRead(); observe.run(); }
        };
        var repository = new ReservationRepository(jdbc) {
            @Override public Map<LocalDate,String> dayStatuses(LocalDate from, LocalDate to) {
                observe.run(); return super.dayStatuses(from, to);
            }
            @Override public Map<QuotaKey,Integer> quotasBetween(LocalDate from, LocalDate to) {
                observe.run(); return super.quotasBetween(from, to);
            }
        };
        var teamRepository = new TeamRepository(jdbc) {
            @Override public Map<Long, ScheduleMetadata> scheduleMetadata(Set<Long> ids) {
                assertEquals(Set.of(team), ids);
                observe.run();
                return super.scheduleMetadata(ids);
            }
        };
        var scheduleViews = new ReservationViews(new MemberAccess(members), members, teamRepository, repository);
        var service = new ScheduleService(repository, scheduleViews, guard, clock, opening, transactions);
        var outer = new TransactionTemplate(transactions);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        outer.setReadOnly(true);
        outer.executeWithoutResult(tx -> {
            Integer outerPid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            service.schedule(administrator.member().id(), TODAY.toString(), TODAY.toString());
            assertEquals(4, observations.size());
            assertEquals(1, observations.stream().distinct().count());
            var actual = observations.get(0);
            assertNotEquals(outerPid, actual.get("pid"));
            assertEquals("read committed", actual.get("isolation"));
            assertEquals("off", actual.get("read_only"));
            assertEquals(outerPid, jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
        });
    }

    @Test
    void explicitAndDefaultWindowsAreRecheckedWhenMidnightPassesAtTheGuard() throws Exception {
        Person reader = person("MEMBER");
        String path = "/api/v1/schedule";
        success(reader.client().get(path), 200);
        clock.set(TODAY + "T23:59:59+09:00");
        try (var executor = Executors.newFixedThreadPool(2);
                Connection writer = lock("SELECT id FROM directory_mutation_guard WHERE id=1 FOR UPDATE")) {
            var explicit = executor.submit(() -> reader.client().get(path + "?from=" + TODAY + "&to=" + TODAY));
            var defaults = executor.submit(() -> administrator.client().get(path));
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(7)).until(() ->
                    jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                            + "AND wait_event_type='Lock' AND query ILIKE '%directory_mutation_guard%'", Integer.class) == 2);
            clock.set(TODAY.plusDays(1) + "T00:00:00+09:00");
            writer.commit();
            assertError(explicit.get(15, TimeUnit.SECONDS), 400, "INVALID_INPUT");
            JsonNode data = success(defaults.get(15, TimeUnit.SECONDS), 200);
            assertEquals(TODAY.plusDays(1).toString(), data.at("/days/0/date").asString());
            assertEquals(TODAY.plusDays(31).toString(), data.at("/days/30/date").asString());
            assertEquals("PREPARING", data.at("/days/30/openingStatus").asString());
        }
        assertEquals("OPEN", success(reader.client().get(path), 200).at("/days/30/openingStatus").asString());
    }

    @Test
    void concurrentScheduleAndBookingMutationsReturnOnlyWholeCommittedViews() throws Exception {
        Person owner = person("MEMBER");
        LocalDate day = TODAY.plusDays(1);
        String path = "/api/v1/schedule?from=" + TODAY + "&to=" + day;
        Request read = () -> administrator.client().get(path);
        JsonNode created = raceWithSchedule(read, () -> create(owner.client(), personal(day, "B01", "DRUMS")), 201);
        var target = Map.of("expectedVersion", created.get("version").asLong(), "date", TODAY.toString(),
                "blockCode", "B02", "instrumentCodes", List.of("VOCAL"));
        JsonNode moved = raceWithSchedule(read,
                () -> owner.client().reservation("PATCH", reservationPath(created), target, key()), 200).at("/reservations/0");
        raceWithSchedule(read, () -> cancel(owner.client(), moved), 200);
        assertEquals(0, activeClaims());
        assertEquals(0, quota(owner, null));
    }

    @Test
    void scheduleAndTeamCreationExposeAllSixClaimsAndQuotaTogether() throws Exception {
        Person owner = person("MEMBER");
        long group = team("REGULAR");
        join(group, owner, true);
        String path = "/api/v1/schedule?from=" + TODAY + "&to=" + TODAY;
        raceWithSchedule(() -> owner.client().get(path),
                () -> create(owner.client(), teamBody(TODAY, "B01", group)), 201);
        assertEquals(6, activeClaims());
        assertEquals(60, quota(null, group));
    }

    private JsonNode raceWithSchedule(Request read, Request mutation, int expectedStatus) throws Exception {
        JsonNode before = success(read.run(), 200);
        var responses = race(read, mutation);
        JsonNode observed = success(responses.get(0), 200);
        JsonNode result = success(responses.get(1), expectedStatus);
        JsonNode after = success(read.run(), 200);
        assertNotEquals(before, after);
        assertTrue(observed.equals(before) || observed.equals(after));
        return result;
    }

    @Test
    void scheduleUsesCanonicalBlocksOnWeekdaysAndWeekendsAndHidesOtherPersonalIdentity() throws Exception {
        clock.set(TODAY + "T00:00:00+09:00");
        Person owner = person("MEMBER");
        Person observer = person("MEMBER");
        JsonNode booking = success(create(owner.client(), personal(TODAY, "B07", "DRUMS")), 201);
        JsonNode schedule = success(observer.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY.plusDays(1)), 200);
        assertEquals(TODAY.toString(), schedule.get("today").asString());
        assertEquals(TODAY.plusDays(30).toString(), schedule.get("bookableThrough").asString());
        assertEquals("Asia/Seoul", schedule.get("timeZone").asString());
        assertEquals(clock.instant(), Instant.parse(schedule.get("serverTime").asString()));
        assertEquals(INSTRUMENTS, strings(schedule.get("instruments"), "code"));
        int[] starts = {0, 60, 120, 180, 240, 300, 360, 420, 480, 540, 600, 660,
                720, 780, 840, 900, 960, 1020, 1080, 1170, 1260, 1350};
        String[] codes = {"B11", "B12", "B13", "B14", "B15", "B16", "B17", "B18", "B19", "B20", "B21", "B22",
                "B01", "B02", "B03", "B04", "B05", "B06", "B07", "B08", "B09", "B10"};
        for (int dayIndex = 0; dayIndex < 2; dayIndex++) {
            JsonNode day = schedule.get("days").get(dayIndex);
            assertEquals(TODAY.plusDays(dayIndex).toString(), day.get("date").asString());
            assertEquals("OPEN", day.get("openingStatus").asString());
            assertEquals(22, day.get("blocks").size());
            for (int i = 0; i < 22; i++) {
                JsonNode block = day.get("blocks").get(i);
                int duration = i < 18 ? 60 : 90;
                assertEquals(codes[i], block.get("blockCode").asString());
                assertEquals(duration, block.get("durationMinutes").asInt());
                Instant start = TODAY.plusDays(dayIndex).atStartOfDay(SEOUL).plusMinutes(starts[i]).toInstant();
                assertEquals(start, Instant.parse(block.get("startsAt").asString()));
                assertEquals(start.plusSeconds(duration * 60L), Instant.parse(block.get("endsAt").asString()));
                assertEquals(dayIndex == 0 && i == 0 ? "IN_PROGRESS" : "FUTURE", block.get("phase").asString());
            }
        }
        JsonNode summary = block(schedule.get("days").get(0), "B07").get("reservations").get(0);
        assertEquals(booking.get("id").asString(), summary.get("id").asString());
        assertFalse(summary.get("isMine").asBoolean());
        assertFalse(summary.get("canCancel").asBoolean());
        for (String field : List.of("ownerUserId", "creatorUserId", "displayName", "loginId", "ownerName", "creatorName")) {
            assertFalse(summary.has(field), "Public occupancy must not expose " + field);
        }
        assertEquals(404, observer.client().get(reservationPath(booking)).statusCode());
        assertEquals(0, success(observer.client().get("/api/v1/reservations?scope=mine"), 200).size());
        assertEquals(0, success(administrator.client().get("/api/v1/reservations?scope=mine"), 200).size(),
                "Administrator's mine list must not become a directory of all personal bookings");
        assertEquals(booking.get("id").asString(), success(administrator.client().get(reservationPath(booking)), 200).get("id").asString());
    }

    @Test
    void earlyHoursShareTheOriginalDailyLimitsAndAssetExclusivityRules() throws Exception {
        Person owner = person("MEMBER"), other = person("MEMBER");
        LocalDate date = TODAY.plusDays(1);
        long group = team("REGULAR");
        join(group, owner, true);
        success(create(owner.client(), personal(date, "B11", "DRUMS")), 201);
        assertError(create(other.client(), personal(date, "B11", "DRUMS")), 409, "RESERVATION_CONFLICT");
        success(create(other.client(), personal(date, "B11", "VOCAL")), 201);
        assertError(create(owner.client(), personal(date, "B11", "BASS")), 409, "PERSONAL_OVERLAP");
        success(create(owner.client(), personal(date, "B22", "DRUMS")), 201);
        assertError(create(owner.client(), personal(date, "B01", "DRUMS")), 409, "DAILY_LIMIT_EXCEEDED");
        success(create(owner.client(), teamBody(date, "B12", group)), 201);
        assertError(create(other.client(), personal(date, "B12", "DRUMS")), 409, "RESERVATION_CONFLICT");
        success(create(owner.client(), teamBody(date, "B13", group)), 201);
        assertError(create(owner.client(), teamBody(date, "B14", group)), 409, "DAILY_LIMIT_EXCEEDED");
        JsonNode day = success(owner.client().get("/api/v1/schedule?from=" + date + "&to=" + date), 200).get("days").get(0);
        assertEquals(120, day.at("/personalQuota/usedMinutes").asInt());
        assertEquals(120, day.at("/teamQuotas/0/usedMinutes").asInt());
        assertEquals(0, block(day, "B12").get("availableInstrumentCodes").size());
    }

    @Test
    void midnightStartsANewQuotaDayAfterTheOriginalLastNinetyMinuteBlock() throws Exception {
        Person owner = person("MEMBER");
        clock.set(TODAY + "T23:30:00+09:00");
        JsonNode night = success(create(owner.client(), personal(TODAY, "B10", "DRUMS")), 201);
        LocalDate next = TODAY.plusDays(1);
        JsonNode midnight = success(create(owner.client(), personal(next, "B11", "DRUMS")), 201);
        assertEquals(night.get("endsAt"), midnight.get("startsAt"));
        assertEquals(0, night.get("quotaMinutes").asInt());
        assertEquals(60, midnight.get("quotaMinutes").asInt());
        clock.set(next + "T00:30:00+09:00");
        assertEquals("ENDED", success(owner.client().get(reservationPath(night)), 200).get("phase").asString());
        JsonNode day = success(owner.client().get("/api/v1/schedule?from=" + next + "&to=" + next), 200).get("days").get(0);
        assertEquals("IN_PROGRESS", block(day, "B11").get("phase").asString());
        assertEquals(30, block(day, "B11").get("remainingMinutes").asInt());
        success(create(owner.client(), personal(next, "B12", "DRUMS")), 201);
        assertError(create(owner.client(), personal(next, "B13", "DRUMS")), 409, "DAILY_LIMIT_EXCEEDED");
        clock.set(next + "T01:00:00+09:00");
        assertError(create(person("MEMBER").client(), personal(next, "B11", "VOCAL")), 409, "RESERVATION_FINISHED");
    }

    @Test
    void mineIncludesAllCurrentTeamsAcrossTheWindowWithoutExpandingAdministratorOrFormerMemberAccess() throws Exception {
        Person viewer = person("MEMBER");
        Person creator = person("MEMBER");
        Person outsider = person("MEMBER");
        Person noTeam = person("MEMBER");
        long regular = team("REGULAR");
        long additional = team("ADDITIONAL");
        long unrelated = team("REGULAR");
        join(regular, viewer, false);
        join(additional, viewer, false);
        join(regular, creator, false);
        join(additional, creator, false);
        join(unrelated, outsider, false);
        join(regular, administrator, false);

        JsonNode firstWeek = success(create(creator.client(), teamBody(TODAY, "B07", regular)), 201);
        JsonNode secondWeek = success(create(creator.client(), teamBody(TODAY.plusDays(7), "B07", regular)), 201);
        JsonNode lastDate = success(create(creator.client(), teamBody(TODAY.plusDays(30), "B08", additional)), 201);
        JsonNode ownPersonal = success(create(viewer.client(), personal(TODAY.plusDays(1), "B01", "DRUMS")), 201);
        JsonNode adminPersonal = success(create(administrator.client(), personal(TODAY.plusDays(2), "B09", "VOCAL")), 201);
        JsonNode unrelatedBooking = success(create(outsider.client(), teamBody(TODAY.plusDays(3), "B10", unrelated)), 201);
        JsonNode otherPersonal = success(create(outsider.client(), personal(TODAY.plusDays(4), "B09", "KEYBOARD")), 201);
        String window = "/api/v1/reservations?scope=mine&from=" + TODAY + "&to=" + TODAY.plusDays(30);

        JsonNode mine = success(viewer.client().get(window), 200);
        assertEquals(Set.of(firstWeek.get("id").asString(), secondWeek.get("id").asString(),
                lastDate.get("id").asString(), ownPersonal.get("id").asString()), strings(mine, "id"));
        assertTrue(mine.valueStream().allMatch(booking -> booking.get("isMine").asBoolean()));
        assertTrue(mine.valueStream().filter(booking -> "TEAM".equals(booking.get("subjectType").asString()))
                .allMatch(booking -> Long.toString(creator.member().id()).equals(booking.get("creatorUserId").asString())),
                "A teammate's reservations belong in mine even when the viewer did not create them");
        assertFalse(strings(mine, "id").contains(unrelatedBooking.get("id").asString()));
        assertFalse(strings(mine, "id").contains(otherPersonal.get("id").asString()));
        assertEquals(0, success(noTeam.client().get(window), 200).size());
        assertEquals(Set.of(firstWeek.get("id").asString(), secondWeek.get("id").asString(),
                adminPersonal.get("id").asString()), strings(success(administrator.client().get(window), 200), "id"),
                "Global administration must not widen mine to teams the administrator has not joined");
        assertEquals(Set.of(firstWeek.get("id").asString(), secondWeek.get("id").asString(),
                ownPersonal.get("id").asString()), strings(success(viewer.client().get(
                "/api/v1/reservations?scope=mine&from=" + TODAY + "&to=" + TODAY.plusDays(7)), 200), "id"));

        assertEquals(1, jdbc.update("UPDATE team_memberships SET status = 'REMOVED', version = version + 1 "
                + "WHERE team_id = ? AND roster_entry_id = ?", regular, viewer.rosterId()));
        assertEquals(Set.of(lastDate.get("id").asString(), ownPersonal.get("id").asString()),
                strings(success(viewer.client().get(window), 200), "id"),
                "Current membership must be checked on every read with the same authenticated session");
        assertEquals(404, viewer.client().get(reservationPath(firstWeek)).statusCode());
        assertEquals("CONFIRMED", success(administrator.client().get(reservationPath(firstWeek)), 200).get("status").asString());
        assertEquals(7, count("reservations"), "Listing and membership removal must preserve all reservations");
    }

    @Test
    void mineRequiresAuthenticationAndLimitsItsInclusiveRangeToThirtyOneDays() throws Exception {
        assertError(new Client().get("/api/v1/reservations?scope=mine&from=" + TODAY + "&to=" + TODAY.plusDays(30)),
                401, "AUTHENTICATION_REQUIRED");
        Person viewer = person("MEMBER");
        JsonNode booking = success(create(viewer.client(), personal(TODAY.plusDays(30), "B07", "DRUMS")), 201);
        assertEquals(Set.of(booking.get("id").asString()), strings(success(viewer.client().get(
                "/api/v1/reservations?scope=mine&from=" + TODAY + "&to=" + TODAY.plusDays(30)), 200), "id"));
        for (String query : List.of("scope=mine&from=" + TODAY.minusDays(1) + "&to=" + TODAY.plusDays(30),
                "scope=mine&from=" + TODAY.plusDays(1) + "&to=" + TODAY,
                "scope=all&from=" + TODAY + "&to=" + TODAY.plusDays(30))) {
            assertError(viewer.client().get("/api/v1/reservations?" + query), 400, "INVALID_INPUT");
        }
        assertEquals(1, count("reservations"));
    }

    @Test
    void opensExactlyThirtyOneKoreanDatesAndAdvancesAtKoreanMidnight() throws Exception {
        Person owner = person("MEMBER");
        JsonNode initial = success(owner.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY.plusDays(30)), 200);
        assertEquals(31, initial.get("days").size());
        assertEquals(682, initial.get("days").valueStream().mapToInt(day -> day.get("blocks").size()).sum());
        assertEquals(TODAY.toString(), initial.get("days").get(0).get("date").asString());
        assertEquals(TODAY.plusDays(30).toString(), initial.get("days").get(30).get("date").asString());
        success(create(owner.client(), personal(TODAY, "B10", "VOCAL")), 201);
        success(create(owner.client(), personal(TODAY.plusDays(30), "B10", "VOCAL")), 201);
        assertError(create(owner.client(), personal(TODAY.minusDays(1), "B07", "VOCAL")), 409, "DATE_NOT_OPEN");
        assertError(create(owner.client(), personal(TODAY.plusDays(31), "B07", "VOCAL")), 409, "DATE_NOT_OPEN");
        assertEquals(400, owner.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY.plusDays(31)).statusCode());
        clock.set(TODAY + "T23:59:59+09:00");
        assertError(create(owner.client(), personal(TODAY.plusDays(31), "B07", "VOCAL")), 409, "DATE_NOT_OPEN");
        clock.set(TODAY.plusDays(1) + "T00:00:00+09:00");
        JsonNode opened = success(create(owner.client(), personal(TODAY.plusDays(31), "B07", "VOCAL")), 201);
        assertEquals(TODAY.plusDays(31).toString(), opened.get("date").asString());
        assertError(create(owner.client(), personal(TODAY, "B09", "KEYBOARD")), 409, "DATE_NOT_OPEN");
        JsonNode nextWindow = success(owner.client().get("/api/v1/schedule"), 200);
        assertEquals(TODAY.plusDays(1).toString(), nextWindow.get("today").asString());
        assertEquals(31, nextWindow.get("days").size());
        assertEquals(TODAY.plusDays(31).toString(), nextWindow.get("days").get(30).get("date").asString());
    }

    @Test
    void ongoingReservationKeepsFullBlockAndQuotaWhileUsingOnlyRemainingTime() throws Exception {
        Person owner = person("MEMBER");
        clock.set(TODAY + "T14:10:00+09:00");
        JsonNode booking = success(create(owner.client(), personal(TODAY, "B03", "DRUMS")), 201);
        assertEquals(Instant.parse(TODAY + "T14:00:00+09:00"), Instant.parse(booking.get("startsAt").asString()));
        assertEquals(Instant.parse(TODAY + "T15:00:00+09:00"), Instant.parse(booking.get("endsAt").asString()));
        assertEquals(clock.instant(), Instant.parse(booking.get("usableFrom").asString()));
        assertEquals(60, booking.get("quotaMinutes").asInt());
        assertEquals("IN_PROGRESS", booking.get("phase").asString());
        JsonNode day = success(owner.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY), 200).get("days").get(0);
        assertEquals(50, block(day, "B03").get("remainingMinutes").asInt());
        assertEquals(60, day.at("/personalQuota/usedMinutes").asInt());
        Person lastMoment = person("MEMBER");
        clock.set(TODAY + "T14:59:59.999+09:00");
        JsonNode lastDay = success(lastMoment.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY), 200).get("days").get(0);
        assertEquals(1, block(lastDay, "B03").get("remainingMinutes").asInt());
        assertTrue(block(lastDay, "B03").get("canReservePersonal").asBoolean());
        assertEquals(clock.instant(), Instant.parse(success(create(lastMoment.client(), personal(TODAY, "B03", "KEYBOARD")), 201)
                .get("usableFrom").asString()));
        clock.set(TODAY + "T15:00:00+09:00");
        assertError(create(person("MEMBER").client(), personal(TODAY, "B03", "KEYBOARD")), 409, "RESERVATION_FINISHED");
        assertEquals(0, block(success(owner.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY), 200)
                .get("days").get(0), "B03").get("remainingMinutes").asInt());
        assertEquals("ENDED", success(owner.client().get(reservationPath(booking)), 200).get("phase").asString());
    }

    @Test
    void validatesCreateShapeAndIdempotencyHeaderWithoutAllowingForgedPrivileges() throws Exception {
        Person owner = person("MEMBER");
        var ordinary = personal(TODAY, "B01", "DRUMS");
        assertError(owner.client().reservation("POST", "/api/v1/reservations", ordinary, null), 400, "INVALID_INPUT");
        for (String key : List.of("short", "x".repeat(129), "contains space 12345")) {
            assertError(owner.client().reservation("POST", "/api/v1/reservations", ordinary, key), 400, "INVALID_INPUT");
        }
        for (String field : List.of("ownerUserId", "creatorUserId", "quotaExempt", "dualAssetException", "startsAt", "originKind")) {
            Map<String, Object> forged = new HashMap<>(ordinary);
            forged.put(field, field.endsWith("Id") ? Long.toString(administrator.member().id()) : true);
            assertError(create(owner.client(), forged), 400, "INVALID_INPUT");
        }
        for (Object instruments : List.of(List.of(), List.of("DRUMS", "KEYBOARD"), List.of("UNKNOWN"))) {
            Map<String, Object> invalid = new HashMap<>(ordinary);
            invalid.put("instrumentCodes", instruments);
            assertEquals(400, create(owner.client(), invalid).statusCode());
        }
        Map<String, Object> invalidBlock = new HashMap<>(ordinary);
        invalidBlock.put("blockCode", "B23");
        assertError(create(owner.client(), invalidBlock), 400, "INVALID_BLOCK");
        assertEquals(0, count("reservations"));
        assertEquals(0, count("reservation_assets"));
        assertEquals(0, count("quota_entries"));
        assertEquals(0, count("idempotency_requests"));
    }

    @Test
    void protectsReservationMutationWithCsrfAndAuthentication() throws Exception {
        Client anonymous = new Client();
        JsonNode csrf = anonymous.csrf();
        assertError(anonymous.send("POST", "/api/v1/reservations", personal(TODAY, "B01", "DRUMS"), csrf, key()),
                401, "AUTHENTICATION_REQUIRED");
        Person owner = person("MEMBER");
        assertError(owner.client().send("POST", "/api/v1/reservations", personal(TODAY, "B01", "DRUMS"), null, key()),
                403, "CSRF_INVALID");
        assertEquals(0, count("reservations"));
    }

    @Test
    void onlyCurrentTeamMembersCanCreateAndTeamCreationAlwaysClaimsAllSixInstruments() throws Exception {
        Person creator = person("MEMBER");
        Person outsider = person("MEMBER");
        long regular = team("REGULAR");
        long additional = team("ADDITIONAL");
        join(regular, creator, false);
        join(additional, creator, false);
        assertEquals(403, create(outsider.client(), teamBody(TODAY, "B01", regular)).statusCode());
        assertEquals(403, create(administrator.client(), teamBody(TODAY, "B01", regular)).statusCode(),
                "Global administration alone is not team creation membership");
        JsonNode first = success(create(creator.client(), teamBody(TODAY, "B01", regular)), 201);
        JsonNode second = success(create(creator.client(), teamBody(TODAY, "B02", additional)), 201);
        assertEquals("REGULAR", first.get("purpose").asString());
        assertEquals("ADDITIONAL", second.get("purpose").asString());
        assertEquals(INSTRUMENTS, strings(first.get("instrumentCodes"), null));
        assertEquals(12, activeClaims());
        assertEquals("TEAM", first.get("subjectType").asString());
        assertEquals(Long.toString(creator.member().id()), first.get("creatorUserId").asString());
        assertTrue(first.get("ownerUserId").isNull());
        assertFalse(first.get("quotaExempt").asBoolean());
        assertEquals("MANUAL", first.get("originKind").asString());
        Map<String, Object> reduced = new HashMap<>(teamBody(TODAY, "B03", regular));
        reduced.put("instrumentCodes", List.of("DRUMS"));
        assertEquals(400, create(creator.client(), reduced).statusCode());
    }

    @Test
    void personalSharingAndTeamExclusivityAreReleasedAtomicallyOnCancellation() throws Exception {
        Person first = person("MEMBER");
        Person second = person("MEMBER");
        Person third = person("MEMBER");
        long group = team("REGULAR");
        join(group, third, false);
        JsonNode drums = success(create(first.client(), personal(TODAY, "B07", "DRUMS")), 201);
        assertError(create(second.client(), personal(TODAY, "B07", "DRUMS")), 409, "RESERVATION_CONFLICT");
        assertError(create(first.client(), personal(TODAY, "B07", "KEYBOARD")), 409, "PERSONAL_OVERLAP");
        JsonNode keys = success(create(second.client(), personal(TODAY, "B07", "KEYBOARD")), 201);
        assertError(create(third.client(), teamBody(TODAY, "B07", group)), 409, "RESERVATION_CONFLICT");
        success(cancel(first.client(), drums), 200);
        assertEquals(1, activeClaims());
        success(cancel(second.client(), keys), 200);
        JsonNode exclusive = success(create(third.client(), teamBody(TODAY, "B07", group)), 201);
        assertEquals(6, activeClaims());
        assertError(create(first.client(), personal(TODAY, "B07", "BASS")), 409, "RESERVATION_CONFLICT");
        success(cancel(third.client(), exclusive), 200);
        assertEquals(0, activeClaims());
        assertEquals(3, count("reservations"), "Canceled records must be retained");
        assertEquals(8, count("reservation_assets"), "Released claims must be retained for history");
    }

    @Test
    void cancellationUsesOwnerCreatorCurrentLeaderAndGlobalAdministratorRights() throws Exception {
        Person owner = person("MEMBER");
        Person teammate = person("MEMBER");
        Person leader = person("MEMBER");
        long group = team("REGULAR");
        join(group, owner, false);
        join(group, teammate, false);
        join(group, leader, true);
        JsonNode personal = success(create(owner.client(), personal(TODAY, "B07", "DRUMS")), 201);
        assertEquals(403, cancel(leader.client(), personal).statusCode());
        success(cancel(administrator.client(), personal), 200);
        JsonNode teamBooking = success(create(owner.client(), teamBody(TODAY, "B08", group)), 201);
        assertEquals(403, cancel(teammate.client(), teamBooking).statusCode());
        assertFalse(success(teammate.client().get(reservationPath(teamBooking)), 200).get("canCancel").asBoolean());
        assertTrue(success(leader.client().get(reservationPath(teamBooking)), 200).get("canCancel").asBoolean());
        JsonNode canceled = success(cancel(leader.client(), teamBooking), 200);
        assertEquals(Long.toString(owner.member().id()), canceled.get("creatorUserId").asString());
        assertEquals(Long.toString(group), canceled.get("teamId").asString());
        assertEquals(leader.member().id(), jdbc.queryForObject("SELECT canceled_by_user_id FROM reservations WHERE id = ?", Long.class, id(teamBooking)));
        assertEquals(0, activeClaims());
    }

    @Test
    void endedBookingsAndOptimisticVersionFailuresPreserveHistoryAndQuota() throws Exception {
        Person owner = person("MEMBER");
        JsonNode booking = success(create(owner.client(), personal(TODAY, "B01", "DRUMS")), 201);
        assertError(owner.client().reservation("POST", reservationPath(booking) + "/cancel",
                Map.of("expectedVersion", booking.get("version").asLong() + 1), key()), 409, "VERSION_CONFLICT");
        assertEquals(1, activeClaims());
        assertEquals(60, quota(owner, null));
        clock.set(TODAY + "T13:00:00+09:00");
        assertError(cancel(owner.client(), booking), 409, "RESERVATION_FINISHED");
        JsonNode ended = success(owner.client().get(reservationPath(booking)), 200);
        assertEquals("CONFIRMED", ended.get("status").asString());
        assertEquals("ENDED", ended.get("phase").asString());
        assertFalse(ended.get("canCancel").asBoolean());
        assertEquals(1, count("reservations"));
        assertEquals(1, count("reservation_operations"));
        assertEquals(60, quota(owner, null));
    }

    @Test
    void twoHourlyBlocksAreTheDailyLimitAndPreStartCancellationRestoresItOnlyOnce() throws Exception {
        Person owner = person("MEMBER");
        JsonNode first = success(create(owner.client(), personal(TODAY, "B01", "DRUMS")), 201);
        success(create(owner.client(), personal(TODAY, "B02", "KEYBOARD")), 201);
        assertError(create(owner.client(), personal(TODAY, "B03", "DRUMS")), 409, "DAILY_LIMIT_EXCEEDED");
        for (String block : List.of("B07", "B08", "B09", "B10")) {
            assertEquals(0, success(create(owner.client(), personal(TODAY, block, "DRUMS")), 201).get("quotaMinutes").asInt());
        }
        JsonNode canceled = success(cancel(owner.client(), first), 200);
        assertEquals(60, quota(owner, null));
        long operations = count("reservation_operations");
        JsonNode noOp = success(cancel(owner.client(), canceled), 200);
        assertEquals(canceled.get("version").asLong(), noOp.get("version").asLong());
        assertEquals(operations, count("reservation_operations"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM quota_entries WHERE reservation_id = ? AND entry_kind = 'RELEASE'", Integer.class, id(first)));
        success(create(owner.client(), personal(TODAY, "B03", "DRUMS")), 201);
        assertEquals(120, quota(owner, null));
        assertError(create(owner.client(), personal(TODAY, "B04", "BASS")), 409, "DAILY_LIMIT_EXCEEDED");
    }

    @Test
    void cancellationAtOrAfterBlockStartKeepsConsumedHourlyQuota() throws Exception {
        Person owner = person("MEMBER");
        JsonNode started = success(create(owner.client(), personal(TODAY, "B01", "DRUMS")), 201);
        JsonNode future = success(create(owner.client(), personal(TODAY, "B02", "DRUMS")), 201);
        clock.set(TODAY + "T12:00:00+09:00");
        success(cancel(owner.client(), started), 200);
        assertEquals(120, quota(owner, null));
        success(cancel(owner.client(), future), 200);
        assertEquals(60, quota(owner, null));
        JsonNode third = success(create(owner.client(), personal(TODAY, "B03", "DRUMS")), 201);
        clock.set(TODAY + "T14:10:00+09:00");
        success(cancel(owner.client(), third), 200);
        assertEquals(120, quota(owner, null));
        assertEquals(0, activeClaims());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM quota_entries WHERE entry_kind = 'RELEASE'", Integer.class));
        assertError(create(owner.client(), personal(TODAY, "B04", "DRUMS")), 409, "DAILY_LIMIT_EXCEEDED");
        JsonNode day = success(owner.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY), 200).get("days").get(0);
        assertEquals(120, day.at("/personalQuota/usedMinutes").asInt());
        assertEquals(0, day.at("/personalQuota/remainingMinutes").asInt());
    }

    @Test
    void quotasAreSeparateForPersonalAndEachTeamAndSharedBetweenTeamCreators() throws Exception {
        Person first = person("MEMBER");
        Person second = person("MEMBER");
        long regular = team("REGULAR");
        long anotherRegular = team("REGULAR");
        join(regular, first, false);
        join(regular, second, false);
        join(anotherRegular, first, false);
        success(create(first.client(), teamBody(TODAY, "B01", regular)), 201);
        success(create(second.client(), teamBody(TODAY, "B02", regular)), 201);
        assertError(create(first.client(), teamBody(TODAY, "B05", regular)), 409, "DAILY_LIMIT_EXCEEDED");
        success(create(first.client(), teamBody(TODAY, "B03", anotherRegular)), 201);
        success(create(first.client(), teamBody(TODAY, "B04", anotherRegular)), 201);
        success(create(first.client(), personal(TODAY, "B05", "DRUMS")), 201);
        success(create(first.client(), personal(TODAY, "B06", "DRUMS")), 201);
        assertEquals(120, quota(first, null));
        assertEquals(120, quota(null, regular));
        assertEquals(120, quota(null, anotherRegular));
        JsonNode day = success(first.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY), 200).get("days").get(0);
        assertEquals(2, day.get("teamQuotas").size());
        day.get("teamQuotas").valueStream().forEach(q -> assertEquals(120, q.get("usedMinutes").asInt()));
    }

    @Test
    void concurrentSameInstrumentAndPersonalOverlapHaveOneWinnerWhileDifferentInstrumentsBothSucceed() throws Exception {
        Person first = person("MEMBER");
        Person second = person("MEMBER");
        JsonNode firstCsrf = first.client().csrf();
        JsonNode secondCsrf = second.client().csrf();
        List<HttpResponse<String>> collision = race(
                () -> first.client().send("POST", "/api/v1/reservations", personal(TODAY, "B07", "DRUMS"), firstCsrf, key()),
                () -> second.client().send("POST", "/api/v1/reservations", personal(TODAY, "B07", "DRUMS"), secondCsrf, key()));
        assertEquals(List.of(201, 409), statuses(collision));
        assertError(collision.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(), 409, "RESERVATION_CONFLICT");
        assertEquals(1, activeClaims());
        List<HttpResponse<String>> sharing = race(
                () -> first.client().send("POST", "/api/v1/reservations", personal(TODAY, "B08", "DRUMS"), firstCsrf, key()),
                () -> second.client().send("POST", "/api/v1/reservations", personal(TODAY, "B08", "KEYBOARD"), secondCsrf, key()));
        assertEquals(List.of(201, 201), statuses(sharing));
        Client anotherDevice = authenticated(first.member());
        JsonNode otherCsrf = anotherDevice.csrf();
        List<HttpResponse<String>> overlap = race(
                () -> first.client().send("POST", "/api/v1/reservations", personal(TODAY, "B09", "VOCAL"), firstCsrf, key()),
                () -> anotherDevice.send("POST", "/api/v1/reservations", personal(TODAY, "B09", "BASS"), otherCsrf, key()));
        assertEquals(List.of(201, 409), statuses(overlap));
        assertError(overlap.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(), 409, "PERSONAL_OVERLAP");
        assertEquals(4, count("reservations"));
        assertEquals(4, activeClaims());
        assertEquals(4, count("reservation_operations"));
        assertEquals(4, count("idempotency_requests"));
    }

    @ParameterizedTest(name = "same slot with {0} concurrent members")
    @ValueSource(ints = {2, 10, 30})
    @Timeout(240)
    void repeatedSameSlotRaceCommitsOneReservationPerRound(int members) throws Exception {
        List<Client> clients = new ArrayList<>();
        for (int i = 0; i < members; i++) { clients.add(person("MEMBER").client()); }
        List<JsonNode> tokens = new ArrayList<>();
        for (Client client : clients) { tokens.add(client.csrf()); }
        prepareRaceDates();
        int successes = 0;
        int conflicts = 0;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                LocalDate date = TODAY.plusDays(round);
                var body = personal(date, "B01", "DRUMS");
                List<Request> requests = new ArrayList<>();
                for (int i = 0; i < members; i++) {
                    Client client = clients.get(i);
                    JsonNode csrf = tokens.get(i);
                    String requestKey = key();
                    requests.add(() -> client.send("POST", "/api/v1/reservations", body, csrf, requestKey));
                }
                var responses = burst(executor, requests);
                List<Long> winners = new ArrayList<>();
                for (var response : responses) {
                    if (response.statusCode() == 201) {
                        winners.add(id(success(response, 201)));
                        successes++;
                    } else {
                        assertError(response, 409, "RESERVATION_CONFLICT");
                        conflicts++;
                    }
                }
                assertEquals(1, winners.size(), "unique winner per round");
                assertEquals(winners, confirmedIds(date));
            }
        }
        assertRaceState("same_slot", members, successes, conflicts, RACE_ROUNDS,
                0, RACE_ROUNDS, 0, RACE_ROUNDS, RACE_ROUNDS * 60, RACE_ROUNDS);
    }

    @Test
    @Timeout(180)
    void repeatedTeamAndPersonalRaceNeverLeavesPartialClaims() throws Exception {
        Client solo = person("MEMBER").client();
        Person bandMember = person("MEMBER");
        long group = team("REGULAR");
        join(group, bandMember, false);
        JsonNode soloToken = solo.csrf();
        JsonNode teamToken = bandMember.client().csrf();
        prepareRaceDates();
        int teamWins = 0;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                LocalDate date = TODAY.plusDays(round);
                var responses = burst(executor, List.of(
                        () -> solo.send("POST", "/api/v1/reservations", personal(date, "B01", "DRUMS"), soloToken, key()),
                        () -> bandMember.client().send("POST", "/api/v1/reservations", teamBody(date, "B01", group), teamToken, key())));
                boolean teamWon = responses.get(1).statusCode() == 201;
                JsonNode winner = success(responses.get(teamWon ? 1 : 0), 201);
                assertError(responses.get(teamWon ? 0 : 1), 409, "RESERVATION_CONFLICT");
                assertEquals(teamWon ? "TEAM" : "PERSONAL", winner.get("subjectType").asString());
                assertEquals(List.of(id(winner)), confirmedIds(date));
                if (teamWon) { teamWins++; }
            }
        }
        assertRaceState("team_vs_personal", 2, RACE_ROUNDS, RACE_ROUNDS, RACE_ROUNDS,
                0, RACE_ROUNDS + 5 * teamWins, 0, RACE_ROUNDS, RACE_ROUNDS * 60, RACE_ROUNDS);
    }

    @Test
    @Timeout(180)
    void repeatedCancellationAndNewBookingRacePreservesOriginalHistory() throws Exception {
        Client owner = person("MEMBER").client();
        Client challenger = person("MEMBER").client();
        JsonNode ownerToken = owner.csrf();
        JsonNode challengerToken = challenger.csrf();
        prepareRaceDates();
        int creates = 0;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                LocalDate date = TODAY.plusDays(round);
                var body = personal(date, "B01", "DRUMS");
                JsonNode original = success(create(owner, body), 201);
                var responses = burst(executor, List.of(
                        () -> owner.send("POST", reservationPath(original) + "/cancel",
                                Map.of("expectedVersion", original.get("version").asLong()), ownerToken, key()),
                        () -> challenger.send("POST", "/api/v1/reservations", body, challengerToken, key())));
                assertEquals(id(original), id(success(responses.get(0), 200)));
                assertEquals("CANCELED", jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class, id(original)));
                assertEquals(List.of(60, -60), jdbc.queryForList(
                        "SELECT amount_minutes FROM quota_entries WHERE reservation_id = ? ORDER BY id", Integer.class, id(original)));
                var createResponse = responses.get(1);
                if (createResponse.statusCode() == 201) {
                    assertEquals(List.of(id(success(createResponse, 201))), confirmedIds(date));
                    creates++;
                } else {
                    assertError(createResponse, 409, "RESERVATION_CONFLICT");
                    assertEquals(List.of(), confirmedIds(date));
                }
            }
        }
        assertRaceState("cancel_vs_create", 2, RACE_ROUNDS + creates, RACE_ROUNDS - creates, creates,
                RACE_ROUNDS, creates, RACE_ROUNDS, 2 * RACE_ROUNDS + creates, creates * 60, 2 * RACE_ROUNDS + creates);
    }

    @Test
    @Timeout(180)
    void repeatedSameKeyReplayReturnsOneIdAndOneCommitPerRound() throws Exception {
        Person actor = person("MEMBER");
        Client otherSession = authenticated(actor.member());
        JsonNode first = actor.client().csrf();
        JsonNode second = otherSession.csrf();
        prepareRaceDates();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                LocalDate date = TODAY.plusDays(round);
                var body = personal(date, "B01", "DRUMS");
                String sharedKey = key();
                var responses = burst(executor, List.of(
                        () -> actor.client().send("POST", "/api/v1/reservations", body, first, sharedKey),
                        () -> otherSession.send("POST", "/api/v1/reservations", body, second, sharedKey)));
                long reservation = id(success(responses.get(0), 201));
                assertEquals(reservation, id(success(responses.get(1), 201)));
                assertEquals(List.of(reservation), confirmedIds(date));
            }
        }
        assertRaceState("same_key", 2, 2 * RACE_ROUNDS, 0, RACE_ROUNDS,
                0, RACE_ROUNDS, 0, RACE_ROUNDS, RACE_ROUNDS * 60, RACE_ROUNDS);
    }

    @Test
    void concurrentTeamAndPersonalClaimsCommitOneWholeReservationWithoutPartialTeamOccupancy() throws Exception {
        Person bandMember = person("MEMBER");
        Person solo = person("MEMBER");
        long firstTeam = team("REGULAR");
        long otherTeam = team("ADDITIONAL");
        join(firstTeam, bandMember, false);
        join(otherTeam, solo, false);
        JsonNode bandCsrf = bandMember.client().csrf();
        JsonNode soloCsrf = solo.client().csrf();
        List<HttpResponse<String>> responses = race(
                () -> bandMember.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B07", firstTeam), bandCsrf, key()),
                () -> solo.client().send("POST", "/api/v1/reservations", personal(TODAY, "B07", "DRUMS"), soloCsrf, key()));
        assertEquals(List.of(201, 409), statuses(responses));
        JsonNode winner = data(responses.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow());
        assertEquals("TEAM".equals(winner.get("subjectType").asString()) ? 6 : 1, activeClaims());
        List<HttpResponse<String>> teams = race(
                () -> bandMember.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B08", firstTeam), bandCsrf, key()),
                () -> solo.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B08", otherTeam), soloCsrf, key()));
        assertEquals(List.of(201, 409), statuses(teams));
        assertEquals(2, count("reservations"));
        assertEquals(2, count("reservation_operations"));
        assertEquals(2, count("idempotency_requests"));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM reservations r WHERE r.owner_type = 'TEAM'
                AND (SELECT count(*) FROM reservation_assets a WHERE a.reservation_id = r.id AND a.released_at IS NULL) <> 6
                """, Integer.class));
    }

    @Test
    void simultaneousPersonalRequestsForLastHourCannotExceedDailyQuota() throws Exception {
        Person owner = person("MEMBER");
        success(create(owner.client(), personal(TODAY, "B01", "DRUMS")), 201);
        Client otherDevice = authenticated(owner.member());
        JsonNode firstCsrf = owner.client().csrf();
        JsonNode secondCsrf = otherDevice.csrf();
        List<HttpResponse<String>> responses = race(
                () -> owner.client().send("POST", "/api/v1/reservations", personal(TODAY, "B02", "DRUMS"), firstCsrf, key()),
                () -> otherDevice.send("POST", "/api/v1/reservations", personal(TODAY, "B03", "KEYBOARD"), secondCsrf, key()));
        assertEquals(List.of(201, 409), statuses(responses));
        assertError(responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(), 409, "DAILY_LIMIT_EXCEEDED");
        assertEquals(120, quota(owner, null));
        assertEquals(2, count("reservations"));
        assertEquals(2, activeClaims());
        assertEquals(2, count("quota_entries"));
        assertEquals(2, count("idempotency_requests"));
        reportQuotaRace("personal_quota", quota(owner, null));
    }

    @Test
    void simultaneousDifferentTeamCreatorsShareTheSameRemainingDailyQuota() throws Exception {
        Person first = person("MEMBER");
        Person second = person("MEMBER");
        long group = team("REGULAR");
        join(group, first, false);
        join(group, second, false);
        success(create(first.client(), teamBody(TODAY, "B01", group)), 201);
        JsonNode firstCsrf = first.client().csrf();
        JsonNode secondCsrf = second.client().csrf();
        List<HttpResponse<String>> responses = race(
                () -> first.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B02", group), firstCsrf, key()),
                () -> second.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B03", group), secondCsrf, key()));
        assertEquals(List.of(201, 409), statuses(responses));
        assertError(responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(), 409, "DAILY_LIMIT_EXCEEDED");
        assertEquals(120, quota(null, group));
        assertEquals(12, activeClaims());
        assertEquals(2, count("reservations"));
        assertEquals(2, count("reservation_operations"));
        assertEquals(2, count("quota_entries"));
        reportQuotaRace("team_quota", quota(null, group));
    }

    @Test
    void membershipRemovedWhileCreateWaitsForDirectoryGuardIsCheckedAgain() throws Exception {
        Person creator = person("MEMBER");
        long group = team("REGULAR");
        join(group, creator, false);
        JsonNode csrf = creator.client().csrf();
        try (Connection connection = lock("SELECT id FROM directory_mutation_guard WHERE id = 1 FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> creator.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B01", group), csrf, key()));
            awaitWaiter("directory_mutation_guard");
            try (var update = connection.prepareStatement("UPDATE team_memberships SET status = 'REMOVED', version = version + 1 WHERE team_id = ? AND roster_entry_id = ?")) {
                update.setLong(1, group);
                update.setLong(2, creator.rosterId());
                assertEquals(1, update.executeUpdate());
            }
            connection.commit();
            assertEquals(403, waiting.get(20, TimeUnit.SECONDS).statusCode());
        }
        assertEquals(0, count("reservations"));
        assertEquals(0, activeClaims());
        assertEquals(0, count("idempotency_requests"));
        assertEquals(0, quota(null, group));
    }

    @Test
    void revokedLeaderWhileCancellationWaitsCannotUseOldSessionRights() throws Exception {
        Person creator = person("MEMBER");
        Person leader = person("MEMBER");
        long group = team("REGULAR");
        join(group, creator, false);
        join(group, leader, true);
        JsonNode booking = success(create(creator.client(), teamBody(TODAY, "B01", group)), 201);
        JsonNode csrf = leader.client().csrf();
        try (Connection connection = lock("SELECT id FROM directory_mutation_guard WHERE id = 1 FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> leader.client().send("POST", reservationPath(booking) + "/cancel",
                    Map.of("expectedVersion", booking.get("version").asLong()), csrf, key()));
            awaitWaiter("directory_mutation_guard");
            try (var update = connection.prepareStatement("UPDATE team_memberships SET role = 'MEMBER', version = version + 1 WHERE team_id = ? AND roster_entry_id = ?")) {
                update.setLong(1, group);
                update.setLong(2, leader.rosterId());
                assertEquals(1, update.executeUpdate());
            }
            connection.commit();
            assertEquals(403, waiting.get(20, TimeUnit.SECONDS).statusCode());
        }
        assertEquals("CONFIRMED", success(creator.client().get(reservationPath(booking)), 200).get("status").asString());
        assertEquals(6, activeClaims());
        assertEquals(60, quota(null, group));
        assertEquals(1, count("reservation_operations"));
    }

    @Test
    void inactiveActorWhileCreateWaitsForGuardCannotCommitReservation() throws Exception {
        Person owner = person("MEMBER");
        JsonNode csrf = owner.client().csrf();
        try (Connection connection = lock("SELECT id FROM directory_mutation_guard WHERE id = 1 FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> owner.client().send("POST", "/api/v1/reservations", personal(TODAY, "B01", "DRUMS"), csrf, key()));
            awaitWaiter("directory_mutation_guard");
            try (var update = connection.prepareStatement("UPDATE users SET status = 'INACTIVE', version = version + 1 WHERE id = ?")) {
                update.setLong(1, owner.member().id());
                assertEquals(1, update.executeUpdate());
            }
            connection.commit();
            assertError(waiting.get(20, TimeUnit.SECONDS), 403, "INACTIVE_USER");
        }
        assertEquals(0, count("reservations"));
        assertEquals(0, count("reservation_operations"));
        assertEquals(0, count("idempotency_requests"));
    }

    @Test
    void blockEndingDuringDayLockWaitIsRejectedAfterLockWithoutLeakingOperationOrQuota() throws Exception {
        Person owner = person("MEMBER");
        success(create(owner.client(), personal(TODAY, "B07", "DRUMS")), 201);
        clock.set(TODAY + "T12:59:00+09:00");
        JsonNode csrf = owner.client().csrf();
        try (Connection connection = lock("SELECT reservation_date FROM booking_days WHERE reservation_date = '2026-10-30' FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> owner.client().send("POST", "/api/v1/reservations", personal(TODAY, "B01", "DRUMS"), csrf, key()));
            awaitWaiter("booking_days");
            clock.set(TODAY + "T13:00:00+09:00");
            connection.commit();
            assertError(waiting.get(20, TimeUnit.SECONDS), 409, "RESERVATION_FINISHED");
        }
        assertEquals(1, count("reservations"));
        assertEquals(1, count("reservation_operations"));
        assertEquals(1, count("idempotency_requests"));
        assertEquals(1, activeClaims());
        assertEquals(0, quota(owner, null));
    }

    @Test
    void idempotentReplaysReturnCurrentReservationWithoutResurrectingCanceledClaims() throws Exception {
        Person owner = person("MEMBER");
        String createKey = key();
        var body = personal(TODAY, "B01", "DRUMS");
        JsonNode first = success(owner.client().reservation("POST", "/api/v1/reservations", body, createKey), 201);
        JsonNode replay = success(owner.client().reservation("POST", "/api/v1/reservations", body, createKey), 201);
        assertEquals(first.get("id").asString(), replay.get("id").asString());
        assertError(owner.client().reservation("POST", "/api/v1/reservations", personal(TODAY, "B02", "DRUMS"), createKey),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertError(owner.client().reservation("POST", reservationPath(first) + "/cancel",
                Map.of("expectedVersion", first.get("version").asLong()), createKey), 409, "IDEMPOTENCY_KEY_REUSED");
        String cancelKey = key();
        var cancelBody = Map.of("expectedVersion", first.get("version").asLong());
        JsonNode canceled = success(owner.client().reservation("POST", reservationPath(first) + "/cancel", cancelBody, cancelKey), 200);
        JsonNode replayCancel = success(owner.client().reservation("POST", reservationPath(first) + "/cancel", cancelBody, cancelKey), 200);
        assertEquals(canceled.get("version").asLong(), replayCancel.get("version").asLong());
        JsonNode replayCreate = success(owner.client().reservation("POST", "/api/v1/reservations", body, createKey), 201);
        assertEquals("CANCELED", replayCreate.get("status").asString());
        assertEquals(0, activeClaims());
        assertEquals(0, quota(owner, null));
        assertEquals(2, count("reservation_operations"));
        assertEquals(2, count("idempotency_requests"));
        assertEquals(1, count("reservations"));
    }

    @Test
    void simultaneousSameKeyCreatesExactlyOneBookingAndKeyIsScopedToActor() throws Exception {
        Person owner = person("MEMBER");
        Client secondDevice = authenticated(owner.member());
        JsonNode firstCsrf = owner.client().csrf();
        JsonNode secondCsrf = secondDevice.csrf();
        String sharedKey = key();
        var body = personal(TODAY, "B01", "DRUMS");
        List<HttpResponse<String>> responses = race(
                () -> owner.client().send("POST", "/api/v1/reservations", body, firstCsrf, sharedKey),
                () -> secondDevice.send("POST", "/api/v1/reservations", body, secondCsrf, sharedKey));
        assertEquals(List.of(201, 201), statuses(responses));
        assertEquals(data(responses.get(0)).get("id").asString(), data(responses.get(1)).get("id").asString());
        assertEquals(1, count("reservations"));
        assertEquals(1, activeClaims());
        assertEquals(1, count("reservation_operations"));
        assertEquals(1, count("quota_entries"));
        assertEquals(1, count("idempotency_requests"));
        assertEquals(60, quota(owner, null));
        Person other = person("MEMBER");
        JsonNode separate = success(other.client().reservation("POST", "/api/v1/reservations", personal(TODAY, "B02", "DRUMS"), sharedKey), 201);
        assertNotEquals(data(responses.get(0)).get("id").asString(), separate.get("id").asString());
        assertEquals(2, count("idempotency_requests"));
    }

    @Test
    void failedIdempotentRequestCanRetryAfterConflictClearsAndReplayStillRequiresCurrentMembership() throws Exception {
        Person first = person("MEMBER");
        Person second = person("MEMBER");
        JsonNode occupied = success(create(first.client(), personal(TODAY, "B01", "DRUMS")), 201);
        String retryKey = key();
        var body = personal(TODAY, "B01", "DRUMS");
        assertError(second.client().reservation("POST", "/api/v1/reservations", body, retryKey), 409, "RESERVATION_CONFLICT");
        assertEquals(1, count("idempotency_requests"));
        assertEquals(1, count("reservation_operations"));
        success(cancel(first.client(), occupied), 200);
        success(second.client().reservation("POST", "/api/v1/reservations", body, retryKey), 201);
        assertEquals(60, quota(second, null));
        long group = team("REGULAR");
        join(group, first, false);
        String teamKey = key();
        var teamBody = teamBody(TODAY, "B07", group);
        JsonNode teamBooking = success(first.client().reservation("POST", "/api/v1/reservations", teamBody, teamKey), 201);
        jdbc.update("UPDATE team_memberships SET status = 'REMOVED', version = version + 1 WHERE team_id = ? AND roster_entry_id = ?",
                group, first.rosterId());
        assertEquals(403, first.client().reservation("POST", "/api/v1/reservations", teamBody, teamKey).statusCode());
        assertEquals(404, first.client().get(reservationPath(teamBooking)).statusCode());
        assertEquals("CONFIRMED", success(administrator.client().get(reservationPath(teamBooking)), 200).get("status").asString());
        assertEquals(7, activeClaims());
    }

    @Test
    void faultyInstrumentPreservesExistingBookingsRejectsNewPersonalAndWarnsTeamWithoutCanceling() throws Exception {
        Person solo = person("MEMBER");
        Person bandMember = person("MEMBER");
        long group = team("ADDITIONAL");
        join(group, bandMember, false);
        JsonNode existing = success(create(solo.client(), personal(TODAY, "B01", "DRUMS")), 201);
        // No fault management endpoint is claimed here: this synthetic fixture exercises reservation validation only.
        jdbc.update("UPDATE assets SET status = 'FAULTY', version = version + 1 WHERE code = 'DRUMS'");
        assertError(create(solo.client(), personal(TODAY, "B02", "DRUMS")), 409, "ASSET_FAULTY");
        assertEquals("CONFIRMED", success(solo.client().get(reservationPath(existing)), 200).get("status").asString());
        JsonNode exclusive = success(create(bandMember.client(), teamBody(TODAY, "B03", group)), 201);
        assertEquals(Set.of("DRUMS"), strings(exclusive.get("teamFaultWarnings"), null));
        assertEquals(7, activeClaims());
        JsonNode day = success(solo.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY), 200).get("days").get(0);
        assertTrue(strings(block(day, "B02").get("faultyInstrumentCodes"), null).contains("DRUMS"));
        assertFalse(strings(block(day, "B02").get("availableInstrumentCodes"), null).contains("DRUMS"));
        jdbc.update("UPDATE assets SET status = 'NORMAL', version = version + 1 WHERE code = 'DRUMS'");
        success(create(solo.client(), personal(TODAY, "B04", "DRUMS")), 201);
        assertEquals(8, activeClaims());
        assertEquals(120, quota(solo, null));
    }

    @Test
    void instrumentFaultCommittedBeforeWaitingPersonalClaimIsRecheckedUnderAssetLock() throws Exception {
        Person owner = person("MEMBER");
        JsonNode csrf = owner.client().csrf();
        try (Connection connection = lock("SELECT id FROM assets WHERE code = 'DRUMS' FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> owner.client().send("POST", "/api/v1/reservations", personal(TODAY, "B01", "DRUMS"), csrf, key()));
            awaitWaiter("assets");
            try (var update = connection.createStatement()) {
                assertEquals(1, update.executeUpdate("UPDATE assets SET status = 'FAULTY', version = version + 1 WHERE code = 'DRUMS'"));
            }
            connection.commit();
            assertError(waiting.get(20, TimeUnit.SECONDS), 409, "ASSET_FAULTY");
        }
        assertEquals(0, count("reservations"));
        assertEquals(0, activeClaims());
        assertEquals(0, count("quota_entries"));
        assertEquals(0, count("idempotency_requests"));
    }

    @Test
    void teamCreationWaitingForAssetLockReturnsNewFaultWarningAndStillClaimsTheWholeRoom() throws Exception {
        Person creator = person("MEMBER");
        long group = team("REGULAR");
        join(group, creator, false);
        JsonNode csrf = creator.client().csrf();
        try (Connection connection = lock("SELECT id FROM assets WHERE code = 'DRUMS' FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> creator.client().send("POST", "/api/v1/reservations", teamBody(TODAY, "B01", group), csrf, key()));
            awaitWaiter("assets");
            try (var update = connection.createStatement()) {
                assertEquals(1, update.executeUpdate("UPDATE assets SET status = 'FAULTY', version = version + 1 WHERE code = 'DRUMS'"));
            }
            connection.commit();
            JsonNode booking = success(waiting.get(20, TimeUnit.SECONDS), 201);
            assertEquals(Set.of("DRUMS"), strings(booking.get("teamFaultWarnings"), null));
            assertEquals(INSTRUMENTS, strings(booking.get("instrumentCodes"), null));
        }
        assertEquals(6, activeClaims());
        assertEquals(60, quota(null, group));
        assertEquals(1, count("reservation_operations"));
    }

    @Test
    void administratorDemotedDuringCancellationWaitCannotCancelAnotherMembersPersonalBooking() throws Exception {
        Person owner = person("MEMBER");
        JsonNode booking = success(create(owner.client(), personal(TODAY, "B01", "DRUMS")), 201);
        JsonNode csrf = administrator.client().csrf();
        try (Connection connection = lock("SELECT id FROM directory_mutation_guard WHERE id = 1 FOR UPDATE");
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            var waiting = executor.submit(() -> administrator.client().send("POST", reservationPath(booking) + "/cancel",
                    Map.of("expectedVersion", booking.get("version").asLong()), csrf, key()));
            awaitWaiter("directory_mutation_guard");
            try (var update = connection.prepareStatement("UPDATE users SET global_role = 'MEMBER', version = version + 1 WHERE id = ?")) {
                update.setLong(1, administrator.member().id());
                assertEquals(1, update.executeUpdate());
            }
            connection.commit();
            assertEquals(403, waiting.get(20, TimeUnit.SECONDS).statusCode());
        }
        assertEquals("CONFIRMED", success(owner.client().get(reservationPath(booking)), 200).get("status").asString());
        assertEquals(1, activeClaims());
        assertEquals(60, quota(owner, null));
        assertEquals(1, count("reservation_operations"));
    }

    @Test
    void databaseConstraintsRejectDuplicateClaimsPersonalOverlapAndForgedParentCoordinates() throws Exception {
        Person first = person("MEMBER");
        Person second = person("MEMBER");
        JsonNode drums = success(create(first.client(), personal(TODAY, "B07", "DRUMS")), 201);
        JsonNode keys = success(create(second.client(), personal(TODAY, "B07", "KEYBOARD")), 201);
        long unrelatedTeam = team("REGULAR");
        jdbc.update("INSERT INTO booking_days(reservation_date, status, opened_at, created_at) VALUES (?, 'OPEN', ?, ?)",
                TODAY.plusDays(1), Timestamp.from(clock.instant()), Timestamp.from(clock.instant()));
        try (Connection connection = fixtureConnection(null)) {
            assertSqlState(connection, "23505", """
                    INSERT INTO reservation_assets(reservation_id, reservation_date, time_block_code, asset_id, claim_kind, created_at)
                    SELECT ?, reservation_date, time_block_code, asset_id, claim_kind, created_at FROM reservation_assets WHERE reservation_id = ?
                    """, id(keys), id(drums));
            assertSqlState(connection, "23503", """
                    INSERT INTO reservation_assets(reservation_id, reservation_date, time_block_code, asset_id, claim_kind, created_at)
                    SELECT id, reservation_date + 1, time_block_code, (SELECT id FROM assets WHERE code = 'VOCAL'), 'PERSONAL', created_at
                    FROM reservations WHERE id = ?
                    """, id(keys));
            assertSqlState(connection, "23505", """
                    INSERT INTO reservations(owner_type, purpose, owner_user_id, creator_user_id, reservation_date, time_block_code,
                        block_start_minute, block_end_minute, duration_minutes, block_start_at, block_end_at,
                        usable_from, status, origin_kind, quota_exempt, dual_asset_exception, created_at, created_operation_id)
                    SELECT owner_type, purpose, owner_user_id, creator_user_id, reservation_date, time_block_code,
                        block_start_minute, block_end_minute, duration_minutes, block_start_at, block_end_at,
                        usable_from, status, origin_kind, quota_exempt, dual_asset_exception, created_at, created_operation_id
                    FROM reservations WHERE id = ?
                    """, id(drums));
            assertSqlState(connection, "23514", "UPDATE reservations SET block_start_at = block_start_at + interval '1 second' WHERE id = ?", id(drums));
            assertSqlState(connection, "23514", "UPDATE reservations SET quota_exempt = true WHERE id = ?", id(drums));
            assertSqlState(connection, "23514", "UPDATE reservations SET dual_asset_exception = true WHERE id = ?", id(drums));
            assertSqlState(connection, "23503", "UPDATE reservation_assets SET claim_kind = 'TEAM' WHERE reservation_id = ?", id(drums));
            assertSqlState(connection, "23503", "UPDATE quota_entries SET quota_date = quota_date + 1 WHERE reservation_id = ?", id(drums));
            assertSqlState(connection, "23503", "UPDATE quota_entries SET owner_user_id = ? WHERE reservation_id = ?", second.member().id(), id(drums));
            assertSqlState(connection, "23503", "UPDATE quota_entries SET owner_user_id = NULL, team_id = ? WHERE reservation_id = ?", unrelatedTeam, id(drums));
        }
        assertEquals(2, count("reservations"));
        assertEquals(2, activeClaims());
        assertEquals(2, count("reservation_operations"));
        assertEquals(Set.of("DRUMS"), strings(success(first.client().get(reservationPath(drums)), 200).get("instrumentCodes"), null));
    }

    @Test
    void upgradesPopulatedV3SchemaWithoutChangingDirectoryInvitationOrJdbcSessionDataAndSeedsOnlyOnce() throws Exception {
        // The schema is disposable, isolated, and populated exclusively with synthetic data.
        String schema = "reservation_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        Flyway baseline = fixtureFlyway(schema, "3");
        baseline.migrate();
        String hash = passwords.encode(password);
        Map<String, String> snapshots = new HashMap<>();
        try (Connection connection = fixtureConnection(schema)) {
            long admin;
            long member;
            try (var insert = connection.prepareStatement("""
                    INSERT INTO users(login_id, password_hash, display_name, global_role, status, created_at)
                    VALUES (?, ?, '합성 V4 보존 계정', ?, 'ACTIVE', ?) RETURNING id
                    """)) {
                insert.setString(1, "upgrade-admin");
                insert.setString(2, hash);
                insert.setString(3, "GLOBAL_ADMIN");
                insert.setTimestamp(4, Timestamp.from(clock.instant()));
                try (var rows = insert.executeQuery()) { assertTrue(rows.next()); admin = rows.getLong(1); }
                insert.setString(1, "upgrade-member");
                insert.setString(3, "MEMBER");
                try (var rows = insert.executeQuery()) { assertTrue(rows.next()); member = rows.getLong(1); }
            }
            long linked = insertId(connection, "INSERT INTO roster_entries(name, user_id) VALUES ('합성 가입 명단', " + member + ") RETURNING id");
            long pending = insertId(connection, "INSERT INTO roster_entries(name) VALUES ('합성 미가입 명단') RETURNING id");
            long team = insertId(connection, "INSERT INTO teams(name, kind) VALUES ('합성 보존 조', 'REGULAR') RETURNING id");
            try (var statement = connection.createStatement()) {
                assertEquals(1, statement.executeUpdate("INSERT INTO team_memberships(team_id, roster_entry_id, role) VALUES (" + team + ", " + linked + ", 'LEADER')"));
                assertEquals(1, statement.executeUpdate("INSERT INTO team_memberships(team_id, roster_entry_id) VALUES (" + team + ", " + pending + ")"));
                assertEquals(1, statement.executeUpdate("INSERT INTO team_songs(team_id, title, artist, memo, sort_order, created_by, updated_by) VALUES ("
                        + team + ", '합성 보존 곡', '합성 가수', '합성 메모', 3, " + admin + ", " + member + ")"));
                assertEquals(1, statement.executeUpdate("INSERT INTO member_role_audit(target_user_id, actor_user_id, old_role, new_role) VALUES ("
                        + member + ", " + admin + ", 'GLOBAL_ADMIN', 'MEMBER')"));
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO invitation_codes(code_digest, recipient_name, issued_by, created_at, expires_at, roster_entry_id)
                    VALUES (?, '합성 미가입 초대', ?, ?, ?, ?)
                    """)) {
                insert.setString(1, InvitationTokens.digest(InvitationTokens.create()));
                insert.setLong(2, admin);
                insert.setTimestamp(3, Timestamp.from(clock.instant()));
                insert.setTimestamp(4, Timestamp.from(clock.instant().plusSeconds(86400)));
                insert.setLong(5, pending);
                assertEquals(1, insert.executeUpdate());
            }
            String sessionPrimary = UUID.randomUUID().toString();
            try (var insert = connection.prepareStatement("""
                    INSERT INTO spring_session(primary_id, session_id, creation_time, last_access_time, max_inactive_interval, expiry_time, principal_name)
                    VALUES (?, ?, ?, ?, 7776000, ?, 'upgrade-member')
                    """)) {
                insert.setString(1, sessionPrimary);
                insert.setString(2, UUID.randomUUID().toString());
                insert.setLong(3, clock.instant().toEpochMilli());
                insert.setLong(4, clock.instant().toEpochMilli());
                insert.setLong(5, clock.instant().plus(Duration.ofDays(90)).toEpochMilli());
                assertEquals(1, insert.executeUpdate());
            }
            try (var insert = connection.prepareStatement("INSERT INTO spring_session_attributes VALUES (?, 'synthetic.v4-upgrade', ?)")) {
                insert.setString(1, sessionPrimary);
                insert.setBytes(2, "synthetic-session-preservation".getBytes(StandardCharsets.UTF_8));
                assertEquals(1, insert.executeUpdate());
            }
            for (String table : List.of("users", "roster_entries", "teams", "team_memberships", "team_songs", "invitation_codes",
                    "member_role_audit", "directory_mutation_guard", "spring_session", "spring_session_attributes")) {
                snapshots.put(table, snapshot(connection, table));
            }
        }
        Flyway upgrade = fixtureFlyway(schema, "4");
        assertEquals(1, upgrade.migrate().migrationsExecuted);
        assertEquals(0, fixtureFlyway(schema, "4").migrate().migrationsExecuted);
        try (Connection connection = fixtureConnection(schema)) {
            for (var snapshot : snapshots.entrySet()) {
                assertTrue(snapshot.getValue().equals(snapshot(connection, snapshot.getKey())),
                        "V4 must preserve synthetic contents of " + snapshot.getKey());
            }
            assertEquals(10, scalar(connection, "SELECT count(*) FROM time_blocks"));
            assertEquals(6, scalar(connection, "SELECT count(*) FROM assets WHERE status = 'NORMAL' AND version = 0"));
            for (String table : List.of("reservations", "reservation_assets", "booking_days", "quota_entries", "reservation_operations", "idempotency_requests")) {
                assertEquals(0, scalar(connection, "SELECT count(*) FROM " + table));
            }
            try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                    "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank")) {
                for (String version : List.of("1", "2", "3", "4")) { assertTrue(rows.next()); assertEquals(version, rows.getString(1)); }
                assertFalse(rows.next());
            }
        }
    }

    private Flyway fixtureFlyway(String schema, String target) {
        return Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).locations("classpath:db/migration").target(target).load();
    }

    private String snapshot(Connection connection, String table) throws Exception {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                "SELECT COALESCE(jsonb_agg(to_jsonb(r) ORDER BY to_jsonb(r)::text), '[]'::jsonb)::text FROM " + table + " r")) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private long scalar(Connection connection, String sql) throws Exception {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private long insertId(Connection connection, String sql) throws Exception { return scalar(connection, sql); }

    private void assertSqlState(Connection connection, String state, String sql, long... parameters) throws Exception {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) { statement.setLong(i + 1, parameters[i]); }
            SQLException exception = assertThrows(SQLException.class, statement::executeUpdate);
            assertEquals(state, exception.getSQLState());
        }
    }

    private Connection lock(String sql) throws Exception {
        Connection connection = fixtureConnection(null);
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) { assertTrue(rows.next()); }
        return connection;
    }

    private Connection fixtureConnection(String schema) throws Exception {
        Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        if (schema != null) { connection.setSchema(schema); }
        return connection;
    }

    private void awaitWaiter(String table) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE ?)", Boolean.class, "%" + table + "%")));
    }

    @FunctionalInterface private interface Request { HttpResponse<String> run() throws Exception; }

    private List<HttpResponse<String>> race(Request first, Request second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { start.await(); return first.run(); });
            var b = executor.submit(() -> { start.await(); return second.run(); });
            start.countDown();
            return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
        }
    }

    private List<HttpResponse<String>> burst(ExecutorService executor, List<Request> requests) throws InterruptedException {
        assertTrue(requests.size() >= 2 && requests.size() <= MAX_RACE_REQUESTS);
        var start = new CyclicBarrier(requests.size());
        List<Callable<HttpResponse<String>>> tasks = requests.stream()
                .<Callable<HttpResponse<String>>>map(request -> () -> {
                    start.await(5, TimeUnit.SECONDS);
                    return request.run();
                }).toList();
        var completed = executor.invokeAll(tasks, 30, TimeUnit.SECONDS);
        List<HttpResponse<String>> responses = new ArrayList<>();
        int transportErrors = 0;
        for (var future : completed) {
            if (future.isCancelled()) {
                transportErrors++;
            } else {
                try {
                    responses.add(future.get());
                } catch (ExecutionException failure) {
                    transportErrors++;
                }
            }
        }
        assertEquals(0, transportErrors, "failed or timed out HTTP requests in batch of " + requests.size());
        return responses;
    }

    private void prepareRaceDates() throws Exception {
        var response = administrator.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + TODAY.plusDays(RACE_ROUNDS - 1));
        assertEquals(RACE_ROUNDS, success(response, 200).get("days").size());
    }

    private List<Long> confirmedIds(LocalDate date) {
        return jdbc.queryForList("SELECT id FROM reservations WHERE reservation_date = ? AND status = 'CONFIRMED' ORDER BY id",
                Long.class, date);
    }

    private void assertRaceState(String scenario, int concurrency, int successes, int conflicts, int confirmedExpected,
            int canceledExpected, int claimsExpected, int releasedExpected, int ledgerExpected, int minutesExpected,
            int operationsExpected) {
        long confirmed = jdbc.queryForObject("SELECT count(*) FROM reservations WHERE status = 'CONFIRMED'", Long.class);
        long canceled = jdbc.queryForObject("SELECT count(*) FROM reservations WHERE status = 'CANCELED'", Long.class);
        long claims = activeClaims();
        long released = count("reservation_assets") - claims;
        long ledgerEntries = count("quota_entries");
        long minutes = jdbc.queryForObject("SELECT coalesce(sum(amount_minutes), 0) FROM quota_entries", Long.class);
        long operations = count("reservation_operations");
        long idempotencyRecords = count("idempotency_requests");
        long duplicateClaims = jdbc.queryForObject("""
                SELECT count(*) FROM (
                    SELECT reservation_date, time_block_code, asset_id FROM reservation_assets
                    WHERE released_at IS NULL GROUP BY reservation_date, time_block_code, asset_id HAVING count(*) > 1
                ) violations
                """, Long.class);
        long invalidCoverage = jdbc.queryForObject("""
                SELECT count(*) FROM reservations r WHERE (
                    SELECT count(*) FROM reservation_assets a WHERE a.reservation_id = r.id AND a.released_at IS NULL
                ) <> CASE WHEN r.status <> 'CONFIRMED' THEN 0 WHEN r.owner_type = 'TEAM' THEN 6 ELSE 1 END
                """, Long.class);
        long quotaViolations = jdbc.queryForObject("""
                SELECT count(*) FROM (
                    SELECT quota_date, owner_user_id, team_id FROM quota_entries
                    GROUP BY quota_date, owner_user_id, team_id HAVING sum(amount_minutes) NOT BETWEEN 0 AND 120
                ) violations
                """, Long.class);
        long quotaMismatches = jdbc.queryForObject("""
                SELECT count(*) FROM reservations r WHERE (
                    SELECT coalesce(sum(amount_minutes), 0) FROM quota_entries q WHERE q.reservation_id = r.id
                ) <> CASE WHEN r.status = 'CONFIRMED' THEN 60 ELSE 0 END
                """, Long.class);
        assertEquals(RACE_ROUNDS * concurrency, successes + conflicts);
        assertEquals(confirmedExpected, confirmed);
        assertEquals(canceledExpected, canceled);
        assertEquals(confirmed + canceled, count("reservations"));
        assertEquals(claimsExpected, claims);
        assertEquals(releasedExpected, released);
        assertEquals(ledgerExpected, ledgerEntries);
        assertEquals(minutesExpected, minutes);
        assertEquals(operationsExpected, operations);
        assertEquals(operations, idempotencyRecords);
        assertEquals(0, duplicateClaims);
        assertEquals(0, invalidCoverage);
        assertEquals(0, quotaViolations);
        assertEquals(0, quotaMismatches);
        System.out.printf(Locale.ROOT, "RESERVATION_RACE_EVIDENCE case=%s concurrency=%d repetitions=%d requests=%d success=%d conflict=%d unexpected=0 confirmed=%d canceled=%d activeClaims=%d releasedClaims=%d ledgerEntries=%d quotaMinutes=%d operations=%d idempotencyRecords=%d duplicateClaims=%d invalidCoverage=%d quotaViolations=%d quotaMismatches=%d%n",
                scenario, concurrency, RACE_ROUNDS, successes + conflicts, successes, conflicts, confirmed, canceled, claims,
                released, ledgerEntries, minutes, operations, idempotencyRecords, duplicateClaims, invalidCoverage,
                quotaViolations, quotaMismatches);
    }

    private void reportQuotaRace(String scenario, int minutes) {
        System.out.printf(Locale.ROOT, "RESERVATION_RACE_EVIDENCE case=%s concurrency=2 repetitions=1 requests=2 success=1 conflict=1 unexpected=0 conflictCode=DAILY_LIMIT_EXCEEDED reservations=%d activeClaims=%d ledgerEntries=%d quotaMinutes=%d%n",
                scenario, count("reservations"), activeClaims(), count("quota_entries"), minutes);
    }

    private List<Integer> statuses(List<HttpResponse<String>> responses) {
        return responses.stream().map(HttpResponse::statusCode).sorted().toList();
    }

    private Person person(String role) throws Exception {
        Member member = members.insert("fixture-" + UUID.randomUUID().toString().substring(0, 16),
                passwords.encode(password), "합성 예약 회원", role, clock.instant()).orElseThrow();
        long roster = jdbc.queryForObject("INSERT INTO roster_entries(name, user_id) VALUES ('합성 예약 명단', ?) RETURNING id",
                Long.class, member.id());
        Client client = authenticated(member);
        return new Person(member, roster, client);
    }

    private Client authenticated(Member member) throws Exception {
        Client client = new Client();
        assertEquals(200, client.mutate("POST", "/api/v1/auth/login", Map.of("loginId", member.loginId(), "password", password)).statusCode());
        return client;
    }

    @Autowired kr.jeongeum.scheduler.recurring.service.RecurringMaterializer materializer;

    @Test
    void readyOneAndThirtyOneDayWindowsRetainSharedGuardAndSingleRangeBatchesAfterWrites() throws Exception {
        LocalDate last = TODAY.plusDays(30);
        opening.prepareRange(TODAY, last);
        long regular = team("REGULAR");
        long additional = team("ADDITIONAL");
        join(regular, administrator, true);
        join(additional, administrator, true);
        success(create(administrator.client(), teamBody(TODAY, "B07", regular)), 201);
        success(create(administrator.client(), teamBody(TODAY, "B08", regular)), 201);
        success(create(administrator.client(), teamBody(last, "B01", additional)), 201);
        success(create(administrator.client(), personal(TODAY, "B01", "DRUMS")), 201);
        var calls = new HashMap<String, Integer>();
        var transactionIds = new java.util.HashSet<String>();
        java.util.function.Consumer<String> batch = name -> {
            calls.merge(name, 1, Integer::sum);
            if (name.equals("precheck")) { return; }
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            transactionIds.add(jdbc.queryForObject("""
                    SELECT pg_current_xact_id()::text WHERE current_setting('transaction_isolation')='read committed'
                        AND current_setting('transaction_read_only')='off'
                    """, String.class));
        };
        var guard = new DirectoryMutationGuard(jdbc) {
            @Override public void lockForScheduleRead() { super.lockForScheduleRead(); batch.accept("share"); }
            @Override public void lock() { throw new AssertionError("Unexpected exclusive lock on ready days"); }
        };
        var repository = new ReservationRepository(jdbc) {
            @Override public Map<LocalDate, String> dayStatuses(LocalDate from, LocalDate to) {
                batch.accept(calls.containsKey("share") ? "statuses" : "precheck");
                return super.dayStatuses(from, to);
            }
            @Override public Map<QuotaKey,Integer> quotasBetween(LocalDate from, LocalDate to) {
                batch.accept("quotas"); return super.quotasBetween(from, to);
            }
            @Override public Map<Long,List<String>> instrumentsBetween(LocalDate from, LocalDate to) {
                batch.accept("instruments"); return super.instrumentsBetween(from, to);
            }
            @Override public List<kr.jeongeum.scheduler.reservation.domain.Reservation> between(LocalDate from, LocalDate to) {
                batch.accept("bookings"); return super.between(from, to);
            }
        };
        var queriedTeams = new java.util.HashSet<Long>();
        var teamRepository = new TeamRepository(jdbc) {
            @Override public Map<Long, ScheduleMetadata> scheduleMetadata(Set<Long> ids) {
                batch.accept("teams");
                queriedTeams.addAll(ids);
                return super.scheduleMetadata(ids);
            }
        };
        var views = new ReservationViews(new MemberAccess(members), members, teamRepository, repository);
        var service = new ScheduleService(repository, views, guard, clock,
                new RecurringOpeningService(materializer, repository, clock), transactions);
        for (int days : List.of(1, 31)) {
            calls.clear(); transactionIds.clear(); queriedTeams.clear();
            String end = TODAY.plusDays(days - 1).toString();
            var response = service.schedule(administrator.member().id(), TODAY.toString(), end);
            assertEquals(Map.of("precheck", 1, "share", 1, "statuses", 1, "bookings", 1, "instruments", 1,
                    "quotas", 1, "teams", 1), calls);
            assertEquals(1, transactionIds.size());
            assertEquals(days == 1 ? Set.of(regular) : Set.of(regular, additional), queriedTeams);
            assertEquals(days, response.days().size());
            assertEquals(22 * days, response.days().stream().mapToInt(d -> d.blocks().size()).sum());
            assertEquals(60, response.days().getFirst().personalQuota().usedMinutes());
            assertTrue(response.days().stream().allMatch(day -> "OPEN".equals(day.openingStatus())));
            JsonNode actual = success(administrator.client().get("/api/v1/schedule?from=" + TODAY + "&to=" + end), 200);
            assertEquals(json.readTree(json.writeValueAsString(response)).get("days"), actual.get("days"));
        }
    }

    private long team(String kind) {
        return jdbc.queryForObject("INSERT INTO teams(name, kind) VALUES ('합성 예약 조', ?) RETURNING id", Long.class, kind);
    }

    private void join(long team, Person person, boolean leader) {
        assertEquals(1, jdbc.update("INSERT INTO team_memberships(team_id, roster_entry_id, role) VALUES (?, ?, ?)",
                team, person.rosterId(), leader ? "LEADER" : "MEMBER"));
    }

    private Map<String, Object> personal(LocalDate date, String block, String instrument) {
        return Map.of("subjectType", "PERSONAL", "date", date.toString(), "blockCode", block, "instrumentCodes", List.of(instrument));
    }

    private Map<String, Object> teamBody(LocalDate date, String block, long team) {
        return Map.of("subjectType", "TEAM", "date", date.toString(), "blockCode", block, "teamId", Long.toString(team));
    }

    private HttpResponse<String> create(Client client, Object body) throws Exception {
        return client.reservation("POST", "/api/v1/reservations", body, key());
    }

    private HttpResponse<String> cancel(Client client, JsonNode booking) throws Exception {
        return client.reservation("POST", reservationPath(booking) + "/cancel", Map.of("expectedVersion", booking.get("version").asLong()), key());
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private long activeClaims() {
        return jdbc.queryForObject("SELECT count(*) FROM reservation_assets WHERE released_at IS NULL", Long.class);
    }

    private int quota(Person person, Long team) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_minutes), 0)::integer FROM quota_entries WHERE quota_date = ? AND "
                + (person != null ? "owner_user_id" : "team_id") + " = ?", Integer.class, TODAY, person != null ? person.member().id() : team);
    }

    private JsonNode block(JsonNode day, String code) {
        return day.get("blocks").valueStream().filter(b -> code.equals(b.get("blockCode").asString())).findFirst().orElseThrow();
    }

    private Set<String> strings(JsonNode array, String field) {
        return array.valueStream().map(n -> field == null ? n.asString() : n.get(field).asString()).collect(java.util.stream.Collectors.toSet());
    }

    private JsonNode success(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), () -> safeFailure(response));
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertSafe(response);
        return data(response);
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertEquals(status, response.statusCode(), () -> safeFailure(response));
        assertEquals(code, json.readTree(response.body()).at("/error/code").asString());
        assertSafe(response);
    }

    private String safeFailure(HttpResponse<String> response) {
        JsonNode error = json.readTree(response.body()).get("error");
        return error == null ? "Unexpected status without API error" : error.get("code").asString();
    }

    private void assertSafe(HttpResponse<String> response) {
        assertFalse(response.body().contains(password));
        for (String field : List.of("passwordHash", "password_hash", "codeDigest", "code_digest", "key_digest", "request_fingerprint")) {
            assertFalse(response.body().contains(field));
        }
    }

    private JsonNode data(HttpResponse<String> response) { return json.readTree(response.body()).get("data"); }
    private long id(JsonNode node) { return Long.parseLong(node.get("id").asString()); }
    private String reservationPath(JsonNode booking) { return "/api/v1/reservations/" + booking.get("id").asString(); }
    private String key() { return UUID.randomUUID().toString(); }

    private record Person(Member member, long rosterId, Client client) {}

    private final class Client {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient transport = HttpClient.newBuilder().cookieHandler(cookies)
                .connectTimeout(Duration.ofSeconds(10)).build();

        HttpResponse<String> get(String path) throws Exception { return send("GET", path, null, null, null); }

        JsonNode csrf() throws Exception {
            return success(get("/api/v1/auth/csrf"), 200);
        }

        HttpResponse<String> mutate(String method, String path, Object body) throws Exception {
            return send(method, path, body, csrf(), null);
        }

        HttpResponse<String> reservation(String method, String path, Object body, String idempotencyKey) throws Exception {
            return send(method, path, body, csrf(), idempotencyKey);
        }

        HttpResponse<String> send(String method, String path, Object body, JsonNode csrf, String idempotencyKey) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(25));
            if (csrf != null) { builder.header(csrf.get("headerName").asString(), csrf.get("token").asString()); }
            if (idempotencyKey != null) { builder.header("Idempotency-Key", idempotencyKey); }
            if (body != null) { builder.header("Content-Type", "application/json"); }
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            return transport.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestTime {
        @Bean @Primary TestClock reservationTestClock() { return new TestClock(); }
    }

    static final class TestClock extends Clock {
        private final AtomicReference<Instant> now;
        private final ZoneId zone;
        TestClock() { this(new AtomicReference<>(Instant.parse("2026-10-30T02:00:00Z")), ZoneId.of("UTC")); }
        private TestClock(AtomicReference<Instant> now, ZoneId zone) { this.now = now; this.zone = zone; }
        void set(String offsetDateTime) { now.set(Instant.parse(offsetDateTime)); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new TestClock(now, zone); }
        @Override public Instant instant() { return now.get(); }
    }
}
