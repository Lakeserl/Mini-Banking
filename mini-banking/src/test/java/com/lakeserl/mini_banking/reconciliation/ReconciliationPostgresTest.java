package com.lakeserl.mini_banking.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.deposit.command.DepositCommandHandler;
import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.mockbank.InMemoryMockBankGateway;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankStatementEntry;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutStatus;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.VerificationStatus;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.rebuild.ProjectionRebuildService;
import com.lakeserl.mini_banking.reconciliation.ReconciliationIssueRepository.ReconciliationIssue;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore;
import com.lakeserl.mini_banking.wallet.command.WalletCommandHandler;
import com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler;
import com.lakeserl.mini_banking.withdrawal.domain.WithdrawalStatus;
import com.lakeserl.mini_banking.withdrawal.infrastructure.WithdrawalRepository;

@PostgresDataTest
@TestPropertySource(properties = "reconciliation.internal.post-rebuild-grace-seconds=0")
class ReconciliationPostgresTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	WalletCommandHandler walletCommands;

	@Autowired
	WalletRepository walletRepository;

	@Autowired
	DepositCommandHandler depositCommands;

	@Autowired
	WithdrawalCommandHandler withdrawalCommands;

	@Autowired
	WithdrawalRepository withdrawalRepository;

	@Autowired
	ProjectionRebuildService rebuildService;

	@Autowired
	InternalReconciliationService internalReconciliation;

	@Autowired
	BankReconciliationService bankReconciliation;

	@Autowired
	ReconciliationIssueRepository issueRepository;

	@Autowired
	InMemoryMockBankGateway mockBank;

	@Autowired
	LedgerQueryRepository ledgerQuery;

	@Autowired
	JournalPostingService journalPostingService;

	@Autowired
	TransferSagaStateStore sagaStateStore;

	@Autowired
	QueryRepository queryRepository;

	@Autowired
	Clock clock;

	@Autowired
	ObjectProvider<ProjectionRebuildService> rebuildServiceProvider;

	@Autowired
	ObjectProvider<PlatformTransactionManager> txManagerProvider;

	@BeforeEach
	void clean() {
		mockBank.reset();
		jdbc.update("TRUNCATE TABLE reconciliation_issues, transfer_saga_state RESTART IDENTITY");
	}

	@Test
	void internalAndBankReconciliationDetectMismatchesIdempotentlyAndAllowAdminResolve() {
		UUID walletId = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		depositCommands.deposit(UUID.randomUUID(), walletId, Money.vnd(500_000), "RECON-DEP-" + UUID.randomUUID());
		rebuildService.rebuildAll();

		// Run once to establish baseline against any shared-container events from earlier tests
		internalReconciliation.run();
		assertThat(issueRepository.findByStatus(ReconciliationIssueStatus.OPEN, null, 100))
				.noneMatch(i -> i.dedupeKey().equals("BALANCE_MISMATCH:" + walletId));

		// Tamper wallet_balances directly to simulate corrupted projection without touching events
		jdbc.update("""
				UPDATE wallet_balances
				SET balance = balance - 1000, ledger_balance = ledger_balance - 1000, available_balance = available_balance - 1000
				WHERE wallet_id = ?
				""", walletId);
		assertThat(internalReconciliation.run().issuesOpened()).isGreaterThanOrEqualTo(1);
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletId)).hasSize(1);
		// Second run must be idempotent (no duplicate OPEN issue)
		assertThat(internalReconciliation.run().issuesOpened()).isZero();

		// Balance was NOT auto-mutated by reconciliation
		Long stillCorrupted = jdbc.queryForObject("SELECT balance FROM wallet_balances WHERE wallet_id = ?",
				Long.class, walletId);
		assertThat(stillCorrupted).isEqualTo(499_000L);

		// Inject an extra bank statement entry for today in Asia/Ho_Chi_Minh
		Instant now = Instant.now();
		LocalDate todayVn = now.atZone(BankReconciliationService.BANK_ZONE).toLocalDate();
		mockBank.addStatementEntry(new BankStatementEntry(
				"BANK-GHOST-" + UUID.randomUUID(), "DEPOSIT", UUID.randomUUID(), Money.vnd(777_000), "SUCCESS", now));
		assertThat(bankReconciliation.reconcileDate(todayVn).issuesOpened()).isGreaterThanOrEqualTo(1);

		var openIssues = issueRepository.findByStatus(ReconciliationIssueStatus.OPEN, null, 20);
		assertThat(openIssues).hasSizeGreaterThanOrEqualTo(2);

		ReconciliationIssue resolved = issueRepository.resolve(openIssues.getFirst().id(), "admin-uuid",
				"Investigated and rebuilt projection", Instant.now());
		assertThat(resolved.status()).isEqualTo(ReconciliationIssueStatus.RESOLVED);
		assertThat(resolved.resolvedBy()).isEqualTo("admin-uuid");

		rebuildService.rebuildAll();
	}

	@Test
	void pendingWithdrawalLifecycleRespects5mSilence24hEscalationResolvedDedupeAndAutoResolve() {
		UUID walletId = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		depositCommands.deposit(UUID.randomUUID(), walletId, Money.vnd(1_000_000), "RECON-WDR-SEED-" + UUID.randomUUID());
		UUID withdrawalId = UUID.randomUUID();
		Money amount = Money.vnd(300_000);

		mockBank.presetPayout(withdrawalId, PayoutStatus.TIMEOUT);
		assertThat(withdrawalCommands.withdraw(withdrawalId, walletId, amount, "97043612345678"))
				.isEqualTo(WithdrawalStatus.PENDING);
		rebuildService.rebuildAll();

		String dedupeKey = "BANK_MISMATCH:PENDING_WITHDRAWAL:" + withdrawalId;
		LocalDate todayVn = Instant.now().atZone(BankReconciliationService.BANK_ZONE).toLocalDate();

		// Age transaction to 10 minutes (> 300s settle threshold, < 24h escalation threshold)
		backdateTransactionHistory(withdrawalId, Instant.now().minus(Duration.ofMinutes(10)));

		// Invariant 1: 5-minute run on TIMEOUT creates 0 issues
		bankReconciliation.reconcileStalePendingTransactions();
		assertThat(findIssuesByDedupeKey(dedupeKey)).isEmpty();

		// Daily run while younger than 24h escalation threshold also creates 0 issues
		bankReconciliation.reconcileDate(todayVn, true);
		assertThat(findIssuesByDedupeKey(dedupeKey)).isEmpty();

		// Age transaction past 24h escalation threshold (25h)
		backdateTransactionHistory(withdrawalId, Instant.now().minus(Duration.ofHours(25)));

		// Statement-only reconcileDate(date) does NOT run 24h pending sweeps
		bankReconciliation.reconcileDate(todayVn);
		assertThat(findIssuesByDedupeKey(dedupeKey)).isEmpty();

		// Invariant 2: daily run (with sweeps) creates exactly 1 issue; running twice consecutively stays 1
		bankReconciliation.reconcileDate(todayVn, true);
		bankReconciliation.reconcileDate(todayVn, true);
		List<ReconciliationIssue> afterDaily = findIssuesByDedupeKey(dedupeKey);
		assertThat(afterDaily).hasSize(1);
		assertThat(afterDaily.getFirst().status()).isEqualTo(ReconciliationIssueStatus.OPEN);

		// Invariant 3a: Ops resolves -> re-running BOTH 5m and daily crons creates 0 new issues
		issueRepository.resolve(afterDaily.getFirst().id(), "ops-1", "Waiting on bank batch", Instant.now());
		bankReconciliation.reconcileStalePendingTransactions();
		bankReconciliation.reconcileDate(todayVn, true);
		assertThat(findIssuesByDedupeKey(dedupeKey)).hasSize(1);
		assertThat(findIssuesByDedupeKey(dedupeKey).getFirst().status()).isEqualTo(ReconciliationIssueStatus.RESOLVED);

		// Invariant 3b: Bank data changes (amount mismatch) -> new OPEN issue IS created
		mockBank.recordPayoutTransaction(withdrawalId, Money.vnd(999_000), PayoutStatus.SUCCESS, Instant.now());
		bankReconciliation.reconcileStalePendingTransactions();
		List<ReconciliationIssue> afterMismatch = findIssuesByDedupeKey(dedupeKey);
		assertThat(afterMismatch).hasSize(2);
		assertThat(afterMismatch.getLast().status()).isEqualTo(ReconciliationIssueStatus.OPEN);

		// Resolve the MISMATCH -> re-running 5m cron does NOT reopen when bank data unchanged
		issueRepository.resolve(afterMismatch.getLast().id(), "ops-1", "Escalated to bank", Instant.now());
		bankReconciliation.reconcileStalePendingTransactions();
		assertThat(findIssuesByDedupeKey(dedupeKey)).hasSize(2);

		// Change bank mismatch amount again -> new OPEN issue created, then bank corrects to REJECTED
		mockBank.recordPayoutTransaction(withdrawalId, Money.vnd(888_000), PayoutStatus.SUCCESS, Instant.now());
		bankReconciliation.reconcileStalePendingTransactions();
		List<ReconciliationIssue> beforeSettle = findIssuesByDedupeKey(dedupeKey);
		assertThat(beforeSettle).hasSize(3);
		assertThat(beforeSettle.getLast().status()).isEqualTo(ReconciliationIssueStatus.OPEN);

		// Invariant 4: Bank settles cleanly to REJECTED -> 5m run settles, compensates wallet, and AUTO-RESOLVES OPEN issue
		mockBank.recordPayoutTransaction(withdrawalId, amount, PayoutStatus.REJECTED, Instant.now());
		bankReconciliation.reconcileStalePendingTransactions();

		assertThat(withdrawalRepository.load(withdrawalId)).get().extracting(w -> w.status())
				.isEqualTo(WithdrawalStatus.FAILED);
		assertThat(walletRepository.load(walletId)).get().extracting(w -> w.balance())
				.isEqualTo(Money.vnd(1_000_000));
		List<ReconciliationIssue> afterSettle = findIssuesByDedupeKey(dedupeKey);
		assertThat(afterSettle).hasSize(3);
		assertThat(afterSettle).allSatisfy(issue ->
				assertThat(issue.status()).isEqualTo(ReconciliationIssueStatus.RESOLVED));
		assertThat(afterSettle.getLast().resolvedBy()).isEqualTo(BankReconciliationService.AUTO_RESOLVED_BY);
	}

	@Test
	void autoResolvedClearingIssueReopensOnFlapWithIdenticalDetailsWhileHumanResolvedStaysSuppressed() {
		UUID flappingTx = UUID.randomUUID();
		String dedupeKey = "CLEARING_NON_ZERO:TX:" + flappingTx + ":VND";
		Instant staleTs = Instant.now().minusSeconds(600);

		// 1. Post stale unmatched TRANSFER_CLEARING credit (50,000) -> opens issue #1
		journalPostingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), flappingTx, null, null,
				EntryCategory.ADJUSTMENT, Currency.VND, staleTs, null,
				"synthetic clearing credit #1", "TEST", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.DEBIT, 50_000L),
						new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, "TRANSFER_CLEARING", EntryType.CREDIT, 50_000L))));

		internalReconciliation.run();
		List<ReconciliationIssue> firstOpen = findIssuesByDedupeKey(dedupeKey);
		assertThat(firstOpen).hasSize(1);
		assertThat(firstOpen.getFirst().status()).isEqualTo(ReconciliationIssueStatus.OPEN);

		// 2. Balance the clearing entry -> next run auto-resolves as SYSTEM_RECONCILIATION
		journalPostingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), flappingTx, null, null,
				EntryCategory.ADJUSTMENT, Currency.VND, staleTs, null,
				"synthetic clearing debit #1", "TEST", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, "TRANSFER_CLEARING", EntryType.DEBIT, 50_000L),
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.CREDIT, 50_000L))));

		internalReconciliation.run();
		List<ReconciliationIssue> afterAutoResolve = findIssuesByDedupeKey(dedupeKey);
		assertThat(afterAutoResolve).hasSize(1);
		assertThat(afterAutoResolve.getFirst().status()).isEqualTo(ReconciliationIssueStatus.RESOLVED);
		assertThat(afterAutoResolve.getFirst().resolvedBy()).isEqualTo(BankReconciliationService.AUTO_RESOLVED_BY);

		// 3. Flap: imbalance recurs with IDENTICAL details (net = 50,000, expected = 0) -> MUST reopen!
		journalPostingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), flappingTx, null, null,
				EntryCategory.ADJUSTMENT, Currency.VND, staleTs, null,
				"synthetic clearing credit #2", "TEST", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.DEBIT, 50_000L),
						new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, "TRANSFER_CLEARING", EntryType.CREDIT, 50_000L))));

		internalReconciliation.run();
		List<ReconciliationIssue> afterFlap = findIssuesByDedupeKey(dedupeKey);
		assertThat(afterFlap).hasSize(2);
		assertThat(afterFlap.getLast().status()).isEqualTo(ReconciliationIssueStatus.OPEN);

		// 4. Human resolves issue #2 -> next run with identical details stays suppressed!
		issueRepository.resolve(afterFlap.getLast().id(), "ops-human", "Tracked manually", Instant.now());
		internalReconciliation.run();
		assertThat(findIssuesByDedupeKey(dedupeKey)).hasSize(2);
		assertThat(findIssuesByDedupeKey(dedupeKey).getLast().status()).isEqualTo(ReconciliationIssueStatus.RESOLVED);

		// 5. Balance clearing via append-only compensating journal so shared container stays clean
		journalPostingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), flappingTx, null, null,
				EntryCategory.ADJUSTMENT, Currency.VND, staleTs, null,
				"synthetic clearing cleanup", "TEST", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, "TRANSFER_CLEARING", EntryType.DEBIT, 50_000L),
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.CREDIT, 50_000L))));
	}

	@Test
	void projectionAuditRunsInRepeatableReadReadOnlyTxDetectsAllMismatchesFlapReopensAndRespectsPostRebuildCooldown() {
		UUID walletMissing = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		UUID walletLag = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		depositCommands.deposit(UUID.randomUUID(), walletLag, Money.vnd(200_000), "RECON-LAG-" + UUID.randomUUID());
		UUID walletAhead = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		UUID walletDrift = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		depositCommands.deposit(UUID.randomUUID(), walletDrift, Money.vnd(300_000), "RECON-DRIFT-" + UUID.randomUUID());
		UUID orphanWallet = UUID.randomUUID();
		rebuildService.rebuildAll();

		// 1. Post-rebuild cooldown (300s) skips checks right after rebuildAll()
		InternalReconciliationService cooldownAware = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock,
				false, 500, 300L, 300L, 300L, 5000, 60_000L, rebuildServiceProvider, txManagerProvider);
		jdbc.update("UPDATE wallet_balances SET balance = balance - 1000, ledger_balance = ledger_balance - 1000, available_balance = available_balance - 1000 WHERE wallet_id = ?", walletDrift);
		assertThat(cooldownAware.run().issuesOpened()).isZero();
		jdbc.update("UPDATE wallet_balances SET balance = balance + 1000, ledger_balance = ledger_balance + 1000, available_balance = available_balance + 1000 WHERE wallet_id = ?", walletDrift);

		// 2. Induce all 5 mismatch types on real PostgreSQL 16 (events table is append-only, so advance clock past 300s grace):
		OffsetDateTime staleTs = OffsetDateTime.ofInstant(Instant.now().minusSeconds(600), ZoneOffset.UTC);
		// a) MISSING_IN_PROJECTION
		jdbc.update("DELETE FROM wallet_balances WHERE wallet_id = ?", walletMissing);
		// b) PROJECTION_VERSION_LAG
		jdbc.update("UPDATE wallet_balances SET aggregate_version = 1 WHERE wallet_id = ?", walletLag);
		// c) PROJECTION_VERSION_AHEAD (immediate, no grace)
		jdbc.update("UPDATE wallet_balances SET aggregate_version = 99 WHERE wallet_id = ?", walletAhead);
		// d) PROJECTION_DRIFT (balance + status, immediate)
		jdbc.update("UPDATE wallet_balances SET balance = 250000, ledger_balance = 250000, available_balance = 250000, status = 'LOCKED' WHERE wallet_id = ?", walletDrift);
		// e) MISSING_IN_EVENT_STORE orphan row (immediate)
		jdbc.update("""
				INSERT INTO wallet_balances (wallet_id, owner_id, currency, balance, ledger_balance, hold_amount, available_balance, status, aggregate_version, updated_at)
				VALUES (?, ?, 'VND', 10000, 10000, 0, 10000, 'ACTIVE', 1, ?)
				""", orphanWallet, UUID.randomUUID(), staleTs);

		// At current time (within 300s grace): immediate anomalies open, fresh lag/missing stay quiet
		internalReconciliation.run();
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletMissing)).isEmpty();
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletLag)).isEmpty();
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletAhead))
				.singleElement().satisfies(i -> assertThat(i.detailsJson()).contains("PROJECTION_VERSION_AHEAD"));
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletDrift))
				.singleElement().satisfies(i -> assertThat(i.detailsJson()).contains("PROJECTION_DRIFT"));
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + orphanWallet))
				.singleElement().satisfies(i -> assertThat(i.detailsJson()).contains("MISSING_IN_EVENT_STORE"));

		// Past 300s projection lag grace (real REPEATABLE READ READ ONLY TX + post-TX writes): lag & missing now open
		InternalReconciliationService futureClockAudit = new InternalReconciliationService(
				ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository,
				Clock.fixed(Instant.now().plusSeconds(600), ZoneOffset.UTC),
				false, 500, 300L, 0L, 300L, 5000, 60_000L, rebuildServiceProvider, txManagerProvider);
		futureClockAudit.run();

		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletMissing))
				.singleElement().satisfies(i -> assertThat(i.detailsJson())
						.contains("MISSING_IN_PROJECTION")
						.contains("\"firstUnprojectedVersion\": 1"));
		assertThat(findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletLag))
				.singleElement().satisfies(i -> assertThat(i.detailsJson())
						.contains("PROJECTION_VERSION_LAG")
						.contains("\"firstUnprojectedVersion\": 2"));

		// 3. Fix walletDrift -> next run auto-resolves as SYSTEM_RECONCILIATION (also writes AFTER read-only TX closes)
		jdbc.update("UPDATE wallet_balances SET balance = 300000, ledger_balance = 300000, available_balance = 300000, status = 'ACTIVE' WHERE wallet_id = ?", walletDrift);
		internalReconciliation.run();
		List<ReconciliationIssue> afterAutoResolve = findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletDrift);
		assertThat(afterAutoResolve).hasSize(1);
		assertThat(afterAutoResolve.getFirst().status()).isEqualTo(ReconciliationIssueStatus.RESOLVED);
		assertThat(afterAutoResolve.getFirst().resolvedBy()).isEqualTo(BankReconciliationService.AUTO_RESOLVED_BY);

		// 4. Flap: re-corrupt walletDrift with IDENTICAL details -> MUST reopen a 2nd OPEN issue!
		jdbc.update("UPDATE wallet_balances SET balance = 250000, ledger_balance = 250000, available_balance = 250000, status = 'LOCKED' WHERE wallet_id = ?", walletDrift);
		internalReconciliation.run();
		List<ReconciliationIssue> afterFlap = findIssuesByDedupeKey("BALANCE_MISMATCH:" + walletDrift);
		assertThat(afterFlap).hasSize(2);
		assertThat(afterFlap.getLast().status()).isEqualTo(ReconciliationIssueStatus.OPEN);

		// Cleanup synthetic corruptions so shared container stays consistent
		jdbc.update("DELETE FROM wallet_balances WHERE wallet_id = ?", orphanWallet);
		rebuildService.rebuildAll();
	}

	@Test
	void detectsGlControl2010MismatchAndGlDailyBalancesDriftAndAutoResolvesAfterRebuild() {
		UUID walletId = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		depositCommands.deposit(UUID.randomUUID(), walletId, Money.vnd(400_000), "RECON-GL-" + UUID.randomUUID());
		rebuildService.rebuildAll();

		// 1. Corrupt wallet_balances.ledger_balance AND gl_daily_balances
		jdbc.update("""
				UPDATE wallet_balances
				SET balance = balance - 5000, ledger_balance = ledger_balance - 5000, available_balance = available_balance - 5000
				WHERE wallet_id = ?
				""", walletId);
		jdbc.update("DELETE FROM gl_daily_balances");

		internalReconciliation.run();
		assertThat(findIssuesByDedupeKey("CONTROL_PARITY:VND"))
				.isNotEmpty()
				.last()
				.satisfies(i -> {
					assertThat(i.status()).isEqualTo(ReconciliationIssueStatus.OPEN);
					assertThat(i.detailsJson()).contains("CONTROL_2010_SUBLEDGER_MISMATCH");
				});
		Integer dailyIssues = jdbc.queryForObject(
				"SELECT COUNT(*) FROM reconciliation_issues WHERE dedupe_key LIKE 'GL_DAILY_PARITY:%' AND status = 'OPEN'",
				Integer.class);
		assertThat(dailyIssues).isGreaterThan(0);

		// 2. Rebuild fixes both wallet_balances and gl_daily_balances -> next run auto-resolves!
		rebuildService.rebuildAll();
		internalReconciliation.run();
		assertThat(findIssuesByDedupeKey("CONTROL_PARITY:VND")).last()
				.satisfies(i -> assertThat(i.status()).isEqualTo(ReconciliationIssueStatus.RESOLVED));
		Integer openDailyAfter = jdbc.queryForObject(
				"SELECT COUNT(*) FROM reconciliation_issues WHERE dedupe_key LIKE 'GL_DAILY_PARITY:%' AND status = 'OPEN'",
				Integer.class);
		assertThat(openDailyAfter).isZero();
	}

	@Test
	void detectsDirectGl2020NullSubledgerUsdClearingAndDailyLineCountMismatch() {
		UUID usdTx = UUID.randomUUID();
		String usdDedupeKey = "CLEARING_NON_ZERO:TX:" + usdTx + ":USD";
		Instant staleTs = Instant.now().minusSeconds(600);

		// 1. Direct GL 2020 credit in USD with NULL subledger_account_id -> MUST be detected (H-1)
		journalPostingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), usdTx, null, null,
				EntryCategory.ADJUSTMENT, Currency.USD, staleTs, null,
				"direct 2020 USD clearing credit", "TEST", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, null, EntryType.DEBIT, 2_500L),
						new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, null, EntryType.CREDIT, 2_500L))));

		// 2. Corrupt ONLY line_count on a gl_daily_balances row without changing debit/credit turnover (M-4)
		jdbc.update("""
				UPDATE gl_daily_balances
				SET line_count = line_count + 1
				WHERE gl_account_code = ? AND currency = 'USD'
				""", ChartOfAccounts.TRANSFER_CLEARING);

		internalReconciliation.run();

		assertThat(findIssuesByDedupeKey(usdDedupeKey))
				.singleElement()
				.satisfies(i -> {
					assertThat(i.status()).isEqualTo(ReconciliationIssueStatus.OPEN);
					assertThat(i.detailsJson()).contains("\"currency\": \"USD\"");
				});
		List<String> dailyCountDetails = jdbc.queryForList(
				"SELECT details::text FROM reconciliation_issues WHERE dedupe_key LIKE 'GL_DAILY_PARITY:2020:USD:%' AND status = 'OPEN'",
				String.class);
		assertThat(dailyCountDetails)
				.isNotEmpty()
				.anySatisfy(details -> assertThat(details).contains("\"linesCount\"").contains("\"dailyCount\""));

		// 3. Balance USD 2020 clearing and rebuild gl_daily_balances -> both auto-resolve cleanly
		journalPostingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), usdTx, null, null,
				EntryCategory.ADJUSTMENT, Currency.USD, staleTs, null,
				"direct 2020 USD clearing cleanup", "TEST", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, null, EntryType.DEBIT, 2_500L),
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, null, EntryType.CREDIT, 2_500L))));
		rebuildService.rebuildAll();
		internalReconciliation.run();

		assertThat(findIssuesByDedupeKey(usdDedupeKey)).last()
				.satisfies(i -> assertThat(i.status()).isEqualTo(ReconciliationIssueStatus.RESOLVED));
		Integer openUsdDaily = jdbc.queryForObject(
				"SELECT COUNT(*) FROM reconciliation_issues WHERE dedupe_key LIKE 'GL_DAILY_PARITY:2020:USD:%' AND status = 'OPEN'",
				Integer.class);
		assertThat(openUsdDaily).isZero();
	}

	@Test
	void bankReconciliationRejectsPendingDepositMismatchWithoutCreditingAndHandlesMalformedStatement() {
		UUID walletId = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		UUID depositId = UUID.randomUUID();
		String ref = "DEP-MISMATCH-" + UUID.randomUUID();

		mockBank.presetDeposit(ref, VerificationStatus.TIMEOUT);
		depositCommands.deposit(depositId, walletId, Money.vnd(250_000), ref);
		rebuildService.rebuildAll();
		backdateTransactionHistory(depositId, Instant.now().minus(Duration.ofMinutes(10)));

		// Bank later reports SUCCESS for the same ref but with a different amount (999,000 != 250,000)
		mockBank.recordDepositTransaction(ref, depositId, Money.vnd(999_000), VerificationStatus.SUCCESS, Instant.now());

		bankReconciliation.reconcileStalePendingTransactions();

		assertThat(walletRepository.load(walletId)).get().extracting(w -> w.balance()).isEqualTo(Money.vnd(0));
		assertThat(findIssuesByDedupeKey("BANK_MISMATCH:PENDING_DEPOSIT:" + depositId))
				.singleElement()
				.satisfies(issue -> {
					assertThat(issue.status()).isEqualTo(ReconciliationIssueStatus.OPEN);
					assertThat(issue.detailsJson()).contains("PENDING_DEPOSIT_MISMATCH");
				});

		// Malformed statement entry (null amount) opens MALFORMED_STATEMENT without throwing NPE
		Instant now = Instant.now();
		LocalDate todayVn = now.atZone(BankReconciliationService.BANK_ZONE).toLocalDate();
		String badRef = "BAD-STMT-" + UUID.randomUUID();
		mockBank.addStatementEntry(new BankStatementEntry(badRef, "DEPOSIT", UUID.randomUUID(), null, "SUCCESS", now));

		bankReconciliation.reconcileDate(todayVn);

		assertThat(findIssuesByDedupeKey("BANK_MISMATCH:MALFORMED_STATEMENT:" + todayVn + ":" + badRef))
				.singleElement()
				.satisfies(issue -> assertThat(issue.detailsJson()).contains("MISSING_AMOUNT"));
	}

	@Test
	void crossDayBankMatchWithinThreeDaysAvoidsFalseMismatchWhileOffsetOverWindowOpensExtraInBank() {
		UUID walletId = walletCommands.openWallet(UUID.randomUUID(), Currency.VND);
		UUID depWithinWindow = UUID.randomUUID();
		UUID depBeyondWindow = UUID.randomUUID();
		String refWithin = "XDAY-PG-OK-" + UUID.randomUUID();
		String refBeyond = "XDAY-PG-FAR-" + UUID.randomUUID();

		depositCommands.deposit(depWithinWindow, walletId, Money.vnd(120_000), refWithin);
		depositCommands.deposit(depBeyondWindow, walletId, Money.vnd(130_000), refBeyond);
		rebuildService.rebuildAll();

		// Move system settled timestamps to D+1 (within 3-day window) and D+5 (outside 3-day window)
		LocalDate statementDate = LocalDate.of(2026, 11, 10);
		Instant bankTsOnDayD = statementDate.atTime(23, 58).atZone(BankReconciliationService.BANK_ZONE).toInstant();
		Instant sysTsDayDPlus1 = statementDate.plusDays(1).atTime(0, 35)
				.atZone(BankReconciliationService.BANK_ZONE).toInstant();
		Instant sysTsDayDPlus5 = statementDate.plusDays(5).atTime(10, 0)
				.atZone(BankReconciliationService.BANK_ZONE).toInstant();

		backdateTransactionHistory(depWithinWindow, sysTsDayDPlus1);
		backdateTransactionHistory(depBeyondWindow, sysTsDayDPlus5);
		mockBank.reset();
		mockBank.addStatementEntry(new BankStatementEntry(refWithin, "DEPOSIT", depWithinWindow,
				Money.vnd(120_000), "SUCCESS", bankTsOnDayD));
		mockBank.addStatementEntry(new BankStatementEntry(refBeyond, "DEPOSIT", depBeyondWindow,
				Money.vnd(130_000), "SUCCESS", bankTsOnDayD));

		bankReconciliation.reconcileDate(statementDate);

		assertThat(findIssuesByDedupeKey("BANK_MISMATCH:EXTRA_IN_BANK:" + statementDate + ":" + refWithin)).isEmpty();
		assertThat(findIssuesByDedupeKey("BANK_MISMATCH:EXTRA_IN_BANK:" + statementDate + ":" + refBeyond))
				.singleElement()
				.satisfies(issue -> assertThat(issue.status()).isEqualTo(ReconciliationIssueStatus.OPEN));
	}

	@Test
	void keysetSweepQueriesPaginateDeterministicallyAcrossIdenticalTimestamps() {
		UUID walletId = UUID.randomUUID();
		Instant t1 = Instant.parse("2026-11-15T10:00:00Z");
		Instant t2 = Instant.parse("2026-11-15T11:00:00Z");
		Instant from = Instant.parse("2026-11-15T00:00:00Z");
		Instant cutoff = Instant.parse("2026-11-15T12:00:00Z");

		UUID dep1 = insertHistoryRow(walletId, "DEPOSIT", "IN", "PENDING", t1, t1);
		UUID dep2 = insertHistoryRow(walletId, "DEPOSIT", "IN", "PENDING", t1, t1);
		UUID dep3 = insertHistoryRow(walletId, "DEPOSIT", "IN", "PENDING", t2, t2);

		var depPage1 = queryRepository.findStalePendingDeposits(cutoff, 1);
		assertThat(depPage1).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(dep1);
		var depLast1 = depPage1.getLast();
		var depPage2 = queryRepository.findStalePendingDepositsAfter(cutoff, depLast1.occurredAt(), depLast1.id(), 1);
		assertThat(depPage2).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(dep2);
		var depLast2 = depPage2.getLast();
		var depPage3 = queryRepository.findStalePendingDepositsAfter(cutoff, depLast2.occurredAt(), depLast2.id(), 1);
		assertThat(depPage3).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(dep3);

		UUID wd1 = insertHistoryRow(walletId, "WITHDRAWAL", "OUT", "PENDING", t1, t1);
		UUID wd2 = insertHistoryRow(walletId, "WITHDRAWAL", "OUT", "PENDING", t1, t1);
		UUID wd3 = insertHistoryRow(walletId, "WITHDRAWAL", "OUT", "PENDING", t2, t2);

		var wdPage1 = queryRepository.findStalePendingWithdrawals(cutoff, 1);
		assertThat(wdPage1).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(wd1);
		var wdLast1 = wdPage1.getLast();
		var wdPage2 = queryRepository.findStalePendingWithdrawalsAfter(cutoff, wdLast1.occurredAt(), wdLast1.id(), 1);
		assertThat(wdPage2).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(wd2);
		var wdLast2 = wdPage2.getLast();
		var wdPage3 = queryRepository.findStalePendingWithdrawalsAfter(cutoff, wdLast2.occurredAt(), wdLast2.id(), 1);
		assertThat(wdPage3).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(wd3);

		UUID fail1 = insertHistoryRow(walletId, "WITHDRAWAL", "OUT", "FAILED", t1, t1);
		UUID fail2 = insertHistoryRow(walletId, "WITHDRAWAL", "OUT", "FAILED", t1, t1);
		UUID fail3 = insertHistoryRow(walletId, "WITHDRAWAL", "OUT", "FAILED", t2, t2);

		var failPage1 = queryRepository.findFailedWithdrawalsBetween(from, cutoff, 1);
		assertThat(failPage1).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(fail1);
		var failLast1 = failPage1.getLast();
		var failPage2 = queryRepository.findFailedWithdrawalsBetweenAfter(from, cutoff, failLast1.updatedAt(),
				failLast1.id(), 1);
		assertThat(failPage2).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(fail2);
		var failLast2 = failPage2.getLast();
		var failPage3 = queryRepository.findFailedWithdrawalsBetweenAfter(from, cutoff, failLast2.updatedAt(),
				failLast2.id(), 1);
		assertThat(failPage3).extracting(QueryRepository.TransactionHistoryRow::transactionId)
				.containsExactly(fail3);
	}

	private UUID insertHistoryRow(UUID walletId, String txType, String direction, String status,
			Instant occurredAt, Instant updatedAt) {
		UUID txId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO transaction_history (
				    transaction_id, wallet_id, tx_type, direction, amount, currency, status,
				    occurred_at, updated_at
				) VALUES (?, ?, ?, ?, 100000, 'VND', ?, ?, ?)
				""", txId, walletId, txType, direction, status,
				OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC),
				OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC));
		return txId;
	}

	private void backdateTransactionHistory(UUID transactionId, Instant ts) {
		OffsetDateTime odt = OffsetDateTime.ofInstant(ts, ZoneOffset.UTC);
		jdbc.update("UPDATE transaction_history SET occurred_at = ?, updated_at = ? WHERE transaction_id = ?",
				odt, odt, transactionId);
	}

	private List<ReconciliationIssue> findIssuesByDedupeKey(String dedupeKey) {
		return jdbc.query("""
				SELECT id, issue_type, dedupe_key, details::text AS details, status, detected_at,
				       resolved_at, resolved_by, resolution_notes
				FROM reconciliation_issues
				WHERE dedupe_key = ?
				ORDER BY id ASC
				""",
				(rs, i) -> {
					OffsetDateTime resolvedTs = rs.getObject("resolved_at", OffsetDateTime.class);
					return new ReconciliationIssue(
							rs.getLong("id"),
							ReconciliationIssueType.valueOf(rs.getString("issue_type")),
							rs.getString("dedupe_key"),
							rs.getString("details"),
							ReconciliationIssueStatus.valueOf(rs.getString("status")),
							rs.getObject("detected_at", OffsetDateTime.class).toInstant(),
							resolvedTs != null ? resolvedTs.toInstant() : null,
							rs.getString("resolved_by"),
							rs.getString("resolution_notes"));
				},
				dedupeKey);
	}
}
