package com.lakeserl.mini_banking.mockbank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutResult;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutStatus;
import com.lakeserl.mini_banking.shared.domain.Money;

@PostgresDataTest
class PostgresMockBankGatewayTest {

	private static final Instant NOW = Instant.parse("2026-11-29T04:00:00Z");

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	private PostgresMockBankGateway gateway;

	@BeforeEach
	void setUp() {
		jdbc.update("DELETE FROM mock_bank_transactions");
		gateway = new PostgresMockBankGateway(jdbc, tx, Clock.fixed(NOW, ZoneOffset.UTC));
	}

	@Test
	void payoutSurvivesOuterTransactionRollbackDueToRequiresNew() {
		UUID withdrawalId = UUID.randomUUID();
		Money amount = Money.vnd(300_000);
		String rawAccount = "97043612349999";

		assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
			PayoutResult result = gateway.payout(withdrawalId, amount, rawAccount);
			assertThat(result.status()).isEqualTo(PayoutStatus.SUCCESS);
			throw new IllegalStateException("simulated caller rollback");
		})).isInstanceOf(IllegalStateException.class);

		// Bank payout must still exist after outer transaction rolled back, and raw account must never be stored
		assertThat(gateway.findPayout(withdrawalId)).get().satisfies(found -> {
			assertThat(found.status()).isEqualTo("SUCCESS");
			assertThat(found.amount()).isEqualTo(amount);
			assertThat(found.reason()).isNull();
		});
		String storedReason = jdbc.queryForObject(
				"SELECT COALESCE(reason, '') FROM mock_bank_transactions WHERE bank_reference = ?",
				String.class, MockBankDecisionRules.payoutBankReference(withdrawalId));
		assertThat(storedReason).doesNotContain(rawAccount);
	}

	@Test
	void terminalStatusRemainsFrozenWhileTimeoutTransitionsToTerminalOnRetry() {
		UUID timeoutId = UUID.randomUUID();
		String timeoutRef = MockBankDecisionRules.payoutBankReference(timeoutId);
		jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'PAYOUT', ?, 200000, 'VND', 'TIMEOUT', 'Bank payout timeout', ?)
				""", timeoutRef, timeoutId, OffsetDateTime.ofInstant(NOW.minusSeconds(60), ZoneOffset.UTC));

		PayoutResult settled = gateway.payout(timeoutId, Money.vnd(200_000), "97043612345678");
		assertThat(settled.status()).isEqualTo(PayoutStatus.SUCCESS);

		// A frozen REJECTED payout stays REJECTED on retry (never overwritten with SUCCESS)
		UUID rejectedId = UUID.randomUUID();
		String rejectedRef = MockBankDecisionRules.payoutBankReference(rejectedId);
		jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'PAYOUT', ?, 200000, 'VND', 'REJECTED', 'Bank rejected', ?)
				""", rejectedRef, rejectedId, OffsetDateTime.ofInstant(NOW.minusSeconds(60), ZoneOffset.UTC));

		PayoutResult replay = gateway.payout(rejectedId, Money.vnd(200_000), "97043612345678");
		assertThat(replay.status()).isEqualTo(PayoutStatus.REJECTED);
		assertThat(replay.reason()).isEqualTo("Bank rejected");
	}

	@Test
	void profileSelectionActivatesPostgresGatewayOnProdAndInMemoryOnNonProd() {
		ApplicationContextRunner runner = new ApplicationContextRunner()
				.withBean(JdbcTemplate.class, () -> jdbc)
				.withBean(TransactionTemplate.class, () -> tx)
				.withBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC))
				.withUserConfiguration(InMemoryMockBankGateway.class, PostgresMockBankGateway.class);

		runner.withPropertyValues("spring.profiles.active=prod").run(ctx -> {
			assertThat(ctx).hasSingleBean(MockBankGateway.class);
			assertThat(ctx).hasSingleBean(PostgresMockBankGateway.class);
			assertThat(ctx).doesNotHaveBean(InMemoryMockBankGateway.class);
		});

		runner.withPropertyValues("spring.profiles.active=dev").run(ctx -> {
			assertThat(ctx).hasSingleBean(MockBankGateway.class);
			assertThat(ctx).hasSingleBean(InMemoryMockBankGateway.class);
			assertThat(ctx).doesNotHaveBean(PostgresMockBankGateway.class);
		});
	}
}
