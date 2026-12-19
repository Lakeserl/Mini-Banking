package com.lakeserl.mini_banking.reconciliation;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.projection.LedgerProjector;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.ClearingTxNet;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.DailyBalanceDrift;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.TxCurrencyKey;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.UnbalancedJournal;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.FirstUnprojectedWalletEvent;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletBalanceRow;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletEventSummary;
import com.lakeserl.mini_banking.query.projection.BalanceProjector;
import com.lakeserl.mini_banking.query.rebuild.ProjectionRebuildService;
import com.lakeserl.mini_banking.transfer.domain.TransferStatus;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore.InFlightClearingSaga;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore.TransferSagaSummary;
import com.lakeserl.mini_banking.wallet.domain.Wallet;
import com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * Hourly internal reconciliation verifying double-entry ledger invariants, per-transaction
 * {@code TRANSFER_CLEARING} balances past a grace window, and {@code wallet_balances} against
 * event-store replay. Never mutates balances or ledger entries.
 */
@Service
public class InternalReconciliationService {

	public static final int DEFAULT_WALLET_BATCH_SIZE = 500;
	public static final long DEFAULT_CLEARING_GRACE_SECONDS = 300L;
	public static final long DEFAULT_POST_REBUILD_GRACE_SECONDS = 300L;
	public static final long DEFAULT_PROJECTION_LAG_GRACE_SECONDS = 300L;
	public static final int DEFAULT_MAX_WALLETS_PER_RUN = 5000;
	public static final long DEFAULT_MAX_DURATION_MS = 60_000L;
	private static final String CLEARING_TX_KEY_PREFIX = "CLEARING_NON_ZERO:TX:";
	private static final String BALANCE_MISMATCH_KEY_PREFIX = "BALANCE_MISMATCH:";
	private static final String CONTROL_PARITY_KEY_PREFIX = "CONTROL_PARITY:";
	private static final String GL_DAILY_PARITY_KEY_PREFIX = "GL_DAILY_PARITY:";
	private static final int MAX_DEDUPE_KEY_LENGTH = 128;
	private static final Logger log = LoggerFactory.getLogger(InternalReconciliationService.class);
	private static final String CLEARING_GL_ACCOUNT = ChartOfAccounts.TRANSFER_CLEARING;

	public record ReconciliationRunResult(String runType, int issuesOpened, Instant checkedAt) {
	}

	private record DetectedIssue(String dedupeKey, Map<String, Object> details) {
	}

	private record ProjectionAuditResult(List<DetectedIssue> issuesToOpen, Set<UUID> cleanWalletIds, boolean truncated) {
	}

	private final LedgerQueryRepository ledgerQuery;
	private final TransferSagaStateStore sagaStateStore;
	private final QueryRepository queryRepository;
	private final WalletRepository walletRepository;
	private final ReconciliationIssueRepository issueRepository;
	private final Clock clock;
	private final boolean schedulerEnabled;
	private final int walletBatchSize;
	private final long clearingGraceSeconds;
	private final long postRebuildGraceSeconds;
	private final long projectionLagGraceSeconds;
	private final int maxWalletsPerRun;
	private final long maxDurationMs;
	private final ObjectProvider<ProjectionRebuildService> rebuildServiceProvider;
	private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider;
	private final ObjectProvider<LedgerProjector> ledgerProjectorProvider;
	private final ObjectProvider<BalanceProjector> balanceProjectorProvider;
	private final io.micrometer.core.instrument.Counter issuesOpenedCounter;
	private final JsonMapper mapper = JsonMapper.builder().build();

	public InternalReconciliationService(
			LedgerQueryRepository ledgerQuery,
			TransferSagaStateStore sagaStateStore,
			QueryRepository queryRepository,
			WalletRepository walletRepository,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			boolean schedulerEnabled,
			int walletBatchSize,
			long clearingGraceSeconds,
			long postRebuildGraceSeconds,
			long projectionLagGraceSeconds,
			int maxWalletsPerRun,
			long maxDurationMs,
			ObjectProvider<ProjectionRebuildService> rebuildServiceProvider,
			ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
		this(ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock,
				schedulerEnabled, walletBatchSize, clearingGraceSeconds, postRebuildGraceSeconds,
				projectionLagGraceSeconds, maxWalletsPerRun, maxDurationMs,
				rebuildServiceProvider, transactionManagerProvider, null, null, null);
	}

	public InternalReconciliationService(
			LedgerQueryRepository ledgerQuery,
			TransferSagaStateStore sagaStateStore,
			QueryRepository queryRepository,
			WalletRepository walletRepository,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			boolean schedulerEnabled,
			int walletBatchSize,
			long clearingGraceSeconds,
			long postRebuildGraceSeconds,
			long projectionLagGraceSeconds,
			int maxWalletsPerRun,
			long maxDurationMs,
			ObjectProvider<ProjectionRebuildService> rebuildServiceProvider,
			ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
			ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
		this(ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock,
				schedulerEnabled, walletBatchSize, clearingGraceSeconds, postRebuildGraceSeconds,
				projectionLagGraceSeconds, maxWalletsPerRun, maxDurationMs,
				rebuildServiceProvider, transactionManagerProvider, meterRegistryProvider, null, null);
	}

	@Autowired
	public InternalReconciliationService(
			LedgerQueryRepository ledgerQuery,
			TransferSagaStateStore sagaStateStore,
			QueryRepository queryRepository,
			WalletRepository walletRepository,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			@Value("${reconciliation.internal.enabled:true}") boolean schedulerEnabled,
			@Value("${reconciliation.internal.wallet-batch-size:" + DEFAULT_WALLET_BATCH_SIZE + "}") int walletBatchSize,
			@Value("${reconciliation.internal.clearing-grace-seconds:" + DEFAULT_CLEARING_GRACE_SECONDS + "}") long clearingGraceSeconds,
			@Value("${reconciliation.internal.post-rebuild-grace-seconds:" + DEFAULT_POST_REBUILD_GRACE_SECONDS + "}") long postRebuildGraceSeconds,
			@Value("${reconciliation.internal.projection-lag-grace-seconds:" + DEFAULT_PROJECTION_LAG_GRACE_SECONDS + "}") long projectionLagGraceSeconds,
			@Value("${reconciliation.internal.max-wallets-per-run:" + DEFAULT_MAX_WALLETS_PER_RUN + "}") int maxWalletsPerRun,
			@Value("${reconciliation.internal.max-duration-ms:" + DEFAULT_MAX_DURATION_MS + "}") long maxDurationMs,
			ObjectProvider<ProjectionRebuildService> rebuildServiceProvider,
			ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
			ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider,
			ObjectProvider<LedgerProjector> ledgerProjectorProvider,
			ObjectProvider<BalanceProjector> balanceProjectorProvider) {
		this.ledgerQuery = Objects.requireNonNull(ledgerQuery, "ledgerQuery");
		this.sagaStateStore = Objects.requireNonNull(sagaStateStore, "sagaStateStore");
		this.queryRepository = Objects.requireNonNull(queryRepository, "queryRepository");
		this.walletRepository = Objects.requireNonNull(walletRepository, "walletRepository");
		this.issueRepository = Objects.requireNonNull(issueRepository, "issueRepository");
		this.clock = Objects.requireNonNull(clock, "clock");
		if (walletBatchSize <= 0) {
			throw new IllegalArgumentException(
					"reconciliation.internal.wallet-batch-size must be positive, got " + walletBatchSize);
		}
		if (clearingGraceSeconds < 0) {
			throw new IllegalArgumentException(
					"reconciliation.internal.clearing-grace-seconds must be >= 0, got " + clearingGraceSeconds);
		}
		if (postRebuildGraceSeconds < 0) {
			throw new IllegalArgumentException(
					"reconciliation.internal.post-rebuild-grace-seconds must be >= 0, got " + postRebuildGraceSeconds);
		}
		if (projectionLagGraceSeconds < 0) {
			throw new IllegalArgumentException(
					"reconciliation.internal.projection-lag-grace-seconds must be >= 0, got " + projectionLagGraceSeconds);
		}
		if (maxWalletsPerRun <= 0) {
			throw new IllegalArgumentException(
					"reconciliation.internal.max-wallets-per-run must be positive, got " + maxWalletsPerRun);
		}
		if (maxDurationMs <= 0) {
			throw new IllegalArgumentException(
					"reconciliation.internal.max-duration-ms must be positive, got " + maxDurationMs);
		}
		this.schedulerEnabled = schedulerEnabled;
		this.walletBatchSize = walletBatchSize;
		this.clearingGraceSeconds = clearingGraceSeconds;
		this.postRebuildGraceSeconds = postRebuildGraceSeconds;
		this.projectionLagGraceSeconds = projectionLagGraceSeconds;
		this.maxWalletsPerRun = maxWalletsPerRun;
		this.maxDurationMs = maxDurationMs;
		this.rebuildServiceProvider = rebuildServiceProvider;
		this.transactionManagerProvider = transactionManagerProvider;
		this.ledgerProjectorProvider = ledgerProjectorProvider;
		this.balanceProjectorProvider = balanceProjectorProvider;
		io.micrometer.core.instrument.MeterRegistry meterRegistry = meterRegistryProvider != null
				? meterRegistryProvider.getIfAvailable(io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
				: new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		this.issuesOpenedCounter = io.micrometer.core.instrument.Counter
				.builder("mini_banking.reconciliation.issues_opened")
				.description("Count of reconciliation issues opened")
				.tag("type", "internal")
				.register(meterRegistry);
	}

	public InternalReconciliationService(
			LedgerQueryRepository ledgerQuery,
			TransferSagaStateStore sagaStateStore,
			QueryRepository queryRepository,
			WalletRepository walletRepository,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			boolean schedulerEnabled,
			int walletBatchSize,
			long clearingGraceSeconds,
			long postRebuildGraceSeconds,
			ObjectProvider<ProjectionRebuildService> rebuildServiceProvider) {
		this(ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock,
				schedulerEnabled, walletBatchSize, clearingGraceSeconds, postRebuildGraceSeconds,
				DEFAULT_PROJECTION_LAG_GRACE_SECONDS, DEFAULT_MAX_WALLETS_PER_RUN, DEFAULT_MAX_DURATION_MS,
				rebuildServiceProvider, null);
	}

	public InternalReconciliationService(
			LedgerQueryRepository ledgerQuery,
			TransferSagaStateStore sagaStateStore,
			QueryRepository queryRepository,
			WalletRepository walletRepository,
			ReconciliationIssueRepository issueRepository,
			Clock clock,
			boolean schedulerEnabled,
			int walletBatchSize) {
		this(ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock,
				schedulerEnabled, walletBatchSize, DEFAULT_CLEARING_GRACE_SECONDS, DEFAULT_POST_REBUILD_GRACE_SECONDS,
				null);
	}

	public InternalReconciliationService(
			LedgerQueryRepository ledgerQuery,
			TransferSagaStateStore sagaStateStore,
			QueryRepository queryRepository,
			WalletRepository walletRepository,
			ReconciliationIssueRepository issueRepository,
			Clock clock) {
		this(ledgerQuery, sagaStateStore, queryRepository, walletRepository, issueRepository, clock, false,
				DEFAULT_WALLET_BATCH_SIZE);
	}

	@Scheduled(fixedDelayString = "${reconciliation.internal.interval-ms:3600000}")
	void scheduledRun() {
		if (!schedulerEnabled) {
			return;
		}
		try {
			run();
		} catch (RuntimeException ex) {
			log.error("Scheduled internal reconciliation failed", ex);
		}
	}

	public ReconciliationRunResult run() {
		Instant checkedAt = clock.instant();
		int opened = 0;

		if (isRebuildActiveOrInCooldown(checkedAt)) {
			log.info("Skipping internal reconciliation during active projection rebuild or post-rebuild cooldown");
			return new ReconciliationRunResult("INTERNAL", 0, checkedAt);
		}

		Map<String, BigInteger> diffByCurrency = ledgerQuery.totalDebitMinusCreditByCurrency();
		if (diffByCurrency != null && !diffByCurrency.isEmpty()) {
			for (Map.Entry<String, BigInteger> entry : diffByCurrency.entrySet()) {
				if (entry.getValue() != null && entry.getValue().signum() != 0) {
					if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION,
							boundDedupeKey("INVARIANT_VIOLATION:GLOBAL:" + entry.getKey()),
							Map.of("currency", entry.getKey(), "debitMinusCredit", entry.getValue().toString()),
							checkedAt)) {
						opened++;
					}
				}
			}
		} else {
			long globalDiff = ledgerQuery.totalDebitMinusCredit();
			if (globalDiff != 0L) {
				if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION, "INVARIANT_VIOLATION:GLOBAL",
						Map.of("debitMinusCredit", globalDiff), checkedAt)) {
					opened++;
				}
			}
		}

		List<UnbalancedJournal> unbalancedJournals = ledgerQuery.unbalancedJournals();
		if (unbalancedJournals != null) {
			for (UnbalancedJournal j : unbalancedJournals) {
				if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION,
						boundDedupeKey("INVARIANT_VIOLATION:JOURNAL:" + j.journalId()),
						Map.of("journalId", j.journalId().toString(),
								"currency", j.currency(),
								"debitMinusCredit", j.debitMinusCredit().toString()),
						checkedAt)) {
					opened++;
				}
			}
		}

		List<UUID> unbalanced = ledgerQuery.unbalancedTransactions();
		if (unbalanced != null) {
			for (UUID txId : unbalanced) {
				if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION, "INVARIANT_VIOLATION:TX:" + txId,
						Map.of("transactionId", txId.toString()), checkedAt)) {
					opened++;
				}
			}
		}

		opened += reconcileClearingTransactions(checkedAt);
		opened += reconcileGlControlAndDailyBalances(checkedAt);

		ProjectionAuditResult audit = executeInReadOnlyRepeatableRead(
				() -> auditWalletProjectionsReadOnly(checkedAt));
		if (audit.truncated()) {
			log.warn("Wallet projection audit reached run budget (maxWalletsPerRun={}, maxDurationMs={}); remaining wallets were skipped in this run — increase max-wallets-per-run or max-duration-ms if needed",
					maxWalletsPerRun, maxDurationMs);
		}

		// All issue writes execute AFTER the read-only REPEATABLE READ transaction has closed.
		for (DetectedIssue issue : audit.issuesToOpen()) {
			if (openIssue(ReconciliationIssueType.BALANCE_MISMATCH, issue.dedupeKey(), issue.details(), checkedAt)) {
				opened++;
			}
		}

		if (!audit.cleanWalletIds().isEmpty()) {
			List<String> openBalanceKeys = issueRepository
					.findOpenDedupeKeysByType(ReconciliationIssueType.BALANCE_MISMATCH);
			for (String key : openBalanceKeys) {
				if (key != null && key.startsWith(BALANCE_MISMATCH_KEY_PREFIX)) {
					String rawId = key.substring(BALANCE_MISMATCH_KEY_PREFIX.length());
					try {
						UUID walletId = UUID.fromString(rawId);
						if (audit.cleanWalletIds().contains(walletId)) {
							issueRepository.resolveOpenByDedupeKey(key, BankReconciliationService.AUTO_RESOLVED_BY,
									"Auto-resolved: wallet projection matches event store", checkedAt);
						}
					} catch (IllegalArgumentException ignored) {
						// Ignore non-UUID dedupe keys.
					}
				}
			}
		}

		log.info("Internal reconciliation completed: issuesOpened={}", opened);
		return new ReconciliationRunResult("INTERNAL", opened, checkedAt);
	}

	private ProjectionAuditResult auditWalletProjectionsReadOnly(Instant checkedAt) {
		Instant auditStartedAt = clock.instant();
		Instant lagCutoff = checkedAt.minusSeconds(projectionLagGraceSeconds);
		List<DetectedIssue> issues = new ArrayList<>();
		Set<UUID> cleanWalletIds = new LinkedHashSet<>();
		Set<UUID> seenEventWalletIds = new LinkedHashSet<>();
		int inspected = 0;
		boolean truncated = false;

		UUID afterEventWalletId = null;
		while (true) {
			if (hasReachedBudget(inspected, auditStartedAt)) {
				truncated = true;
				break;
			}
			int remaining = maxWalletsPerRun - inspected;
			int fetchLimit = Math.min(walletBatchSize, remaining);
			List<WalletEventSummary> eventBatch = queryRepository.findWalletEventSummariesBatch(afterEventWalletId,
					fetchLimit);
			if (eventBatch.isEmpty()) {
				break;
			}
			List<UUID> batchIds = eventBatch.stream().map(WalletEventSummary::walletId).toList();
			Map<UUID, WalletBalanceRow> projectedById = queryRepository.findBalancesByIds(batchIds);

			Map<UUID, Long> laggedAfterVersion = new LinkedHashMap<>();
			for (WalletEventSummary summary : eventBatch) {
				WalletBalanceRow projected = projectedById.get(summary.walletId());
				if (projected == null) {
					laggedAfterVersion.put(summary.walletId(), 0L);
				} else if (projected.version() < summary.maxVersion()) {
					laggedAfterVersion.put(summary.walletId(), projected.version());
				}
			}
			Map<UUID, FirstUnprojectedWalletEvent> firstUnprojectedById = laggedAfterVersion.isEmpty()
					? Map.of()
					: queryRepository.findFirstUnprojectedWalletEvents(laggedAfterVersion);

			for (WalletEventSummary summary : eventBatch) {
				if (hasReachedBudget(inspected, auditStartedAt)) {
					truncated = true;
					break;
				}
				inspected++;
				UUID walletId = summary.walletId();
				seenEventWalletIds.add(walletId);
				WalletBalanceRow projected = projectedById.get(walletId);
				if (projected == null) {
					FirstUnprojectedWalletEvent firstUnprojected = (firstUnprojectedById != null)
							? firstUnprojectedById.get(walletId)
							: null;
					Instant lagAnchor = (firstUnprojected != null) ? firstUnprojected.occurredAt()
							: summary.maxOccurredAt();
					if (!lagAnchor.isAfter(lagCutoff)) {
						issues.add(new DetectedIssue(BALANCE_MISMATCH_KEY_PREFIX + walletId,
								missingInProjectionDetails(summary, firstUnprojected)));
					}
					continue;
				}
				if (projected.version() > summary.maxVersion()) {
					issues.add(new DetectedIssue(BALANCE_MISMATCH_KEY_PREFIX + walletId,
							versionAheadDetails(summary, projected)));
					continue;
				}
				if (projected.version() < summary.maxVersion()) {
					FirstUnprojectedWalletEvent firstUnprojected = (firstUnprojectedById != null)
							? firstUnprojectedById.get(walletId)
							: null;
					Instant lagAnchor = (firstUnprojected != null) ? firstUnprojected.occurredAt()
							: summary.maxOccurredAt();
					if (!lagAnchor.isAfter(lagCutoff)) {
						issues.add(new DetectedIssue(BALANCE_MISMATCH_KEY_PREFIX + walletId,
								versionLagDetails(summary, projected, firstUnprojected)));
					}
					continue;
				}
				Optional<Wallet> replayedOpt = walletRepository.load(walletId);
				if (replayedOpt.isEmpty()) {
					issues.add(new DetectedIssue(BALANCE_MISMATCH_KEY_PREFIX + walletId,
							missingInEventStoreDetails(projected)));
					continue;
				}
				Wallet replayed = replayedOpt.get();
				boolean threeBalanceBroken = projected.ledgerBalance() != replayed.balance().amount()
						|| projected.availableBalance() != projected.ledgerBalance() - projected.holdAmount()
						|| projected.balance() != projected.availableBalance();
				if (replayed.committedVersion() != projected.version()
						|| threeBalanceBroken
						|| !Objects.equals(projected.status(), replayed.status().name())
						|| !Objects.equals(projected.ownerId(), replayed.ownerId())
						|| !Objects.equals(projected.currency(), replayed.currency().name())) {
					issues.add(new DetectedIssue(BALANCE_MISMATCH_KEY_PREFIX + walletId,
							projectionDriftDetails(projected, replayed)));
				} else {
					cleanWalletIds.add(walletId);
				}
			}

			if (truncated || eventBatch.size() < fetchLimit) {
				break;
			}
			afterEventWalletId = eventBatch.getLast().walletId();
		}

		if (!truncated) {
			UUID afterProjectedId = null;
			while (true) {
				if (hasReachedBudget(inspected, auditStartedAt)) {
					truncated = true;
					break;
				}
				int fetchLimit = walletBatchSize;
				List<WalletBalanceRow> projectedBatch = queryRepository.findBalancesBatch(afterProjectedId, fetchLimit);
				if (projectedBatch.isEmpty()) {
					break;
				}
				List<WalletBalanceRow> unseenRows = new ArrayList<>();
				List<UUID> unseenIds = new ArrayList<>();
				for (WalletBalanceRow row : projectedBatch) {
					if (!seenEventWalletIds.contains(row.walletId())) {
						unseenRows.add(row);
						unseenIds.add(row.walletId());
					}
				}
				if (!unseenIds.isEmpty()) {
					Set<UUID> existingInEvents = queryRepository.findExistingWalletIdsInEvents(unseenIds);
					for (WalletBalanceRow row : unseenRows) {
						if (hasReachedBudget(inspected, auditStartedAt)) {
							truncated = true;
							break;
						}
						inspected++;
						if (!existingInEvents.contains(row.walletId())) {
							issues.add(new DetectedIssue(BALANCE_MISMATCH_KEY_PREFIX + row.walletId(),
									missingInEventStoreDetails(row)));
						}
					}
				}
				if (truncated || projectedBatch.size() < fetchLimit) {
					break;
				}
				afterProjectedId = projectedBatch.getLast().walletId();
			}
		}

		return new ProjectionAuditResult(List.copyOf(issues), Set.copyOf(cleanWalletIds), truncated);
	}

	private boolean hasReachedBudget(int inspected, Instant auditStartedAt) {
		if (inspected >= maxWalletsPerRun) {
			return true;
		}
		long elapsedMs = Duration.between(auditStartedAt, clock.instant()).toMillis();
		return elapsedMs >= maxDurationMs;
	}

	private <T> T executeInReadOnlyRepeatableRead(Supplier<T> action) {
		PlatformTransactionManager txManager = (transactionManagerProvider != null)
				? transactionManagerProvider.getIfAvailable()
				: null;
		if (txManager == null) {
			return action.get();
		}
		TransactionTemplate tx = new TransactionTemplate(txManager);
		tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		tx.setReadOnly(true);
		return tx.execute(status -> action.get());
	}

	private static Map<String, Object> missingInProjectionDetails(WalletEventSummary summary,
			FirstUnprojectedWalletEvent firstUnprojected) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("walletId", summary.walletId().toString());
		details.put("reason", "MISSING_IN_PROJECTION");
		details.put("eventVersion", summary.maxVersion());
		details.put("lastEventOccurredAt", summary.maxOccurredAt().toString());
		if (firstUnprojected != null) {
			details.put("firstUnprojectedVersion", firstUnprojected.version());
			details.put("firstUnprojectedOccurredAt", firstUnprojected.occurredAt().toString());
		}
		return details;
	}

	private static Map<String, Object> versionAheadDetails(WalletEventSummary summary, WalletBalanceRow projected) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("walletId", summary.walletId().toString());
		details.put("reason", "PROJECTION_VERSION_AHEAD");
		details.put("projectedVersion", projected.version());
		details.put("eventVersion", summary.maxVersion());
		return details;
	}

	private static Map<String, Object> versionLagDetails(WalletEventSummary summary, WalletBalanceRow projected,
			FirstUnprojectedWalletEvent firstUnprojected) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("walletId", summary.walletId().toString());
		details.put("reason", "PROJECTION_VERSION_LAG");
		details.put("projectedVersion", projected.version());
		details.put("eventVersion", summary.maxVersion());
		details.put("lastEventOccurredAt", summary.maxOccurredAt().toString());
		if (firstUnprojected != null) {
			details.put("firstUnprojectedVersion", firstUnprojected.version());
			details.put("firstUnprojectedOccurredAt", firstUnprojected.occurredAt().toString());
		}
		return details;
	}

	private static Map<String, Object> missingInEventStoreDetails(WalletBalanceRow projected) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("walletId", projected.walletId().toString());
		details.put("reason", "MISSING_IN_EVENT_STORE");
		details.put("projectedVersion", projected.version());
		details.put("projectedBalance", projected.balance());
		return details;
	}

	private static Map<String, Object> projectionDriftDetails(WalletBalanceRow projected, Wallet replayed) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("walletId", projected.walletId().toString());
		details.put("reason", "PROJECTION_DRIFT");
		details.put("projectedVersion", projected.version());
		details.put("replayedVersion", replayed.committedVersion());
		details.put("projectedBalance", projected.balance());
		details.put("replayedBalance", replayed.balance().amount());
		details.put("projectedStatus", projected.status());
		details.put("replayedStatus", replayed.status().name());
		details.put("projectedOwnerId", projected.ownerId().toString());
		details.put("replayedOwnerId", replayed.ownerId().toString());
		details.put("projectedCurrency", projected.currency());
		details.put("replayedCurrency", replayed.currency().name());
		return details;
	}

	private record ClearingAuditSnapshot(
			Set<TxCurrencyKey> staleKeys,
			Map<String, TxCurrencyKey> openKeyToTxCurrency,
			Map<TxCurrencyKey, BigInteger> ledgerNetByKey,
			Map<UUID, TransferSagaSummary> sagaByTx) {
	}

	private int reconcileClearingTransactions(Instant checkedAt) {
		Instant cutoff = checkedAt.minusSeconds(clearingGraceSeconds);
		ClearingAuditSnapshot snapshot = executeInReadOnlyRepeatableRead(() -> readClearingAuditSnapshot(cutoff));

		if (snapshot.staleKeys().isEmpty() && snapshot.openKeyToTxCurrency().isEmpty()) {
			return 0;
		}

		int opened = 0;
		for (TxCurrencyKey key : snapshot.staleKeys()) {
			UUID txId = key.transactionId();
			String currency = key.currency();
			BigInteger actualNet = snapshot.ledgerNetByKey().getOrDefault(key, BigInteger.ZERO);
			TransferSagaSummary saga = snapshot.sagaByTx().get(txId);
			if (saga != null
					&& saga.currency().name().equals(currency)
					&& (saga.status() == TransferStatus.COMPLETED || saga.status() == TransferStatus.REVERSED)
					&& saga.updatedAt().isAfter(cutoff)) {
				continue;
			}
			BigInteger expectedNet = expectedClearingAmount(saga, currency);
			if (!actualNet.equals(expectedNet)) {
				String sagaStatus = (saga != null && saga.currency().name().equals(currency))
						? saga.status().name()
						: "MISSING";
				String dedupeKey = boundDedupeKey(CLEARING_TX_KEY_PREFIX + txId + ":" + currency);
				if (openIssue(ReconciliationIssueType.CLEARING_NON_ZERO, dedupeKey,
						Map.of("transactionId", txId.toString(),
								"currency", currency,
								"clearingBalance", actualNet.toString(),
								"expectedInFlightClearing", expectedNet.toString(),
								"sagaStatus", sagaStatus),
						checkedAt)) {
					opened++;
				}
			}
		}

		// Auto-resolve OPEN per-(tx, currency) clearing issues (including legacy UUID-only keys) ONLY when verified clean.
		for (Map.Entry<String, TxCurrencyKey> entry : snapshot.openKeyToTxCurrency().entrySet()) {
			TxCurrencyKey key = entry.getValue();
			BigInteger actualNet = snapshot.ledgerNetByKey().getOrDefault(key, BigInteger.ZERO);
			BigInteger expectedNet = expectedClearingAmount(snapshot.sagaByTx().get(key.transactionId()), key.currency());
			if (actualNet.equals(expectedNet)) {
				issueRepository.resolveOpenByDedupeKey(entry.getKey(), BankReconciliationService.AUTO_RESOLVED_BY,
						"Auto-resolved: clearing balance reconciled", checkedAt);
			}
		}
		return opened;
	}

	private ClearingAuditSnapshot readClearingAuditSnapshot(Instant cutoff) {
		List<ClearingTxNet> staleLedger = ledgerQuery.findStaleNonZeroClearingTransactions(CLEARING_GL_ACCOUNT, cutoff);
		List<InFlightClearingSaga> staleSagas = sagaStateStore.findStaleInFlightClearingSagas(cutoff);

		Set<TxCurrencyKey> staleKeys = new LinkedHashSet<>();
		Set<UUID> candidateIds = new LinkedHashSet<>();
		if (staleLedger != null) {
			for (ClearingTxNet row : staleLedger) {
				staleKeys.add(new TxCurrencyKey(row.transactionId(), row.currency()));
				candidateIds.add(row.transactionId());
			}
		}
		if (staleSagas != null) {
			for (InFlightClearingSaga saga : staleSagas) {
				staleKeys.add(new TxCurrencyKey(saga.transferId(), saga.currency().name()));
				candidateIds.add(saga.transferId());
			}
		}

		List<String> openClearingKeys = issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.CLEARING_NON_ZERO);
		Map<String, TxCurrencyKey> openKeyToTxCurrency = new LinkedHashMap<>();
		if (openClearingKeys != null) {
			for (String key : openClearingKeys) {
				if (key != null && key.startsWith(CLEARING_TX_KEY_PREFIX)) {
					TxCurrencyKey parsed = parseClearingDedupeKey(key.substring(CLEARING_TX_KEY_PREFIX.length()));
					if (parsed != null) {
						openKeyToTxCurrency.put(key, parsed);
						candidateIds.add(parsed.transactionId());
					}
				}
			}
		}

		if (candidateIds.isEmpty()) {
			return new ClearingAuditSnapshot(Set.of(), Map.of(), Map.of(), Map.of());
		}

		Map<TxCurrencyKey, BigInteger> ledgerNetByKey = ledgerQuery.glAccountNetCreditMinusDebitByTransactions(
				CLEARING_GL_ACCOUNT, candidateIds);
		Map<UUID, TransferSagaSummary> sagaByTx = sagaStateStore.findByIds(candidateIds);
		return new ClearingAuditSnapshot(
				staleKeys,
				openKeyToTxCurrency,
				ledgerNetByKey == null ? Map.of() : ledgerNetByKey,
				sagaByTx == null ? Map.of() : sagaByTx);
	}

	private static TxCurrencyKey parseClearingDedupeKey(String suffix) {
		int colon = suffix.indexOf(':');
		try {
			if (colon < 0) {
				return new TxCurrencyKey(UUID.fromString(suffix), "VND");
			}
			UUID txId = UUID.fromString(suffix.substring(0, colon));
			String currency = suffix.substring(colon + 1);
			if (currency.isBlank()) {
				return null;
			}
			return new TxCurrencyKey(txId, currency);
		} catch (IllegalArgumentException ignored) {
			return null;
		}
	}

	private static BigInteger expectedClearingAmount(TransferSagaSummary saga, String currency) {
		if (saga != null
				&& saga.currency().name().equals(currency)
				&& (saga.status() == TransferStatus.DEBITED || saga.status() == TransferStatus.REVERSING)) {
			return BigInteger.valueOf(saga.amount());
		}
		return BigInteger.ZERO;
	}

	private boolean isRebuildActiveOrInCooldown(Instant checkedAt) {
		ProjectionRebuildService rebuildService = (rebuildServiceProvider != null)
				? rebuildServiceProvider.getIfAvailable()
				: null;
		if (rebuildService == null) {
			return false;
		}
		if (rebuildService.isRunning()) {
			return true;
		}
		if (postRebuildGraceSeconds == 0L) {
			return false;
		}
		Optional<Instant> lastCompleted = rebuildService.lastCompletedAt();
		return lastCompleted.isPresent() && checkedAt.isBefore(lastCompleted.get().plusSeconds(postRebuildGraceSeconds));
	}

	private record GlParitySnapshot(
			boolean skippedControlDueToLag,
			Map<String, BigInteger> control2010ByCurrency,
			Map<String, BigInteger> walletLedgerByCurrency,
			List<DailyBalanceDrift> dailyDrifts) {
	}

	private int reconcileGlControlAndDailyBalances(Instant checkedAt) {
		Instant lagCutoff = checkedAt.minusSeconds(projectionLagGraceSeconds);
		String ledgerGroup = resolveLedgerConsumerGroup();
		String balanceGroup = resolveBalanceConsumerGroup();

		GlParitySnapshot snap = executeInReadOnlyRepeatableRead(() -> {
			Optional<Instant> earliestUnprojected = ledgerQuery.earliestUnprojectedWalletMovementAt(
					ledgerGroup, balanceGroup);
			boolean skipControl = earliestUnprojected != null
					&& earliestUnprojected.isPresent()
					&& earliestUnprojected.get().isAfter(lagCutoff);
			Map<String, BigInteger> control = skipControl
					? Map.of()
					: nullSafeMap(ledgerQuery.netCreditMinusDebitByGlAccountAndCurrency(ChartOfAccounts.CUSTOMER_WALLETS));
			Map<String, BigInteger> wallets = skipControl
					? Map.of()
					: nullSafeMap(ledgerQuery.sumWalletLedgerBalancesByCurrency());
			List<DailyBalanceDrift> drifts = ledgerQuery.findGlDailyBalanceMismatches();
			return new GlParitySnapshot(skipControl, control, wallets, drifts == null ? List.of() : drifts);
		});

		int opened = 0;

		if (!snap.skippedControlDueToLag()) {
			Set<String> currencies = new LinkedHashSet<>();
			currencies.addAll(snap.control2010ByCurrency().keySet());
			currencies.addAll(snap.walletLedgerByCurrency().keySet());
			Set<String> mismatchedCurrencies = new LinkedHashSet<>();
			for (String currency : currencies) {
				BigInteger glNet = snap.control2010ByCurrency().getOrDefault(currency, BigInteger.ZERO);
				BigInteger walletSum = snap.walletLedgerByCurrency().getOrDefault(currency, BigInteger.ZERO);
				if (!glNet.equals(walletSum)) {
					mismatchedCurrencies.add(currency);
					String key = boundDedupeKey(CONTROL_PARITY_KEY_PREFIX + currency);
					if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION, key,
							Map.of("reason", "CONTROL_2010_SUBLEDGER_MISMATCH",
									"currency", currency,
									"glControl2010Net", glNet.toString(),
									"walletLedgerSum", walletSum.toString()),
							checkedAt)) {
						opened++;
					}
				}
			}
			List<String> openInvariantKeys = issueRepository
					.findOpenDedupeKeysByType(ReconciliationIssueType.INVARIANT_VIOLATION);
			if (openInvariantKeys != null) {
				for (String key : openInvariantKeys) {
					if (key != null && key.startsWith(CONTROL_PARITY_KEY_PREFIX)) {
						String currency = key.substring(CONTROL_PARITY_KEY_PREFIX.length());
						if (!mismatchedCurrencies.contains(currency)) {
							issueRepository.resolveOpenByDedupeKey(key, BankReconciliationService.AUTO_RESOLVED_BY,
									"Auto-resolved: GL control 2010 matches wallet_balances.ledger_balance", checkedAt);
						}
					}
				}
			}
		}

		Set<String> activeDailyKeys = new LinkedHashSet<>();
		for (DailyBalanceDrift drift : snap.dailyDrifts()) {
			String key = boundDedupeKey(GL_DAILY_PARITY_KEY_PREFIX
					+ drift.glAccountCode() + ":" + drift.currency() + ":" + drift.bookingDate());
			activeDailyKeys.add(key);
			if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION, key,
					Map.of("reason", "GL_DAILY_BALANCES_MISMATCH",
							"glAccountCode", drift.glAccountCode(),
							"currency", drift.currency(),
							"bookingDate", drift.bookingDate().toString(),
							"linesDebit", drift.linesDebit().toString(),
							"dailyDebit", drift.dailyDebit().toString(),
							"linesCredit", drift.linesCredit().toString(),
							"dailyCredit", drift.dailyCredit().toString(),
							"linesCount", drift.linesCount(),
							"dailyCount", drift.dailyCount()),
					checkedAt)) {
				opened++;
			}
		}
		List<String> openInvariantKeys = issueRepository
				.findOpenDedupeKeysByType(ReconciliationIssueType.INVARIANT_VIOLATION);
		if (openInvariantKeys != null) {
			for (String key : openInvariantKeys) {
				if (key != null && key.startsWith(GL_DAILY_PARITY_KEY_PREFIX) && !activeDailyKeys.contains(key)) {
					issueRepository.resolveOpenByDedupeKey(key, BankReconciliationService.AUTO_RESOLVED_BY,
							"Auto-resolved: gl_daily_balances matches journal_lines", checkedAt);
				}
			}
		}
		return opened;
	}

	private String resolveLedgerConsumerGroup() {
		LedgerProjector p = ledgerProjectorProvider != null ? ledgerProjectorProvider.getIfAvailable() : null;
		return p != null ? p.consumerGroup() : LedgerProjector.DEFAULT_CONSUMER_GROUP;
	}

	private String resolveBalanceConsumerGroup() {
		BalanceProjector p = balanceProjectorProvider != null ? balanceProjectorProvider.getIfAvailable() : null;
		return p != null ? p.consumerGroup() : BalanceProjector.DEFAULT_CONSUMER_GROUP;
	}

	private static Map<String, BigInteger> nullSafeMap(Map<String, BigInteger> map) {
		return map == null ? Map.of() : map;
	}

	static String boundDedupeKey(String key) {
		if (key.length() <= MAX_DEDUPE_KEY_LENGTH) {
			return key;
		}
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(16);
			for (int i = 0; i < 8; i++) {
				hex.append(String.format("%02x", hash[i]));
			}
			int prefixLen = MAX_DEDUPE_KEY_LENGTH - 17;
			return key.substring(0, prefixLen) + ":" + hex;
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	private boolean openIssue(ReconciliationIssueType type, String dedupeKey, Map<String, Object> details,
			Instant detectedAt) {
		String json = mapper.writeValueAsString(details);
		boolean opened = issueRepository.openIfAbsent(type, dedupeKey, json, detectedAt);
		if (opened) {
			issuesOpenedCounter.increment();
		}
		return opened;
	}
}
