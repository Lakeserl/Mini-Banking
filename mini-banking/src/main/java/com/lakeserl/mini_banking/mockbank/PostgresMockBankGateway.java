package com.lakeserl.mini_banking.mockbank;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.Money;

/**
 * Durable PostgreSQL-backed simulated bank gateway for {@code prod} deployments until a real external
 * bank switch is integrated. Uses {@code PROPAGATION_REQUIRES_NEW} so persisted bank outcomes survive
 * any outer caller transaction rollback and freezes terminal {@code SUCCESS}/{@code REJECTED} rows
 * atomically while keeping {@code TIMEOUT} retryable. Never persists raw {@code bankAccount}.
 */
@Component
@Profile("prod")
public class PostgresMockBankGateway implements MockBankGateway {

	private static final String UPSERT_NON_TERMINAL_SQL = """
			INSERT INTO mock_bank_transactions (
				bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT (bank_reference) DO UPDATE
			SET status = EXCLUDED.status,
			    reason = EXCLUDED.reason,
			    recorded_at = EXCLUDED.recorded_at
			WHERE mock_bank_transactions.status = 'TIMEOUT'
			  AND mock_bank_transactions.tx_type = EXCLUDED.tx_type
			  AND mock_bank_transactions.transaction_id = EXCLUDED.transaction_id
			  AND mock_bank_transactions.amount = EXCLUDED.amount
			  AND mock_bank_transactions.currency = EXCLUDED.currency
			""";

	private static final String SELECT_BY_REF_SQL = """
			SELECT bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at
			FROM mock_bank_transactions
			WHERE bank_reference = ?
			""";

	private static final String SELECT_PAYOUT_BY_REF_SQL = """
			SELECT bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at
			FROM mock_bank_transactions
			WHERE bank_reference = ? AND tx_type = 'PAYOUT'
			""";

	private static final String SELECT_STATEMENT_SQL = """
			SELECT bank_reference, tx_type, transaction_id, amount, currency, status, recorded_at
			FROM mock_bank_transactions
			WHERE recorded_at >= ? AND recorded_at < ?
			ORDER BY recorded_at ASC, bank_reference ASC
			""";

	private static final RowMapper<BankTransaction> TX_MAPPER = (rs, i) -> new BankTransaction(
			rs.getString("bank_reference"),
			rs.getString("tx_type"),
			rs.getObject("transaction_id", UUID.class),
			new Money(rs.getLong("amount"), Currency.valueOf(rs.getString("currency"))),
			rs.getString("status"),
			rs.getString("reason"),
			rs.getObject("recorded_at", OffsetDateTime.class).toInstant());

	private static final RowMapper<BankStatementEntry> STATEMENT_MAPPER = (rs, i) -> new BankStatementEntry(
			rs.getString("bank_reference"),
			rs.getString("tx_type"),
			rs.getObject("transaction_id", UUID.class),
			new Money(rs.getLong("amount"), Currency.valueOf(rs.getString("currency"))),
			rs.getString("status"),
			rs.getObject("recorded_at", OffsetDateTime.class).toInstant());

	private final JdbcTemplate jdbc;
	private final TransactionTemplate requiresNewTx;
	private final Clock clock;

	@Autowired
	public PostgresMockBankGateway(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		Objects.requireNonNull(tx, "tx must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		if (tx.getTransactionManager() != null) {
			TransactionTemplate isolated = new TransactionTemplate(tx.getTransactionManager());
			isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
			this.requiresNewTx = isolated;
		} else {
			this.requiresNewTx = tx;
		}
	}

	@Override
	public DepositVerificationResult verifyDeposit(UUID depositId, Money amount, String bankReference) {
		Objects.requireNonNull(depositId, "depositId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		if (bankReference.isBlank()) {
			throw new IllegalArgumentException("bankReference must not be blank");
		}
		if (MockBankDecisionRules.isReservedPayoutReference(bankReference)) {
			return DepositVerificationResult.rejected(MockBankDecisionRules.CONFLICT_REASON);
		}
		DepositVerificationResult decision = MockBankDecisionRules.depositResult(VerificationStatus.SUCCESS, bankReference);
		BankTransaction stored = persistAndRead(bankReference, "DEPOSIT", depositId, amount,
				decision.status().name(), decision.reason());
		return MockBankDecisionRules.toDepositResult(stored, depositId, amount);
	}

	@Override
	public PayoutResult payout(UUID withdrawalId, Money amount, String bankAccount) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		String bankReference = MockBankDecisionRules.payoutBankReference(withdrawalId);
		PayoutResult decision = MockBankDecisionRules.payoutResult(PayoutStatus.SUCCESS, bankReference, bankAccount);
		BankTransaction stored = persistAndRead(bankReference, "PAYOUT", withdrawalId, amount,
				decision.status().name(), decision.reason());
		return MockBankDecisionRules.toPayoutResult(stored, withdrawalId, amount);
	}

	@Override
	public Optional<BankTransaction> findPayout(UUID withdrawalId) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		return jdbc.query(SELECT_PAYOUT_BY_REF_SQL, TX_MAPPER,
				MockBankDecisionRules.payoutBankReference(withdrawalId)).stream().findFirst();
	}

	@Override
	public Optional<BankTransaction> findTransaction(String bankReference) {
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		return jdbc.query(SELECT_BY_REF_SQL, TX_MAPPER, bankReference).stream().findFirst();
	}

	@Override
	public List<BankStatementEntry> getDailyStatement(LocalDate date, ZoneId zone) {
		Objects.requireNonNull(date, "date must not be null");
		Objects.requireNonNull(zone, "zone must not be null");
		Instant dayStart = date.atStartOfDay(zone).toInstant();
		Instant dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant();
		return jdbc.query(SELECT_STATEMENT_SQL, STATEMENT_MAPPER,
				OffsetDateTime.ofInstant(dayStart, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(dayEnd, ZoneOffset.UTC));
	}

	private BankTransaction persistAndRead(String bankReference, String txType, UUID transactionId, Money amount,
			String status, String reason) {
		Instant now = clock.instant();
		return requiresNewTx.execute(txStatus -> {
			jdbc.update(UPSERT_NON_TERMINAL_SQL,
					bankReference,
					txType,
					transactionId,
					amount.amount(),
					amount.currency().name(),
					status,
					reason,
					OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
			return jdbc.query(SELECT_BY_REF_SQL, TX_MAPPER, bankReference).stream().findFirst()
					.orElseThrow(() -> new IllegalStateException(
							"Bank transaction missing immediately after upsert: " + bankReference));
		});
	}
}
