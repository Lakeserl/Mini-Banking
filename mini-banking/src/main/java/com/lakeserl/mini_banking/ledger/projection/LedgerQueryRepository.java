package com.lakeserl.mini_banking.ledger.projection;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Array;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-side query repository for General Ledger balance, trial balance, and reconciliation checks.
 * Uses {@link BigInteger} for all cross-transaction sums to avoid 64-bit overflow.
 */
@Repository
public class LedgerQueryRepository {

	public record ClearingTxNet(UUID transactionId, String currency, BigInteger netCreditMinusDebit,
			Instant lastOccurredAt) {
		public ClearingTxNet(UUID transactionId, long netCreditMinusDebit, Instant lastOccurredAt) {
			this(transactionId, "VND", BigInteger.valueOf(netCreditMinusDebit), lastOccurredAt);
		}
	}

	public record UnbalancedJournal(UUID journalId, String currency, BigInteger debitMinusCredit) {
	}

	public record DailyBalanceDrift(
			String glAccountCode,
			String currency,
			LocalDate bookingDate,
			BigInteger linesDebit,
			BigInteger dailyDebit,
			BigInteger linesCredit,
			BigInteger dailyCredit,
			long linesCount,
			long dailyCount) {
	}

	public record TrialBalanceRow(
			String accountCode,
			String accountName,
			String accountClass,
			String normalBalance,
			String currency,
			BigInteger debitTurnover,
			BigInteger creditTurnover,
			BigInteger netBalance) {
	}

	public record TxCurrencyKey(UUID transactionId, String currency) {
	}

	private static final String TOTAL_DEBIT_MINUS_CREDIT_SQL = """
			SELECT COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END), 0)
			FROM journal_lines
			""";

	private static final String TOTAL_DEBIT_MINUS_CREDIT_BY_CURRENCY_SQL = """
			SELECT currency,
			       COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END), 0) AS diff
			FROM journal_lines
			GROUP BY currency
			ORDER BY currency
			""";

	private static final String ACCOUNT_NET_CREDIT_MINUS_DEBIT_SQL = """
			SELECT COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END), 0)
			FROM journal_lines
			WHERE subledger_account_id = ? OR gl_account_code = ?
			""";

	private static final String ACCOUNT_NET_DEBIT_MINUS_CREDIT_SQL = """
			SELECT COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END), 0)
			FROM journal_lines
			WHERE subledger_account_id = ? OR gl_account_code = ?
			""";

	private static final String GL_NET_CREDIT_MINUS_DEBIT_BY_CURRENCY_SQL = """
			SELECT currency,
			       COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END), 0) AS net
			FROM journal_lines
			WHERE gl_account_code = ?
			GROUP BY currency
			ORDER BY currency
			""";

	private static final String WALLET_LEDGER_BALANCES_BY_CURRENCY_SQL = """
			SELECT currency, COALESCE(SUM(ledger_balance), 0) AS total_ledger
			FROM wallet_balances
			GROUP BY currency
			ORDER BY currency
			""";

	private static final String UNBALANCED_TRANSACTIONS_SQL = """
			SELECT je.transaction_id
			FROM journal_lines jl
			JOIN journal_entries je ON je.journal_id = jl.journal_id
			GROUP BY je.transaction_id, jl.currency
			HAVING SUM(CASE WHEN jl.entry_type = 'DEBIT' THEN jl.amount ELSE -jl.amount END) <> 0
			ORDER BY je.transaction_id
			""";

	private static final String UNBALANCED_JOURNALS_SQL = """
			SELECT journal_id,
			       currency,
			       SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END) AS diff
			FROM journal_lines
			GROUP BY journal_id, currency
			HAVING SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END) <> 0
			ORDER BY journal_id
			""";

	private static final String STALE_NON_ZERO_CLEARING_TX_SQL = """
			SELECT je.transaction_id,
			       jl.currency,
			       SUM(CASE WHEN jl.entry_type = 'CREDIT' THEN jl.amount ELSE -jl.amount END) AS net_amount,
			       MAX(jl.occurred_at) AS last_occurred_at
			FROM journal_lines jl
			JOIN journal_entries je ON je.journal_id = jl.journal_id
			WHERE jl.gl_account_code = ? OR jl.subledger_account_id = ?
			GROUP BY je.transaction_id, jl.currency
			HAVING SUM(CASE WHEN jl.entry_type = 'CREDIT' THEN jl.amount ELSE -jl.amount END) <> 0
			   AND MAX(jl.occurred_at) <= ?
			ORDER BY je.transaction_id, jl.currency
			""";

	private static final String ACCOUNT_NET_BY_TRANSACTIONS_SQL = """
			SELECT je.transaction_id,
			       SUM(CASE WHEN jl.entry_type = 'CREDIT' THEN jl.amount ELSE -jl.amount END) AS net_amount
			FROM journal_lines jl
			JOIN journal_entries je ON je.journal_id = jl.journal_id
			WHERE (jl.gl_account_code = ? OR jl.subledger_account_id = ?)
			  AND je.transaction_id = ANY(?)
			GROUP BY je.transaction_id
			""";

	private static final String GL_ACCOUNT_NET_BY_TX_AND_CURRENCY_SQL = """
			SELECT je.transaction_id,
			       jl.currency,
			       SUM(CASE WHEN jl.entry_type = 'CREDIT' THEN jl.amount ELSE -jl.amount END) AS net_amount
			FROM journal_lines jl
			JOIN journal_entries je ON je.journal_id = jl.journal_id
			WHERE jl.gl_account_code = ?
			  AND je.transaction_id = ANY(?)
			GROUP BY je.transaction_id, jl.currency
			""";

	private static final String DAILY_BALANCE_DRIFT_SQL = """
			WITH line_agg AS (
			    SELECT gl_account_code, currency, booking_date,
			           COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0) AS dr,
			           COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0) AS cr,
			           COUNT(*) AS cnt
			    FROM journal_lines
			    GROUP BY gl_account_code, currency, booking_date
			)
			SELECT COALESCE(l.gl_account_code, d.gl_account_code) AS gl_account_code,
			       COALESCE(l.currency, d.currency) AS currency,
			       COALESCE(l.booking_date, d.booking_date) AS booking_date,
			       COALESCE(l.dr, 0) AS lines_dr,
			       COALESCE(d.debit_turnover, 0) AS daily_dr,
			       COALESCE(l.cr, 0) AS lines_cr,
			       COALESCE(d.credit_turnover, 0) AS daily_cr,
			       COALESCE(l.cnt, 0) AS lines_cnt,
			       COALESCE(d.line_count, 0) AS daily_cnt
			FROM line_agg l
			FULL OUTER JOIN gl_daily_balances d
			  ON l.gl_account_code = d.gl_account_code
			 AND l.currency = d.currency
			 AND l.booking_date = d.booking_date
			WHERE COALESCE(l.dr, -1) <> COALESCE(d.debit_turnover, -1)
			   OR COALESCE(l.cr, -1) <> COALESCE(d.credit_turnover, -1)
			   OR COALESCE(l.cnt, -1) <> COALESCE(d.line_count, -1)
			ORDER BY 1, 2, 3
			""";

	private static final String TRIAL_BALANCE_SQL = """
			SELECT ga.account_code,
			       ga.name,
			       ga.account_class,
			       ga.normal_balance,
			       d.currency,
			       COALESCE(SUM(d.debit_turnover), 0) AS debit_turnover,
			       COALESCE(SUM(d.credit_turnover), 0) AS credit_turnover
			FROM gl_daily_balances d
			JOIN gl_accounts ga ON ga.account_code = d.gl_account_code
			WHERE d.booking_date <= ?
			GROUP BY ga.account_code, ga.name, ga.account_class, ga.normal_balance, d.currency
			ORDER BY d.currency ASC, ga.account_code ASC
			""";

	private static final String EARLIEST_UNPROJECTED_WALLET_MOVEMENT_SQL = """
			SELECT MIN(e.occurred_at)
			FROM events e
			WHERE e.aggregate_type = 'Wallet'
			  AND e.event_type IN ('WalletCredited', 'WalletDebited')
			  AND (
			      NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.consumer_group = ? AND p.event_id = e.event_id)
			      OR NOT EXISTS (SELECT 1 FROM processed_events p WHERE p.consumer_group = ? AND p.event_id = e.event_id)
			  )
			""";

	private final JdbcTemplate jdbc;

	public LedgerQueryRepository(JdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
	}

	public long totalDebitMinusCredit() {
		BigDecimal total = jdbc.queryForObject(TOTAL_DEBIT_MINUS_CREDIT_SQL, BigDecimal.class);
		return total != null ? total.longValueExact() : 0L;
	}

	public Map<String, BigInteger> totalDebitMinusCreditByCurrency() {
		Map<String, BigInteger> result = new LinkedHashMap<>();
		jdbc.query(TOTAL_DEBIT_MINUS_CREDIT_BY_CURRENCY_SQL, rs -> {
			result.put(rs.getString("currency"), toBigInt(rs.getBigDecimal("diff")));
		});
		return result;
	}

	public long accountNetCreditMinusDebit(String accountIdOrGlCode) {
		requireAccountId(accountIdOrGlCode);
		BigDecimal net = jdbc.queryForObject(
				ACCOUNT_NET_CREDIT_MINUS_DEBIT_SQL, BigDecimal.class, accountIdOrGlCode, accountIdOrGlCode);
		return net != null ? net.longValueExact() : 0L;
	}

	public long accountNetDebitMinusCredit(String accountIdOrGlCode) {
		requireAccountId(accountIdOrGlCode);
		BigDecimal net = jdbc.queryForObject(
				ACCOUNT_NET_DEBIT_MINUS_CREDIT_SQL, BigDecimal.class, accountIdOrGlCode, accountIdOrGlCode);
		return net != null ? net.longValueExact() : 0L;
	}

	public Map<String, BigInteger> netCreditMinusDebitByGlAccountAndCurrency(String glAccountCode) {
		requireAccountId(glAccountCode);
		Map<String, BigInteger> result = new LinkedHashMap<>();
		jdbc.query(GL_NET_CREDIT_MINUS_DEBIT_BY_CURRENCY_SQL, rs -> {
			result.put(rs.getString("currency"), toBigInt(rs.getBigDecimal("net")));
		}, glAccountCode);
		return result;
	}

	public Map<String, BigInteger> sumWalletLedgerBalancesByCurrency() {
		Map<String, BigInteger> result = new LinkedHashMap<>();
		jdbc.query(WALLET_LEDGER_BALANCES_BY_CURRENCY_SQL, rs -> {
			result.put(rs.getString("currency"), toBigInt(rs.getBigDecimal("total_ledger")));
		});
		return result;
	}

	public List<UUID> unbalancedTransactions() {
		return jdbc.query(UNBALANCED_TRANSACTIONS_SQL, (rs, rowNum) -> rs.getObject("transaction_id", UUID.class));
	}

	public List<UnbalancedJournal> unbalancedJournals() {
		return jdbc.query(UNBALANCED_JOURNALS_SQL, (rs, rowNum) -> new UnbalancedJournal(
				rs.getObject("journal_id", UUID.class),
				rs.getString("currency"),
				toBigInt(rs.getBigDecimal("diff"))));
	}

	public List<ClearingTxNet> findStaleNonZeroClearingTransactions(String accountIdOrGlCode, Instant cutoff) {
		requireAccountId(accountIdOrGlCode);
		Objects.requireNonNull(cutoff, "cutoff");
		return jdbc.query(STALE_NON_ZERO_CLEARING_TX_SQL,
				(rs, rowNum) -> new ClearingTxNet(
						rs.getObject("transaction_id", UUID.class),
						rs.getString("currency"),
						toBigInt(rs.getBigDecimal("net_amount")),
						rs.getObject("last_occurred_at", OffsetDateTime.class).toInstant()),
				accountIdOrGlCode,
				accountIdOrGlCode,
				OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC));
	}

	public Map<UUID, Long> accountNetCreditMinusDebitByTransactions(
			String accountIdOrGlCode, Collection<UUID> transactionIds) {
		requireAccountId(accountIdOrGlCode);
		Objects.requireNonNull(transactionIds, "transactionIds");
		if (transactionIds.isEmpty()) {
			return Map.of();
		}
		UUID[] idArray = transactionIds.stream().filter(Objects::nonNull).distinct().toArray(UUID[]::new);
		if (idArray.length == 0) {
			return Map.of();
		}
		Map<UUID, Long> result = new LinkedHashMap<>();
		jdbc.query(conn -> {
			var ps = conn.prepareStatement(ACCOUNT_NET_BY_TRANSACTIONS_SQL);
			ps.setString(1, accountIdOrGlCode);
			ps.setString(2, accountIdOrGlCode);
			Array sqlArray = conn.createArrayOf("uuid", idArray);
			ps.setArray(3, sqlArray);
			return ps;
		}, rs -> {
			result.put(rs.getObject("transaction_id", UUID.class), rs.getBigDecimal("net_amount").longValueExact());
		});
		return result;
	}

	public Map<TxCurrencyKey, BigInteger> glAccountNetCreditMinusDebitByTransactions(
			String glAccountCode, Collection<UUID> transactionIds) {
		requireAccountId(glAccountCode);
		Objects.requireNonNull(transactionIds, "transactionIds");
		if (transactionIds.isEmpty()) {
			return Map.of();
		}
		UUID[] idArray = transactionIds.stream().filter(Objects::nonNull).distinct().toArray(UUID[]::new);
		if (idArray.length == 0) {
			return Map.of();
		}
		Map<TxCurrencyKey, BigInteger> result = new LinkedHashMap<>();
		jdbc.query(conn -> {
			var ps = conn.prepareStatement(GL_ACCOUNT_NET_BY_TX_AND_CURRENCY_SQL);
			ps.setString(1, glAccountCode);
			Array sqlArray = conn.createArrayOf("uuid", idArray);
			ps.setArray(2, sqlArray);
			return ps;
		}, rs -> {
			TxCurrencyKey key = new TxCurrencyKey(
					rs.getObject("transaction_id", UUID.class),
					rs.getString("currency"));
			result.put(key, toBigInt(rs.getBigDecimal("net_amount")));
		});
		return result;
	}

	public List<DailyBalanceDrift> findGlDailyBalanceMismatches() {
		return jdbc.query(DAILY_BALANCE_DRIFT_SQL, (rs, rowNum) -> new DailyBalanceDrift(
				rs.getString("gl_account_code"),
				rs.getString("currency"),
				rs.getObject("booking_date", LocalDate.class),
				toBigInt(rs.getBigDecimal("lines_dr")),
				toBigInt(rs.getBigDecimal("daily_dr")),
				toBigInt(rs.getBigDecimal("lines_cr")),
				toBigInt(rs.getBigDecimal("daily_cr")),
				rs.getLong("lines_cnt"),
				rs.getLong("daily_cnt")));
	}

	public List<TrialBalanceRow> getTrialBalance(LocalDate asOfDate) {
		Objects.requireNonNull(asOfDate, "asOfDate");
		return jdbc.query(TRIAL_BALANCE_SQL, (rs, rowNum) -> {
			String normalBalance = rs.getString("normal_balance");
			BigInteger debit = toBigInt(rs.getBigDecimal("debit_turnover"));
			BigInteger credit = toBigInt(rs.getBigDecimal("credit_turnover"));
			BigInteger net = "DEBIT".equals(normalBalance) ? debit.subtract(credit) : credit.subtract(debit);
			return new TrialBalanceRow(
					rs.getString("account_code"),
					rs.getString("name"),
					rs.getString("account_class"),
					normalBalance,
					rs.getString("currency"),
					debit,
					credit,
					net);
		}, asOfDate);
	}

	public java.util.Optional<Instant> earliestUnprojectedWalletMovementAt(String ledgerGroup, String balanceGroup) {
		requireAccountId(ledgerGroup);
		requireAccountId(balanceGroup);
		OffsetDateTime earliest = jdbc.queryForObject(
				EARLIEST_UNPROJECTED_WALLET_MOVEMENT_SQL,
				OffsetDateTime.class,
				ledgerGroup,
				balanceGroup);
		return earliest == null ? java.util.Optional.empty() : java.util.Optional.of(earliest.toInstant());
	}

	private static BigInteger toBigInt(BigDecimal val) {
		return val == null ? BigInteger.ZERO : val.toBigIntegerExact();
	}

	private static void requireAccountId(String accountId) {
		Objects.requireNonNull(accountId, "accountId");
		if (accountId.isBlank()) {
			throw new IllegalArgumentException("accountId must not be blank");
		}
	}
}
