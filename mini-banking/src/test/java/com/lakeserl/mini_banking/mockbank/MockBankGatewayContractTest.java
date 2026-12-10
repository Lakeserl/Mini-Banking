package com.lakeserl.mini_banking.mockbank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankStatementEntry;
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

	@Test
	void verifyDepositAndPayoutRejectCrossTypeOrParameterConflictWithoutMutatingTimeoutRow() {
		// 1. Seed TIMEOUT payout on BOTH gateways
		UUID timeoutWdrInMem = UUID.randomUUID();
		inMemoryGateway.presetPayout(timeoutWdrInMem, PayoutStatus.TIMEOUT);
		assertThat(inMemoryGateway.payout(timeoutWdrInMem, Money.vnd(100_000), "97043612345678").status())
				.isEqualTo(PayoutStatus.TIMEOUT);

		UUID timeoutWdrPg = UUID.randomUUID();
		String pgTimeoutRef = MockBankDecisionRules.payoutBankReference(timeoutWdrPg);
		jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'PAYOUT', ?, 100000, 'VND', 'TIMEOUT', 'Bank payout timeout', ?)
				""", pgTimeoutRef, timeoutWdrPg, OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));

		// Attempting verifyDeposit using the TIMEOUT payout's bankReference MUST be REJECTED and leave TIMEOUT untouched
		assertCrossTypeConflict(inMemoryGateway, timeoutWdrInMem);
		assertCrossTypeConflict(postgresGateway, timeoutWdrPg);

		// 2. Terminal payout (10k) reused by deposit (50M) + terminal deposit reused by different depositId/amount -> REJECTED
		assertTerminalConflict(inMemoryGateway, "INMEM");
		assertTerminalConflict(postgresGateway, "PG");

		// 3. Blank bankReference throws IllegalArgumentException on BOTH gateways
		assertThatThrownBy(() -> inMemoryGateway.verifyDeposit(UUID.randomUUID(), Money.vnd(10_000), "   "))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> postgresGateway.verifyDeposit(UUID.randomUUID(), Money.vnd(10_000), "   "))
				.isInstanceOf(IllegalArgumentException.class);
	}

	private void assertCrossTypeConflict(MockBankGateway gateway, UUID timeoutWithdrawalId) {
		String payoutRef = MockBankDecisionRules.payoutBankReference(timeoutWithdrawalId);
		DepositVerificationResult hijack = gateway.verifyDeposit(UUID.randomUUID(), Money.vnd(100_000), payoutRef);
		assertThat(hijack.status()).isEqualTo(VerificationStatus.REJECTED);
		assertThat(hijack.reason()).isEqualTo(MockBankDecisionRules.CONFLICT_REASON);
		assertThat(gateway.findPayout(timeoutWithdrawalId)).get().satisfies(found -> {
			assertThat(found.type()).isEqualTo("PAYOUT");
			assertThat(found.status()).isEqualTo("TIMEOUT");
			assertThat(found.transactionId()).isEqualTo(timeoutWithdrawalId);
		});
	}

	private void assertTerminalConflict(MockBankGateway gateway, String prefix) {
		UUID withdrawalId = UUID.randomUUID();
		PayoutResult payout = gateway.payout(withdrawalId, Money.vnd(10_000), "97043612345678");
		assertThat(payout.status()).isEqualTo(PayoutStatus.SUCCESS);

		DepositVerificationResult crossType = gateway.verifyDeposit(
				UUID.randomUUID(), Money.vnd(50_000_000), payout.bankReference());
		assertThat(crossType.status()).isEqualTo(VerificationStatus.REJECTED);
		assertThat(crossType.reason()).isEqualTo(MockBankDecisionRules.CONFLICT_REASON);

		UUID depositId = UUID.randomUUID();
		String depRef = prefix + "-TERM-" + depositId;
		assertThat(gateway.verifyDeposit(depositId, Money.vnd(100_000), depRef).status())
				.isEqualTo(VerificationStatus.SUCCESS);
		assertThat(gateway.verifyDeposit(UUID.randomUUID(), Money.vnd(100_000), depRef).status())
				.isEqualTo(VerificationStatus.REJECTED);
		assertThat(gateway.verifyDeposit(depositId, Money.vnd(200_000), depRef).status())
				.isEqualTo(VerificationStatus.REJECTED);
		// Payout with mismatched amount for same withdrawalId -> REJECTED
		assertThat(gateway.payout(withdrawalId, Money.vnd(999_000), "97043612345678").status())
				.isEqualTo(PayoutStatus.REJECTED);
	}

	@Test
	void verifyDepositRejectsReservedPayoutPrefixWithoutClaimingKeyAndFindPayoutIgnoresDepositRows() {
		assertReservedPayoutPrefixCannotBePreClaimed(inMemoryGateway);
		assertReservedPayoutPrefixCannotBePreClaimed(postgresGateway);

		// Defense-in-depth: even if a legacy DEPOSIT row exists under BANK-PAY-<id>, findPayout must ignore it
		UUID legacyId = UUID.randomUUID();
		String legacyRef = MockBankDecisionRules.payoutBankReference(legacyId);
		inMemoryGateway.recordDepositTransaction(legacyRef, UUID.randomUUID(), Money.vnd(1_000),
				VerificationStatus.SUCCESS, FIXED_NOW);
		assertThat(inMemoryGateway.findPayout(legacyId)).isEmpty();

		jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'DEPOSIT', ?, 1000, 'VND', 'SUCCESS', NULL, ?)
				""", legacyRef, UUID.randomUUID(), OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
		assertThat(postgresGateway.findPayout(legacyId)).isEmpty();
	}

	private void assertReservedPayoutPrefixCannotBePreClaimed(MockBankGateway gateway) {
		UUID futureWithdrawalId = UUID.randomUUID();
		String reservedRef = MockBankDecisionRules.payoutBankReference(futureWithdrawalId);

		DepositVerificationResult upperAttempt = gateway.verifyDeposit(UUID.randomUUID(), Money.vnd(1_000), reservedRef);
		assertThat(upperAttempt.status()).isEqualTo(VerificationStatus.REJECTED);
		assertThat(upperAttempt.reason()).isEqualTo(MockBankDecisionRules.CONFLICT_REASON);
		assertThat(gateway.findTransaction(reservedRef)).isEmpty();

		DepositVerificationResult lowerAttempt = gateway.verifyDeposit(
				UUID.randomUUID(), Money.vnd(1_000), "bank-pay-" + futureWithdrawalId);
		assertThat(lowerAttempt.status()).isEqualTo(VerificationStatus.REJECTED);
		assertThat(gateway.findTransaction("bank-pay-" + futureWithdrawalId)).isEmpty();

		PayoutResult payout = gateway.payout(futureWithdrawalId, Money.vnd(100_000), "97043612345678");
		assertThat(payout.status()).isEqualTo(PayoutStatus.SUCCESS);
		assertThat(payout.bankReference()).isEqualTo(reservedRef);
	}
}
