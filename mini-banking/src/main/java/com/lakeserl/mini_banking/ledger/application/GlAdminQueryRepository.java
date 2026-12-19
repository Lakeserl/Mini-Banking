package com.lakeserl.mini_banking.ledger.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.lakeserl.mini_banking.ledger.api.GlJournalCursorCodec;
import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;

@Repository
public class GlAdminQueryRepository {

	public record GlAccountRow(
			String accountCode,
			String name,
			String accountClass,
			String normalBalance,
			String parentCode,
			boolean controlAccount,
			boolean allowDirectPosting,
			String currency,
			String status,
			String description) {
	}

	public record JournalHeaderRow(
			UUID journalId,
			long journalNumber,
			UUID transactionId,
			UUID sourceEventId,
			String sourceEventType,
			String entryCategory,
			String currency,
			LocalDate bookingDate,
			LocalDate valueDate,
			String periodCode,
			Instant occurredAt,
			Instant postedAt,
			UUID reversesJournalId,
			String description,
			String createdBy,
			String approvedBy,
			Instant approvedAt) {
	}

	public record JournalLineRow(
			long lineId,
			int lineNumber,
			String glAccountCode,
			String subledgerAccountType,
			String subledgerAccountId,
			String entryType,
			long amount,
			String currency,
			LocalDate bookingDate,
			LocalDate valueDate,
			Instant occurredAt) {
	}

	public record JournalDetail(JournalHeaderRow header, List<JournalLineRow> lines) {
	}

	public record PeriodCloseBlockerSummary(
			long pendingOutboxCount,
			long unprojectedWalletEventsCount,
			long nonZeroClearingTxCount) {
		public boolean hasBlockers() {
			return pendingOutboxCount > 0 || unprojectedWalletEventsCount > 0 || nonZeroClearingTxCount > 0;
		}
	}

	private static final String SELECT_ACCOUNTS_SQL = """
			SELECT account_code, name, account_class, normal_balance, parent_code,
			       is_control_account, allow_direct_posting, currency, status, description
			FROM gl_accounts
			ORDER BY account_code ASC
			""";

	private static final String BASE_JOURNAL_HEADER_SELECT = """
			SELECT journal_id, journal_number, transaction_id, source_event_id, source_event_type,
			       entry_category, currency, booking_date, value_date, period_code,
			       occurred_at, posted_at, reverses_journal_id, description,
			       created_by, approved_by, approved_at
			FROM journal_entries
			""";

	private static final String SELECT_JOURNAL_LINES_SQL = """
			SELECT line_id, line_number, gl_account_code, subledger_account_type, subledger_account_id,
			       entry_type, amount, currency, booking_date, value_date, occurred_at
			FROM journal_lines
			WHERE journal_id = ?
			ORDER BY line_number ASC
			""";

	private static final RowMapper<GlAccountRow> ACCOUNT_MAPPER = (rs, rowNum) -> new GlAccountRow(
			rs.getString("account_code"),
			rs.getString("name"),
			rs.getString("account_class"),
			rs.getString("normal_balance"),
			rs.getString("parent_code"),
			rs.getBoolean("is_control_account"),
			rs.getBoolean("allow_direct_posting"),
			rs.getString("currency"),
			rs.getString("status"),
			rs.getString("description"));

	private static final RowMapper<JournalHeaderRow> HEADER_MAPPER = (rs, rowNum) -> {
		Timestamp approvedTs = rs.getTimestamp("approved_at");
		return new JournalHeaderRow(
				rs.getObject("journal_id", UUID.class),
				rs.getLong("journal_number"),
				rs.getObject("transaction_id", UUID.class),
				rs.getObject("source_event_id", UUID.class),
				rs.getString("source_event_type"),
				rs.getString("entry_category"),
				rs.getString("currency"),
				rs.getObject("booking_date", LocalDate.class),
				rs.getObject("value_date", LocalDate.class),
				rs.getString("period_code"),
				rs.getTimestamp("occurred_at").toInstant(),
				rs.getTimestamp("posted_at").toInstant(),
				rs.getObject("reverses_journal_id", UUID.class),
				rs.getString("description"),
				rs.getString("created_by"),
				rs.getString("approved_by"),
				approvedTs == null ? null : approvedTs.toInstant());
	};

	private static final RowMapper<JournalLineRow> LINE_MAPPER = (rs, rowNum) -> new JournalLineRow(
			rs.getLong("line_id"),
			rs.getInt("line_number"),
			rs.getString("gl_account_code"),
			rs.getString("subledger_account_type"),
			rs.getString("subledger_account_id"),
			rs.getString("entry_type"),
			rs.getLong("amount"),
			rs.getString("currency"),
			rs.getObject("booking_date", LocalDate.class),
			rs.getObject("value_date", LocalDate.class),
			rs.getTimestamp("occurred_at").toInstant());

	private final JdbcTemplate jdbc;

	public GlAdminQueryRepository(JdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
	}

	public List<GlAccountRow> findAllAccounts() {
		return jdbc.query(SELECT_ACCOUNTS_SQL, ACCOUNT_MAPPER);
	}

	public List<JournalHeaderRow> findJournals(
			LocalDate bookingDate,
			UUID transactionId,
			GlJournalCursorCodec.Cursor cursor,
			int fetchSize) {
		if (fetchSize <= 0) {
			throw new IllegalArgumentException("fetchSize must be positive");
		}
		StringBuilder sql = new StringBuilder(BASE_JOURNAL_HEADER_SELECT).append(" WHERE 1=1");
		List<Object> params = new ArrayList<>();
		if (bookingDate != null) {
			sql.append(" AND booking_date = ?");
			params.add(bookingDate);
		}
		if (transactionId != null) {
			sql.append(" AND transaction_id = ?");
			params.add(transactionId);
		}
		if (cursor != null) {
			sql.append(" AND (booking_date < ? OR (booking_date = ? AND journal_number < ?))");
			params.add(cursor.bookingDate());
			params.add(cursor.bookingDate());
			params.add(cursor.journalNumber());
		}
		sql.append(" ORDER BY booking_date DESC, journal_number DESC LIMIT ?");
		params.add(fetchSize);
		return jdbc.query(sql.toString(), HEADER_MAPPER, params.toArray());
	}

	public Optional<JournalDetail> findJournalDetail(UUID journalId) {
		Objects.requireNonNull(journalId, "journalId");
		List<JournalHeaderRow> headers = jdbc.query(
				BASE_JOURNAL_HEADER_SELECT + " WHERE journal_id = ?", HEADER_MAPPER, journalId);
		if (headers.isEmpty()) {
			return Optional.empty();
		}
		List<JournalLineRow> lines = jdbc.query(SELECT_JOURNAL_LINES_SQL, LINE_MAPPER, journalId);
		return Optional.of(new JournalDetail(headers.getFirst(), lines));
	}

	public PeriodCloseBlockerSummary inspectPeriodCloseBlockers(AccountingPeriod period, String ledgerConsumerGroup) {
		Objects.requireNonNull(period, "period");
		Objects.requireNonNull(ledgerConsumerGroup, "ledgerConsumerGroup");

		Long pendingOutbox = jdbc.queryForObject("""
				SELECT COUNT(*)
				FROM outbox
				WHERE published_at IS NULL
				  AND (created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE <= ?
				""", Long.class, period.endDate());

		Long unprojectedWallet = jdbc.queryForObject("""
				SELECT COUNT(*)
				FROM events e
				WHERE e.aggregate_type = 'Wallet'
				  AND e.event_type IN ('WalletCredited', 'WalletDebited')
				  AND (e.occurred_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE BETWEEN ? AND ?
				  AND NOT EXISTS (
				      SELECT 1 FROM processed_events p
				      WHERE p.consumer_group = ? AND p.event_id = e.event_id
				  )
				""", Long.class, period.startDate(), period.endDate(), ledgerConsumerGroup);

		Long nonZeroClearing = jdbc.queryForObject("""
				SELECT COUNT(*)
				FROM (
				    SELECT je.transaction_id, jl.currency
				    FROM journal_lines jl
				    JOIN journal_entries je ON je.journal_id = jl.journal_id
				    WHERE jl.gl_account_code = ?
				      AND jl.booking_date <= ?
				    GROUP BY je.transaction_id, jl.currency
				    HAVING SUM(CASE WHEN jl.entry_type = 'CREDIT' THEN jl.amount ELSE -jl.amount END) <> 0
				) nz
				""", Long.class, ChartOfAccounts.TRANSFER_CLEARING, period.endDate());

		return new PeriodCloseBlockerSummary(
				pendingOutbox == null ? 0L : pendingOutbox,
				unprojectedWallet == null ? 0L : unprojectedWallet,
				nonZeroClearing == null ? 0L : nonZeroClearing);
	}
}
