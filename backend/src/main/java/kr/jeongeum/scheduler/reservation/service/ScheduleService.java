package kr.jeongeum.scheduler.reservation.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import kr.jeongeum.scheduler.common.api.ApiException;
import kr.jeongeum.scheduler.common.concurrency.DirectoryMutationGuard;
import kr.jeongeum.scheduler.recurring.service.RecurringOpeningService;
import kr.jeongeum.scheduler.reservation.api.InstrumentResponse;
import kr.jeongeum.scheduler.reservation.api.ScheduleResponse;
import kr.jeongeum.scheduler.reservation.domain.BookingWindow;
import kr.jeongeum.scheduler.reservation.domain.Instrument;
import kr.jeongeum.scheduler.reservation.domain.Reservation;
import kr.jeongeum.scheduler.reservation.domain.TimeBlock;
import kr.jeongeum.scheduler.reservation.repository.ReservationRepository;
import kr.jeongeum.scheduler.team.repository.TeamRepository.ScheduleMetadata;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ScheduleService {
    private final ReservationRepository reservations;
    private final ReservationViews views;
    private final DirectoryMutationGuard guard;
    private final Clock clock;
    private final RecurringOpeningService opening;
    private final TransactionTemplate scheduleTransaction;
    public ScheduleService(ReservationRepository reservations, ReservationViews views, DirectoryMutationGuard guard, Clock clock,
            RecurringOpeningService opening, PlatformTransactionManager transactionManager) {
        this.reservations = reservations; this.views = views; this.guard = guard; this.clock = clock;
        this.opening = opening;
        this.scheduleTransaction = new TransactionTemplate(transactionManager);
        this.scheduleTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.scheduleTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.scheduleTransaction.setTimeout(10);
    }
    public ScheduleResponse schedule(long actorId, String fromInput, String toInput) {
        views.context(actorId);
        DateRange requested = range(fromInput, toInput, now());
        opening.prepareRange(requested.from(), requested.to());
        ScheduleResponse ready = scheduleTransaction.execute(tx -> {
            guard.lockForScheduleRead();
            // READ COMMITTED gives the queries after this lock a fresh view of any preceding writer.
            ReservationViews.Context context = views.context(actorId);
            DateRange range = range(fromInput, toInput, now());
            Map<LocalDate, String> states = reservations.dayStatuses(range.from(), range.to());
            for (LocalDate date = range.from(); !date.isAfter(range.to()); date = date.plusDays(1)) {
                if (!"OPEN".equals(states.get(date))) { return null; }
            }
            return response(context, range, states);
        });
        if (ready != null) { return ready; }
        // End the shared transaction before acquiring an exclusive lock; never upgrade in place.
        return scheduleTransaction.execute(tx -> scheduleTransactional(actorId, fromInput, toInput));
    }
    private ScheduleResponse scheduleTransactional(long actorId, String fromInput, String toInput) {
        guard.lock();
        ReservationViews.Context context = views.context(actorId);
        Instant initialNow = now();
        DateRange range = range(fromInput, toInput, initialNow);
        List<Instrument> instruments = reservations.lockInstruments();
        context = new ReservationViews.Context(context.actor(), context.memberships(), context.roles(), instruments);
        Map<LocalDate,String> statuses = new HashMap<>();
        for (LocalDate date = range.from(); !date.isAfter(range.to()); date = date.plusDays(1)) {
            statuses.put(date, reservations.ensureAndLockDay(date, initialNow));
        }
        return response(context, range, statuses);
    }
    private record DateRange(LocalDate from, LocalDate to) {}
    private static DateRange range(String fromInput, String toInput, Instant at) {
        LocalDate today = LocalDate.ofInstant(at, TimeBlock.SEOUL);
        LocalDate from = fromInput == null ? today : ReservationInputs.date(fromInput);
        LocalDate to = toInput == null ? BookingWindow.through(today) : ReservationInputs.date(toInput);
        requireRange(from, to, today);
        return new DateRange(from, to);
    }
    private ScheduleResponse response(ReservationViews.Context context, DateRange range, Map<LocalDate,String> statuses) {
        LocalDate from = range.from();
        LocalDate to = range.to();
        Instant now = now();
        LocalDate today = LocalDate.ofInstant(now, TimeBlock.SEOUL);
        requireRange(from, to, today);
        Map<Long,List<String>> codes = reservations.instrumentsBetween(from, to);
        Map<ReservationRepository.QuotaKey,Integer> quotas = reservations.quotasBetween(from, to);
        List<Reservation> confirmed = reservations.between(from, to).stream()
                .filter(reservation -> "CONFIRMED".equals(reservation.status())).toList();
        Map<Long, ScheduleMetadata> teams = views.scheduleTeams(confirmed);
        Map<LocalDate,List<Reservation>> byDay = confirmed.stream()
                .collect(Collectors.groupingBy(Reservation::date));
        List<ScheduleResponse.Day> days = new ArrayList<>();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            days.add(day(context, date, statuses.get(date), byDay.getOrDefault(date, List.of()), codes, quotas, teams, now));
        }
        return new ScheduleResponse(today, BookingWindow.through(today), now, TimeBlock.SEOUL.getId(),
                context.instruments().stream().map(InstrumentResponse::from).toList(), days);
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<InstrumentResponse> instruments(long actorId) {
        return views.context(actorId).instruments().stream().map(InstrumentResponse::from).toList();
    }
    private ScheduleResponse.Day day(ReservationViews.Context context, LocalDate date, String status,
            List<Reservation> confirmed, Map<Long,List<String>> codes,
            Map<ReservationRepository.QuotaKey,Integer> quotas, Map<Long, ScheduleMetadata> teams, Instant now) {
        int personalUsed = quotas.getOrDefault(new ReservationRepository.QuotaKey(date, context.actor().id(), null), 0);
        List<ScheduleResponse.TeamQuota> teamQuotas = context.memberships().stream().map(membership -> {
            int used = quotas.getOrDefault(new ReservationRepository.QuotaKey(date, null, Long.parseLong(membership.teamId())), 0);
            return new ScheduleResponse.TeamQuota(membership.teamId(), membership.teamName(), used, Math.max(0, 120 - used));
        }).toList();
        List<ScheduleResponse.Block> blocks = new ArrayList<>();
        for (TimeBlock block : TimeBlock.chronological()) {
            List<Reservation> occupancies = confirmed.stream().filter(reservation -> block.name().equals(reservation.blockCode())).toList();
            Set<String> occupiedCodes = occupancies.stream().flatMap(reservation -> codes.getOrDefault(reservation.id(), List.of()).stream())
                    .collect(Collectors.toSet());
            List<String> available = context.instruments().stream().filter(instrument -> !instrument.faulty() && !occupiedCodes.contains(instrument.code()))
                    .map(Instrument::code).toList();
            boolean personalOverlap = occupancies.stream().anyMatch(reservation -> reservation.ownerUserId() != null
                    && reservation.ownerUserId() == context.actor().id());
            boolean reservable = "OPEN".equals(status) && now.isBefore(block.endsAt(date));
            int consumption = block.durationMinutes() == 60 ? 60 : 0;
            boolean personal = reservable && personalUsed + consumption <= 120 && !personalOverlap && !available.isEmpty();
            boolean team = reservable && occupancies.isEmpty()
                    && teamQuotas.stream().anyMatch(quota -> quota.usedMinutes() + consumption <= 120);
            blocks.add(new ScheduleResponse.Block(block.name(), block.startsAt(date), block.endsAt(date), block.durationMinutes(),
                    block.phase(date, now), block.remainingMinutes(date, now), personal, team, available, context.faults(), context.faults(),
                    occupancies.stream().map(reservation -> views.scheduleSummary(context, reservation,
                            codes.getOrDefault(reservation.id(), List.of()), now,
                            reservation.teamId() == null ? null : teams.get(reservation.teamId()))).toList()));
        }
        return new ScheduleResponse.Day(date, status, new ScheduleResponse.Quota(personalUsed, Math.max(0, 120 - personalUsed)), teamQuotas, blocks);
    }
    private static void requireRange(LocalDate from, LocalDate to, LocalDate today) {
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= BookingWindow.DATE_COUNT || from.isBefore(today) || to.isAfter(BookingWindow.through(today))) {
            throw ApiException.invalidInput();
        }
    }
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
}
