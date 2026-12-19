package com.lakeserl.mini_banking.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.PeriodClosedException;

class AccountingCalendarServiceUnitTest {

	private AccountingPeriodRepository periodRepository;
	private AccountingCalendarService service;

	@BeforeEach
	void setUp() {
		periodRepository = mock(AccountingPeriodRepository.class);
		AccountingCalendarService.CalendarConfig vnCore = new AccountingCalendarService.CalendarConfig(
				"VN_CORE",
				ZoneId.of("Asia/Ho_Chi_Minh"),
				LocalTime.of(16, 30),
				Set.of(6, 7));
		Map<LocalDate, AccountingCalendarService.CalendarOverride> overrides = Map.of(
				LocalDate.of(2026, 4, 30), new AccountingCalendarService.CalendarOverride(false, null),
				LocalDate.of(2026, 5, 1), new AccountingCalendarService.CalendarOverride(false, null),
				LocalDate.of(2026, 5, 12), new AccountingCalendarService.CalendarOverride(true, LocalTime.of(12, 0)));

		service = new AccountingCalendarService(
				code -> Optional.of(vnCore).filter(c -> c.calendarCode().equals(code)),
				(code, date) -> Optional.ofNullable(overrides.get(date)),
				periodRepository);

		when(periodRepository.findByCode("2026-04")).thenReturn(Optional.of(openPeriod("2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30))));
		when(periodRepository.findByCode("2026-05")).thenReturn(Optional.of(openPeriod("2026-05", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31))));
	}

	@Test
	void depositAppliesCutoffHolidayAndWeekendShifts() {
		// Pre-cutoff Monday 2026-05-11 16:29:59 ICT -> same day
		var preCutoff = service.resolveDates(Instant.parse("2026-05-11T09:29:59Z"), EntryCategory.DEPOSIT, true);
		assertThat(preCutoff.bookingDate()).isEqualTo(LocalDate.of(2026, 5, 11));
		assertThat(preCutoff.valueDate()).isEqualTo(LocalDate.of(2026, 5, 11));

		// At/after cutoff Friday 2026-05-08 16:30:00 ICT -> Monday 2026-05-11
		var postCutoffFri = service.resolveDates(Instant.parse("2026-05-08T09:30:00Z"), EntryCategory.WITHDRAWAL, true);
		assertThat(postCutoffFri.bookingDate()).isEqualTo(LocalDate.of(2026, 5, 8));
		assertThat(postCutoffFri.valueDate()).isEqualTo(LocalDate.of(2026, 5, 11));

		// Holiday chain: 2026-04-30 (Thu holiday) + 05-01 (Fri holiday) + 05-02/03 (weekend) -> 2026-05-04
		var holidayChain = service.resolveDates(Instant.parse("2026-04-30T03:00:00Z"), EntryCategory.COMPENSATION, true);
		assertThat(holidayChain.bookingDate()).isEqualTo(LocalDate.of(2026, 4, 30));
		assertThat(holidayChain.valueDate()).isEqualTo(LocalDate.of(2026, 5, 4));
		assertThat(holidayChain.periodCode()).isEqualTo("2026-04");

		// Special cutoff override 12:00 ICT on 2026-05-12 -> 12:05 ICT shifts to 2026-05-13
		var specialCutoff = service.resolveDates(Instant.parse("2026-05-12T05:05:00Z"), EntryCategory.DEPOSIT, true);
		assertThat(specialCutoff.valueDate()).isEqualTo(LocalDate.of(2026, 5, 13));
	}

	@Test
	void transferReversalAndAdjustmentAreAlwaysTZero() {
		// Friday 17:00 ICT -> value_date stays Friday (T+0)
		Instant fridayLate = Instant.parse("2026-05-08T10:00:00Z");
		assertThat(service.resolveDates(fridayLate, EntryCategory.TRANSFER, true).valueDate())
				.isEqualTo(LocalDate.of(2026, 5, 8));
		assertThat(service.resolveDates(fridayLate, EntryCategory.REVERSAL, false).valueDate())
				.isEqualTo(LocalDate.of(2026, 5, 8));
		assertThat(service.resolveDates(fridayLate, EntryCategory.ADJUSTMENT, false).valueDate())
				.isEqualTo(LocalDate.of(2026, 5, 8));
	}

	@Test
	void closedPeriodRollsBookingDateForwardInProjectionModeButRejectsInDirectMode() {
		AccountingPeriod closedApril = new AccountingPeriod(
				"2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30),
				AccountingPeriod.Status.CLOSED, Instant.now(), "ADMIN", "month close");
		AccountingPeriod openMay = openPeriod("2026-05", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31));

		when(periodRepository.findByCode("2026-04")).thenReturn(Optional.of(closedApril));
		when(periodRepository.findEarliestOpenOnOrAfter(LocalDate.of(2026, 4, 15))).thenReturn(Optional.of(openMay));

		Instant aprilEvent = Instant.parse("2026-04-15T03:00:00Z");
		var projected = service.resolveDates(aprilEvent, EntryCategory.DEPOSIT, true);
		assertThat(projected.bookingDate()).isEqualTo(LocalDate.of(2026, 5, 1));
		assertThat(projected.periodCode()).isEqualTo("2026-05");
		assertThat(projected.valueDate()).isEqualTo(LocalDate.of(2026, 4, 15));

		assertThatThrownBy(() -> service.resolveDates(aprilEvent, EntryCategory.ADJUSTMENT, false))
				.isInstanceOf(PeriodClosedException.class);
	}

	@Test
	void softClosedAllowsAdjustmentWithTargetBookingDateButRollsOperationalProjectionForward() {
		AccountingPeriod softClosedApril = new AccountingPeriod(
				"2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30),
				AccountingPeriod.Status.SOFT_CLOSED, Instant.now(), "ADMIN", "soft close");
		AccountingPeriod openMay = openPeriod("2026-05", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31));

		when(periodRepository.findByCode("2026-04")).thenReturn(Optional.of(softClosedApril));
		when(periodRepository.findEarliestOpenOnOrAfter(LocalDate.of(2026, 4, 28))).thenReturn(Optional.of(openMay));

		// Operational deposit in projectionMode rolls forward to OPEN 2026-05
		var projected = service.resolveDates(Instant.parse("2026-04-28T03:00:00Z"), EntryCategory.DEPOSIT, true);
		assertThat(projected.periodCode()).isEqualTo("2026-05");
		assertThat(projected.bookingDate()).isEqualTo(LocalDate.of(2026, 5, 1));
		assertThat(projected.valueDate()).isEqualTo(LocalDate.of(2026, 4, 28));

		// Direct admin ADJUSTMENT targeting 2026-04-30 is permitted in SOFT_CLOSED
		var directAdj = service.resolveDates(
				Instant.parse("2026-05-02T03:00:00Z"),
				EntryCategory.ADJUSTMENT,
				AccountingCalendarService.DEFAULT_CALENDAR_CODE,
				false,
				LocalDate.of(2026, 4, 30));
		assertThat(directAdj.periodCode()).isEqualTo("2026-04");
		assertThat(directAdj.bookingDate()).isEqualTo(LocalDate.of(2026, 4, 30));
		assertThat(directAdj.valueDate()).isEqualTo(LocalDate.of(2026, 4, 30));
	}

	private static AccountingPeriod openPeriod(String code, LocalDate start, LocalDate end) {
		return new AccountingPeriod(code, start, end, AccountingPeriod.Status.OPEN, null, null, null);
	}
}
