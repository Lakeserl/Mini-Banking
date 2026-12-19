package com.lakeserl.mini_banking.ledger.application;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.ledger.domain.DuplicateReversalException;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.GlAccountNotFoundException;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;

/**
 * Append-only General Ledger posting engine.
 * Coordinates with ProjectionRebuildService via shared/exclusive PostgreSQL advisory locks
 * and sorts gl_daily_balances upserts to prevent concurrent row-lock deadlocks.
 */
@Service
public class JournalPostingService {

	public static final long GL_REBUILD_ADVISORY_LOCK_KEY = 7283910465192837465L;

	private static final String SHARED_ADVISORY_LOCK_SQL = "SELECT pg_advisory_xact_lock_shared(?)";
	private static final String EXCLUSIVE_ADVISORY_LOCK_SQL = "SELECT pg_advisory_xact_lock(?)";

	private static final String INSERT_EVENT_HEADER_SQL = """
			INSERT INTO journal_entries (
			    journal_id, transaction_id, source_event_id, source_event_type,
			    entry_category, currency, booking_date, value_date, period_code,
			    occurred_at, reverses_journal_id, description, created_by, correlation_id
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT (source_event_id) DO NOTHING
			RETURNING journal_number
			""";

	private static final String INSERT_DIRECT_HEADER_SQL = """
			INSERT INTO journal_entries (
			    journal_id, transaction_id, source_event_id, source_event_type,
			    entry_category, currency, booking_date, value_date, period_code,
			    occurred_at, reverses_journal_id, description, created_by, correlation_id
			) VALUES (?, ?, NULL, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			RETURNING journal_number
			""";

	private static final String INSERT_LINE_SQL = """
			INSERT INTO journal_lines (
			    journal_id, line_number, gl_account_code, subledger_account_type,
			    subledger_account_id, entry_type, amount, currency,
			    booking_date, value_date, occurred_at
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			""";

	private static final String UPSERT_DAILY_BALANCE_SQL = """
			INSERT INTO gl_daily_balances (
			    gl_account_code, currency, booking_date,
			    debit_turnover, credit_turnover, line_count, updated_at
			) VALUES (?, ?, ?, ?, ?, ?, now())
			ON CONFLICT (gl_account_code, currency, booking_date) DO UPDATE SET
			    debit_turnover  = gl_daily_balances.debit_turnover  + EXCLUDED.debit_turnover,
			    credit_turnover = gl_daily_balances.credit_turnover + EXCLUDED.credit_turnover,
			    line_count      = gl_daily_balances.line_count      + EXCLUDED.line_count,
			    updated_at      = now()
			""";

	public record PostedJournal(
			UUID journalId,
			long journalNumber,
			LocalDate bookingDate,
			LocalDate valueDate,
			String periodCode) {
	}

	private record DailyKey(String glAccountCode, String currency, LocalDate bookingDate)
			implements Comparable<DailyKey> {
		private static final Comparator<DailyKey> ORDER = Comparator
				.comparing(DailyKey::glAccountCode)
				.thenComparing(DailyKey::currency)
				.thenComparing(DailyKey::bookingDate);

		@Override
		public int compareTo(DailyKey other) {
			return ORDER.compare(this, other);
		}
	}

	private static final class DailyDelta {
		long debit = 0L;
		long credit = 0L;
		long lines = 0L;
	}

	private final JdbcTemplate jdbc;
	private final AccountingCalendarService calendarService;
	private final TransactionTemplate txTemplate;

	public JournalPostingService(
			JdbcTemplate jdbc,
			AccountingCalendarService calendarService,
			PlatformTransactionManager txManager) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
		this.calendarService = Objects.requireNonNull(calendarService, "calendarService");
		this.txTemplate = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
	}

	/**
	 * Idempotently posts an event-sourced journal. Returns empty when source_event_id was already posted,
	 * skipping both journal_lines inserts and gl_daily_balances updates.
	 */
	public Optional<PostedJournal> postEventJournal(JournalEntryRequest request) {
		Objects.requireNonNull(request, "request");
		if (request.sourceEventId() == null) {
			throw new IllegalArgumentException("Event journal requires non-null sourceEventId");
		}
		return txTemplate.execute(status -> {
			acquireSharedRebuildLock();
			var dates = calendarService.resolveDates(request.occurredAt(), request.entryCategory(), true);

			List<Long> numbers = jdbc.query(
					INSERT_EVENT_HEADER_SQL,
					(rs, rowNum) -> rs.getLong("journal_number"),
					request.journalId(),
					request.transactionId(),
					request.sourceEventId(),
					request.sourceEventType(),
					request.entryCategory().name(),
					request.currency().name(),
					dates.bookingDate(),
					dates.valueDate(),
					dates.periodCode(),
					Timestamp.from(request.occurredAt()),
					request.reversesJournalId(),
					request.description(),
					request.createdBy(),
					request.correlationId());

			if (numbers.isEmpty()) {
				return Optional.empty();
			}

			insertLinesAndUpdateDailyBalances(request, dates);
			return Optional.of(new PostedJournal(
					request.journalId(),
					numbers.getFirst(),
					dates.bookingDate(),
					dates.valueDate(),
					dates.periodCode()));
		});
	}

	/** Posts a direct (manual adjustment, reversal, or closing) journal with strict period checks. */
	public PostedJournal postDirectJournal(JournalEntryRequest request) {
		Objects.requireNonNull(request, "request");
		return txTemplate.execute(status -> {
			acquireSharedRebuildLock();
			verifyGlAccountsExist(request.lines());

			var dates = calendarService.resolveDates(
					request.occurredAt(),
					request.entryCategory(),
					AccountingCalendarService.DEFAULT_CALENDAR_CODE,
					false,
					request.targetBookingDate());

			long journalNumber;
			try {
				Long num = jdbc.queryForObject(
						INSERT_DIRECT_HEADER_SQL,
						Long.class,
						request.journalId(),
						request.transactionId(),
						request.entryCategory().name(),
						request.currency().name(),
						dates.bookingDate(),
						dates.valueDate(),
						dates.periodCode(),
						Timestamp.from(request.occurredAt()),
						request.reversesJournalId(),
						request.description(),
						request.createdBy(),
						request.correlationId());
				journalNumber = Objects.requireNonNull(num, "journal_number");
			} catch (DataIntegrityViolationException e) {
				if (request.reversesJournalId() != null && isSingleReversalConflict(e)) {
					throw new DuplicateReversalException(request.reversesJournalId());
				}
				throw e;
			}

			insertLinesAndUpdateDailyBalances(request, dates);
			return new PostedJournal(
					request.journalId(),
					journalNumber,
					dates.bookingDate(),
					dates.valueDate(),
					dates.periodCode());
		});
	}

	/**
	 * Recomputes gl_daily_balances from immutable journal_lines using DELETE (never TRUNCATE,
	 * preserving compatibility with least-privilege mb_prod_app roles).
	 */
	public void recomputeDailyBalances() {
		txTemplate.executeWithoutResult(status -> {
			jdbc.queryForObject(EXCLUSIVE_ADVISORY_LOCK_SQL, Object.class, GL_REBUILD_ADVISORY_LOCK_KEY);
			jdbc.update("DELETE FROM gl_daily_balances");
			jdbc.update("""
					INSERT INTO gl_daily_balances (
					    gl_account_code, currency, booking_date,
					    debit_turnover, credit_turnover, line_count, updated_at
					)
					SELECT
					    gl_account_code,
					    currency,
					    booking_date,
					    COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0),
					    COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0),
					    COUNT(*),
					    now()
					FROM journal_lines
					GROUP BY gl_account_code, currency, booking_date
					ORDER BY gl_account_code, currency, booking_date
					""");
		});
	}

	/**
	 * Acquires the shared transaction-scoped rebuild advisory lock. Callers that write
	 * {@code processed_events} before posting journals must acquire this first to match
	 * {@code ProjectionRebuildService}'s lock order and prevent deadlocks.
	 */
	public void acquireSharedRebuildLock() {
		jdbc.queryForObject(SHARED_ADVISORY_LOCK_SQL, Object.class, GL_REBUILD_ADVISORY_LOCK_KEY);
	}

	private void verifyGlAccountsExist(List<JournalLineSpec> lines) {
		Set<String> codes = new HashSet<>();
		for (JournalLineSpec line : lines) {
			codes.add(line.glAccountCode());
		}
		for (String code : codes) {
			Integer exists = jdbc.queryForObject(
					"SELECT COUNT(*) FROM gl_accounts WHERE account_code = ?",
					Integer.class,
					code);
			if (exists == null || exists == 0) {
				throw new GlAccountNotFoundException(code);
			}
		}
	}

	private void insertLinesAndUpdateDailyBalances(
			JournalEntryRequest request,
			AccountingCalendarService.ResolvedPostingDates dates) {
		Timestamp occurredTs = Timestamp.from(request.occurredAt());
		String currency = request.currency().name();
		Map<DailyKey, DailyDelta> dailyDeltas = new HashMap<>();

		int lineNumber = 1;
		for (JournalLineSpec line : request.lines()) {
			jdbc.update(
					INSERT_LINE_SQL,
					request.journalId(),
					lineNumber++,
					line.glAccountCode(),
					line.subledgerAccountType() == null ? null : line.subledgerAccountType().name(),
					line.subledgerAccountId(),
					line.entryType().name(),
					line.amount(),
					currency,
					dates.bookingDate(),
					dates.valueDate(),
					occurredTs);

			DailyKey key = new DailyKey(line.glAccountCode(), currency, dates.bookingDate());
			DailyDelta delta = dailyDeltas.computeIfAbsent(key, k -> new DailyDelta());
			if (line.entryType() == EntryType.DEBIT) {
				delta.debit = Math.addExact(delta.debit, line.amount());
			} else {
				delta.credit = Math.addExact(delta.credit, line.amount());
			}
			delta.lines++;
		}

		// Deterministic lock ordering across concurrent multi-leg transactions prevents PG row-lock deadlocks.
		dailyDeltas.entrySet().stream()
				.sorted(Map.Entry.comparingByKey())
				.forEach(entry -> {
					DailyKey key = entry.getKey();
					DailyDelta delta = entry.getValue();
					jdbc.update(
							UPSERT_DAILY_BALANCE_SQL,
							key.glAccountCode(),
							key.currency(),
							key.bookingDate(),
							BigDecimal.valueOf(delta.debit),
							BigDecimal.valueOf(delta.credit),
							delta.lines);
				});
	}

	private static boolean isSingleReversalConflict(DataIntegrityViolationException e) {
		Throwable cur = e;
		while (cur != null) {
			String msg = cur.getMessage();
			if (msg != null && msg.contains("uq_journal_single_reversal")) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}
}
