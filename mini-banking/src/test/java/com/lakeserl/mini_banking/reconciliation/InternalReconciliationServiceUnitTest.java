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

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.ClearingTxNet;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.DailyBalanceDrift;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.TxCurrencyKey;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletBalanceRow;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletEventSummary;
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
		when(ledgerQuery.glAccountNetCreditMinusDebitByTransactions(anyString(), anyCollection())).thenReturn(Map.of());
		when(sagaStateStore.findStaleInFlightClearingSagas(any())).thenReturn(List.of());
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of());
		when(queryRepository.findBalancesBatch(any(), eq(InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE)))
				.thenReturn(List.of());
		when(queryRepository.findWalletEventSummariesBatch(any(), eq(InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE)))
				.thenReturn(List.of());
		when(queryRepository.findBalancesByIds(anyCollection())).thenReturn(Map.of());
		when(queryRepository.findExistingWalletIdsInEvents(anyCollection())).thenReturn(Set.of());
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
		when(ledgerQuery.findStaleNonZeroClearingTransactions(ChartOfAccounts.TRANSFER_CLEARING, NOW.minusSeconds(300)))
				.thenReturn(List.of(new ClearingTxNet(inFlightTx, 100_000L, oldTime)));
		when(sagaStateStore.findStaleInFlightClearingSagas(NOW.minusSeconds(300)))
				.thenReturn(List.of(new InFlightClearingSaga(inFlightTx, 100_000L, TransferStatus.DEBITED, oldTime)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(inFlightTx,
				sagaSummary(inFlightTx, 100_000L, TransferStatus.DEBITED, oldTime)));
		when(ledgerQuery.glAccountNetCreditMinusDebitByTransactions(eq(ChartOfAccounts.TRANSFER_CLEARING), anyCollection()))
				.thenReturn(Map.of(new TxCurrencyKey(inFlightTx, "VND"), BigInteger.valueOf(100_000L)));
		when(queryRepository.findWalletEventSummariesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(new WalletEventSummary(walletId, 2L, NOW)));
		when(queryRepository.findBalancesByIds(anyCollection()))
				.thenReturn(Map.of(walletId, new WalletBalanceRow(walletId, ownerId, "VND", 0L, "ACTIVE", 1L, NOW)));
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
		when(ledgerQuery.findStaleNonZeroClearingTransactions(ChartOfAccounts.TRANSFER_CLEARING, NOW.minusSeconds(300)))
				.thenReturn(List.of(new ClearingTxNet(staleLedgerTx, 50_000L, oldTime)));
		// Direction B: stale DEBITED saga whose ledger debit was lost (.DLT -> ledger net 0 != 80k)
		when(sagaStateStore.findStaleInFlightClearingSagas(NOW.minusSeconds(300)))
				.thenReturn(List.of(new InFlightClearingSaga(missingLedgerSagaTx, 80_000L, TransferStatus.DEBITED, oldTime)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(
				staleLedgerTx, sagaSummary(staleLedgerTx, 50_000L, TransferStatus.COMPLETED, oldTime),
				missingLedgerSagaTx, sagaSummary(missingLedgerSagaTx, 80_000L, TransferStatus.DEBITED, oldTime)));
		when(ledgerQuery.glAccountNetCreditMinusDebitByTransactions(eq(ChartOfAccounts.TRANSFER_CLEARING), anyCollection()))
				.thenReturn(Map.of(new TxCurrencyKey(staleLedgerTx, "VND"), BigInteger.valueOf(50_000L)));
		when(queryRepository.findWalletEventSummariesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(new WalletEventSummary(walletId, 2L, NOW)));
		when(queryRepository.findBalancesByIds(anyCollection()))
				.thenReturn(Map.of(walletId, new WalletBalanceRow(walletId, ownerId, "VND", 400_000L, "ACTIVE", 2L, NOW)));
		when(walletRepository.load(walletId)).thenReturn(Optional.of(replayed));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.issuesOpened()).isEqualTo(5);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.INVARIANT_VIOLATION),
				eq("INVARIANT_VIOLATION:GLOBAL"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.INVARIANT_VIOLATION),
				eq("INVARIANT_VIOLATION:TX:" + badTxId), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + staleLedgerTx + ":VND"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + missingLedgerSagaTx + ":VND"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + walletId), anyString(), eq(NOW));
		verify(walletRepository, never()).save(any());
	}

	@Test
	void autoResolvesOpenClearingIssueOnlyWhenExplicitlyConfirmedCleanNeverWhenMaskedByGrace() {
		UUID cleanLegacyTx = UUID.randomUUID();
		UUID cleanUsdTx = UUID.randomUUID();
		UUID stillBrokenButFreshTx = UUID.randomUUID();
		String cleanLegacyKey = "CLEARING_NON_ZERO:TX:" + cleanLegacyTx;
		String cleanUsdKey = "CLEARING_NON_ZERO:TX:" + cleanUsdTx + ":USD";
		String stillBrokenKey = "CLEARING_NON_ZERO:TX:" + stillBrokenButFreshTx + ":VND";

		when(issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.CLEARING_NON_ZERO))
				.thenReturn(List.of(cleanLegacyKey, cleanUsdKey, stillBrokenKey));
		// Neither tx appears in stale query (stillBrokenButFreshTx had a fresh ledger entry pushing MAX(occurred_at) inside grace)
		when(ledgerQuery.glAccountNetCreditMinusDebitByTransactions(eq(ChartOfAccounts.TRANSFER_CLEARING), anyCollection()))
				.thenReturn(Map.of(new TxCurrencyKey(stillBrokenButFreshTx, "VND"), BigInteger.valueOf(25_000L)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(
				cleanLegacyTx, sagaSummary(cleanLegacyTx, 10_000L, TransferStatus.COMPLETED, NOW.minusSeconds(10)),
				cleanUsdTx, sagaSummary(cleanUsdTx, 5_000L, Currency.USD, TransferStatus.COMPLETED, NOW.minusSeconds(10)),
				stillBrokenButFreshTx, sagaSummary(stillBrokenButFreshTx, 25_000L, TransferStatus.COMPLETED, NOW.minusSeconds(10))));

		service.run();

		verify(issueRepository).resolveOpenByDedupeKey(eq(cleanLegacyKey),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository).resolveOpenByDedupeKey(eq(cleanUsdKey),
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

		when(queryRepository.findWalletEventSummariesBatch(null, 2)).thenReturn(List.of(
				new WalletEventSummary(w1, 1L, NOW),
				new WalletEventSummary(w2, 1L, NOW)));
		when(queryRepository.findWalletEventSummariesBatch(w2, 2)).thenReturn(List.of(
				new WalletEventSummary(w3, 2L, NOW)));
		when(queryRepository.findBalancesByIds(List.of(w1, w2))).thenReturn(Map.of(
				w1, new WalletBalanceRow(w1, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				w2, new WalletBalanceRow(w2, owner, "VND", 0L, "ACTIVE", 1L, NOW)));
		when(queryRepository.findBalancesByIds(List.of(w3))).thenReturn(Map.of(
				w3, new WalletBalanceRow(w3, owner, "VND", 99_000L, "ACTIVE", 2L, NOW)));
		when(queryRepository.findBalancesBatch(null, 2)).thenReturn(List.of());

		when(walletRepository.load(w1)).thenReturn(Optional.of(wallet1));
		when(walletRepository.load(w2)).thenReturn(Optional.of(wallet2));
		when(walletRepository.load(w3)).thenReturn(Optional.of(wallet3));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = pagedService.run();

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(queryRepository, never()).findAllBalances();
		verify(queryRepository).findWalletEventSummariesBatch(null, 2);
		verify(queryRepository).findWalletEventSummariesBatch(w2, 2);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + w3), anyString(), eq(NOW));
	}

	@Test
	void detectsMissingInProjectionLagPastGraceVersionAheadFieldDriftAndOrphanRowAndAutoResolvesOnlyCleanWallets() {
		UUID owner = UUID.randomUUID();
		UUID wMissingFresh = UUID.fromString("00000000-0000-0000-0000-000000000010");
		UUID wMissingStale = UUID.fromString("00000000-0000-0000-0000-000000000011");
		UUID wLagFresh = UUID.fromString("00000000-0000-0000-0000-000000000012");
		UUID wLagStale = UUID.fromString("00000000-0000-0000-0000-000000000013");
		UUID wAhead = UUID.fromString("00000000-0000-0000-0000-000000000014");
		UUID wStatusDrift = UUID.fromString("00000000-0000-0000-0000-000000000015");
		UUID wClean = UUID.fromString("00000000-0000-0000-0000-000000000016");
		UUID wOrphan = UUID.fromString("00000000-0000-0000-0000-000000000099");

		Instant fresh = NOW.minusSeconds(60);
		Instant stale = NOW.minusSeconds(400);

		Wallet replayedLocked = Wallet.open(wStatusDrift, owner, Currency.VND);
		replayedLocked.lock("fraud");
		replayedLocked.markCommitted();
		Wallet replayedClean = Wallet.open(wClean, owner, Currency.VND);
		replayedClean.markCommitted();

		when(queryRepository.findWalletEventSummariesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(
						new WalletEventSummary(wMissingFresh, 1L, fresh),
						new WalletEventSummary(wMissingStale, 1L, stale),
						new WalletEventSummary(wLagFresh, 2L, fresh),
						new WalletEventSummary(wLagStale, 2L, stale),
						new WalletEventSummary(wAhead, 2L, fresh),
						new WalletEventSummary(wStatusDrift, 2L, stale),
						new WalletEventSummary(wClean, 1L, stale)));
		when(queryRepository.findBalancesByIds(anyCollection())).thenReturn(Map.of(
				wLagFresh, new WalletBalanceRow(wLagFresh, owner, "VND", 0L, "ACTIVE", 1L, fresh),
				wLagStale, new WalletBalanceRow(wLagStale, owner, "VND", 0L, "ACTIVE", 1L, stale),
				wAhead, new WalletBalanceRow(wAhead, owner, "VND", 0L, "ACTIVE", 3L, fresh),
				wStatusDrift, new WalletBalanceRow(wStatusDrift, owner, "VND", 0L, "ACTIVE", 2L, stale),
				wClean, new WalletBalanceRow(wClean, owner, "VND", 0L, "ACTIVE", 1L, stale)));
		when(walletRepository.load(wStatusDrift)).thenReturn(Optional.of(replayedLocked));
		when(walletRepository.load(wClean)).thenReturn(Optional.of(replayedClean));

		when(queryRepository.findBalancesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(
						new WalletBalanceRow(wClean, owner, "VND", 0L, "ACTIVE", 1L, stale),
						new WalletBalanceRow(wOrphan, owner, "VND", 10_000L, "ACTIVE", 1L, stale)));
		when(queryRepository.findExistingWalletIdsInEvents(anyCollection())).thenReturn(Set.of());
		when(issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.BALANCE_MISMATCH))
				.thenReturn(List.of("BALANCE_MISMATCH:" + wClean, "BALANCE_MISMATCH:" + wLagFresh));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.issuesOpened()).isEqualTo(5);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wMissingStale), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wLagStale), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wAhead), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wStatusDrift), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wOrphan), anyString(), eq(NOW));
		verify(issueRepository, never()).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wMissingFresh), anyString(), any());
		verify(issueRepository, never()).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wLagFresh), anyString(), any());
		verify(issueRepository).resolveOpenByDedupeKey(eq("BALANCE_MISMATCH:" + wClean),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository, never()).resolveOpenByDedupeKey(eq("BALANCE_MISMATCH:" + wLagFresh),
				anyString(), anyString(), any());
	}

	@Test
	void detectsOwnerIdAndCurrencyDriftOnMatchedVersion() {
		UUID owner = UUID.randomUUID();
		UUID otherOwner = UUID.randomUUID();
		UUID wOwnerDrift = UUID.fromString("00000000-0000-0000-0000-000000000021");
		UUID wCurrencyDrift = UUID.fromString("00000000-0000-0000-0000-000000000022");

		Wallet replayed1 = Wallet.open(wOwnerDrift, owner, Currency.VND);
		replayed1.markCommitted();
		Wallet replayed2 = Wallet.open(wCurrencyDrift, owner, Currency.VND);
		replayed2.markCommitted();

		when(queryRepository.findWalletEventSummariesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(
						new WalletEventSummary(wOwnerDrift, 1L, NOW),
						new WalletEventSummary(wCurrencyDrift, 1L, NOW)));
		when(queryRepository.findBalancesByIds(anyCollection())).thenReturn(Map.of(
				wOwnerDrift, new WalletBalanceRow(wOwnerDrift, otherOwner, "VND", 0L, "ACTIVE", 1L, NOW),
				wCurrencyDrift, new WalletBalanceRow(wCurrencyDrift, owner, "USD", 0L, "ACTIVE", 1L, NOW)));
		when(walletRepository.load(wOwnerDrift)).thenReturn(Optional.of(replayed1));
		when(walletRepository.load(wCurrencyDrift)).thenReturn(Optional.of(replayed2));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		assertThat(service.run().issuesOpened()).isEqualTo(2);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wOwnerDrift), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wCurrencyDrift), anyString(), eq(NOW));
	}

	@Test
	@SuppressWarnings("unchecked")
	void runsProjectionReadsInsideRepeatableReadReadOnlyRequiresNewTxAndWritesAfterTxCloses() {
		AtomicBoolean inReadOnlyTx = new AtomicBoolean(false);
		AtomicReference<TransactionDefinition> capturedDef = new AtomicReference<>();
		AtomicBoolean readsSawActiveTx = new AtomicBoolean(false);
		AtomicBoolean openWriteSawActiveTx = new AtomicBoolean(true);
		AtomicBoolean resolveWriteSawActiveTx = new AtomicBoolean(true);

		PlatformTransactionManager txManager = new PlatformTransactionManager() {
			@Override
			public TransactionStatus getTransaction(TransactionDefinition definition) {
				capturedDef.set(definition);
				inReadOnlyTx.set(true);
				return new SimpleTransactionStatus();
			}

			@Override
			public void commit(TransactionStatus status) {
				inReadOnlyTx.set(false);
			}

			@Override
			public void rollback(TransactionStatus status) {
				inReadOnlyTx.set(false);
			}
		};
		ObjectProvider<PlatformTransactionManager> txProvider = mock(ObjectProvider.class);
		when(txProvider.getIfAvailable()).thenReturn(txManager);

		InternalReconciliationService txService = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				Clock.fixed(NOW, ZoneOffset.UTC), false,
				InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE,
				300L, 300L, 300L, 5000, 60_000L, null, txProvider);

		UUID owner = UUID.randomUUID();
		UUID wDirty = UUID.fromString("00000000-0000-0000-0000-000000000031");
		UUID wClean = UUID.fromString("00000000-0000-0000-0000-000000000032");
		Wallet replayedClean = Wallet.open(wClean, owner, Currency.VND);
		replayedClean.markCommitted();

		when(queryRepository.findWalletEventSummariesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenAnswer(inv -> {
					readsSawActiveTx.set(inReadOnlyTx.get());
					return List.of(
							new WalletEventSummary(wDirty, 1L, NOW.minusSeconds(400)),
							new WalletEventSummary(wClean, 1L, NOW.minusSeconds(400)));
				});
		when(queryRepository.findBalancesByIds(anyCollection())).thenReturn(Map.of(
				wClean, new WalletBalanceRow(wClean, owner, "VND", 0L, "ACTIVE", 1L, NOW)));
		when(walletRepository.load(wClean)).thenAnswer(inv -> {
			assertThat(inReadOnlyTx.get()).isTrue();
			return Optional.of(replayedClean);
		});
		when(issueRepository.openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH), eq("BALANCE_MISMATCH:" + wDirty),
				anyString(), eq(NOW))).thenAnswer(inv -> {
					openWriteSawActiveTx.set(inReadOnlyTx.get());
					return true;
				});
		when(issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.BALANCE_MISMATCH))
				.thenReturn(List.of("BALANCE_MISMATCH:" + wClean));
		when(issueRepository.resolveOpenByDedupeKey(eq("BALANCE_MISMATCH:" + wClean),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW))).thenAnswer(inv -> {
					resolveWriteSawActiveTx.set(inReadOnlyTx.get());
					return true;
				});

		assertThat(txService.run().issuesOpened()).isEqualTo(1);
		assertThat(capturedDef.get()).isNotNull();
		assertThat(capturedDef.get().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		assertThat(capturedDef.get().getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		assertThat(capturedDef.get().isReadOnly()).isTrue();
		assertThat(readsSawActiveTx.get()).isTrue();
		assertThat(openWriteSawActiveTx.get()).isFalse();
		assertThat(resolveWriteSawActiveTx.get()).isFalse();
	}

	@Test
	void respectsMaxWalletsPerRunAndMaxDurationMsBoundsAndNeverAutoResolvesUncheckedWallets() {
		UUID owner = UUID.randomUUID();
		UUID w1 = UUID.fromString("00000000-0000-0000-0000-000000000041");
		UUID w2 = UUID.fromString("00000000-0000-0000-0000-000000000042");
		UUID w3 = UUID.fromString("00000000-0000-0000-0000-000000000043");
		Wallet wallet1 = Wallet.open(w1, owner, Currency.VND);
		wallet1.markCommitted();
		Wallet wallet2 = Wallet.open(w2, owner, Currency.VND);
		wallet2.markCommitted();

		// Case 1: maxWalletsPerRun = 2 truncates before w3; w1 auto-resolves, w3 does NOT auto-resolve
		InternalReconciliationService cappedService = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				Clock.fixed(NOW, ZoneOffset.UTC), false, 2, 300L, 300L, 300L, 2, 60_000L, null, null);

		when(queryRepository.findWalletEventSummariesBatch(null, 2)).thenReturn(List.of(
				new WalletEventSummary(w1, 1L, NOW),
				new WalletEventSummary(w2, 1L, NOW)));
		when(queryRepository.findBalancesByIds(List.of(w1, w2))).thenReturn(Map.of(
				w1, new WalletBalanceRow(w1, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				w2, new WalletBalanceRow(w2, owner, "VND", 0L, "ACTIVE", 1L, NOW)));
		when(walletRepository.load(w1)).thenReturn(Optional.of(wallet1));
		when(walletRepository.load(w2)).thenReturn(Optional.of(wallet2));
		when(issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.BALANCE_MISMATCH))
				.thenReturn(List.of("BALANCE_MISMATCH:" + w1, "BALANCE_MISMATCH:" + w3));

		cappedService.run();

		verify(queryRepository, never()).findWalletEventSummariesBatch(w2, 2);
		verify(issueRepository).resolveOpenByDedupeKey(eq("BALANCE_MISMATCH:" + w1),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository, never()).resolveOpenByDedupeKey(eq("BALANCE_MISMATCH:" + w3),
				anyString(), anyString(), any());

		// Case 2: maxDurationMs = 50 truncates on second clock tick before scanning second batch
		AtomicInteger tick = new AtomicInteger(0);
		Clock advancingClock = new Clock() {
			@Override
			public ZoneId getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				int step = tick.getAndIncrement();
				// Calls: 0=run() checkedAt, 1=auditStartedAt, 2=batch1 check, 3=w1 check, 4=w2 check -> jump +100ms
				return step < 4 ? NOW : NOW.plusMillis(100);
			}
		};
		InternalReconciliationService timeBoundedService = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				advancingClock, false, 2, 300L, 300L, 300L, 5000, 50L, null, null);
		timeBoundedService.run();
		verify(queryRepository, never()).findWalletEventSummariesBatch(w2, 2);
	}

	@Test
	void orphanScanUsesFullBatchSizeEvenWhenRemainingBudgetIsSmall() {
		UUID owner = UUID.randomUUID();
		UUID w1 = UUID.fromString("00000000-0000-0000-0000-000000000051");
		UUID w2 = UUID.fromString("00000000-0000-0000-0000-000000000052");
		UUID w3 = UUID.fromString("00000000-0000-0000-0000-000000000053");
		UUID w4 = UUID.fromString("00000000-0000-0000-0000-000000000054");

		Wallet wallet1 = Wallet.open(w1, owner, Currency.VND);
		wallet1.markCommitted();
		Wallet wallet2 = Wallet.open(w2, owner, Currency.VND);
		wallet2.markCommitted();
		Wallet wallet3 = Wallet.open(w3, owner, Currency.VND);
		wallet3.markCommitted();
		Wallet wallet4 = Wallet.open(w4, owner, Currency.VND);
		wallet4.markCommitted();

		// maxWalletsPerRun = 5, walletBatchSize = 500, 4 wallets in Pass 1 -> remaining = 1; Pass 2 MUST still fetch 500, not 1!
		InternalReconciliationService nearCapService = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				Clock.fixed(NOW, ZoneOffset.UTC), false, 500, 300L, 300L, 300L, 5, 60_000L, null, null);

		when(queryRepository.findWalletEventSummariesBatch(null, 5)).thenReturn(List.of(
				new WalletEventSummary(w1, 1L, NOW),
				new WalletEventSummary(w2, 1L, NOW),
				new WalletEventSummary(w3, 1L, NOW),
				new WalletEventSummary(w4, 1L, NOW)));
		when(queryRepository.findBalancesByIds(List.of(w1, w2, w3, w4))).thenReturn(Map.of(
				w1, new WalletBalanceRow(w1, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				w2, new WalletBalanceRow(w2, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				w3, new WalletBalanceRow(w3, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				w4, new WalletBalanceRow(w4, owner, "VND", 0L, "ACTIVE", 1L, NOW)));
		when(walletRepository.load(w1)).thenReturn(Optional.of(wallet1));
		when(walletRepository.load(w2)).thenReturn(Optional.of(wallet2));
		when(walletRepository.load(w3)).thenReturn(Optional.of(wallet3));
		when(walletRepository.load(w4)).thenReturn(Optional.of(wallet4));
		when(queryRepository.findBalancesBatch(null, 500)).thenReturn(List.of(
				new WalletBalanceRow(w1, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				new WalletBalanceRow(w2, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				new WalletBalanceRow(w3, owner, "VND", 0L, "ACTIVE", 1L, NOW),
				new WalletBalanceRow(w4, owner, "VND", 0L, "ACTIVE", 1L, NOW)));

		nearCapService.run();

		verify(queryRepository).findBalancesBatch(null, 500);
		verify(queryRepository, never()).findBalancesBatch(any(), eq(1));
	}

	@Test
	void recordsReconciliationIssuesOpenedMetricInMeterRegistry() {
		io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
				new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		@SuppressWarnings("unchecked")
		ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterProvider = mock(ObjectProvider.class);
		when(meterProvider.getIfAvailable(any())).thenReturn(registry);

		InternalReconciliationService metered = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				Clock.fixed(NOW, ZoneOffset.UTC), false, 500, 300L, 300L, 300L, 5000, 60_000L,
				null, null, meterProvider);
		when(ledgerQuery.totalDebitMinusCredit()).thenReturn(1000L);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		metered.run();

		assertThat(registry.get("mini_banking.reconciliation.issues_opened")
				.tag("type", "internal").counter().count()).isEqualTo(1.0);
	}

	@Test
	void skipsClearingIssueWhenCompletedOrReversedSagaUpdatedWithinGraceWindow() {
		UUID txCompletedRecent = UUID.randomUUID();
		UUID txReversedRecent = UUID.randomUUID();
		UUID txCompletedStale = UUID.randomUUID();
		Instant stale = NOW.minusSeconds(400);
		Instant recent = NOW.minusSeconds(5);

		when(ledgerQuery.findStaleNonZeroClearingTransactions(anyString(), any())).thenReturn(List.of(
				new ClearingTxNet(txCompletedRecent, 100_000L, stale),
				new ClearingTxNet(txReversedRecent, 50_000L, stale),
				new ClearingTxNet(txCompletedStale, 75_000L, stale)));
		when(ledgerQuery.glAccountNetCreditMinusDebitByTransactions(anyString(), anyCollection())).thenReturn(Map.of(
				new TxCurrencyKey(txCompletedRecent, "VND"), BigInteger.valueOf(100_000L),
				new TxCurrencyKey(txReversedRecent, "VND"), BigInteger.valueOf(50_000L),
				new TxCurrencyKey(txCompletedStale, "VND"), BigInteger.valueOf(75_000L)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(
				txCompletedRecent, sagaSummary(txCompletedRecent, 100_000L, TransferStatus.COMPLETED, recent),
				txReversedRecent, sagaSummary(txReversedRecent, 50_000L, TransferStatus.REVERSED, recent),
				txCompletedStale, sagaSummary(txCompletedStale, 75_000L, TransferStatus.COMPLETED, stale)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + txCompletedStale + ":VND"), anyString(), eq(NOW));
		verify(issueRepository, never()).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + txCompletedRecent + ":VND"), anyString(), any());
		verify(issueRepository, never()).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + txReversedRecent + ":VND"), anyString(), any());
	}

	@Test
	void detectsClearingCurrencyMismatchAndDailyBalanceLineCountDrift() {
		UUID mismatchTx = UUID.randomUUID();
		Instant stale = NOW.minusSeconds(600);

		when(ledgerQuery.findStaleNonZeroClearingTransactions(ChartOfAccounts.TRANSFER_CLEARING, NOW.minusSeconds(300)))
				.thenReturn(List.of(new ClearingTxNet(mismatchTx, "USD", BigInteger.valueOf(5_000L), stale)));
		when(sagaStateStore.findStaleInFlightClearingSagas(NOW.minusSeconds(300)))
				.thenReturn(List.of(new InFlightClearingSaga(mismatchTx, 5_000L, Currency.VND, TransferStatus.DEBITED, stale)));
		when(ledgerQuery.glAccountNetCreditMinusDebitByTransactions(eq(ChartOfAccounts.TRANSFER_CLEARING), anyCollection()))
				.thenReturn(Map.of(new TxCurrencyKey(mismatchTx, "USD"), BigInteger.valueOf(5_000L)));
		when(sagaStateStore.findByIds(anyCollection())).thenReturn(Map.of(
				mismatchTx, sagaSummary(mismatchTx, 5_000L, Currency.VND, TransferStatus.DEBITED, stale)));
		when(ledgerQuery.findGlDailyBalanceMismatches()).thenReturn(List.of(
				new DailyBalanceDrift("2010", "VND", LocalDate.of(2026, 11, 21),
						BigInteger.valueOf(100_000L), BigInteger.valueOf(100_000L),
						BigInteger.valueOf(100_000L), BigInteger.valueOf(100_000L),
						3L, 2L)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.issuesOpened()).isEqualTo(3);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + mismatchTx + ":USD"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.CLEARING_NON_ZERO),
				eq("CLEARING_NON_ZERO:TX:" + mismatchTx + ":VND"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.INVARIANT_VIOLATION),
				eq("GL_DAILY_PARITY:2010:VND:2026-11-21"),
				org.mockito.ArgumentMatchers.argThat(json -> json.contains("\"linesCount\"") && json.contains("\"dailyCount\"")),
				eq(NOW));
	}

	@Test
	void detectsMissingOrLaggedProjectionOnActiveWalletUsingFirstUnprojectedEventOccurredAt() {
		UUID owner = UUID.randomUUID();
		UUID wMissingActive = UUID.fromString("00000000-0000-0000-0000-000000000051");
		UUID wLagActive = UUID.fromString("00000000-0000-0000-0000-000000000052");
		UUID wFreshLag = UUID.fromString("00000000-0000-0000-0000-000000000053");
		Instant fresh = NOW.minusSeconds(30);
		Instant veryOld = NOW.minusSeconds(3600);

		when(queryRepository.findWalletEventSummariesBatch(null, InternalReconciliationService.DEFAULT_WALLET_BATCH_SIZE))
				.thenReturn(List.of(
						new WalletEventSummary(wMissingActive, 500L, fresh),
						new WalletEventSummary(wLagActive, 500L, fresh),
						new WalletEventSummary(wFreshLag, 500L, fresh)));
		when(queryRepository.findBalancesByIds(anyCollection())).thenReturn(Map.of(
				wLagActive, new WalletBalanceRow(wLagActive, owner, "VND", 0L, "ACTIVE", 10L, veryOld),
				wFreshLag, new WalletBalanceRow(wFreshLag, owner, "VND", 0L, "ACTIVE", 499L, fresh)));
		when(queryRepository.findFirstUnprojectedWalletEvents(Map.of(
				wMissingActive, 0L,
				wLagActive, 10L,
				wFreshLag, 499L)))
				.thenReturn(Map.of(
						wMissingActive, new QueryRepository.FirstUnprojectedWalletEvent(wMissingActive, 1L, veryOld),
						wLagActive, new QueryRepository.FirstUnprojectedWalletEvent(wLagActive, 11L, veryOld),
						wFreshLag, new QueryRepository.FirstUnprojectedWalletEvent(wFreshLag, 500L, fresh)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		InternalReconciliationService.ReconciliationRunResult result = service.run();

		assertThat(result.issuesOpened()).isEqualTo(2);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wMissingActive), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wLagActive), anyString(), eq(NOW));
		verify(issueRepository, never()).openIfAbsent(eq(ReconciliationIssueType.BALANCE_MISMATCH),
				eq("BALANCE_MISMATCH:" + wFreshLag), anyString(), any());
	}

	private static TransferSagaSummary sagaSummary(UUID id, long amount, TransferStatus status, Instant ts) {
		return sagaSummary(id, amount, Currency.VND, status, ts);
	}

	private static TransferSagaSummary sagaSummary(UUID id, long amount, Currency currency, TransferStatus status, Instant ts) {
		return new TransferSagaSummary(id, UUID.randomUUID(), UUID.randomUUID(), amount, currency,
				TransferType.STANDARD, null, status, 0, null, ts, ts);
	}
}
