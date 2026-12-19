package com.lakeserl.mini_banking.ledger.application;

import java.sql.Array;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.PeriodClosedException;

/**
 * Deterministically resolves booking_date, value_date, and accounting period for GL postings
 * using the configured business calendar (cutoff time, weekends, holidays).
 */
@Service
public class AccountingCalendarService {

	public static final String DEFAULT_CALENDAR_CODE = "VN_CORE";
	private static final int MAX_BUSINESS_DAY_SEARCH_DAYS = 30;

	public record CalendarConfig(
			String calendarCode,
			ZoneId timezone,
			LocalTime defaultCutoffTime,
			Set<Integer> weekendIsoDays) {
	}

	public record CalendarOverride(boolean businessDay, LocalTime cutoffTime) {
	}

	public record ResolvedPostingDates(LocalDate bookingDate, LocalDate valueDate, String periodCode) {
	}

	private final Function<String, Optional<CalendarConfig>> configLoader;
	private final BiFunction<String, LocalDate, Optional<CalendarOverride>> overrideLoader;
	private final AccountingPeriodRepository periodRepository;

	@Autowired
	public AccountingCalendarService(JdbcTemplate jdbc, AccountingPeriodRepository periodRepository) {
		Objects.requireNonNull(jdbc, "jdbc");
		this.periodRepository = Objects.requireNonNull(periodRepository, "periodRepository");
		this.configLoader = code -> loadConfig(jdbc, code);
		this.overrideLoader = (code, date) -> loadOverride(jdbc, code, date);
	}

	AccountingCalendarService(
			Function<String, Optional<CalendarConfig>> configLoader,
			BiFunction<String, LocalDate, Optional<CalendarOverride>> overrideLoader,
			AccountingPeriodRepository periodRepository) {
		this.configLoader = Objects.requireNonNull(configLoader, "configLoader");
		this.overrideLoader = Objects.requireNonNull(overrideLoader, "overrideLoader");
		this.periodRepository = Objects.requireNonNull(periodRepository, "periodRepository");
	}

	public ResolvedPostingDates resolveDates(Instant occurredAt, EntryCategory category, boolean projectionMode) {
		return resolveDates(occurredAt, category, DEFAULT_CALENDAR_CODE, projectionMode, null);
	}

	public ResolvedPostingDates resolveDates(
			Instant occurredAt,
			EntryCategory category,
			String calendarCode,
			boolean projectionMode) {
		return resolveDates(occurredAt, category, calendarCode, projectionMode, null);
	}

	public ResolvedPostingDates resolveDates(
			Instant occurredAt,
			EntryCategory category,
			String calendarCode,
			boolean projectionMode,
			LocalDate targetBookingDate) {
		Objects.requireNonNull(occurredAt, "occurredAt");
		Objects.requireNonNull(category, "category");
		String resolvedCalendar = (calendarCode == null || calendarCode.isBlank()) ? DEFAULT_CALENDAR_CODE : calendarCode;

		CalendarConfig config = configLoader.apply(resolvedCalendar)
				.orElseThrow(() -> new IllegalStateException("Unknown business calendar: " + resolvedCalendar));

		ZonedDateTime localZdt = occurredAt.atZone(config.timezone());
		LocalDate localDate = localZdt.toLocalDate();
		LocalTime localTime = localZdt.toLocalTime();

		LocalDate initialBookingDate = targetBookingDate != null ? targetBookingDate : localDate;
		LocalDate valueDate = resolveValueDate(config, localDate, localTime, category, targetBookingDate);

		String initialPeriodCode = YearMonth.from(initialBookingDate).toString();
		Optional<AccountingPeriod> targetPeriodOpt = periodRepository.findByCode(initialPeriodCode);

		if (targetPeriodOpt.isPresent() && isAllowed(targetPeriodOpt.get(), category)) {
			return new ResolvedPostingDates(initialBookingDate, valueDate, initialPeriodCode);
		}

		if (!projectionMode) {
			if (targetPeriodOpt.isEmpty()) {
				throw new AccountingPeriod.AccountingPeriodNotFoundException(initialPeriodCode);
			}
			AccountingPeriod period = targetPeriodOpt.get();
			throw new PeriodClosedException(
					period.periodCode(),
					"Accounting period " + period.periodCode() + " has status " + period.status()
							+ " and does not allow category " + category);
		}

		// Projection mode: roll booking_date forward to next OPEN period start_date while preserving original value_date
		AccountingPeriod nextOpen = periodRepository.findEarliestOpenOnOrAfter(initialBookingDate)
				.orElseThrow(() -> new PeriodClosedException(
						initialPeriodCode,
						"No OPEN accounting period available on or after " + initialBookingDate));

		LocalDate rolledBookingDate = initialBookingDate.isBefore(nextOpen.startDate())
				? nextOpen.startDate()
				: initialBookingDate;
		return new ResolvedPostingDates(rolledBookingDate, valueDate, nextOpen.periodCode());
	}

	public LocalDate todayInCalendar(String calendarCode, Instant now) {
		String resolvedCalendar = (calendarCode == null || calendarCode.isBlank()) ? DEFAULT_CALENDAR_CODE : calendarCode;
		CalendarConfig config = configLoader.apply(resolvedCalendar)
				.orElseThrow(() -> new IllegalStateException("Unknown business calendar: " + resolvedCalendar));
		return now.atZone(config.timezone()).toLocalDate();
	}

	private LocalDate resolveValueDate(
			CalendarConfig config,
			LocalDate localDate,
			LocalTime localTime,
			EntryCategory category,
			LocalDate targetBookingDate) {
		if (!category.appliesCutoffAndHolidays()) {
			return targetBookingDate != null ? targetBookingDate : localDate;
		}
		Optional<CalendarOverride> todayOverride = overrideLoader.apply(config.calendarCode(), localDate);
		LocalTime effectiveCutoff = todayOverride
				.map(CalendarOverride::cutoffTime)
				.orElse(config.defaultCutoffTime());

		LocalDate candidate = localDate;
		if (!isBusinessDay(config, candidate) || !localTime.isBefore(effectiveCutoff)) {
			candidate = candidate.plusDays(1);
			int steps = 0;
			while (!isBusinessDay(config, candidate)) {
				steps++;
				if (steps > MAX_BUSINESS_DAY_SEARCH_DAYS) {
					throw new IllegalStateException(
							"No business day found within " + MAX_BUSINESS_DAY_SEARCH_DAYS
									+ " days after " + localDate + " in calendar " + config.calendarCode());
				}
				candidate = candidate.plusDays(1);
			}
		}
		return candidate;
	}

	private boolean isBusinessDay(CalendarConfig config, LocalDate date) {
		Optional<CalendarOverride> override = overrideLoader.apply(config.calendarCode(), date);
		if (override.isPresent()) {
			return override.get().businessDay();
		}
		return !config.weekendIsoDays().contains(date.getDayOfWeek().getValue());
	}

	private static boolean isAllowed(AccountingPeriod period, EntryCategory category) {
		if (period.status() == AccountingPeriod.Status.OPEN) {
			return true;
		}
		if (period.status() == AccountingPeriod.Status.SOFT_CLOSED) {
			return category.allowedInSoftClosedPeriod();
		}
		return false;
	}

	private static Optional<CalendarConfig> loadConfig(JdbcTemplate jdbc, String calendarCode) {
		List<CalendarConfig> rows = jdbc.query("""
				SELECT calendar_code, timezone, default_cutoff_time, weekend_days
				FROM business_calendar_configs
				WHERE calendar_code = ?
				""", (rs, rowNum) -> {
			Array pgArray = rs.getArray("weekend_days");
			Set<Integer> weekends = new HashSet<>();
			if (pgArray != null) {
				Object raw = pgArray.getArray();
				if (raw instanceof Object[] arr) {
					for (Object item : arr) {
						if (item instanceof Number n) {
							weekends.add(n.intValue());
						}
					}
				}
			}
			return new CalendarConfig(
					rs.getString("calendar_code"),
					ZoneId.of(rs.getString("timezone")),
					rs.getObject("default_cutoff_time", LocalTime.class),
					Set.copyOf(weekends));
		}, calendarCode);
		return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
	}

	private static Optional<CalendarOverride> loadOverride(JdbcTemplate jdbc, String calendarCode, LocalDate date) {
		List<CalendarOverride> rows = jdbc.query("""
				SELECT is_business_day, cutoff_time
				FROM business_calendar
				WHERE calendar_code = ? AND calendar_date = ?
				""", (rs, rowNum) -> new CalendarOverride(
				rs.getBoolean("is_business_day"),
				rs.getObject("cutoff_time", LocalTime.class)), calendarCode, date);
		return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
	}
}
