package com.lakeserl.mini_banking.query.api;

import java.math.BigInteger;
import java.sql.Array;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.lakeserl.mini_banking.query.api.CursorCodec.Cursor;

/**
 * Read-side repository reading exclusively from query projection tables ({@code wallet_balances},
 * {@code transaction_history}, {@code daily_reports}).
 */
@Repository
public class QueryRepository {

	public record WalletBalanceRow(UUID walletId, UUID ownerId, String currency, long balance,
			long ledgerBalance, long availableBalance, long holdAmount,
			String status, long version, Instant updatedAt) {
		public WalletBalanceRow(UUID walletId, UUID ownerId, String currency, long balance, String status,
				long version, Instant updatedAt) {
			this(walletId, ownerId, currency, balance, balance, balance, 0L, status, version, updatedAt);
		}
	}

	public record WalletEventSummary(UUID walletId, long maxVersion, Instant maxOccurredAt) {
	}

	public record FirstUnprojectedWalletEvent(UUID walletId, long version, Instant occurredAt) {
	}

	public record TransactionHistoryRow(long id, UUID transactionId, UUID walletId, String txType, String direction,
			long amount, String currency, String status, UUID counterpartWalletId, String counterpartLabel,
			String bankReference, UUID originalTransferId, String failureReason, Instant occurredAt,
			Instant updatedAt) {
	}

	public record DailyReportRow(LocalDate date, String currency, BigInteger totalDeposit, BigInteger totalWithdrawal,
			BigInteger totalTransfer, BigInteger totalRefund, long transactionCount) {
	}

	private static final String SELECT_BALANCE_SQL = """
			SELECT wallet_id, owner_id, currency, balance, ledger_balance, available_balance, hold_amount,
			       status, aggregate_version, updated_at
			FROM wallet_balances
			WHERE wallet_id = ?
			""";

	private static final String SELECT_BALANCES_BY_OWNER_SQL = """
			SELECT wallet_id, owner_id, currency, balance, ledger_balance, available_balance, hold_amount,
			       status, aggregate_version, updated_at
			FROM wallet_balances
			WHERE owner_id = ?
			ORDER BY currency ASC, wallet_id ASC
			""";

	private static final String SELECT_ALL_BALANCES_SQL = """
			SELECT wallet_id, owner_id, currency, balance, ledger_balance, available_balance, hold_amount,
			       status, aggregate_version, updated_at
			FROM wallet_balances
			ORDER BY wallet_id ASC
			""";

	private static final String SELECT_BALANCES_FIRST_BATCH_SQL = """
			SELECT wallet_id, owner_id, currency, balance, ledger_balance, available_balance, hold_amount,
			       status, aggregate_version, updated_at
			FROM wallet_balances
			ORDER BY wallet_id ASC
			LIMIT ?
			""";

	private static final String SELECT_BALANCES_AFTER_BATCH_SQL = """
			SELECT wallet_id, owner_id, currency, balance, ledger_balance, available_balance, hold_amount,
			       status, aggregate_version, updated_at
			FROM wallet_balances
			WHERE wallet_id > ?
			ORDER BY wallet_id ASC
			LIMIT ?
			""";

	private static final String SELECT_BALANCES_BY_IDS_SQL = """
			SELECT wallet_id, owner_id, currency, balance, ledger_balance, available_balance, hold_amount,
			       status, aggregate_version, updated_at
			FROM wallet_balances
			WHERE wallet_id = ANY(?)
			""";

	private static final String SELECT_WALLET_EVENT_SUMMARIES_FIRST_BATCH_SQL = """
			SELECT DISTINCT ON (aggregate_id)
			       aggregate_id AS wallet_id,
			       version AS max_version,
			       occurred_at AS max_occurred_at
			FROM events
			WHERE aggregate_type = 'Wallet'
			ORDER BY aggregate_id ASC, version DESC
			LIMIT ?
			""";

	private static final String SELECT_WALLET_EVENT_SUMMARIES_AFTER_BATCH_SQL = """
			SELECT DISTINCT ON (aggregate_id)
			       aggregate_id AS wallet_id,
			       version AS max_version,
			       occurred_at AS max_occurred_at
			FROM events
			WHERE aggregate_type = 'Wallet'
			  AND aggregate_id > ?
			ORDER BY aggregate_id ASC, version DESC
			LIMIT ?
			""";

	private static final String SELECT_EXISTING_WALLET_IDS_IN_EVENTS_SQL = """
			SELECT DISTINCT aggregate_id
			FROM events
			WHERE aggregate_type = 'Wallet'
			  AND aggregate_id = ANY(?)
			""";

	private static final String SELECT_FIRST_UNPROJECTED_WALLET_EVENTS_SQL = """
			SELECT DISTINCT ON (e.aggregate_id)
			       e.aggregate_id AS wallet_id,
			       e.version AS first_version,
			       e.occurred_at AS first_occurred_at
			FROM unnest(?::uuid[], ?::bigint[]) AS req(wallet_id, after_version)
			JOIN events e
			  ON e.aggregate_type = 'Wallet'
			 AND e.aggregate_id = req.wallet_id
			 AND e.version > req.after_version
			ORDER BY e.aggregate_id ASC, e.version ASC
			""";

	private static final String SELECT_TX_FIRST_PAGE_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE wallet_id = ?
			ORDER BY occurred_at DESC, id DESC
			LIMIT ?
			""";

	private static final String SELECT_TX_AFTER_CURSOR_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE wallet_id = ?
			  AND (occurred_at < ? OR (occurred_at = ? AND id < ?))
			ORDER BY occurred_at DESC, id DESC
			LIMIT ?
			""";

	private static final String SELECT_DAILY_REPORTS_SQL = """
			SELECT report_date, currency, total_deposit, total_withdrawal, total_transfer, total_refund, tx_count
			FROM daily_reports
			WHERE report_date BETWEEN ? AND ?
			ORDER BY report_date DESC, currency ASC
			""";

	private static final String SELECT_SETTLED_BANK_TX_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type IN ('DEPOSIT', 'WITHDRAWAL')
			  AND status = 'CONFIRMED'
			  AND updated_at >= ? AND updated_at < ?
			ORDER BY updated_at ASC, id ASC
			""";

	private static final String SELECT_CONFIRMED_BANK_TX_BY_REF_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type IN ('DEPOSIT', 'WITHDRAWAL')
			  AND status = 'CONFIRMED'
			  AND bank_reference = ?
			ORDER BY updated_at ASC, id ASC
			""";

	private static final String SELECT_CONFIRMED_BANK_TX_BY_REFS_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type IN ('DEPOSIT', 'WITHDRAWAL')
			  AND status = 'CONFIRMED'
			  AND bank_reference = ANY(?)
			ORDER BY updated_at ASC, id ASC
			""";

	public static final int DEFAULT_SWEEP_BATCH_SIZE = 500;

	private static final String SELECT_STALE_PENDING_DEPOSITS_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type = 'DEPOSIT'
			  AND status = 'PENDING'
			  AND occurred_at <= ?
			ORDER BY occurred_at ASC, id ASC
			LIMIT ?
			""";

	private static final String SELECT_STALE_PENDING_DEPOSITS_AFTER_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type = 'DEPOSIT'
			  AND status = 'PENDING'
			  AND occurred_at <= ?
			  AND (occurred_at, id) > (?, ?)
			ORDER BY occurred_at ASC, id ASC
			LIMIT ?
			""";

	private static final String SELECT_STALE_PENDING_WITHDRAWALS_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type = 'WITHDRAWAL'
			  AND status = 'PENDING'
			  AND occurred_at <= ?
			ORDER BY occurred_at ASC, id ASC
			LIMIT ?
			""";

	private static final String SELECT_STALE_PENDING_WITHDRAWALS_AFTER_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type = 'WITHDRAWAL'
			  AND status = 'PENDING'
			  AND occurred_at <= ?
			  AND (occurred_at, id) > (?, ?)
			ORDER BY occurred_at ASC, id ASC
			LIMIT ?
			""";

	private static final String SELECT_FAILED_WITHDRAWALS_BETWEEN_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type = 'WITHDRAWAL'
			  AND status = 'FAILED'
			  AND updated_at >= ? AND updated_at < ?
			ORDER BY updated_at ASC, id ASC
			LIMIT ?
			""";

	private static final String SELECT_FAILED_WITHDRAWALS_BETWEEN_AFTER_SQL = """
			SELECT id, transaction_id, wallet_id, tx_type, direction, amount, currency, status,
			       counterpart_wallet_id, counterpart_label, bank_reference, original_transfer_id,
			       failure_reason, occurred_at, updated_at
			FROM transaction_history
			WHERE tx_type = 'WITHDRAWAL'
			  AND status = 'FAILED'
			  AND updated_at >= ? AND updated_at < ?
			  AND (updated_at, id) > (?, ?)
			ORDER BY updated_at ASC, id ASC
			LIMIT ?
			""";

	private static final RowMapper<WalletBalanceRow> BALANCE_MAPPER = (rs, i) -> new WalletBalanceRow(
			rs.getObject("wallet_id", UUID.class),
			rs.getObject("owner_id", UUID.class),
			rs.getString("currency"),
			rs.getLong("balance"),
			rs.getLong("ledger_balance"),
			rs.getLong("available_balance"),
			rs.getLong("hold_amount"),
			rs.getString("status"),
			rs.getLong("aggregate_version"),
			rs.getObject("updated_at", OffsetDateTime.class).toInstant());

	private static final RowMapper<WalletEventSummary> WALLET_EVENT_SUMMARY_MAPPER = (rs, i) -> new WalletEventSummary(
			rs.getObject("wallet_id", UUID.class),
			rs.getLong("max_version"),
			rs.getObject("max_occurred_at", OffsetDateTime.class).toInstant());

	private static final RowMapper<FirstUnprojectedWalletEvent> FIRST_UNPROJECTED_WALLET_EVENT_MAPPER = (rs, i) -> new FirstUnprojectedWalletEvent(
			rs.getObject("wallet_id", UUID.class),
			rs.getLong("first_version"),
			rs.getObject("first_occurred_at", OffsetDateTime.class).toInstant());

	private static final RowMapper<TransactionHistoryRow> TX_MAPPER = (rs, i) -> new TransactionHistoryRow(
			rs.getLong("id"),
			rs.getObject("transaction_id", UUID.class),
			rs.getObject("wallet_id", UUID.class),
			rs.getString("tx_type"),
			rs.getString("direction"),
			rs.getLong("amount"),
			rs.getString("currency"),
			rs.getString("status"),
			rs.getObject("counterpart_wallet_id", UUID.class),
			rs.getString("counterpart_label"),
			rs.getString("bank_reference"),
			rs.getObject("original_transfer_id", UUID.class),
			rs.getString("failure_reason"),
			rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
			rs.getObject("updated_at", OffsetDateTime.class).toInstant());

	private static final RowMapper<DailyReportRow> DAILY_MAPPER = (rs, i) -> new DailyReportRow(
			rs.getDate("report_date").toLocalDate(),
			rs.getString("currency"),
			rs.getBigDecimal("total_deposit").toBigIntegerExact(),
			rs.getBigDecimal("total_withdrawal").toBigIntegerExact(),
			rs.getBigDecimal("total_transfer").toBigIntegerExact(),
			rs.getBigDecimal("total_refund").toBigIntegerExact(),
			rs.getLong("tx_count"));

	private final JdbcTemplate jdbc;

	public QueryRepository(JdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
	}

	public Optional<WalletBalanceRow> findBalance(UUID walletId) {
		Objects.requireNonNull(walletId, "walletId");
		return jdbc.query(SELECT_BALANCE_SQL, BALANCE_MAPPER, walletId).stream().findFirst();
	}

	public List<WalletBalanceRow> findBalancesByOwner(UUID ownerId) {
		Objects.requireNonNull(ownerId, "ownerId");
		return jdbc.query(SELECT_BALANCES_BY_OWNER_SQL, BALANCE_MAPPER, ownerId);
	}

	public List<WalletBalanceRow> findAllBalances() {
		return jdbc.query(SELECT_ALL_BALANCES_SQL, BALANCE_MAPPER);
	}

	public List<WalletBalanceRow> findBalancesBatch(UUID afterWalletId, int limit) {
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		if (afterWalletId == null) {
			return jdbc.query(SELECT_BALANCES_FIRST_BATCH_SQL, BALANCE_MAPPER, limit);
		}
		return jdbc.query(SELECT_BALANCES_AFTER_BATCH_SQL, BALANCE_MAPPER, afterWalletId, limit);
	}

	public Map<UUID, WalletBalanceRow> findBalancesByIds(Collection<UUID> walletIds) {
		Objects.requireNonNull(walletIds, "walletIds");
		if (walletIds.isEmpty()) {
			return Map.of();
		}
		UUID[] idArray = walletIds.toArray(UUID[]::new);
		List<WalletBalanceRow> rows = jdbc.query(conn -> {
			var ps = conn.prepareStatement(SELECT_BALANCES_BY_IDS_SQL);
			Array sqlArray = conn.createArrayOf("uuid", idArray);
			ps.setArray(1, sqlArray);
			return ps;
		}, BALANCE_MAPPER);
		Map<UUID, WalletBalanceRow> result = new LinkedHashMap<>();
		for (WalletBalanceRow row : rows) {
			result.put(row.walletId(), row);
		}
		return result;
	}

	public List<WalletEventSummary> findWalletEventSummariesBatch(UUID afterWalletId, int limit) {
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		if (afterWalletId == null) {
			return jdbc.query(SELECT_WALLET_EVENT_SUMMARIES_FIRST_BATCH_SQL, WALLET_EVENT_SUMMARY_MAPPER, limit);
		}
		return jdbc.query(SELECT_WALLET_EVENT_SUMMARIES_AFTER_BATCH_SQL, WALLET_EVENT_SUMMARY_MAPPER,
				afterWalletId, limit);
	}

	public Set<UUID> findExistingWalletIdsInEvents(Collection<UUID> walletIds) {
		Objects.requireNonNull(walletIds, "walletIds");
		if (walletIds.isEmpty()) {
			return Set.of();
		}
		UUID[] idArray = walletIds.toArray(UUID[]::new);
		List<UUID> rows = jdbc.query(conn -> {
			var ps = conn.prepareStatement(SELECT_EXISTING_WALLET_IDS_IN_EVENTS_SQL);
			Array sqlArray = conn.createArrayOf("uuid", idArray);
			ps.setArray(1, sqlArray);
			return ps;
		}, (rs, i) -> rs.getObject("aggregate_id", UUID.class));
		return new LinkedHashSet<>(rows);
	}

	public Map<UUID, FirstUnprojectedWalletEvent> findFirstUnprojectedWalletEvents(
			Map<UUID, Long> afterVersionByWalletId) {
		Objects.requireNonNull(afterVersionByWalletId, "afterVersionByWalletId");
		if (afterVersionByWalletId.isEmpty()) {
			return Map.of();
		}
		UUID[] idArray = new UUID[afterVersionByWalletId.size()];
		Long[] afterVersionArray = new Long[afterVersionByWalletId.size()];
		int idx = 0;
		for (Map.Entry<UUID, Long> entry : afterVersionByWalletId.entrySet()) {
			idArray[idx] = Objects.requireNonNull(entry.getKey(), "walletId");
			afterVersionArray[idx] = Objects.requireNonNull(entry.getValue(), "afterVersion");
			idx++;
		}
		List<FirstUnprojectedWalletEvent> rows = jdbc.query(conn -> {
			var ps = conn.prepareStatement(SELECT_FIRST_UNPROJECTED_WALLET_EVENTS_SQL);
			ps.setArray(1, conn.createArrayOf("uuid", idArray));
			ps.setArray(2, conn.createArrayOf("bigint", afterVersionArray));
			return ps;
		}, FIRST_UNPROJECTED_WALLET_EVENT_MAPPER);
		Map<UUID, FirstUnprojectedWalletEvent> result = new LinkedHashMap<>();
		for (FirstUnprojectedWalletEvent row : rows) {
			result.put(row.walletId(), row);
		}
		return result;
	}

	public List<TransactionHistoryRow> findTransactions(UUID walletId, Cursor cursor, int fetchSize) {
		Objects.requireNonNull(walletId, "walletId");
		if (fetchSize <= 0) {
			throw new IllegalArgumentException("fetchSize must be positive");
		}
		if (cursor == null) {
			return jdbc.query(SELECT_TX_FIRST_PAGE_SQL, TX_MAPPER, walletId, fetchSize);
		}
		OffsetDateTime cursorTs = OffsetDateTime.ofInstant(cursor.occurredAt(), ZoneOffset.UTC);
		return jdbc.query(SELECT_TX_AFTER_CURSOR_SQL, TX_MAPPER, walletId, cursorTs, cursorTs, cursor.id(), fetchSize);
	}

	public List<DailyReportRow> findDailyReports(LocalDate from, LocalDate to) {
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(to, "to");
		return jdbc.query(SELECT_DAILY_REPORTS_SQL, DAILY_MAPPER, Date.valueOf(from), Date.valueOf(to));
	}

	public List<TransactionHistoryRow> findSettledBankTransactions(Instant fromInclusive, Instant toExclusive) {
		Objects.requireNonNull(fromInclusive, "fromInclusive");
		Objects.requireNonNull(toExclusive, "toExclusive");
		return jdbc.query(SELECT_SETTLED_BANK_TX_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(fromInclusive, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(toExclusive, ZoneOffset.UTC));
	}

	public List<TransactionHistoryRow> findConfirmedBankTxByReference(String bankReference) {
		Objects.requireNonNull(bankReference, "bankReference");
		return jdbc.query(SELECT_CONFIRMED_BANK_TX_BY_REF_SQL, TX_MAPPER, bankReference);
	}

	public Map<String, List<TransactionHistoryRow>> findConfirmedBankTxByReferences(Collection<String> bankReferences) {
		if (bankReferences == null || bankReferences.isEmpty()) {
			return Map.of();
		}
		String[] refArray = bankReferences.stream()
				.filter(ref -> ref != null && !ref.isBlank())
				.distinct()
				.toArray(String[]::new);
		if (refArray.length == 0) {
			return Map.of();
		}
		List<TransactionHistoryRow> rows = jdbc.query(conn -> {
			var ps = conn.prepareStatement(SELECT_CONFIRMED_BANK_TX_BY_REFS_SQL);
			Array sqlArray = conn.createArrayOf("text", refArray);
			ps.setArray(1, sqlArray);
			return ps;
		}, TX_MAPPER);
		Map<String, List<TransactionHistoryRow>> grouped = new LinkedHashMap<>();
		for (TransactionHistoryRow row : rows) {
			if (row.bankReference() != null) {
				grouped.computeIfAbsent(row.bankReference(), k -> new ArrayList<>()).add(row);
			}
		}
		return grouped;
	}

	public List<TransactionHistoryRow> findStalePendingDeposits(Instant olderThan) {
		return findStalePendingDeposits(olderThan, DEFAULT_SWEEP_BATCH_SIZE);
	}

	public List<TransactionHistoryRow> findStalePendingDeposits(Instant olderThan, int limit) {
		Objects.requireNonNull(olderThan, "olderThan");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		return jdbc.query(SELECT_STALE_PENDING_DEPOSITS_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(olderThan, ZoneOffset.UTC), limit);
	}

	public List<TransactionHistoryRow> findStalePendingDepositsAfter(Instant olderThan, Instant afterOccurredAt,
			long afterId, int limit) {
		Objects.requireNonNull(olderThan, "olderThan");
		Objects.requireNonNull(afterOccurredAt, "afterOccurredAt");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		return jdbc.query(SELECT_STALE_PENDING_DEPOSITS_AFTER_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(olderThan, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(afterOccurredAt, ZoneOffset.UTC),
				afterId,
				limit);
	}

	public List<TransactionHistoryRow> findStalePendingWithdrawals(Instant olderThan) {
		return findStalePendingWithdrawals(olderThan, DEFAULT_SWEEP_BATCH_SIZE);
	}

	public List<TransactionHistoryRow> findStalePendingWithdrawals(Instant olderThan, int limit) {
		Objects.requireNonNull(olderThan, "olderThan");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		return jdbc.query(SELECT_STALE_PENDING_WITHDRAWALS_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(olderThan, ZoneOffset.UTC), limit);
	}

	public List<TransactionHistoryRow> findStalePendingWithdrawalsAfter(Instant olderThan, Instant afterOccurredAt,
			long afterId, int limit) {
		Objects.requireNonNull(olderThan, "olderThan");
		Objects.requireNonNull(afterOccurredAt, "afterOccurredAt");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		return jdbc.query(SELECT_STALE_PENDING_WITHDRAWALS_AFTER_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(olderThan, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(afterOccurredAt, ZoneOffset.UTC),
				afterId,
				limit);
	}

	public List<TransactionHistoryRow> findFailedWithdrawalsBetween(Instant fromInclusive, Instant toExclusive) {
		return findFailedWithdrawalsBetween(fromInclusive, toExclusive, DEFAULT_SWEEP_BATCH_SIZE);
	}

	public List<TransactionHistoryRow> findFailedWithdrawalsBetween(Instant fromInclusive, Instant toExclusive,
			int limit) {
		Objects.requireNonNull(fromInclusive, "fromInclusive");
		Objects.requireNonNull(toExclusive, "toExclusive");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		return jdbc.query(SELECT_FAILED_WITHDRAWALS_BETWEEN_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(fromInclusive, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(toExclusive, ZoneOffset.UTC),
				limit);
	}

	public List<TransactionHistoryRow> findFailedWithdrawalsBetweenAfter(Instant fromInclusive, Instant toExclusive,
			Instant afterUpdatedAt, long afterId, int limit) {
		Objects.requireNonNull(fromInclusive, "fromInclusive");
		Objects.requireNonNull(toExclusive, "toExclusive");
		Objects.requireNonNull(afterUpdatedAt, "afterUpdatedAt");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit must be positive");
		}
		return jdbc.query(SELECT_FAILED_WITHDRAWALS_BETWEEN_AFTER_SQL, TX_MAPPER,
				OffsetDateTime.ofInstant(fromInclusive, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(toExclusive, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(afterUpdatedAt, ZoneOffset.UTC),
				afterId,
				limit);
	}
}
