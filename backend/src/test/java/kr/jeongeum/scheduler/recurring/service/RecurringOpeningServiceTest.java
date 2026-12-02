package kr.jeongeum.scheduler.recurring.service;

import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import kr.jeongeum.scheduler.reservation.repository.ReservationRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class RecurringOpeningServiceTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-31T15:00:00Z"), ZoneOffset.UTC);
    private final LocalDate today = LocalDate.of(2027, 1, 1);
    private final ReservationRepository reservations = mock(ReservationRepository.class);
    private final RecurringMaterializer materializer = mock(RecurringMaterializer.class);
    private final RecurringOpeningService opening = new RecurringOpeningService(materializer, reservations, clock);

    @Test
    void workerChecksTheSeoulWindowOnceAndOnlyOpensUnpreparedOrMissingDates() {
        var last = today.plusDays(30);
        var statuses = new HashMap<LocalDate, String>();
        today.datesUntil(last).forEach(date -> statuses.put(date, "OPEN"));
        statuses.put(today, "PREPARING");
        when(reservations.dayStatuses(today, last)).thenReturn(statuses);

        opening.openBookableWindow();

        verify(reservations).dayStatuses(today, last);
        verify(materializer).openDate(today);
        verify(materializer).openDate(last);
        verifyNoMoreInteractions(reservations, materializer);
    }

    @Test
    void noDateInTheBookableWindowNeedsNoPrecheck() {
        opening.prepareRange(today.minusDays(2), today.minusDays(1));
        opening.prepareRange(today.plusDays(31), today.plusDays(32));
        verifyNoInteractions(reservations, materializer);
    }

    @Test
    void failedRangeReadFallsBackToIndependentAttemptsIncludingDatesAfterAFailure() {
        var last = today.plusDays(1);
        var unavailable = new DataAccessResourceFailureException("synthetic");
        when(reservations.dayStatuses(today, last)).thenThrow(unavailable);
        doThrow(unavailable).when(materializer).openDate(today);
        opening.prepareRange(today.minusDays(1), last);
        verify(materializer).openDate(today);
        verify(materializer).openDate(last);
    }
}
