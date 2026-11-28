package com.lakeserl.mini_banking.mockbank;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankStatementEntry;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankTransaction;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.DepositVerificationResult;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutResult;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutStatus;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.VerificationStatus;
import com.lakeserl.mini_banking.shared.domain.Money;

@PostgresDataTest
class MockBankGatewayContractTest {

	private static final ZoneId ICT = ZoneId.of("Asia/Ho_Chi_Minh");
	private static final Instant FIXED_NOW = Instant.parse("2026-11-29T03:00:00Z");

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	private InMemoryMockBankGateway inMemoryGateway;
	private PostgresMockBankGateway postgresGateway;

	@BeforeEach
	void setUp() {
		jdbc.update("DELETE FROM mock_bank_transactions");
		Clock fixedClock = Clock.fixed(FIXED_NOW, ICT);
		inMemoryGateway = new InMemoryMockBankGateway(fixedClock);
		postgresGateway = new PostgresMockBankGateway(jdbc, tx, fixedClock);
	}

	@Test
	void bothGatewaysObeyIdenticalDepositPayoutLookupAndDailyStatementContract() {
		assertContract(inMemoryGateway, "INMEM");
		assertContract(postgresGateway, "PG");
	}

	private void assertContract(MockBankGateway gateway, String prefix) {
		UUID depositId = UUID.randomUUID();
		String depRef = prefix + "-DEP-" + depositId;
		Money depAmount = Money.vnd(250_000);

		DepositVerificationResult depResult = gateway.verifyDeposit(depositId, depAmount, depRef);
		assertThat(depResult.status()).isEqualTo(VerificationStatus.SUCCESS);
		assertThat(depResult.bankReference()).isEqualTo(depRef);
		assertThat(gateway.findTransaction(depRef)).get().satisfies(found -> {
			assertThat(found.type()).isEqualTo("DEPOSIT");
			assertThat(found.transactionId()).isEqualTo(depositId);
			assertThat(found.amount()).isEqualTo(depAmount);
			assertThat(found.status()).isEqualTo("SUCCESS");
			assertThat(found.recordedAt()).isEqualTo(FIXED_NOW);
		});

		UUID withdrawalId = UUID.randomUUID();
		Money wdrAmount = Money.vnd(150_000);
		PayoutResult payout1 = gateway.payout(withdrawalId, wdrAmount, "97043612345678");
		PayoutResult payout2 = gateway.payout(withdrawalId, wdrAmount, "97043612345678");
		assertThat(payout1.status()).isEqualTo(PayoutStatus.SUCCESS);
		assertThat(payout1.bankReference()).isEqualTo(MockBankDecisionRules.payoutBankReference(withdrawalId));
		assertThat(payout2).isEqualTo(payout1);

		assertThat(gateway.findPayout(withdrawalId)).get().satisfies(found -> {
			assertThat(found.type()).isEqualTo("PAYOUT");
			assertThat(found.transactionId()).isEqualTo(withdrawalId);
			assertThat(found.amount()).isEqualTo(wdrAmount);
			assertThat(found.status()).isEqualTo("SUCCESS");
			assertThat(found.recordedAt()).isEqualTo(FIXED_NOW);
		});

		LocalDate ictDate = FIXED_NOW.atZone(ICT).toLocalDate();
		List<BankStatementEntry> statement = gateway.getDailyStatement(ictDate, ICT);
		assertThat(statement).extracting(BankStatementEntry::bankReference)
				.contains(depRef, payout1.bankReference());
		assertThat(gateway.getDailyStatement(ictDate.minusDays(1), ICT))
				.extracting(BankStatementEntry::bankReference)
				.doesNotContain(depRef, payout1.bankReference());
	}
}
