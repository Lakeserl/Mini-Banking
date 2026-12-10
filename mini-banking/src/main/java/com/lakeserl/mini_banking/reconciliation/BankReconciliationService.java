package com.lakeserl.mini_banking.reconciliation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.lakeserl.mini_banking.deposit.command.DepositCommandHandler;
import com.lakeserl.mini_banking.deposit.domain.DepositStatus;
import com.lakeserl.mini_banking.mockbank.MockBankGateway;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankStatementEntry;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankTransaction;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.TransactionHistoryRow;
import com.lakeserl.mini_banking.reconciliation.InternalReconciliationService.ReconciliationRunResult;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler.ReconcileOutcome;

import tools.jackson.databind.json.JsonMapper;

/**
 * Bank reconciliation service:
 * <ul>
 *   <li>Every 5 minutes (configurable): settles stale {@code PENDING} deposits and withdrawals
 *       without escalating transient bank timeouts as alerts.</li>
 *   <li>Daily at 00:16 {@code Asia/Ho_Chi_Minh}: compares bank statements against settled system
 *       transactions, escalates {@code PENDING} items unresolved past the escalation threshold
 *       (default 24h), and ensures {@code FAILED} withdrawals within the lookback window are compensated.</li>
 * </ul>
 */
@Service
public class BankReconciliationService {

	private static final Logger log = LoggerFactory.getLogger(BankReconciliationService.class);
	public static final ZoneId BANK_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
	public static final String AUTO_RESOLVED_BY = "SYSTEM_RECONCILIATION";
	public static final long DEFAULT_PENDING_THRESHOLD_SECONDS = 300L;
	public static final long DEFAULT_PENDING_ESCALATION_THRESHOLD_SECONDS = 86_400L;
	public static final int DEFAULT_FAILED_WITHDRAWAL_LOOKBACK_DAYS = 7;
	public static final int DEFAULT_CROSS_DAY_MATCH_WINDOW_DAYS = 3;

	private final MockBankGateway mockBankGateway;
	private final QueryRepository queryRepository;
	private final DepositCommandHandler depositCommandHandler;
	private final WithdrawalCommandHandler withdrawalCommandHandler;
	private final ReconciliationIssueRepository issueRepository;
	private final Clock clock;
	private final boolean schedulerEnabled;
	private final long pendingDepositThresholdSeconds;
	private final long pendingEscalationThresholdSeconds;
	private final int failedWithdrawalLookbackDays;
	private final int crossDayMatchWindowDays;
	private final io.micrometer.core.instrument.Counter issuesOpenedCounter;
	private final JsonMapper mapper = JsonMapper.builder().build();

	public BankReconciliationService(
			MockBankGateway mockBankGateway,
			QueryRepository queryRepository,
			DepositCommandHandler depositCommandHandler,
			WithdrawalCommandHandler withdrawalCommandHandler,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			boolean schedulerEnabled,
			long pendingDepositThresholdSeconds,
			long pendingEscalationThresholdSeconds,
			int failedWithdrawalLookbackDays,
			int crossDayMatchWindowDays) {
		this(mockBankGateway, queryRepository, depositCommandHandler, withdrawalCommandHandler, issueRepository, clock,
				schedulerEnabled, pendingDepositThresholdSeconds, pendingEscalationThresholdSeconds,
				failedWithdrawalLookbackDays, crossDayMatchWindowDays, null);
	}

	@Autowired
	public BankReconciliationService(
			MockBankGateway mockBankGateway,
			QueryRepository queryRepository,
			DepositCommandHandler depositCommandHandler,
			WithdrawalCommandHandler withdrawalCommandHandler,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			@Value("${reconciliation.bank.enabled:true}") boolean schedulerEnabled,
			@Value("${reconciliation.bank.pending-deposit-threshold-seconds:"
					+ DEFAULT_PENDING_THRESHOLD_SECONDS + "}") long pendingDepositThresholdSeconds,
			@Value("${reconciliation.bank.pending-escalation-threshold-seconds:"
					+ DEFAULT_PENDING_ESCALATION_THRESHOLD_SECONDS + "}") long pendingEscalationThresholdSeconds,
			@Value("${reconciliation.bank.failed-withdrawal-lookback-days:"
					+ DEFAULT_FAILED_WITHDRAWAL_LOOKBACK_DAYS + "}") int failedWithdrawalLookbackDays,
			@Value("${reconciliation.bank.cross-day-match-window-days:"
					+ DEFAULT_CROSS_DAY_MATCH_WINDOW_DAYS + "}") int crossDayMatchWindowDays,
			org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
		this.mockBankGateway = Objects.requireNonNull(mockBankGateway, "mockBankGateway");
		this.queryRepository = Objects.requireNonNull(queryRepository, "queryRepository");
		this.depositCommandHandler = Objects.requireNonNull(depositCommandHandler, "depositCommandHandler");
		this.withdrawalCommandHandler = Objects.requireNonNull(withdrawalCommandHandler, "withdrawalCommandHandler");
		this.issueRepository = Objects.requireNonNull(issueRepository, "issueRepository");
		this.clock = Objects.requireNonNull(clock, "clock");
		if (pendingDepositThresholdSeconds < 0) {
			throw new IllegalArgumentException(
					"reconciliation.bank.pending-deposit-threshold-seconds must be >= 0, got "
							+ pendingDepositThresholdSeconds);
		}
		if (pendingEscalationThresholdSeconds < 0) {
			throw new IllegalArgumentException(
					"reconciliation.bank.pending-escalation-threshold-seconds must be >= 0, got "
							+ pendingEscalationThresholdSeconds);
		}
		if (failedWithdrawalLookbackDays < 1) {
			throw new IllegalArgumentException(
					"reconciliation.bank.failed-withdrawal-lookback-days must be >= 1, got "
							+ failedWithdrawalLookbackDays);
		}
		if (crossDayMatchWindowDays < 0) {
			throw new IllegalArgumentException(
					"reconciliation.bank.cross-day-match-window-days must be >= 0, got "
							+ crossDayMatchWindowDays);
		}
		this.schedulerEnabled = schedulerEnabled;
		this.pendingDepositThresholdSeconds = pendingDepositThresholdSeconds;
		this.pendingEscalationThresholdSeconds = pendingEscalationThresholdSeconds;
		this.failedWithdrawalLookbackDays = failedWithdrawalLookbackDays;
		this.crossDayMatchWindowDays = crossDayMatchWindowDays;
		io.micrometer.core.instrument.MeterRegistry meterRegistry = meterRegistryProvider != null
				? meterRegistryProvider.getIfAvailable(io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
				: new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		this.issuesOpenedCounter = io.micrometer.core.instrument.Counter
				.builder("mini_banking.reconciliation.issues_opened")
				.description("Count of reconciliation issues opened")
				.tag("type", "bank")
				.register(meterRegistry);
	}

	public BankReconciliationService(
			MockBankGateway mockBankGateway,
			QueryRepository queryRepository,
			DepositCommandHandler depositCommandHandler,
			WithdrawalCommandHandler withdrawalCommandHandler,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			boolean schedulerEnabled,
			long pendingDepositThresholdSeconds,
			long pendingEscalationThresholdSeconds,
			int failedWithdrawalLookbackDays) {
		this(mockBankGateway, queryRepository, depositCommandHandler, withdrawalCommandHandler, issueRepository, clock,
				schedulerEnabled, pendingDepositThresholdSeconds, pendingEscalationThresholdSeconds,
				failedWithdrawalLookbackDays, DEFAULT_CROSS_DAY_MATCH_WINDOW_DAYS);
	}

	@Scheduled(cron = "${reconciliation.bank.cron:0 16 0 * * *}", zone = "Asia/Ho_Chi_Minh")
	void scheduledDailyRun() {
		if (!schedulerEnabled) {
			return;
		}
		try {
			runDailyReconciliation();
		} catch (RuntimeException ex) {
			log.error("Scheduled daily bank reconciliation failed", ex);
		}
	}

	public ReconciliationRunResult runDailyReconciliation() {
		LocalDate yesterday = clock.instant().atZone(BANK_ZONE).toLocalDate().minusDays(1);
		return reconcileDate(yesterday, true);
	}

	@Scheduled(cron = "${reconciliation.bank.pending-cron:0 */5 * * * *}", zone = "Asia/Ho_Chi_Minh")
	void scheduledPendingRun() {
		if (!schedulerEnabled) {
			return;
		}
		try {
			reconcileStalePendingTransactions();
		} catch (RuntimeException ex) {
			log.error("Scheduled pending bank reconciliation failed", ex);
		}
	}

	public ReconciliationRunResult reconcileStalePendingTransactions() {
		Instant checkedAt = clock.instant();
		int opened = 0;
		opened += reconcileStalePendingDeposits(checkedAt, false);
		opened += reconcileStalePendingWithdrawals(checkedAt, false);
		log.info("Pending bank reconciliation completed: issuesOpened={}", opened);
		return new ReconciliationRunResult("BANK_PENDING", opened, checkedAt);
	}

	public ReconciliationRunResult reconcileDate(LocalDate date) {
		return reconcileDate(date, false);
	}

	public ReconciliationRunResult reconcileDate(LocalDate date, boolean includeSweeps) {
		Objects.requireNonNull(date, "date");
		Instant checkedAt = clock.instant();
		int opened = 0;

		Instant dayStart = date.atStartOfDay(BANK_ZONE).toInstant();
		Instant dayEnd = date.plusDays(1).atStartOfDay(BANK_ZONE).toInstant();

		List<BankStatementEntry> statement = mockBankGateway.getDailyStatement(date, BANK_ZONE);
		if (statement == null) {
			statement = List.of();
		}
		List<TransactionHistoryRow> settledSystem = queryRepository.findSettledBankTransactions(dayStart, dayEnd);

		Map<String, BankStatementEntry> bankByRef = new LinkedHashMap<>();
		Set<String> duplicateRefs = new HashSet<>();
		for (int i = 0; i < statement.size(); i++) {
			BankStatementEntry entry = statement.get(i);
			if (entry == null) {
				if (openIssue("BANK_MISMATCH:MALFORMED_STATEMENT:" + date + ":INDEX:" + i,
						malformedStatementDetails(date, i, null, "NULL_ENTRY"), checkedAt)) {
					opened++;
				}
				continue;
			}
			String status = entry.status();
			if (status == null || status.isBlank()) {
				String keyId = statementMalformedId(entry, i);
				if (openIssue("BANK_MISMATCH:MALFORMED_STATEMENT:" + date + ":" + keyId,
						malformedStatementDetails(date, i, entry, "MISSING_STATUS"), checkedAt)) {
					opened++;
				}
				continue;
			}
			if (!"SUCCESS".equals(status)) {
				continue;
			}
			String malformedReason = validateSuccessStatementEntry(entry);
			if (malformedReason != null) {
				String keyId = statementMalformedId(entry, i);
				if (openIssue("BANK_MISMATCH:MALFORMED_STATEMENT:" + date + ":" + keyId,
						malformedStatementDetails(date, i, entry, malformedReason), checkedAt)) {
					opened++;
				}
				continue;
			}
			String ref = entry.bankReference();
			if (bankByRef.containsKey(ref)) {
				if (duplicateRefs.add(ref)) {
					if (openIssue("BANK_MISMATCH:DUPLICATE:" + date + ":" + ref,
							Map.of("kind", "DUPLICATE_IN_BANK", "date", date.toString(),
									"bankReference", ref),
							checkedAt)) {
						opened++;
					}
				}
			} else {
				bankByRef.put(ref, entry);
			}
		}

		Map<String, TransactionHistoryRow> systemByRef = new LinkedHashMap<>();
		Set<String> duplicateSystemRefs = new HashSet<>();
		for (TransactionHistoryRow row : settledSystem) {
			String ref = row.bankReference();
			if (ref == null || ref.isBlank()) {
				if (openIssue("BANK_MISMATCH:MISSING_BANK_REF:" + date + ":" + row.transactionId(),
						missingBankRefDetails(date, row), checkedAt)) {
					opened++;
				}
				continue;
			}
			if (systemByRef.containsKey(ref)) {
				if (duplicateSystemRefs.add(ref)) {
					if (openIssue("BANK_MISMATCH:DUPLICATE_IN_SYSTEM:" + date + ":" + ref,
							duplicateInSystemDetails(date, ref, systemByRef.get(ref), row), checkedAt)) {
						opened++;
					}
				}
				continue;
			}
			systemByRef.put(ref, row);
		}

		List<String> unmatchedBankRefs = new ArrayList<>();
		for (String ref : bankByRef.keySet()) {
			if (!systemByRef.containsKey(ref)) {
				unmatchedBankRefs.add(ref);
			}
		}
		Map<String, List<TransactionHistoryRow>> crossDaySystemByRef = unmatchedBankRefs.isEmpty()
				? Map.of()
				: queryRepository.findConfirmedBankTxByReferences(unmatchedBankRefs);

		for (Map.Entry<String, BankStatementEntry> e : bankByRef.entrySet()) {
			String ref = e.getKey();
			BankStatementEntry bank = e.getValue();
			TransactionHistoryRow sys = systemByRef.get(ref);
			if (sys == null) {
				if (isCrossDayMatchedInSystem(date, ref, bank, crossDaySystemByRef.getOrDefault(ref, List.of()))) {
					continue;
				}
				if (openIssue("BANK_MISMATCH:EXTRA_IN_BANK:" + date + ":" + ref,
						Map.of("kind", "EXTRA_IN_BANK", "date", date.toString(), "bankReference", ref,
								"bankAmount", bank.amount().amount(), "bankType", bank.type()),
						checkedAt)) {
					opened++;
				}
				continue;
			}
			if (!matchesStatementEntry(sys, bank)) {
				if (openIssue("BANK_MISMATCH:AMOUNT_MISMATCH:" + date + ":" + ref,
						statementMismatchDetails(date, ref, sys, bank),
						checkedAt)) {
					opened++;
				}
			}
		}

		for (Map.Entry<String, TransactionHistoryRow> e : systemByRef.entrySet()) {
			String ref = e.getKey();
			if (!bankByRef.containsKey(ref)) {
				TransactionHistoryRow sys = e.getValue();
				if (isCrossDayMatchedInBank(date, ref, sys)) {
					continue;
				}
				if (openIssue("BANK_MISMATCH:MISSING_IN_BANK:" + date + ":" + ref,
						Map.of("kind", "MISSING_IN_BANK", "date", date.toString(), "bankReference", ref,
								"transactionId", sys.transactionId().toString(), "systemAmount", sys.amount()),
						checkedAt)) {
					opened++;
				}
			}
		}

		if (includeSweeps) {
			opened += reconcileStalePendingDeposits(checkedAt, true);
			opened += reconcileStalePendingWithdrawals(checkedAt, true);
			opened += reconcileUncompensatedFailedWithdrawals(dayStart, checkedAt);
		}

		log.info("Bank reconciliation completed: date={}, includeSweeps={}, issuesOpened={}",
				date, includeSweeps, opened);
		return new ReconciliationRunResult("BANK", opened, checkedAt);
	}

	private static final int MAX_SWEEP_BATCHES = 200;

	private int reconcileStalePendingDeposits(Instant checkedAt, boolean escalateUnresolved) {
		int opened = 0;
		Instant settleCutoff = checkedAt.minusSeconds(pendingDepositThresholdSeconds);
		Instant escalationCutoff = checkedAt.minusSeconds(pendingEscalationThresholdSeconds);
		List<TransactionHistoryRow> batch = queryRepository.findStalePendingDeposits(settleCutoff);
		int batches = 0;
		while (!batch.isEmpty()) {
			for (TransactionHistoryRow pending : batch) {
				opened += reconcileSinglePendingDeposit(pending, checkedAt, escalationCutoff, escalateUnresolved);
			}
			batches++;
			if (batch.size() < QueryRepository.DEFAULT_SWEEP_BATCH_SIZE) {
				break;
			}
			if (batches >= MAX_SWEEP_BATCHES) {
				log.warn("Bank reconciliation sweep reached batch cap ({} batches); remaining rows deferred to next cycle",
						MAX_SWEEP_BATCHES);
				break;
			}
			TransactionHistoryRow last = batch.getLast();
			batch = queryRepository.findStalePendingDepositsAfter(settleCutoff, last.occurredAt(), last.id(),
					QueryRepository.DEFAULT_SWEEP_BATCH_SIZE);
		}
		return opened;
	}

	private int reconcileSinglePendingDeposit(TransactionHistoryRow pending, Instant checkedAt,
			Instant escalationCutoff, boolean escalateUnresolved) {
		int opened = 0;
		String dedupeKey = boundDedupeKey("BANK_MISMATCH:PENDING_DEPOSIT:" + pending.transactionId());
		String ref = pending.bankReference();
		try {
			Optional<BankTransaction> bankTx = Optional.empty();
			boolean bankLookupFailed = false;
			if (ref != null && !ref.isBlank()) {
				try {
					bankTx = mockBankGateway.findTransaction(ref);
				} catch (RuntimeException ex) {
					bankLookupFailed = true;
					log.warn("Could not read bank transaction details for reference {}", ref, ex);
				}
			}
			if (bankTx.isPresent()
					&& ("SUCCESS".equals(bankTx.get().status()) || "REJECTED".equals(bankTx.get().status()))) {
				BankTransaction tx = bankTx.get();
				if (!matchesPendingDeposit(pending, tx)) {
					if (openIssue(dedupeKey, pendingDepositMismatchDetails(pending, ref, tx), checkedAt)) {
						opened++;
					}
					return opened;
				}
				Money money = new Money(pending.amount(), Currency.valueOf(pending.currency()));
				try {
					DepositStatus settledStatus = depositCommandHandler.deposit(pending.transactionId(),
							pending.walletId(), money, ref);
					if (settledStatus != DepositStatus.PENDING) {
						issueRepository.resolveOpenByDedupeKey(dedupeKey, AUTO_RESOLVED_BY,
								"Auto-resolved: pending deposit settled (" + settledStatus + ")", checkedAt);
					} else if (escalateUnresolved && !pending.occurredAt().isAfter(escalationCutoff)) {
						if (openIssue(dedupeKey,
								Map.of("kind", "PENDING_DEPOSIT_UNRESOLVED",
										"depositId", pending.transactionId().toString(),
										"walletId", pending.walletId().toString(),
										"bankReference", ref != null ? ref : "",
										"bankStatus", tx.status()),
								checkedAt)) {
							opened++;
						}
					}
				} catch (RuntimeException ex) {
					log.warn("Failed to settle stale pending deposit {}; opening reconciliation issue",
							pending.transactionId(), ex);
					if (openIssue(dedupeKey,
							Map.of("kind", "PENDING_DEPOSIT_SETTLE_FAILED",
									"depositId", pending.transactionId().toString(),
									"walletId", pending.walletId().toString(),
									"bankReference", ref != null ? ref : "",
									"bankStatus", tx.status(),
									"error", ex.getClass().getSimpleName()),
							checkedAt)) {
						opened++;
					}
				}
			} else {
				boolean settled = false;
				if (ref != null && !ref.isBlank()) {
					Money money = new Money(pending.amount(), Currency.valueOf(pending.currency()));
					settled = depositCommandHandler.settleIfAlreadyVerified(
							pending.transactionId(), pending.walletId(), money, ref);
				}
				if (settled) {
					issueRepository.resolveOpenByDedupeKey(dedupeKey, AUTO_RESOLVED_BY,
							"Auto-resolved: already-verified pending deposit settled", checkedAt);
				} else if (escalateUnresolved && !pending.occurredAt().isAfter(escalationCutoff)) {
					String bankStatus = bankLookupFailed
							? "LOOKUP_ERROR"
							: bankTx.map(BankTransaction::status).orElse("MISSING");
					if (openIssue(dedupeKey,
							Map.of("kind", "PENDING_DEPOSIT_UNRESOLVED",
									"depositId", pending.transactionId().toString(),
									"walletId", pending.walletId().toString(),
									"bankReference", ref != null ? ref : "",
									"bankStatus", bankStatus),
							checkedAt)) {
						opened++;
					}
				}
			}
		} catch (RuntimeException ex) {
			log.warn("Failed to reconcile stale pending deposit {}; opening reconciliation issue",
					pending.transactionId(), ex);
			if (openIssue(dedupeKey,
					Map.of("kind", "PENDING_DEPOSIT_SETTLE_FAILED",
							"depositId", pending.transactionId().toString(),
							"walletId", pending.walletId().toString(),
							"bankReference", ref != null ? ref : "",
							"error", ex.getClass().getSimpleName()),
					checkedAt)) {
				opened++;
			}
		}
		return opened;
	}

	private int reconcileStalePendingWithdrawals(Instant checkedAt, boolean escalateUnresolved) {
		int opened = 0;
		Instant settleCutoff = checkedAt.minusSeconds(pendingDepositThresholdSeconds);
		Instant escalationCutoff = checkedAt.minusSeconds(pendingEscalationThresholdSeconds);
		List<TransactionHistoryRow> batch = queryRepository.findStalePendingWithdrawals(settleCutoff);
		int batches = 0;
		while (!batch.isEmpty()) {
			for (TransactionHistoryRow pending : batch) {
				opened += reconcileSinglePendingWithdrawal(pending, checkedAt, escalationCutoff, escalateUnresolved);
			}
			batches++;
			if (batch.size() < QueryRepository.DEFAULT_SWEEP_BATCH_SIZE) {
				break;
			}
			if (batches >= MAX_SWEEP_BATCHES) {
				log.warn("Bank reconciliation sweep reached batch cap ({} batches); remaining rows deferred to next cycle",
						MAX_SWEEP_BATCHES);
				break;
			}
			TransactionHistoryRow last = batch.getLast();
			batch = queryRepository.findStalePendingWithdrawalsAfter(settleCutoff, last.occurredAt(), last.id(),
					QueryRepository.DEFAULT_SWEEP_BATCH_SIZE);
		}
		return opened;
	}

	private int reconcileSinglePendingWithdrawal(TransactionHistoryRow pending, Instant checkedAt,
			Instant escalationCutoff, boolean escalateUnresolved) {
		int opened = 0;
		String dedupeKey = boundDedupeKey("BANK_MISMATCH:PENDING_WITHDRAWAL:" + pending.transactionId());
		try {
			ReconcileOutcome outcome = withdrawalCommandHandler.reconcilePendingWithdrawal(pending.transactionId());
			switch (outcome) {
				case SETTLED -> issueRepository.resolveOpenByDedupeKey(dedupeKey, AUTO_RESOLVED_BY,
						"Auto-resolved: pending withdrawal settled", checkedAt);
				case MISMATCH -> {
					Optional<BankTransaction> bankTx = safeFindPayout(pending.transactionId());
					if (openIssue(dedupeKey,
							Map.of("kind", "PENDING_WITHDRAWAL_MISMATCH",
									"withdrawalId", pending.transactionId().toString(),
									"walletId", pending.walletId().toString(),
									"amount", pending.amount(),
									"bankStatus", bankTx.map(BankTransaction::status).orElse("MISSING"),
									"bankAmount", bankTx.map(t -> t.amount() != null ? t.amount().amount() : -1L)
											.orElse(-1L),
									"bankReference", bankTx.map(t -> t.bankReference() != null ? t.bankReference() : "")
											.orElse("")),
							checkedAt)) {
						opened++;
					}
				}
				case UNRESOLVED -> {
					if (escalateUnresolved && !pending.occurredAt().isAfter(escalationCutoff)) {
						Optional<BankTransaction> bankTx = safeFindPayout(pending.transactionId());
						if (openIssue(dedupeKey,
								Map.of("kind", "PENDING_WITHDRAWAL_UNRESOLVED",
										"withdrawalId", pending.transactionId().toString(),
										"walletId", pending.walletId().toString(),
										"amount", pending.amount(),
										"bankStatus", bankTx.map(BankTransaction::status).orElse("MISSING")),
								checkedAt)) {
							opened++;
						}
					}
				}
			}
		} catch (RuntimeException ex) {
			log.warn("Failed to reconcile stale pending withdrawal {}; opening reconciliation issue",
					pending.transactionId(), ex);
			if (openIssue(dedupeKey,
					Map.of("kind", "PENDING_WITHDRAWAL_SETTLE_FAILED",
							"withdrawalId", pending.transactionId().toString(),
							"walletId", pending.walletId().toString(),
							"amount", pending.amount(),
							"error", ex.getClass().getSimpleName()),
					checkedAt)) {
				opened++;
			}
		}
		return opened;
	}

	private int reconcileUncompensatedFailedWithdrawals(Instant dayStart, Instant checkedAt) {
		int opened = 0;
		Instant lookbackStart = checkedAt.minus(Duration.ofDays(failedWithdrawalLookbackDays));
		Instant dayLookback = dayStart.minus(Duration.ofDays(1));
		Instant from = dayLookback.isBefore(lookbackStart) ? dayLookback : lookbackStart;
		List<TransactionHistoryRow> batch = queryRepository.findFailedWithdrawalsBetween(from, checkedAt);
		int batches = 0;
		while (!batch.isEmpty()) {
			for (TransactionHistoryRow failed : batch) {
				String dedupeKey = boundDedupeKey("BANK_MISMATCH:FAILED_WITHDRAWAL_COMPENSATION:" + failed.transactionId());
				try {
					withdrawalCommandHandler.ensureCompensatedIfFailed(failed.transactionId());
					issueRepository.resolveOpenByDedupeKey(dedupeKey, AUTO_RESOLVED_BY,
							"Auto-resolved: failed withdrawal compensation verified", checkedAt);
				} catch (RuntimeException ex) {
					log.warn("Failed to verify compensation for failed withdrawal {}; opening reconciliation issue",
							failed.transactionId(), ex);
					if (openIssue(dedupeKey,
							Map.of("kind", "FAILED_WITHDRAWAL_COMPENSATION_ERROR",
									"withdrawalId", failed.transactionId().toString(),
									"walletId", failed.walletId().toString(),
									"amount", failed.amount(),
									"error", ex.getClass().getSimpleName()),
							checkedAt)) {
						opened++;
					}
				}
			}
			batches++;
			if (batch.size() < QueryRepository.DEFAULT_SWEEP_BATCH_SIZE) {
				break;
			}
			if (batches >= MAX_SWEEP_BATCHES) {
				log.warn("Bank reconciliation sweep reached batch cap ({} batches); remaining rows deferred to next cycle",
						MAX_SWEEP_BATCHES);
				break;
			}
			TransactionHistoryRow last = batch.getLast();
			batch = queryRepository.findFailedWithdrawalsBetweenAfter(from, checkedAt, last.updatedAt(), last.id(),
					QueryRepository.DEFAULT_SWEEP_BATCH_SIZE);
		}
		return opened;
	}

	private static String validateSuccessStatementEntry(BankStatementEntry entry) {
		if (entry.bankReference() == null || entry.bankReference().isBlank()) {
			return "MISSING_BANK_REFERENCE";
		}
		if (entry.type() == null || entry.type().isBlank()) {
			return "MISSING_TYPE";
		}
		if (entry.amount() == null || entry.amount().currency() == null) {
			return "MISSING_AMOUNT";
		}
		if (entry.transactionId() == null) {
			return "MISSING_TRANSACTION_ID";
		}
		return null;
	}

	private static String statementMalformedId(BankStatementEntry entry, int index) {
		if (entry != null && entry.bankReference() != null && !entry.bankReference().isBlank()) {
			return entry.bankReference();
		}
		if (entry != null && entry.transactionId() != null) {
			return entry.transactionId().toString();
		}
		return "INDEX:" + index;
	}

	private static Map<String, Object> malformedStatementDetails(LocalDate date, int index, BankStatementEntry entry,
			String reason) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("kind", "MALFORMED_STATEMENT");
		details.put("date", date.toString());
		details.put("index", index);
		details.put("reason", reason);
		if (entry != null) {
			details.put("bankReference", entry.bankReference() != null ? entry.bankReference() : "");
			details.put("bankType", entry.type() != null ? entry.type() : "");
			details.put("bankStatus", entry.status() != null ? entry.status() : "");
			details.put("transactionId", entry.transactionId() != null ? entry.transactionId().toString() : "");
		}
		return details;
	}

	private static Map<String, Object> missingBankRefDetails(LocalDate date, TransactionHistoryRow row) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("kind", "MISSING_BANK_REF");
		details.put("date", date.toString());
		details.put("transactionId", row.transactionId().toString());
		details.put("systemType", row.txType());
		details.put("systemAmount", row.amount());
		details.put("systemCurrency", row.currency());
		return details;
	}

	private static Map<String, Object> duplicateInSystemDetails(LocalDate date, String ref,
			TransactionHistoryRow first, TransactionHistoryRow duplicate) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("kind", "DUPLICATE_IN_SYSTEM");
		details.put("date", date.toString());
		details.put("bankReference", ref);
		details.put("firstTransactionId", first.transactionId().toString());
		details.put("duplicateTransactionId", duplicate.transactionId().toString());
		return details;
	}

	private static boolean matchesStatementEntry(TransactionHistoryRow sys, BankStatementEntry bank) {
		String expectedBankType = "DEPOSIT".equals(sys.txType()) ? "DEPOSIT" : "PAYOUT";
		return sys.amount() == bank.amount().amount()
				&& Objects.equals(sys.currency(), bank.amount().currency().name())
				&& expectedBankType.equals(bank.type())
				&& Objects.equals(sys.transactionId(), bank.transactionId());
	}

	private static Map<String, Object> statementMismatchDetails(LocalDate date, String ref,
			TransactionHistoryRow sys, BankStatementEntry bank) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("kind", "AMOUNT_MISMATCH");
		details.put("date", date.toString());
		details.put("bankReference", ref);
		details.put("systemAmount", sys.amount());
		details.put("bankAmount", bank.amount().amount());
		details.put("systemCurrency", sys.currency() != null ? sys.currency() : "");
		details.put("bankCurrency", bank.amount().currency().name());
		details.put("systemType", sys.txType());
		details.put("bankType", bank.type());
		details.put("systemTransactionId", sys.transactionId().toString());
		details.put("bankTransactionId", bank.transactionId().toString());
		return details;
	}

	private static boolean matchesPendingDeposit(TransactionHistoryRow pending, BankTransaction tx) {
		return "DEPOSIT".equals(tx.type())
				&& Objects.equals(pending.transactionId(), tx.transactionId())
				&& tx.amount() != null
				&& tx.amount().amount() == pending.amount()
				&& tx.amount().currency() != null
				&& Objects.equals(pending.currency(), tx.amount().currency().name());
	}

	private static Map<String, Object> pendingDepositMismatchDetails(TransactionHistoryRow pending, String ref,
			BankTransaction tx) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("kind", "PENDING_DEPOSIT_MISMATCH");
		details.put("depositId", pending.transactionId().toString());
		details.put("walletId", pending.walletId().toString());
		details.put("bankReference", ref != null ? ref : "");
		details.put("systemAmount", pending.amount());
		details.put("systemCurrency", pending.currency() != null ? pending.currency() : "");
		details.put("bankType", tx.type() != null ? tx.type() : "");
		details.put("bankStatus", tx.status() != null ? tx.status() : "");
		details.put("bankAmount", tx.amount() != null ? tx.amount().amount() : -1L);
		details.put("bankCurrency", (tx.amount() != null && tx.amount().currency() != null)
				? tx.amount().currency().name()
				: "");
		details.put("bankTransactionId", tx.transactionId() != null ? tx.transactionId().toString() : "");
		return details;
	}

	private boolean isCrossDayMatchedInSystem(LocalDate statementDate, String bankReference, BankStatementEntry bank,
			List<TransactionHistoryRow> matches) {
		if (crossDayMatchWindowDays == 0 || matches.size() != 1) {
			return false;
		}
		TransactionHistoryRow sys = matches.getFirst();
		if (sys.updatedAt() == null || !matchesStatementEntry(sys, bank)) {
			return false;
		}
		LocalDate sysDate = sys.updatedAt().atZone(BANK_ZONE).toLocalDate();
		long dayOffset = Math.abs(ChronoUnit.DAYS.between(statementDate, sysDate));
		long minOffset = statementDate.isBefore(clock.instant().atZone(BANK_ZONE).toLocalDate()) ? 1L : 0L;
		if (dayOffset >= minOffset && dayOffset <= crossDayMatchWindowDays) {
			log.info("Bank reconciliation cross-day match: bankReference={} dayOffset={}", bankReference, dayOffset);
			return true;
		}
		return false;
	}

	private boolean isCrossDayMatchedInBank(LocalDate systemDate, String bankReference, TransactionHistoryRow sys) {
		if (crossDayMatchWindowDays == 0) {
			return false;
		}
		Optional<BankTransaction> bankTxOpt = safeFindTransaction(bankReference);
		if (bankTxOpt.isEmpty()) {
			return false;
		}
		BankTransaction tx = bankTxOpt.get();
		if (!"SUCCESS".equals(tx.status()) || tx.recordedAt() == null || !matchesBankTransaction(sys, tx)) {
			return false;
		}
		LocalDate bankDate = tx.recordedAt().atZone(BANK_ZONE).toLocalDate();
		long dayOffset = Math.abs(ChronoUnit.DAYS.between(systemDate, bankDate));
		long minOffset = systemDate.isBefore(clock.instant().atZone(BANK_ZONE).toLocalDate()) ? 1L : 0L;
		if (dayOffset >= minOffset && dayOffset <= crossDayMatchWindowDays) {
			log.info("Bank reconciliation cross-day match: bankReference={} dayOffset={}", bankReference, dayOffset);
			return true;
		}
		return false;
	}

	private static boolean matchesBankTransaction(TransactionHistoryRow sys, BankTransaction tx) {
		String expectedBankType = "DEPOSIT".equals(sys.txType()) ? "DEPOSIT" : "PAYOUT";
		return tx.amount() != null
				&& tx.amount().currency() != null
				&& sys.amount() == tx.amount().amount()
				&& Objects.equals(sys.currency(), tx.amount().currency().name())
				&& expectedBankType.equals(tx.type())
				&& Objects.equals(sys.transactionId(), tx.transactionId());
	}

	private Optional<BankTransaction> safeFindTransaction(String bankReference) {
		try {
			return mockBankGateway.findTransaction(bankReference);
		} catch (RuntimeException ex) {
			log.warn("Could not read bank transaction details for reference {}", bankReference, ex);
			return Optional.empty();
		}
	}

	private Optional<BankTransaction> safeFindPayout(UUID withdrawalId) {
		try {
			return mockBankGateway.findPayout(withdrawalId);
		} catch (RuntimeException ex) {
			log.warn("Could not read bank payout details for withdrawal {}", withdrawalId, ex);
			return Optional.empty();
		}
	}

	private boolean openIssue(String dedupeKey, Map<String, Object> details, Instant detectedAt) {
		String json = mapper.writeValueAsString(details);
		boolean opened = issueRepository.openIfAbsent(ReconciliationIssueType.BANK_MISMATCH, boundDedupeKey(dedupeKey),
				json, detectedAt);
		if (opened) {
			issuesOpenedCounter.increment();
		}
		return opened;
	}

	private static String boundDedupeKey(String dedupeKey) {
		if (dedupeKey.length() <= 128) {
			return dedupeKey;
		}
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			String hash = HexFormat.of().formatHex(digest.digest(dedupeKey.getBytes(StandardCharsets.UTF_8)));
			return dedupeKey.substring(0, 63) + ":" + hash;
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}
}
