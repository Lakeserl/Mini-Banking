package com.lakeserl.mini_banking.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.ClearingTxNet;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletBalanceRow;
import com.lakeserl.mini_banking.query.rebuild.ProjectionRebuildService;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.transfer.domain.TransferStatus;
import com.lakeserl.mini_banking.transfer.domain.TransferType;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore.InFlightClearingSaga;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore.TransferSagaSummary;
import com.lakeserl.mini_banking.wallet.domain.Wallet;
import com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository;

class InternalReconciliationServiceUnitTest {

	private static final Instant NOW = Instant.parse("2026-11-21T10:00:00Z");

	private LedgerQueryRepository ledgerQuery;
	private TransferSagaStateStore sagaStateStore;
	private QueryRepository queryRepository;
	private WalletRepository walletRepository;
	private ReconciliationIssueRepository issueRepository;
	private InternalReconciliationService service;

	@BeforeEach
	void setUp() {
		ledgerQuery = mock(LedgerQueryRepository.class);
		sagaStateStore = mock(TransferSagaStateStore.class);
		queryRepository = mock(QueryRepository.class);
		walletRepository = mock(WalletRepository.class);
		issueRepository = mock(ReconciliationIssueRepository.class);
		when(ledgerQuery.totalDebitMinusCredit()).thenReturn(0L);
		when(ledgerQuery.unbalancedTransactions()).thenReturn(List.of());
		when(ledgerQuery.findStaleNonZeroClearingTransactions(anyString(), any())).thenReturn(List.of());
		when(ledgerQuery.accountNetCreditMinusDebitByTransactions(anyString(), anyCollection())).thenReturn(Map.of());
		when(sagaStateStore.findStaleInFlightClearingSagas(any())).thenReturn(List.of());
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of());
		when(queryRepository.findBalancesBatch(any(), eq(InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE)))
				.thenReturn(List.of());
		when(issueRepository.findOpenDedupeKeysByType(any())).thenReturn(List.of());
		Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
		service = new InternalReconciliationService(ledgerQuery, sagaStateStore, queryRepository,
				walletRepository, issueRepository, clock);
	}

	@Test
	void cleanSystemOpensZeroIssuesEvenWhenInFlightSagaMatchesClearingAndLagExists() {
		UUID walletId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		UUID inFlightTx = UUID.randomUUID();
		Wallet replayed = Wallet.open(walletId, ownerId, Currency.VND);
		replayed.credit(UUID.randomUUID(), Money.vnd(500_000), "BANK_SETTLEMENT", AccountType.SETTLEMENT);
		replayed.markCommitted();

		Instant oldTime = NOW.minusSeconds(600);
		when(ledgerQuery.findStaleNonZeroClearingTransactions("TRANSFER_CLEARING", NOW.minusSeconds(300)))
				.thenReturn(List.of(new ClearingTxNet(inFlightTx, 100_000L, oldTime)));
		when(sagaStateStore.findStaleInFlightClearingSagas(NOW.minusSeconds(300)))
				.thenReturn(List.of(new InFlightClearingSaga(inFlightTx, 100_000L, TransferStatus.DEBITED, oldTime)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(inFlightTx,
				sagaSummary(inFlightTx, 100_000L, TransferStatus.DEBITED, oldTime)));
		when(ledgerQuery.accountNetCreditMinusDebitByTransactions(eq("TRANSFER_CLEARING"), anyCollection()))
				.thenReturn(Map.of(inFlightTx, 100_000L));
		when(queryRepository.findBalancesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(new WalletBalanceRow(walletId, ownerId, "VND", 0L, "ACTIVE", 1L, NOW)));
		when(walletRepository.load(walletId)).thenReturn(Optional.of(replayed));

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.runType()).isEqualTo("INTERNAL");
		assertThat(result.issuesOpened()).isZero();
		verify(issueRepository, never()).openIfAbsent(any(), anyString(), anyString(), any());
	}

	@Test
	void detectsLedgerInvariantPerTxClearingInBothDirectionsAndBalanceMismatchesWithoutMutatingState() {
		UUID walletId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		UUID badTxId = UUID.randomUUID();
		UUID staleLedgerTx = UUID.randomUUID();
		UUID missingLedgerSagaTx = UUID.randomUUID();
		Instant oldTime = NOW.minusSeconds(600);
		Wallet replayed = Wallet.open(walletId, ownerId, Currency.VND);
		replayed.credit(UUID.randomUUID(), Money.vnd(500_000), "BANK_SETTLEMENT", AccountType.SETTLEMENT);
		replayed.markCommitted();

		when(ledgerQuery.totalDebitMinusCredit()).thenReturn(10_000L);
		when(ledgerQuery.unbalancedTransactions()).thenReturn(List.of(badTxId));
		// Direction A: stale non-zero ledger tx with COMPLETED saga (expected 0 != 50k)
		when(ledgerQuery.findStaleNonZeroClearingTransactions("TRANSFER_CLEARING", NOW.minusSeconds(300)))
				.thenReturn(List.of(new ClearingTxNet(staleLedgerTx, 50_000L, oldTime)));
		// Direction B: stale DEBITED saga whose ledger debit was lost (.DLT -> ledger net 0 != 80k)
		when(sagaStateStore.findStaleInFlightClearingSagas(NOW.minusSeconds(300)))
				.thenReturn(List.of(new InFlightClearingSaga(missingLedgerSagaTx, 80_000L, TransferStatus.DEBITED, oldTime)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(
				staleLedgerTx, sagaSummary(staleLedgerTx, 50_000L, TransferStatus.COMPLETED, oldTime),
				missingLedgerSagaTx, sagaSummary(missingLedgerSagaTx, 80_000L, TransferStatus.DEBITED, oldTime)));
		when(ledgerQuery.accountNetCreditMinusDebitByTransactions(eq("TRANSFER_CLEARING"), anyCollection()))
				.thenReturn(Map.of(staleLedgerTx, 50_000L));
		when(queryRepository.findBalancesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(new WalletBalanceRow(walletId, ownerId, "VND", 400_000L, "ACTIVE", 2L, NOW)));
		when(walletRepository.load(walletId)).thenReturn(Optional.of(replayed));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.issuesOpened()).isEqualTo(5);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.INVARIANT_VIOLATION),
				eq("INVARIANT_VIOLATION:GLOBAL"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.INVARIANT_VIOLATION),
				eq("INVARIANT_VIOLATION:TX:" + badTxId), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + staleLedgerTx), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + missingLedgerSagaTx), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + walletId), anyString(), eq(NOW));
		verify(walletRepository, never()).save(any());
	}

	@Test
	void autoResolvesOpenClearingIssueOnlyWhenExplicitlyConfirmedCleanNeverWhenMaskedByGrace() {
		UUID cleanTx = UUID.randomUUID();
		UUID stillBrokenButFreshTx = UUID.randomUUID();
		String cleanKey = "CLEARING_NON_ZERO:TX:" + cleanTx;
		String stillBrokenKey = "CLEARING_NON_ZERO:TX:" + stillBrokenButFreshTx;

		when(issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.CLEARING_NON_ZERO))
				.thenReturn(List.of(cleanKey, stillBrokenKey));
		// Neither tx appears in stale query (stillBrokenButFreshTx had a fresh ledger entry pushing MAX(occurred_at) inside grace)
		when(ledgerQuery.accountNetCreditMinusDebitByTransactions(eq("TRANSFER_CLEARING"), anyCollection()))
				.thenReturn(Map.of(stillBrokenButFreshTx, 25_000L));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(
				cleanTx, sagaSummary(cleanTx, 10_000L, TransferStatus.COMPLETED, NOW.minusSeconds(10)),
				stillBrokenButFreshTx, sagaSummary(stillBrokenButFreshTx, 25_000L, TransferStatus.COMPLETED, NOW.minusSeconds(10))));

		service.run();

		verify(issueRepository).resolveOpenByDedupeKey(eq(cleanKey),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository, never()).resolveOpenByDedupeKey(eq(stillBrokenKey), anyString(), anyString(), any());
	}

	@Test
	@SuppressWarnings("unchecked")
	void skipsClearingAndProjectionChecksWhileRebuildIsRunningOrWithinPostRebuildCooldown() {
		ProjectionRebuildService rebuildService = mock(ProjectionRebuildService.class);
		ObjectProvider<ProjectionRebuildService> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(rebuildService);

		InternalReconciliationService guardedService = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				Clock.fixed(NOW, ZoneOffset.UTC), false,
				InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE,
				300L, 300L, provider);

		// Case 1: rebuild currently running
		when(rebuildService.isRunning()).thenReturn(true);
		when(rebuildService.lastCompletedAt()).thenReturn(Optional.empty());
		assertThat(guardedService.run().issuesOpened()).isZero();
		verify(ledgerQuery, never()).findStaleNonZeroClearingTransactions(anyString(), any());
		verify(issueRepository, never()).resolveOpenByDedupeKey(anyString(), anyString(), anyString(), any());

		// Case 2: rebuild finished 120s ago (< 300s post-rebuild cooldown)
		when(rebuildService.isRunning()).thenReturn(false);
		when(rebuildService.lastCompletedAt()).thenReturn(Optional.of(NOW.minusSeconds(120)));
		assertThat(guardedService.run().issuesOpened()).isZero();
		verify(ledgerQuery, never()).findStaleNonZeroClearingTransactions(anyString(), any());
		verify(queryRepository, never()).findBalancesBatch(any(), any(Integer.class));
	}

	@Test
	void paginatesWalletBalanceVerificationAcrossMultipleBatches() {
		Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
		InternalReconciliationService pagedService = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock, false, 2);

		UUID w1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
		UUID w2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
		UUID w3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
		UUID owner = UUID.randomUUID();

		Wallet wallet1 = Wallet.open(w1, owner, Currency.VND);
		wallet1.markCommitted();
		Wallet wallet2 = Wallet.open(w2, owner, Currency.VND);
		wallet2.markCommitted();
		Wallet wallet3 = Wallet.open(w3, owner, Currency.VND);
		wallet3.credit(UUID.randomUUID(), Money.vnd(100_000), "BANK_SETTLEMENT", AccountType.SETTLEMENT);
		wallet3.markCommitted();

		when(queryRepository.findBalancesBatch(null, 2)).thenReturn(List.of(
				new WalletBalanceRow(w1, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				new WalletBalanceRow(w2, owner, "VND", 0L, "ACTIVE", 1L, NOW)));
		when(queryRepository.findBalancesBatch(w2, 2)).thenReturn(List.of(
				new WalletBalanceRow(w3, owner, "VND", 99_000L, "ACTIVE", 2L, NOW)));

		when(walletRepository.load(w1)).thenReturn(Optional.of(wallet1));
		when(walletRepository.load(w2)).thenReturn(Optional.of(wallet2));
		when(walletRepository.load(w3)).thenReturn(Optional.of(wallet3));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = pagedService.run();

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(queryRepository, never()).findAllBalances();
		verify(queryRepository).findBalancesBatch(null, 2);
		verify(queryRepository).findBalancesBatch(w2, 2);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + w3), anyString(), eq(NOW));
	}

	private static TransferSagaSummary sagaSummary(UUID id, long amount, TransferStatus status, Instant ts) {
		return new TransferSagaSummary(id, UUID.randomUUID(), UUID.randomUUID(), amount, Currency.VND,
				TransferType.STANDARD, null, status, 0, null, ts, ts);
	}
}
