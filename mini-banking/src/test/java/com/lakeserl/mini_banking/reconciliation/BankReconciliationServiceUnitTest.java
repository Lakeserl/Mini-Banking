package com.lakeserl.mini_banking.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.lakeserl.mini_banking.deposit.command.DepositCommandHandler;
import com.lakeserl.mini_banking.deposit.domain.DepositStatus;
import com.lakeserl.mini_banking.mockbank.MockBankGateway;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankStatementEntry;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankTransaction;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.TransactionHistoryRow;
import com.lakeserl.mini_banking.reconciliation.InternalReconciliationService.ReconciliationRunResult;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler.ReconcileOutcome;

@ExtendWith(OutputCaptureExtension.class)
class BankReconciliationServiceUnitTest {

	private static final Instant NOW = Instant.parse("2026-11-21T10:00:00Z");
	private static final LocalDate REPORT_DATE = LocalDate.of(2026, 11, 21);

	private MockBankGateway mockBankGateway;
	private QueryRepository queryRepository;
	private DepositCommandHandler depositCommandHandler;
	private WithdrawalCommandHandler withdrawalCommandHandler;
	private ReconciliationIssueRepository issueRepository;
	private BankReconciliationService service;

	@BeforeEach
	void setUp() {
		mockBankGateway = mock(MockBankGateway.class);
		queryRepository = mock(QueryRepository.class);
		depositCommandHandler = mock(DepositCommandHandler.class);
		withdrawalCommandHandler = mock(WithdrawalCommandHandler.class);
		issueRepository = mock(ReconciliationIssueRepository.class);
		when(queryRepository.findStalePendingDeposits(any())).thenReturn(List.of());
		when(queryRepository.findStalePendingWithdrawals(any())).thenReturn(List.of());
		when(queryRepository.findFailedWithdrawalsBetween(any(), any())).thenReturn(List.of());
		when(queryRepository.findConfirmedBankTxByReferences(any())).thenReturn(Map.of());
		when(mockBankGateway.findTransaction(anyString())).thenReturn(Optional.empty());
		when(mockBankGateway.findPayout(any())).thenReturn(Optional.empty());
		service = new BankReconciliationService(mockBankGateway, queryRepository, depositCommandHandler,
				withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC), false,
				300L, 86_400L, 7);
	}

	@Test
	void constructorRejectsInvalidThresholdsAndLookback() {
		assertThatThrownBy(() -> new BankReconciliationService(mockBankGateway, queryRepository, depositCommandHandler,
				withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC), false, 300L, 86_400L, 0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new BankReconciliationService(mockBankGateway, queryRepository, depositCommandHandler,
				withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC), false, -1L, 86_400L, 7))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new BankReconciliationService(mockBankGateway, queryRepository, depositCommandHandler,
				withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC), false, 300L, -1L, 7))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new BankReconciliationService(mockBankGateway, queryRepository, depositCommandHandler,
				withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC), false, 300L, 86_400L, 7, -1))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void matchingBankStatementAndSystemTransactionsOpensZeroIssues() {
		UUID depId = UUID.randomUUID();
		UUID wdrId = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant txTime = Instant.parse("2026-11-21T03:00:00Z");

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(
						new BankStatementEntry("DEP-1", "DEPOSIT", depId, Money.vnd(500_000), "SUCCESS", txTime),
						new BankStatementEntry("PAY-1", "PAYOUT", wdrId, Money.vnd(200_000), "SUCCESS", txTime)));
		when(queryRepository.findSettledBankTransactions(any(), any()))
				.thenReturn(List.of(
						txRow(depId, walletId, "DEPOSIT", 500_000L, "CONFIRMED", "DEP-1", txTime),
						txRow(wdrId, walletId, "WITHDRAWAL", 200_000L, "CONFIRMED", "PAY-1", txTime)));

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.runType()).isEqualTo("BANK");
		assertThat(result.issuesOpened()).isZero();
		verify(issueRepository, never()).openIfAbsent(any(), anyString(), anyString(), any());
	}

	@Test
	void detectsDuplicateExtraMissingAndAmountMismatchInBankStatement() {
		UUID depMatch = UUID.randomUUID();
		UUID depMismatch = UUID.randomUUID();
		UUID depMissingInBank = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant txTime = Instant.parse("2026-11-21T04:00:00Z");

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(
						new BankStatementEntry("DUP-REF", "DEPOSIT", depMatch, Money.vnd(100_000), "SUCCESS", txTime),
						new BankStatementEntry("DUP-REF", "DEPOSIT", depMatch, Money.vnd(100_000), "SUCCESS", txTime),
						new BankStatementEntry("EXTRA-REF", "DEPOSIT", UUID.randomUUID(), Money.vnd(300_000), "SUCCESS", txTime),
						new BankStatementEntry("MISMATCH-REF", "DEPOSIT", depMismatch, Money.vnd(999_000), "SUCCESS", txTime)));
		when(queryRepository.findSettledBankTransactions(any(), any()))
				.thenReturn(List.of(
						txRow(depMatch, walletId, "DEPOSIT", 100_000L, "CONFIRMED", "DUP-REF", txTime),
						txRow(depMismatch, walletId, "DEPOSIT", 500_000L, "CONFIRMED", "MISMATCH-REF", txTime),
						txRow(depMissingInBank, walletId, "DEPOSIT", 400_000L, "CONFIRMED", "SYS-ONLY-REF", txTime)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.issuesOpened()).isEqualTo(4);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:DUPLICATE:2026-11-21:DUP-REF"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:EXTRA_IN_BANK:2026-11-21:EXTRA-REF"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:AMOUNT_MISMATCH:2026-11-21:MISMATCH-REF"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_IN_BANK:2026-11-21:SYS-ONLY-REF"), anyString(), eq(NOW));
	}

	@Test
	void stalePendingDepositsEscalateOnlyPast24hAndAutoResolveWhenSettled() {
		UUID resolvedDep = UUID.randomUUID();
		UUID youngUnresolvedDep = UUID.randomUUID();
		UUID oldUnresolvedDep = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant youngTime = NOW.minusSeconds(600);
		Instant oldTime = NOW.minusSeconds(90_000);

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(resolvedDep, walletId, "DEPOSIT", 200_000L, "PENDING", "PEND-OK", oldTime),
						txRow(youngUnresolvedDep, walletId, "DEPOSIT", 250_000L, "PENDING", "PEND-YOUNG", youngTime),
						txRow(oldUnresolvedDep, walletId, "DEPOSIT", 300_000L, "PENDING", "PEND-OLD", oldTime)));
		when(mockBankGateway.findTransaction("PEND-OK")).thenReturn(Optional.of(
				new BankTransaction("PEND-OK", "DEPOSIT", resolvedDep, Money.vnd(200_000), "SUCCESS", null, oldTime)));
		when(mockBankGateway.findTransaction("PEND-YOUNG")).thenReturn(Optional.of(
				new BankTransaction("PEND-YOUNG", "DEPOSIT", youngUnresolvedDep, Money.vnd(250_000), "TIMEOUT", "timeout", youngTime)));
		when(mockBankGateway.findTransaction("PEND-OLD")).thenReturn(Optional.of(
				new BankTransaction("PEND-OLD", "DEPOSIT", oldUnresolvedDep, Money.vnd(300_000), "TIMEOUT", "timeout", oldTime)));
		when(depositCommandHandler.deposit(resolvedDep, walletId, Money.vnd(200_000), "PEND-OK"))
				.thenReturn(DepositStatus.CONFIRMED);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE, true);

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(depositCommandHandler).deposit(resolvedDep, walletId, Money.vnd(200_000), "PEND-OK");
		verify(issueRepository).resolveOpenByDedupeKey(eq("BANK_MISMATCH:PENDING_DEPOSIT:" + resolvedDep),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository, never()).openIfAbsent(any(), eq("BANK_MISMATCH:PENDING_DEPOSIT:" + youngUnresolvedDep),
				anyString(), any());
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + oldUnresolvedDep), anyString(), eq(NOW));
	}

	@Test
	void fiveMinutePendingRunDoesNotOpenIssuesForUnresolvedTimeoutsButSettlesAndAutoResolves() {
		UUID settledDep = UUID.randomUUID();
		UUID timeoutDep = UUID.randomUUID();
		UUID settledWdr = UUID.randomUUID();
		UUID timeoutWdr = UUID.randomUUID();
		UUID mismatchWdr = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant veryOld = NOW.minusSeconds(100_000);

		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(settledDep, walletId, "DEPOSIT", 100_000L, "PENDING", "DEP-SETTLED", veryOld),
						txRow(timeoutDep, walletId, "DEPOSIT", 120_000L, "PENDING", "DEP-TIMEOUT", veryOld)));
		when(mockBankGateway.findTransaction("DEP-SETTLED")).thenReturn(Optional.of(
				new BankTransaction("DEP-SETTLED", "DEPOSIT", settledDep, Money.vnd(100_000), "SUCCESS", null, veryOld)));
		when(mockBankGateway.findTransaction("DEP-TIMEOUT")).thenReturn(Optional.of(
				new BankTransaction("DEP-TIMEOUT", "DEPOSIT", timeoutDep, Money.vnd(120_000), "TIMEOUT", "timeout", veryOld)));
		when(depositCommandHandler.deposit(settledDep, walletId, Money.vnd(100_000), "DEP-SETTLED"))
				.thenReturn(DepositStatus.CONFIRMED);

		when(queryRepository.findStalePendingWithdrawals(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(settledWdr, walletId, "WITHDRAWAL", 200_000L, "PENDING", null, veryOld),
						txRow(timeoutWdr, walletId, "WITHDRAWAL", 220_000L, "PENDING", null, veryOld),
						txRow(mismatchWdr, walletId, "WITHDRAWAL", 250_000L, "PENDING", null, veryOld)));
		when(withdrawalCommandHandler.reconcilePendingWithdrawal(settledWdr)).thenReturn(ReconcileOutcome.SETTLED);
		when(withdrawalCommandHandler.reconcilePendingWithdrawal(timeoutWdr)).thenReturn(ReconcileOutcome.UNRESOLVED);
		when(withdrawalCommandHandler.reconcilePendingWithdrawal(mismatchWdr)).thenReturn(ReconcileOutcome.MISMATCH);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileStalePendingTransactions();

		assertThat(result.runType()).isEqualTo("BANK_PENDING");
		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(issueRepository).resolveOpenByDedupeKey(eq("BANK_MISMATCH:PENDING_DEPOSIT:" + settledDep),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository).resolveOpenByDedupeKey(eq("BANK_MISMATCH:PENDING_WITHDRAWAL:" + settledWdr),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(issueRepository, never()).openIfAbsent(any(), eq("BANK_MISMATCH:PENDING_DEPOSIT:" + timeoutDep),
				anyString(), any());
		verify(issueRepository, never()).openIfAbsent(any(), eq("BANK_MISMATCH:PENDING_WITHDRAWAL:" + timeoutWdr),
				anyString(), any());
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_WITHDRAWAL:" + mismatchWdr), anyString(), eq(NOW));
	}

	@Test
	void dailyRunEscalatesOldPendingWithdrawalsAndIsolatesFailedWithdrawalLookbackErrors() {
		UUID youngWdr = UUID.randomUUID();
		UUID oldWdr = UUID.randomUUID();
		UUID failedErrWdr = UUID.randomUUID();
		UUID failedOkWdr = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant youngTime = NOW.minusSeconds(600);
		Instant oldTime = NOW.minusSeconds(90_000);

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingWithdrawals(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(youngWdr, walletId, "WITHDRAWAL", 150_000L, "PENDING", null, youngTime),
						txRow(oldWdr, walletId, "WITHDRAWAL", 250_000L, "PENDING", null, oldTime)));
		when(withdrawalCommandHandler.reconcilePendingWithdrawal(youngWdr)).thenReturn(ReconcileOutcome.UNRESOLVED);
		when(withdrawalCommandHandler.reconcilePendingWithdrawal(oldWdr)).thenReturn(ReconcileOutcome.UNRESOLVED);

		Instant expectedLookbackStart = NOW.minus(Duration.ofDays(7));
		when(queryRepository.findFailedWithdrawalsBetween(expectedLookbackStart, NOW))
				.thenReturn(List.of(
						txRow(failedErrWdr, walletId, "WITHDRAWAL", 300_000L, "FAILED", null, oldTime),
						txRow(failedOkWdr, walletId, "WITHDRAWAL", 400_000L, "FAILED", null, oldTime)));
		when(withdrawalCommandHandler.ensureCompensatedIfFailed(failedErrWdr))
				.thenThrow(new IllegalStateException("transient db error"));
		when(withdrawalCommandHandler.ensureCompensatedIfFailed(failedOkWdr)).thenReturn(true);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE, true);

		assertThat(result.issuesOpened()).isEqualTo(2);
		verify(issueRepository, never()).openIfAbsent(any(), eq("BANK_MISMATCH:PENDING_WITHDRAWAL:" + youngWdr),
				anyString(), any());
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_WITHDRAWAL:" + oldWdr), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:FAILED_WITHDRAWAL_COMPENSATION:" + failedErrWdr), anyString(), eq(NOW));
		verify(withdrawalCommandHandler).ensureCompensatedIfFailed(failedOkWdr);
		verify(issueRepository).resolveOpenByDedupeKey(
				eq("BANK_MISMATCH:FAILED_WITHDRAWAL_COMPENSATION:" + failedOkWdr),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
	}

	@Test
	void findTransactionErrorOnPendingDepositIsIsolatedAndDoesNotBlockWithdrawals() {
		UUID failingDep = UUID.randomUUID();
		UUID okDep = UUID.randomUUID();
		UUID okWdr = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant oldTime = NOW.minusSeconds(600);

		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(failingDep, walletId, "DEPOSIT", 100_000L, "PENDING", "DEP-ERR", oldTime),
						txRow(okDep, walletId, "DEPOSIT", 200_000L, "PENDING", "DEP-OK", oldTime)));
		when(mockBankGateway.findTransaction("DEP-ERR")).thenReturn(Optional.of(
				new BankTransaction("DEP-ERR", "DEPOSIT", failingDep, Money.vnd(100_000), "SUCCESS", null, oldTime)));
		when(depositCommandHandler.deposit(failingDep, walletId, Money.vnd(100_000), "DEP-ERR"))
				.thenThrow(new RuntimeException("deposit settle failed"));
		when(mockBankGateway.findTransaction("DEP-OK")).thenReturn(Optional.of(
				new BankTransaction("DEP-OK", "DEPOSIT", okDep, Money.vnd(200_000), "SUCCESS", null, oldTime)));
		when(depositCommandHandler.deposit(okDep, walletId, Money.vnd(200_000), "DEP-OK"))
				.thenReturn(DepositStatus.CONFIRMED);

		when(queryRepository.findStalePendingWithdrawals(NOW.minusSeconds(300)))
				.thenReturn(List.of(txRow(okWdr, walletId, "WITHDRAWAL", 300_000L, "PENDING", null, oldTime)));
		when(withdrawalCommandHandler.reconcilePendingWithdrawal(okWdr)).thenReturn(ReconcileOutcome.SETTLED);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileStalePendingTransactions();

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + failingDep), anyString(), eq(NOW));
		verify(depositCommandHandler).deposit(okDep, walletId, Money.vnd(200_000), "DEP-OK");
		verify(withdrawalCommandHandler).reconcilePendingWithdrawal(okWdr);
		verify(issueRepository).resolveOpenByDedupeKey(eq("BANK_MISMATCH:PENDING_WITHDRAWAL:" + okWdr),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
	}

	@Test
	void longBankReferenceProducesDedupeKeyWithin128Chars() {
		String longRef = "R".repeat(100);
		Instant txTime = Instant.parse("2026-11-21T04:00:00Z");
		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(new BankStatementEntry(longRef, "DEPOSIT", UUID.randomUUID(),
						Money.vnd(100_000), "SUCCESS", txTime)));
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenAnswer(inv -> {
			String key = inv.getArgument(1);
			assertThat(key.length()).isLessThanOrEqualTo(128);
			return true;
		});

		assertThat(service.reconcileDate(REPORT_DATE).issuesOpened()).isEqualTo(1);
	}

	@Test
	void failingPendingDepositOpensIssueAndContinuesRemainingPendingDeposits() {
		UUID lockedDep = UUID.randomUUID();
		UUID okDep = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant oldTime = NOW.minusSeconds(600);

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(lockedDep, walletId, "DEPOSIT", 100_000L, "PENDING", "PEND-LOCKED", oldTime),
						txRow(okDep, walletId, "DEPOSIT", 200_000L, "PENDING", "PEND-NEXT", oldTime)));
		when(mockBankGateway.findTransaction("PEND-LOCKED")).thenReturn(Optional.of(
				new BankTransaction("PEND-LOCKED", "DEPOSIT", lockedDep, Money.vnd(100_000), "SUCCESS", null, oldTime)));
		when(mockBankGateway.findTransaction("PEND-NEXT")).thenReturn(Optional.of(
				new BankTransaction("PEND-NEXT", "DEPOSIT", okDep, Money.vnd(200_000), "SUCCESS", null, oldTime)));
		when(depositCommandHandler.deposit(lockedDep, walletId, Money.vnd(100_000), "PEND-LOCKED"))
				.thenThrow(new IllegalStateException("wallet locked"));
		when(depositCommandHandler.deposit(okDep, walletId, Money.vnd(200_000), "PEND-NEXT"))
				.thenReturn(DepositStatus.CONFIRMED);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE, true);

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(depositCommandHandler).deposit(okDep, walletId, Money.vnd(200_000), "PEND-NEXT");
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + lockedDep), anyString(), eq(NOW));
	}

	@Test
	void stalePendingDepositAlreadyVerifiedSettlesWithoutOpeningIssueEvenWhenBankLookupIsEmpty() {
		UUID verifiedDep = UUID.randomUUID();
		UUID unresolvedDep = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant oldTime = NOW.minusSeconds(90_000);

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(verifiedDep, walletId, "DEPOSIT", 400_000L, "PENDING", "VERIFIED-EMPTY", oldTime),
						txRow(unresolvedDep, walletId, "DEPOSIT", 150_000L, "PENDING", "UNKNOWN-EMPTY", oldTime)));
		when(mockBankGateway.findTransaction("VERIFIED-EMPTY")).thenReturn(Optional.empty());
		when(mockBankGateway.findTransaction("UNKNOWN-EMPTY")).thenReturn(Optional.empty());
		when(depositCommandHandler.settleIfAlreadyVerified(verifiedDep, walletId, Money.vnd(400_000), "VERIFIED-EMPTY"))
				.thenReturn(true);
		when(depositCommandHandler.settleIfAlreadyVerified(unresolvedDep, walletId, Money.vnd(150_000), "UNKNOWN-EMPTY"))
				.thenReturn(false);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE, true);

		assertThat(result.issuesOpened()).isEqualTo(1);
		verify(depositCommandHandler).settleIfAlreadyVerified(verifiedDep, walletId, Money.vnd(400_000), "VERIFIED-EMPTY");
		verify(issueRepository).resolveOpenByDedupeKey(eq("BANK_MISMATCH:PENDING_DEPOSIT:" + verifiedDep),
				eq(BankReconciliationService.AUTO_RESOLVED_BY), anyString(), eq(NOW));
		verify(depositCommandHandler).settleIfAlreadyVerified(unresolvedDep, walletId, Money.vnd(150_000), "UNKNOWN-EMPTY");
		verify(depositCommandHandler, never()).deposit(eq(verifiedDep), any(), any(), any());
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + unresolvedDep), anyString(), eq(NOW));
	}

	@Test
	void malformedBankStatementEntriesOpenIssuesWithoutNpeAndContinueReconciliation() {
		Instant txTime = Instant.parse("2026-11-21T04:00:00Z");
		UUID validExtraId = UUID.randomUUID();

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(Arrays.asList(
						null,
						new BankStatementEntry("BAD-STATUS", "DEPOSIT", UUID.randomUUID(), Money.vnd(10_000), null, txTime),
						new BankStatementEntry("   ", "DEPOSIT", UUID.randomUUID(), Money.vnd(10_000), "SUCCESS", txTime),
						new BankStatementEntry("BAD-AMT", "DEPOSIT", UUID.randomUUID(), null, "SUCCESS", txTime),
						new BankStatementEntry("BAD-TYPE", " ", UUID.randomUUID(), Money.vnd(10_000), "SUCCESS", txTime),
						new BankStatementEntry("BAD-TXID", "DEPOSIT", null, Money.vnd(10_000), "SUCCESS", txTime),
						new BankStatementEntry("VALID-EXTRA", "DEPOSIT", validExtraId, Money.vnd(50_000), "SUCCESS", txTime)));
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.issuesOpened()).isEqualTo(7);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MALFORMED_STATEMENT:2026-11-21:INDEX:0"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MALFORMED_STATEMENT:2026-11-21:BAD-STATUS"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MALFORMED_STATEMENT:2026-11-21:BAD-AMT"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MALFORMED_STATEMENT:2026-11-21:BAD-TYPE"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MALFORMED_STATEMENT:2026-11-21:BAD-TXID"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:EXTRA_IN_BANK:2026-11-21:VALID-EXTRA"), anyString(), eq(NOW));
	}

	@Test
	void settledSystemRowsWithMissingOrDuplicateBankRefOpenDedicatedIssuesWithoutSilentOverwrite() {
		UUID walletId = UUID.randomUUID();
		UUID nullRefTx = UUID.randomUUID();
		UUID blankRefTx = UUID.randomUUID();
		UUID firstDupTx = UUID.randomUUID();
		UUID secondDupTx = UUID.randomUUID();
		Instant txTime = Instant.parse("2026-11-21T04:00:00Z");

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(
						new BankStatementEntry("DUP-SYS-REF", "DEPOSIT", firstDupTx, Money.vnd(100_000), "SUCCESS", txTime)));
		when(queryRepository.findSettledBankTransactions(any(), any()))
				.thenReturn(List.of(
						txRow(nullRefTx, walletId, "DEPOSIT", 50_000L, "CONFIRMED", null, txTime),
						txRow(blankRefTx, walletId, "DEPOSIT", 60_000L, "CONFIRMED", "  ", txTime),
						txRow(firstDupTx, walletId, "DEPOSIT", 100_000L, "CONFIRMED", "DUP-SYS-REF", txTime),
						txRow(secondDupTx, walletId, "DEPOSIT", 999_000L, "CONFIRMED", "DUP-SYS-REF", txTime)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.issuesOpened()).isEqualTo(3);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_BANK_REF:2026-11-21:" + nullRefTx), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_BANK_REF:2026-11-21:" + blankRefTx), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:DUPLICATE_IN_SYSTEM:2026-11-21:DUP-SYS-REF"), anyString(), eq(NOW));
		// First entry kept (matches bank 100,000 + firstDupTx), so no AMOUNT_MISMATCH opened
		verify(issueRepository, never()).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:AMOUNT_MISMATCH:2026-11-21:DUP-SYS-REF"), anyString(), any());
	}

	@Test
	void statementComparisonDetectsCurrencyAndTransactionIdMismatch() {
		UUID walletId = UUID.randomUUID();
		UUID depTxId = UUID.randomUUID();
		UUID otherTxId = UUID.randomUUID();
		UUID currencyTxId = UUID.randomUUID();
		Instant txTime = Instant.parse("2026-11-21T04:00:00Z");

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(
						new BankStatementEntry("REF-TX-MISMATCH", "DEPOSIT", otherTxId, Money.vnd(100_000), "SUCCESS", txTime),
						new BankStatementEntry("REF-CUR-MISMATCH", "DEPOSIT", currencyTxId, Money.vnd(100_000), "SUCCESS", txTime)));
		when(queryRepository.findSettledBankTransactions(any(), any()))
				.thenReturn(List.of(
						txRow(depTxId, walletId, "DEPOSIT", 100_000L, "CONFIRMED", "REF-TX-MISMATCH", txTime),
						new TransactionHistoryRow(2L, currencyTxId, walletId, "DEPOSIT", "IN", 100_000L, "USD",
								"CONFIRMED", null, "BANK_SETTLEMENT", "REF-CUR-MISMATCH", null, null, txTime, txTime)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.issuesOpened()).isEqualTo(2);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:AMOUNT_MISMATCH:2026-11-21:REF-TX-MISMATCH"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:AMOUNT_MISMATCH:2026-11-21:REF-CUR-MISMATCH"), anyString(), eq(NOW));
	}

	@Test
	void stalePendingDepositValidatesTypeTransactionIdAmountAndCurrencyBeforeSettling() {
		UUID walletId = UUID.randomUUID();
		UUID badTypeDep = UUID.randomUUID();
		UUID badTxIdDep = UUID.randomUUID();
		UUID badAmountDep = UUID.randomUUID();
		UUID badCurrencyDep = UUID.randomUUID();
		Instant oldTime = NOW.minusSeconds(600);

		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(
						txRow(badTypeDep, walletId, "DEPOSIT", 100_000L, "PENDING", "REF-TYPE", oldTime),
						txRow(badTxIdDep, walletId, "DEPOSIT", 100_000L, "PENDING", "REF-TXID", oldTime),
						txRow(badAmountDep, walletId, "DEPOSIT", 100_000L, "PENDING", "REF-AMT", oldTime),
						new TransactionHistoryRow(4L, badCurrencyDep, walletId, "DEPOSIT", "IN", 100_000L, "USD",
								"PENDING", null, "BANK_SETTLEMENT", "REF-CUR", null, null, oldTime, oldTime)));
		when(mockBankGateway.findTransaction("REF-TYPE")).thenReturn(Optional.of(
				new BankTransaction("REF-TYPE", "PAYOUT", badTypeDep, Money.vnd(100_000), "SUCCESS", null, oldTime)));
		when(mockBankGateway.findTransaction("REF-TXID")).thenReturn(Optional.of(
				new BankTransaction("REF-TXID", "DEPOSIT", UUID.randomUUID(), Money.vnd(100_000), "SUCCESS", null, oldTime)));
		when(mockBankGateway.findTransaction("REF-AMT")).thenReturn(Optional.of(
				new BankTransaction("REF-AMT", "DEPOSIT", badAmountDep, Money.vnd(999_000), "SUCCESS", null, oldTime)));
		when(mockBankGateway.findTransaction("REF-CUR")).thenReturn(Optional.of(
				new BankTransaction("REF-CUR", "DEPOSIT", badCurrencyDep, Money.vnd(100_000), "SUCCESS", null, oldTime)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileStalePendingTransactions();

		assertThat(result.issuesOpened()).isEqualTo(4);
		verify(depositCommandHandler, never()).deposit(any(), any(), any(), any());
		verify(issueRepository, never()).resolveOpenByDedupeKey(anyString(), anyString(), anyString(), any());

		ArgumentCaptor<String> detailsCaptor = ArgumentCaptor.forClass(String.class);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + badTypeDep), detailsCaptor.capture(), eq(NOW));
		assertThat(detailsCaptor.getValue()).contains("PENDING_DEPOSIT_MISMATCH");
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + badTxIdDep), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + badAmountDep), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + badCurrencyDep), anyString(), eq(NOW));
	}

	@Test
	void crossDayFallbackMatchesWithinWindowAndLogsOffsetButOpensIssueWhenExceedingWindowOrInvariantMismatch(
			CapturedOutput output) {
		UUID walletId = UUID.randomUUID();
		UUID xdayBankTxId = UUID.randomUUID();
		UUID xdayBankFarTxId = UUID.randomUUID();
		UUID xdaySysTxId = UUID.randomUUID();
		UUID xdaySysFarTxId = UUID.randomUUID();
		UUID xdaySysBadAmtTxId = UUID.randomUUID();

		// 2026-11-21 23:58 ICT = 2026-11-21T16:58:00Z
		Instant lateReportDay = Instant.parse("2026-11-21T16:58:00Z");
		// 2026-11-22 00:35 ICT = 2026-11-21T17:35:00Z (dayOffset = 1 <= 3)
		Instant earlyNextDay = Instant.parse("2026-11-21T17:35:00Z");
		// 2026-11-26 10:00 ICT (dayOffset = 5 > 3)
		Instant fiveDaysLater = Instant.parse("2026-11-26T03:00:00Z");
		// 2026-11-20 23:58 ICT = 2026-11-20T16:58:00Z (dayOffset = 1 <= 3)
		Instant latePrevDay = Instant.parse("2026-11-20T16:58:00Z");
		// 2026-11-15 10:00 ICT (dayOffset = 6 > 3)
		Instant sixDaysEarlier = Instant.parse("2026-11-15T03:00:00Z");

		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(
						new BankStatementEntry("XDAY-BANK-OK", "PAYOUT", xdayBankTxId, Money.vnd(100_000), "SUCCESS", lateReportDay),
						new BankStatementEntry("XDAY-BANK-FAR", "PAYOUT", xdayBankFarTxId, Money.vnd(200_000), "SUCCESS", lateReportDay)));
		when(queryRepository.findSettledBankTransactions(any(), any()))
				.thenReturn(List.of(
						txRow(xdaySysTxId, walletId, "WITHDRAWAL", 300_000L, "CONFIRMED", "XDAY-SYS-OK", earlyNextDay),
						txRow(xdaySysFarTxId, walletId, "WITHDRAWAL", 400_000L, "CONFIRMED", "XDAY-SYS-FAR", earlyNextDay),
						txRow(xdaySysBadAmtTxId, walletId, "WITHDRAWAL", 500_000L, "CONFIRMED", "XDAY-SYS-BADAMT", earlyNextDay)));

		when(queryRepository.findConfirmedBankTxByReferences(List.of("XDAY-BANK-OK", "XDAY-BANK-FAR")))
				.thenReturn(Map.of(
						"XDAY-BANK-OK",
						List.of(txRow(xdayBankTxId, walletId, "WITHDRAWAL", 100_000L, "CONFIRMED", "XDAY-BANK-OK",
								earlyNextDay)),
						"XDAY-BANK-FAR",
						List.of(txRow(xdayBankFarTxId, walletId, "WITHDRAWAL", 200_000L, "CONFIRMED", "XDAY-BANK-FAR",
								fiveDaysLater))));

		when(mockBankGateway.findTransaction("XDAY-SYS-OK")).thenReturn(Optional.of(
				new BankTransaction("XDAY-SYS-OK", "PAYOUT", xdaySysTxId, Money.vnd(300_000), "SUCCESS", null, latePrevDay)));
		when(mockBankGateway.findTransaction("XDAY-SYS-FAR")).thenReturn(Optional.of(
				new BankTransaction("XDAY-SYS-FAR", "PAYOUT", xdaySysFarTxId, Money.vnd(400_000), "SUCCESS", null, sixDaysEarlier)));
		when(mockBankGateway.findTransaction("XDAY-SYS-BADAMT")).thenReturn(Optional.of(
				new BankTransaction("XDAY-SYS-BADAMT", "PAYOUT", xdaySysBadAmtTxId, Money.vnd(999_000), "SUCCESS", null, latePrevDay)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.issuesOpened()).isEqualTo(3);
		verify(issueRepository, never()).openIfAbsent(any(), eq("BANK_MISMATCH:EXTRA_IN_BANK:2026-11-21:XDAY-BANK-OK"),
				anyString(), any());
		verify(issueRepository, never()).openIfAbsent(any(), eq("BANK_MISMATCH:MISSING_IN_BANK:2026-11-21:XDAY-SYS-OK"),
				anyString(), any());
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:EXTRA_IN_BANK:2026-11-21:XDAY-BANK-FAR"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_IN_BANK:2026-11-21:XDAY-SYS-FAR"), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_IN_BANK:2026-11-21:XDAY-SYS-BADAMT"), anyString(), eq(NOW));
		assertThat(output.getOut()).contains("Bank reconciliation cross-day match: bankReference=XDAY-BANK-OK dayOffset=1");
		assertThat(output.getOut()).contains("Bank reconciliation cross-day match: bankReference=XDAY-SYS-OK dayOffset=1");
	}

	@Test
	void reconcileDateIsStatementOnlyAndDoesNotRunPendingOrFailedSweeps() {
		when(mockBankGateway.getDailyStatement(REPORT_DATE, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());

		ReconciliationRunResult result = service.reconcileDate(REPORT_DATE);

		assertThat(result.issuesOpened()).isZero();
		verify(queryRepository, never()).findStalePendingDeposits(any());
		verify(queryRepository, never()).findStalePendingWithdrawals(any());
		verify(queryRepository, never()).findFailedWithdrawalsBetween(any(), any());
	}

	@Test
	void runDailyReconciliationReconcilesYesterdayStatementAndExecutesSweeps() {
		LocalDate yesterday = REPORT_DATE.minusDays(1);
		when(mockBankGateway.getDailyStatement(yesterday, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());

		ReconciliationRunResult result = service.runDailyReconciliation();

		assertThat(result.issuesOpened()).isZero();
		verify(mockBankGateway).getDailyStatement(yesterday, BankReconciliationService.BANK_ZONE);
		verify(queryRepository).findStalePendingDeposits(NOW.minusSeconds(300));
		verify(queryRepository).findStalePendingWithdrawals(NOW.minusSeconds(300));
		verify(queryRepository).findFailedWithdrawalsBetween(any(), eq(NOW));
	}

	@Test
	void fiveMinuteSweepSuppressesTransientBankExceptionOnStalePendingDeposit() {
		UUID depositId = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		TransactionHistoryRow pending = txRow(depositId, walletId, "DEPOSIT", 500_000L, "PENDING",
				"REF-TIMEOUT-5M", NOW.minusSeconds(600));
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300)))
				.thenReturn(List.of(pending));
		when(mockBankGateway.findTransaction("REF-TIMEOUT-5M"))
				.thenThrow(new RuntimeException("transient gateway timeout"));
		when(depositCommandHandler.settleIfAlreadyVerified(eq(depositId), eq(walletId), any(), eq("REF-TIMEOUT-5M")))
				.thenReturn(false);

		ReconciliationRunResult result = service.reconcileStalePendingTransactions();

		assertThat(result.issuesOpened()).isZero();
		verify(issueRepository, never()).openIfAbsent(any(), any(), any(), any());
	}

	@Test
	void failedWithdrawalSweepPaginatesPast500RowBatchCap() {
		UUID walletId = UUID.randomUUID();
		Instant occurredAt = NOW.minusSeconds(7200);
		List<TransactionHistoryRow> firstBatch = new java.util.ArrayList<>(QueryRepository.DEFAULT_SWEEP_BATCH_SIZE);
		for (int i = 1; i <= QueryRepository.DEFAULT_SWEEP_BATCH_SIZE; i++) {
			firstBatch.add(new TransactionHistoryRow(i, UUID.randomUUID(), walletId, "WITHDRAWAL", "OUT",
					100_000L, "VND", "FAILED", null, "BANK_SETTLEMENT", null, null, "ERR", occurredAt, occurredAt));
		}
		UUID overflowId = UUID.randomUUID();
		TransactionHistoryRow overflowRow = new TransactionHistoryRow(501L, overflowId, walletId, "WITHDRAWAL", "OUT",
				100_000L, "VND", "FAILED", null, "BANK_SETTLEMENT", null, null, "ERR",
				occurredAt.plusSeconds(1), occurredAt.plusSeconds(1));

		when(mockBankGateway.getDailyStatement(REPORT_DATE.minusDays(1), BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findFailedWithdrawalsBetween(any(), eq(NOW))).thenReturn(firstBatch);
		when(queryRepository.findFailedWithdrawalsBetweenAfter(any(), eq(NOW), eq(occurredAt),
				eq((long) QueryRepository.DEFAULT_SWEEP_BATCH_SIZE), eq(QueryRepository.DEFAULT_SWEEP_BATCH_SIZE)))
				.thenReturn(List.of(overflowRow));

		service.runDailyReconciliation();

		verify(withdrawalCommandHandler).ensureCompensatedIfFailed(overflowId);
	}

	@Test
	void dailyEscalationRecordsLookupErrorInsteadOfMissingWhenFindTransactionThrows() {
		UUID walletId = UUID.randomUUID();
		UUID depositId = UUID.randomUUID();
		Instant olderThan24h = NOW.minusSeconds(90_000);
		TransactionHistoryRow pending = txRow(depositId, walletId, "DEPOSIT", 100_000L, "PENDING",
				"REF-ERR-24H", olderThan24h);

		when(mockBankGateway.getDailyStatement(REPORT_DATE.minusDays(1), BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300))).thenReturn(List.of(pending));
		when(mockBankGateway.findTransaction("REF-ERR-24H"))
				.thenThrow(new RuntimeException("bank gateway 503"));
		when(depositCommandHandler.settleIfAlreadyVerified(eq(depositId), eq(walletId), any(), eq("REF-ERR-24H")))
				.thenReturn(false);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.runDailyReconciliation();

		assertThat(result.issuesOpened()).isEqualTo(1);
		ArgumentCaptor<String> detailsCaptor = ArgumentCaptor.forClass(String.class);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + depositId), detailsCaptor.capture(), eq(NOW));
		assertThat(detailsCaptor.getValue())
				.contains("PENDING_DEPOSIT_UNRESOLVED")
				.contains("\"bankStatus\":\"LOOKUP_ERROR\"")
				.doesNotContain("\"bankStatus\":\"MISSING\"");
	}

	@Test
	void recordsBankReconciliationIssuesOpenedMetricInMeterRegistry() {
		io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
				new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		@SuppressWarnings("unchecked")
		org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterProvider =
				mock(org.springframework.beans.factory.ObjectProvider.class);
		when(meterProvider.getIfAvailable(any())).thenReturn(registry);

		BankReconciliationService metered = new BankReconciliationService(mockBankGateway, queryRepository,
				depositCommandHandler, withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC),
				false, 300L, 86_400L, 7, 1000, meterProvider);
		UUID depId = UUID.randomUUID();
		Instant olderThan24h = NOW.minusSeconds(90_000);
		TransactionHistoryRow pending = txRow(depId, UUID.randomUUID(), "DEPOSIT", 100_000L, "PENDING",
				"REF-METRIC", olderThan24h);
		when(mockBankGateway.getDailyStatement(REPORT_DATE.minusDays(1), BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300))).thenReturn(List.of(pending));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		metered.runDailyReconciliation();

		assertThat(registry.get("mini_banking.reconciliation.issues_opened")
				.tag("type", "bank").counter().count()).isEqualTo(1.0);
	}

	@Test
	void dailyEscalationOpensIssueWhenBankIsTerminalButDepositSettleReturnsPending() {
		UUID walletId = UUID.randomUUID();
		UUID depositId = UUID.randomUUID();
		Instant olderThan24h = NOW.minusSeconds(90_000);
		TransactionHistoryRow pending = txRow(depositId, walletId, "DEPOSIT", 100_000L, "PENDING",
				"REF-TERM-PEND", olderThan24h);

		when(mockBankGateway.getDailyStatement(REPORT_DATE.minusDays(1), BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of());
		when(queryRepository.findStalePendingDeposits(NOW.minusSeconds(300))).thenReturn(List.of(pending));
		when(mockBankGateway.findTransaction("REF-TERM-PEND")).thenReturn(Optional.of(
				new BankTransaction("REF-TERM-PEND", "DEPOSIT", depositId, Money.vnd(100_000),
						"REJECTED", "Declined", olderThan24h)));
		when(depositCommandHandler.deposit(depositId, walletId, Money.vnd(100_000), "REF-TERM-PEND"))
				.thenReturn(DepositStatus.PENDING);
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		ReconciliationRunResult result = service.runDailyReconciliation();

		assertThat(result.issuesOpened()).isEqualTo(1);
		ArgumentCaptor<String> detailsCaptor = ArgumentCaptor.forClass(String.class);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:PENDING_DEPOSIT:" + depositId), detailsCaptor.capture(), eq(NOW));
		assertThat(detailsCaptor.getValue())
				.contains("PENDING_DEPOSIT_UNRESOLVED")
				.contains("\"bankStatus\":\"REJECTED\"");
	}

	@Test
	void crossDayMatchRespectsZeroWindowAndDoesNotTreatSameDayOmissionAsCrossDayOnClosedDate() {
		LocalDate closedDate = REPORT_DATE.minusDays(1);
		Instant closedDayNoon = closedDate.atTime(12, 0).atZone(BankReconciliationService.BANK_ZONE).toInstant();
		UUID depositId = UUID.randomUUID();
		String ref = "REF-SAME-DAY-OMIT";
		TransactionHistoryRow settled = txRow(depositId, UUID.randomUUID(), "DEPOSIT", 250_000L, "CONFIRMED",
				ref, closedDayNoon);

		when(mockBankGateway.getDailyStatement(closedDate, BankReconciliationService.BANK_ZONE)).thenReturn(List.of());
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of(settled));
		when(mockBankGateway.findTransaction(ref)).thenReturn(Optional.of(
				new BankTransaction(ref, "DEPOSIT", depositId, Money.vnd(250_000), "SUCCESS", null, closedDayNoon)));
		when(issueRepository.openIfAbsent(any(), anyString(), anyString(), eq(NOW))).thenReturn(true);

		// Default window = 3: same-day (dayOffset == 0) missing from closed-day EOD statement MUST still open MISSING_IN_BANK
		ReconciliationRunResult resultWithWindow = service.reconcileDate(closedDate);
		assertThat(resultWithWindow.issuesOpened()).isEqualTo(1);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_IN_BANK:" + closedDate + ":" + ref), anyString(), eq(NOW));

		// Window = 0: disables cross-day fallback even when dayOffset == 1 (both MISSING_IN_BANK and EXTRA_IN_BANK)
		Instant nextDayNoon = closedDate.plusDays(1).atTime(12, 0).atZone(BankReconciliationService.BANK_ZONE).toInstant();
		UUID crossDayMissingId = UUID.randomUUID();
		String refMissingDay1 = "REF-DAY1-MISSING";
		TransactionHistoryRow sysDay0 = txRow(crossDayMissingId, UUID.randomUUID(), "DEPOSIT", 150_000L, "CONFIRMED",
				refMissingDay1, closedDayNoon);
		UUID crossDayExtraId = UUID.randomUUID();
		String refExtraDay1 = "REF-DAY1-EXTRA";
		BankStatementEntry bankExtraDay0 = new BankStatementEntry(refExtraDay1, "DEPOSIT", crossDayExtraId,
				Money.vnd(175_000), "SUCCESS", closedDayNoon);
		TransactionHistoryRow sysNextDay = txRow(crossDayExtraId, UUID.randomUUID(), "DEPOSIT", 175_000L, "CONFIRMED",
				refExtraDay1, nextDayNoon);
		UUID sameDayExtraId = UUID.randomUUID();
		String refExtraDay0 = "REF-DAY0-EXTRA";
		BankStatementEntry bankSameDayExtra = new BankStatementEntry(refExtraDay0, "DEPOSIT", sameDayExtraId,
				Money.vnd(125_000), "SUCCESS", closedDayNoon);
		TransactionHistoryRow sysSameDay = txRow(sameDayExtraId, UUID.randomUUID(), "DEPOSIT", 125_000L, "CONFIRMED",
				refExtraDay0, closedDayNoon);

		when(mockBankGateway.getDailyStatement(closedDate, BankReconciliationService.BANK_ZONE))
				.thenReturn(List.of(bankExtraDay0, bankSameDayExtra));
		when(queryRepository.findSettledBankTransactions(any(), any())).thenReturn(List.of(sysDay0));
		when(mockBankGateway.findTransaction(refMissingDay1)).thenReturn(Optional.of(
				new BankTransaction(refMissingDay1, "DEPOSIT", crossDayMissingId, Money.vnd(150_000),
						"SUCCESS", null, nextDayNoon)));
		when(queryRepository.findConfirmedBankTxByReferences(any())).thenReturn(Map.of(
				refExtraDay1, List.of(sysNextDay),
				refExtraDay0, List.of(sysSameDay)));

		// With window = 3 on closedDate: dayOffset == 1 matches both directions, but same-day (dayOffset == 0) EXTRA_IN_BANK opens
		ReconciliationRunResult resultWindow3 = service.reconcileDate(closedDate);
		assertThat(resultWindow3.issuesOpened()).isEqualTo(1);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:EXTRA_IN_BANK:" + closedDate + ":" + refExtraDay0), anyString(), eq(NOW));

		// With window = 0: disables cross-day fallback for dayOffset == 1 in both directions (all 3 open)
		BankReconciliationService zeroWindowService = new BankReconciliationService(mockBankGateway, queryRepository,
				depositCommandHandler, withdrawalCommandHandler, issueRepository, Clock.fixed(NOW, ZoneOffset.UTC),
				false, 300L, 86_400L, 7, 0);
		ReconciliationRunResult resultZeroWindow = zeroWindowService.reconcileDate(closedDate);
		assertThat(resultZeroWindow.issuesOpened()).isEqualTo(3);
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:MISSING_IN_BANK:" + closedDate + ":" + refMissingDay1), anyString(), eq(NOW));
		verify(issueRepository).openIfAbsent(eq(ReconciliationIssueType.BANK_MISMATCH),
				eq("BANK_MISMATCH:EXTRA_IN_BANK:" + closedDate + ":" + refExtraDay1), anyString(), eq(NOW));
	}

	private static TransactionHistoryRow txRow(UUID txId, UUID walletId, String txType, long amount,
			String status, String bankRef, Instant occurredAt) {
		return new TransactionHistoryRow(1L, txId, walletId, txType, "DEPOSIT".equals(txType) ? "IN" : "OUT",
				amount, "VND", status, null, "BANK_SETTLEMENT", bankRef, null, null, occurredAt, occurredAt);
	}
}
