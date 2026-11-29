package com.lakeserl.mini_banking.ledger.projection;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-side query repository for double-entry ledger balance and reconciliation checks.
 */
@Repository
public class LedgerQueryRepository {

	public record ClearingTxNet(UUID transactionId, long netCreditMinusDebit, Instant lastOccurredAt) {
	}

	private static final String TOTAL_DEBIT_MINUS_CREDIT_SQL = """
			SELECT COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END), 0)
			FROM ledger_entries
			""";

	private static final String ACCOUNT_NET_CREDIT_MINUS_DEBIT_SQL = """
			SELECT COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END), 0)
			FROM ledger_entries
			WHERE account_id = ?
			""";

	private static final String ACCOUNT_NET_DEBIT_MINUS_CREDIT_SQL = """
			SELECT COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END), 0)
			FROM ledger_entries
			WHERE account_id = ?
			""";

	private static final String UNBALANCED_TRANSACTIONS_SQL = """
			SELECT transaction_id
			FROM ledger_entries
			GROUP BY transaction_id
			HAVING SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END) <> 0
			ORDER BY transaction_id
			""";

	private static final String STALE_NON_ZERO_CLEARING_TX_SQL = """
			SELECT transaction_id,
			       SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END) AS net_amount,
			       MAX(occurred_at) AS last_occurred_at
			FROM ledger_entries
			WHERE account_id = ?
			GROUP BY transaction_id
			HAVING SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END) <> 0
			   AND MAX(occurred_at) <= ?
			ORDER BY transaction_id
			""";

	private final JdbcTemplate jdbc;

	public LedgerQueryRepository(JdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
	}

	public long totalDebitMinusCredit() {
		Long total = jdbc.queryForObject(TOTAL_DEBIT_MINUS_CREDIT_SQL, Long.class);
		return total != null ? total : 0L;
	}

	public long accountNetCreditMinusDebit(String accountId) {
		requireAccountId(accountId);
		Long net = jdbc.queryForObject(ACCOUNT_NET_CREDIT_MINUS_DEBIT_SQL, Long.class, accountId);
		return net != null ? net : 0L;
	}

	public long accountNetDebitMinusCredit(String accountId) {
		requireAccountId(accountId);
		Long net = jdbc.queryForObject(ACCOUNT_NET_DEBIT_MINUS_CREDIT_SQL, Long.class, accountId);
		return net != null ? net : 0L;
	}

	public List<UUID> unbalancedTransactions() {
		return jdbc.query(UNBALANCED_TRANSACTIONS_SQL, (rs, rowNum) -> rs.getObject("transaction_id", UUID.class));
	}

	public List<ClearingTxNet> findStaleNonZeroClearingTransactions(String accountId, Instant cutoff) {
		requireAccountId(accountId);
		Objects.requireNonNull(cutoff, "cutoff");
		return jdbc.query(STALE_NON_ZERO_CLEARING_TX_SQL,
				(rs, rowNum) -> new ClearingTxNet(
						rs.getObject("transaction_id", UUID.class),
						rs.getLong("net_amount"),
						rs.getObject("last_occurred_at", OffsetDateTime.class).toInstant()),
				accountId,
				OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC));
	}

	public Map<UUID, Long> accountNetCreditMinusDebitByTransactions(String accountId, Collection<UUID> transactionIds) {
		requireAccountId(accountId);
		Objects.requireNonNull(transactionIds, "transactionIds");
		if (transactionIds.isEmpty()) {
			return Map.of();
		}
		List<UUID> distinct = transactionIds.stream().filter(Objects::nonNull).distinct().toList();
		if (distinct.isEmpty()) {
			return Map.of();
		}
		String placeholders = String.join(", ", Collections.nCopies(distinct.size(), "?"));
		String sql = """
				SELECT transaction_id,
				       SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END) AS net_amount
				FROM ledger_entries
				WHERE account_id = ?
				  AND transaction_id IN (""" + placeholders + """
				)
				GROUP BY transaction_id
				""";
		List<Object> params = new ArrayList<>(distinct.size() + 1);
		params.add(accountId);
		params.addAll(distinct);
		Map<UUID, Long> result = new LinkedHashMap<>();
		jdbc.query(sql, rs -> {
			result.put(rs.getObject("transaction_id", UUID.class), rs.getLong("net_amount"));
		}, params.toArray());
		return result;
	}

	private static void requireAccountId(String accountId) {
		Objects.requireNonNull(accountId, "accountId");
		if (accountId.isBlank()) {
			throw new IllegalArgumentException("accountId must not be blank");
		}
	}
}
