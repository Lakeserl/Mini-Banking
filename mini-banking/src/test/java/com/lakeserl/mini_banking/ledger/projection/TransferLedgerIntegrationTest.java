package com.lakeserl.mini_banking.ledger.projection;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.deposit.command.DepositCommandHandler;
import com.lakeserl.mini_banking.deposit.domain.DepositStatus;
import com.lakeserl.mini_banking.mockbank.InMemoryMockBankGateway;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutStatus;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.VerificationStatus;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.DomainEvent;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.shared.eventsourcing.EventSerializer;
import com.lakeserl.mini_banking.transfer.domain.Transfer;
import com.lakeserl.mini_banking.transfer.domain.TransferStatus;
import com.lakeserl.mini_banking.transfer.domain.TransferType;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferRepository;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore;
import com.lakeserl.mini_banking.transfer.saga.TransferSagaOrchestrator;
import com.lakeserl.mini_banking.wallet.command.WalletCommandHandler;
import com.lakeserl.mini_banking.wallet.domain.Wallet;
import com.lakeserl.mini_banking.wallet.domain.WalletStatus;
import com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler;
import com.lakeserl.mini_banking.withdrawal.domain.WithdrawalStatus;

@PostgresDataTest
class TransferLedgerIntegrationTest {

	private static final String TRANSFER_CLEARING = TransferSagaOrchestrator.TRANSFER_CLEARING_ACCOUNT;

	@Autowired
	WalletCommandHandler walletHandler;

	@Autowired
	DepositCommandHandler depositHandler;

	@Autowired
	WithdrawalCommandHandler withdrawalHandler;

	@Autowired
	TransferSagaOrchestrator orchestrator;

	@Autowired
	TransferRepository transferRepository;

	@Autowired
	TransferSagaStateStore sagaStateStore;

	@Autowired
	WalletRepository walletRepository;

	@Autowired
	EventSerializer eventSerializer;

	@Autowired
	LedgerProjector ledgerProjector;

	@Autowired
	LedgerQueryRepository ledgerQuery;

	@Autowired
	InMemoryMockBankGateway mockBank;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	record WalletOutboxRow(long id, UUID eventId, UUID aggregateId, String eventType, String payload, Instant createdAt) {
	}

	@BeforeEach
	void resetMockBank() {
		mockBank.reset();
	}

	@Test
	void fullLifecycleOutboxToLedgerProjectionPreservesInvariantsIdempotencyAndTimestamps() {
		long settlementBefore = ledgerQuery.accountNetDebitMinusCredit("1010");
		long clearingBefore = ledgerQuery.accountNetCreditMinusDebit("2020");

		// 1. Open 3 wallets: A, B, C
		UUID walletA = walletHandler.openWallet(UUID.randomUUID(), Currency.VND);
		UUID walletB = walletHandler.openWallet(UUID.randomUUID(), Currency.VND);
		UUID walletC = walletHandler.openWallet(UUID.randomUUID(), Currency.VND);
		Set<UUID> scopedWallets = Set.of(walletA, walletB, walletC);

		// 2. Confirmed deposit (+5,000,000) and rejected deposit into A
		String depOkRef = "DEP-OK-A-" + UUID.randomUUID();
		String depRejRef = "DEP-REJ-A-" + UUID.randomUUID();
		assertThat(depositHandler.deposit(UUID.randomUUID(), walletA, Money.vnd(5_000_000L), depOkRef))
				.isEqualTo(DepositStatus.CONFIRMED);
		mockBank.presetDeposit(depRejRef, VerificationStatus.REJECTED);
		assertThat(depositHandler.deposit(UUID.randomUUID(), walletA, Money.vnd(900_000L), depRejRef))
				.isEqualTo(DepositStatus.FAILED);

		// 3. Confirmed withdrawal (-1,000,000) and rejected/reversed withdrawal (-500,000 then +500,000) on A
		assertThat(withdrawalHandler.withdraw(UUID.randomUUID(), walletA, Money.vnd(1_000_000L), "970436-1001"))
				.isEqualTo(WithdrawalStatus.CONFIRMED);
		UUID failedWithdrawalId = UUID.randomUUID();
		mockBank.presetPayout(failedWithdrawalId, PayoutStatus.REJECTED);
		assertThat(withdrawalHandler.withdraw(failedWithdrawalId, walletA, Money.vnd(500_000L), "970436-1002"))
				.isEqualTo(WithdrawalStatus.FAILED);

		// 4. Two completed transfers A -> B (1,200,000 and 600,000)
		UUID transferAbToRefundId = UUID.randomUUID();
		assertThat(orchestrator.transfer(transferAbToRefundId, walletA, walletB, Money.vnd(1_200_000L)).status())
				.isEqualTo(TransferStatus.COMPLETED);
		UUID transferAbKeptId = UUID.randomUUID();
		assertThat(orchestrator.transfer(transferAbKeptId, walletA, walletB, Money.vnd(600_000L)).status())
				.isEqualTo(TransferStatus.COMPLETED);

		// 5. Refund of the first completed transfer A -> B
		UUID refundId = UUID.randomUUID();
		Transfer refund = orchestrator.refund(refundId, transferAbToRefundId);
		assertThat(refund.status()).isEqualTo(TransferStatus.COMPLETED);
		assertThat(refund.type()).isEqualTo(TransferType.REFUND);

		// 6. Compensated transfer A -> C (700,000) with both wallets locked before compensation
		UUID compensatedTransferId = UUID.randomUUID();
		seedDebitedTransfer(compensatedTransferId, walletA, walletC, Money.vnd(700_000L));
		walletHandler.lockWallet(walletC, "destination frozen mid-saga");
		walletHandler.lockWallet(walletA, "source also locked before compensation");

		Transfer resumed = orchestrator.resume(compensatedTransferId, 0, 3);
		assertThat(resumed.status()).isEqualTo(TransferStatus.REVERSED);
		assertThat(walletRepository.load(walletA)).get().extracting(Wallet::status).isEqualTo(WalletStatus.LOCKED);
		assertThat(walletRepository.load(walletC)).get().extracting(Wallet::status).isEqualTo(WalletStatus.LOCKED);

		// 7. Drain all scoped Wallet outbox rows into LedgerProjector (Pass 1)
		List<WalletOutboxRow> outboxRows = loadWalletOutboxRows(scopedWallets);
		assertThat(outboxRows).hasSize(17);

		for (WalletOutboxRow row : outboxRows) {
			DomainEvent event = eventSerializer.deserialize(row.eventType(), row.payload());
			boolean applied = ledgerProjector.project(row.eventId(), event, row.createdAt());
			assertThat(applied).isTrue();

			assertThat(ledgerQuery.totalDebitMinusCreditByCurrency().values())
					.allSatisfy(diff -> assertThat(diff).isEqualTo(BigInteger.ZERO));
			assertThat(ledgerQuery.unbalancedJournals()).isEmpty();
			long walletsSum = ledgerQuery.accountNetCreditMinusDebit(walletA.toString())
					+ ledgerQuery.accountNetCreditMinusDebit(walletB.toString())
					+ ledgerQuery.accountNetCreditMinusDebit(walletC.toString());
			long clearingDelta = ledgerQuery.accountNetCreditMinusDebit("2020") - clearingBefore;
			assertThat(ledgerQuery.accountNetDebitMinusCredit("1010") - settlementBefore)
					.isEqualTo(walletsSum + clearingDelta);
		}

		// Verify 12 monetary events created 24 journal_lines and preserved outbox.created_at
		List<UUID> eventIds = outboxRows.stream().map(WalletOutboxRow::eventId).toList();
		Integer scopedLines = jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_lines WHERE journal_id = ANY(?)",
				Integer.class,
				(Object) eventIds.toArray(UUID[]::new));
		assertThat(scopedLines).isEqualTo(24);

		Integer mismatchedTimestamps = jdbc.queryForObject("""
				SELECT COUNT(*)
				FROM journal_lines jl
				JOIN outbox o ON o.event_id = jl.journal_id
				WHERE jl.journal_id = ANY(?) AND jl.occurred_at <> o.created_at
				""", Integer.class, (Object) eventIds.toArray(UUID[]::new));
		assertThat(mismatchedTimestamps).isZero();

		// 8. Second pass redelivery is 100% idempotent
		for (WalletOutboxRow row : outboxRows) {
			DomainEvent event = eventSerializer.deserialize(row.eventType(), row.payload());
			assertThat(ledgerProjector.project(row.eventId(), event, row.createdAt())).isFalse();
		}

		// 9. Final terminal accounting invariants match replayed Wallet aggregates
		long expectedA = walletRepository.load(walletA).orElseThrow().balance().amount();
		long expectedB = walletRepository.load(walletB).orElseThrow().balance().amount();
		long expectedC = walletRepository.load(walletC).orElseThrow().balance().amount();
		assertThat(expectedA).isEqualTo(3_400_000L);
		assertThat(expectedB).isEqualTo(600_000L);
		assertThat(expectedC).isZero();

		assertThat(ledgerQuery.accountNetCreditMinusDebit("2020") - clearingBefore).isZero();
		assertThat(ledgerQuery.accountNetDebitMinusCredit("1010") - settlementBefore)
				.isEqualTo(expectedA + expectedB + expectedC);
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletA.toString())).isEqualTo(expectedA);
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletB.toString())).isEqualTo(expectedB);
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletC.toString())).isEqualTo(expectedC);
	}

	@Test
	void midSagaDebitedStateHoldsClearingBalanceAndZeroesUponCompletion() {
		long settlementBefore = ledgerQuery.accountNetDebitMinusCredit("1010");
		long clearingBefore = ledgerQuery.accountNetCreditMinusDebit("2020");

		UUID walletA = walletHandler.openWallet(UUID.randomUUID(), Currency.VND);
		UUID walletB = walletHandler.openWallet(UUID.randomUUID(), Currency.VND);
		Set<UUID> scopedWallets = Set.of(walletA, walletB);

		assertThat(depositHandler.deposit(UUID.randomUUID(), walletA, Money.vnd(1_000_000L),
				"DEP-MID-A-" + UUID.randomUUID())).isEqualTo(DepositStatus.CONFIRMED);

		UUID transferId = UUID.randomUUID();
		seedDebitedTransfer(transferId, walletA, walletB, Money.vnd(400_000L));

		for (WalletOutboxRow row : loadWalletOutboxRows(scopedWallets)) {
			DomainEvent event = eventSerializer.deserialize(row.eventType(), row.payload());
			ledgerProjector.project(row.eventId(), event, row.createdAt());
		}

		assertThat(ledgerQuery.accountNetCreditMinusDebit("2020") - clearingBefore).isEqualTo(400_000L);
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletA.toString())).isEqualTo(600_000L);
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletB.toString())).isZero();
		assertThat(ledgerQuery.accountNetDebitMinusCredit("1010") - settlementBefore).isEqualTo(1_000_000L);

		Transfer completed = orchestrator.resume(transferId, 0, 3);
		assertThat(completed.status()).isEqualTo(TransferStatus.COMPLETED);

		int newlyApplied = 0;
		for (WalletOutboxRow row : loadWalletOutboxRows(scopedWallets)) {
			DomainEvent event = eventSerializer.deserialize(row.eventType(), row.payload());
			if (ledgerProjector.project(row.eventId(), event, row.createdAt())) {
				newlyApplied++;
			}
		}
		assertThat(newlyApplied).isEqualTo(1);
		assertThat(ledgerQuery.accountNetCreditMinusDebit("2020") - clearingBefore).isZero();
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletA.toString())).isEqualTo(600_000L);
		assertThat(ledgerQuery.accountNetCreditMinusDebit(walletB.toString())).isEqualTo(400_000L);
		assertThat(ledgerQuery.accountNetDebitMinusCredit("1010") - settlementBefore).isEqualTo(1_000_000L);
	}

	private void seedDebitedTransfer(UUID transferId, UUID sourceWalletId, UUID destWalletId, Money amount) {
		tx.executeWithoutResult(status -> {
			sagaStateStore.insertInitiated(transferId, sourceWalletId, destWalletId, amount,
					TransferType.STANDARD, null, TransferSagaOrchestrator.MAX_DAILY_OUTGOING_VND);
			Transfer initiated = Transfer.initiate(transferId, sourceWalletId, destWalletId, amount,
					TransferType.STANDARD, null);
			transferRepository.save(initiated);
		});
		walletHandler.debit(sourceWalletId, transferId, amount, TRANSFER_CLEARING, AccountType.CLEARING);
		tx.executeWithoutResult(status -> {
			Transfer latest = transferRepository.load(transferId).orElseThrow();
			latest.markDebitCompleted();
			transferRepository.save(latest);
			sagaStateStore.updateStatus(transferId, TransferStatus.DEBITED, null);
		});
	}

	private List<WalletOutboxRow> loadWalletOutboxRows(Set<UUID> walletIds) {
		return jdbc.query("""
				SELECT id, event_id, aggregate_id, event_type, payload::text AS payload, created_at
				FROM outbox
				WHERE aggregate_type = 'Wallet'
				  AND aggregate_id = ANY(?)
				ORDER BY id
				""",
				(rs, rowNum) -> new WalletOutboxRow(
						rs.getLong("id"),
						rs.getObject("event_id", UUID.class),
						rs.getObject("aggregate_id", UUID.class),
						rs.getString("event_type"),
						rs.getString("payload"),
						rs.getObject("created_at", OffsetDateTime.class).toInstant()),
				(Object) walletIds.toArray(UUID[]::new));
	}
}
