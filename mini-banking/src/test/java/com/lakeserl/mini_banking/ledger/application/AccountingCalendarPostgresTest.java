package com.lakeserl.mini_banking.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.PeriodClosedException;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.CurrencyNotEnabledException;

@PostgresDataTest
class AccountingCalendarPostgresTest {

	@Autowired
	CurrencyCatalogService currencyCatalog;

	@Autowired
	AccountingPeriodRepository periodRepository;

	@Autowired
	AccountingCalendarService calendarService;

	@Test
	void currencyCatalogMatchesEnumAndEnablesOnlyVndByDefault() {
		currencyCatalog.verifyEnumAlignment();
		assertThat(currencyCatalog.isEnabled(Currency.VND)).isTrue();
		assertThat(currencyCatalog.isEnabled(Currency.USD)).isFalse();
		assertThat(currencyCatalog.isEnabled(Currency.KWD)).isFalse();
		assertThat(currencyCatalog.listCurrencies()).hasSize(Currency.values().length);

		currencyCatalog.requireEnabled(Currency.VND);
		assertThatThrownBy(() -> currencyCatalog.requireEnabled(Currency.USD))
				.isInstanceOf(CurrencyNotEnabledException.class);
	}

	@Test
	void calendarResolvesSeededVnHolidaysAndRollsClosedHistoricalPeriodForward() {
		// 2026-04-30 holiday -> 2026-05-04
		var holiday = calendarService.resolveDates(Instant.parse("2026-04-30T03:00:00Z"), EntryCategory.DEPOSIT, true);
		assertThat(holiday.bookingDate()).isEqualTo(LocalDate.of(2026, 4, 30));
		assertThat(holiday.valueDate()).isEqualTo(LocalDate.of(2026, 5, 4));
		assertThat(holiday.periodCode()).isEqualTo("2026-04");

		// Close isolated historical period 2020-02 (unused by other tests)
		AccountingPeriod closed = periodRepository.transitionStatus(
				"2020-02", AccountingPeriod.Status.CLOSED, "TEST_ADMIN", "closed for calendar test");
		assertThat(closed.status()).isEqualTo(AccountingPeriod.Status.CLOSED);

		Instant feb2020 = Instant.parse("2020-02-10T03:00:00Z");
		var rolled = calendarService.resolveDates(feb2020, EntryCategory.DEPOSIT, true);
		assertThat(rolled.periodCode()).isEqualTo("2020-03");
		assertThat(rolled.bookingDate()).isEqualTo(LocalDate.of(2020, 3, 1));
		assertThat(rolled.valueDate()).isEqualTo(LocalDate.of(2020, 2, 10));

		assertThatThrownBy(() -> calendarService.resolveDates(feb2020, EntryCategory.ADJUSTMENT, false))
				.isInstanceOf(PeriodClosedException.class);
	}

	@Test
	void canOpenSequentialFuturePeriodBeyondInitialSeed() {
		AccountingPeriod opened = periodRepository.openPeriod("2099-01", "future period test");
		assertThat(opened.periodCode()).isEqualTo("2099-01");
		assertThat(opened.startDate()).isEqualTo(LocalDate.of(2099, 1, 1));
		assertThat(opened.endDate()).isEqualTo(LocalDate.of(2099, 1, 31));
		assertThat(opened.status()).isEqualTo(AccountingPeriod.Status.OPEN);

		assertThatThrownBy(() -> periodRepository.openPeriod("2099-01", "duplicate"))
				.isInstanceOf(PeriodClosedException.class);

		// Soft-closing twice is idempotent; closing once succeeds; closing or soft-closing a CLOSED period throws PeriodClosedException (409)
		AccountingPeriod soft1 = periodRepository.transitionStatus("2099-01", AccountingPeriod.Status.SOFT_CLOSED, "ADMIN", "soft");
		AccountingPeriod soft2 = periodRepository.transitionStatus("2099-01", AccountingPeriod.Status.SOFT_CLOSED, "ADMIN2", "soft2");
		assertThat(soft1.status()).isEqualTo(AccountingPeriod.Status.SOFT_CLOSED);
		assertThat(soft2.closedBy()).isEqualTo("ADMIN");

		AccountingPeriod closed = periodRepository.transitionStatus("2099-01", AccountingPeriod.Status.CLOSED, "ADMIN", "final");
		assertThat(closed.status()).isEqualTo(AccountingPeriod.Status.CLOSED);

		assertThatThrownBy(() -> periodRepository.transitionStatus("2099-01", AccountingPeriod.Status.CLOSED, "ADMIN2", "again"))
				.isInstanceOf(PeriodClosedException.class);
		assertThatThrownBy(() -> periodRepository.transitionStatus("2099-01", AccountingPeriod.Status.SOFT_CLOSED, "ADMIN2", "downgrade"))
				.isInstanceOf(PeriodClosedException.class);
	}
}
