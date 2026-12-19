package com.lakeserl.mini_banking.ledger.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.PeriodClosedException;

@Repository
public class AccountingPeriodRepository {

	private static final Pattern PERIOD_CODE_PATTERN = Pattern.compile("^[0-9]{4}-(0[1-9]|1[0-2])$");

	private static final String BASE_SELECT = """
			SELECT period_code, start_date, end_date, status, closed_at, closed_by, notes
			FROM accounting_periods
			""";

	private static final RowMapper<AccountingPeriod> ROW_MAPPER = (rs, rowNum) -> {
		Timestamp closedTs = rs.getTimestamp("closed_at");
		return new AccountingPeriod(
				rs.getString("period_code"),
				rs.getObject("start_date", LocalDate.class),
				rs.getObject("end_date", LocalDate.class),
				AccountingPeriod.Status.valueOf(rs.getString("status")),
				closedTs == null ? null : closedTs.toInstant(),
				rs.getString("closed_by"),
				rs.getString("notes"));
	};

	private final JdbcTemplate jdbc;

	public AccountingPeriodRepository(JdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
	}

	public Optional<AccountingPeriod> findByCode(String periodCode) {
		List<AccountingPeriod> rows = jdbc.query(
				BASE_SELECT + " WHERE period_code = ?",
				ROW_MAPPER,
				periodCode);
		return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
	}

	public Optional<AccountingPeriod> findEarliestOpenOnOrAfter(LocalDate date) {
		List<AccountingPeriod> rows = jdbc.query(
				BASE_SELECT + " WHERE status = 'OPEN' AND end_date >= ? ORDER BY start_date ASC LIMIT 1",
				ROW_MAPPER,
				date);
		return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
	}

	public List<AccountingPeriod> findAll() {
		return jdbc.query(BASE_SELECT + " ORDER BY start_date DESC", ROW_MAPPER);
	}

	public AccountingPeriod openPeriod(String periodCode, String notes) {
		if (periodCode == null || !PERIOD_CODE_PATTERN.matcher(periodCode).matches()) {
			throw new IllegalArgumentException("periodCode must match YYYY-MM, got: " + periodCode);
		}
		YearMonth ym = YearMonth.parse(periodCode);
		LocalDate startDate = ym.atDay(1);
		LocalDate endDate = ym.atEndOfMonth();

		int inserted = jdbc.update("""
				INSERT INTO accounting_periods (period_code, start_date, end_date, status, notes)
				VALUES (?, ?, ?, 'OPEN', ?)
				ON CONFLICT (period_code) DO NOTHING
				""", periodCode, startDate, endDate, notes);
		if (inserted == 0) {
			throw new PeriodClosedException(periodCode, "Accounting period already exists: " + periodCode);
		}
		return findByCode(periodCode).orElseThrow(() -> new AccountingPeriod.AccountingPeriodNotFoundException(periodCode));
	}

	public AccountingPeriod transitionStatus(
			String periodCode,
			AccountingPeriod.Status targetStatus,
			String actor,
			String notes) {
		Objects.requireNonNull(targetStatus, "targetStatus");
		if (targetStatus == AccountingPeriod.Status.OPEN) {
			throw new PeriodClosedException(periodCode, "Transitioning accounting period to OPEN is not supported");
		}
		Instant now = Instant.now();
		String whereClause = (targetStatus == AccountingPeriod.Status.SOFT_CLOSED)
				? "WHERE period_code = ? AND status = 'OPEN'"
				: "WHERE period_code = ? AND status <> 'CLOSED'";
		int updated = jdbc.update("""
				UPDATE accounting_periods
				SET status = ?,
				    closed_at = ?,
				    closed_by = ?,
				    notes = COALESCE(?, notes),
				    updated_at = ?
				""" + whereClause,
				targetStatus.name(), Timestamp.from(now), actor, notes, Timestamp.from(now), periodCode);
		AccountingPeriod current = findByCode(periodCode)
				.orElseThrow(() -> new AccountingPeriod.AccountingPeriodNotFoundException(periodCode));
		if (updated == 0) {
			if (current.status() == AccountingPeriod.Status.CLOSED) {
				throw new PeriodClosedException(periodCode, "Accounting period " + periodCode + " is already CLOSED");
			}
			if (current.status() == targetStatus) {
				return current;
			}
			throw new PeriodClosedException(periodCode,
					"Cannot transition accounting period " + periodCode + " from " + current.status() + " to " + targetStatus);
		}
		return current;
	}
}
