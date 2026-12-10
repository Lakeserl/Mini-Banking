package com.lakeserl.mini_banking.reconciliation;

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

import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.ClearingTxNet;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.FirstUnprojectedWalletEvent;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletBalanceRow;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletEventSummary;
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
	private static final Logger log = LoggerFactory.getLogger(InternalReconciliationService.class);
	private static final String CLEARING_ACCOUNT = "TRANSFER_CLEARING";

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
				rebuildServiceProvider, transactionManagerProvider, null);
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
			ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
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

		long globalDiff = ledgerQuery.totalDebitMinusCredit();
		if (globalDiff != 0L) {
			if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION, "INVARIANT_VIOLATION:GLOBAL",
					Map.of("debitMinusCredit", globalDiff), checkedAt)) {
				opened++;
			}
		}

		List<UUID> unbalanced = ledgerQuery.unbalancedTransactions();
		for (UUID txId : unbalanced) {
			if (openIssue(ReconciliationIssueType.INVARIANT_VIOLATION, "INVARIANT_VIOLATION:TX:" + txId,
					Map.of("transactionId", txId.toString()), checkedAt)) {
				opened++;
			}
		}

		opened += reconcileClearingTransactions(checkedAt);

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
				if (replayed.committedVersion() != projected.version()
						|| projected.balance() != replayed.balance().amount()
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
			Set<UUID> staleIds,
			Map<UUID, String> openKeyByTxId,
			Map<UUID, Long> ledgerNetByTx,
			Map<UUID, TransferSagaSummary> sagaByTx) {
	}

	private int reconcileClearingTransactions(Instant checkedAt) {
		Instant cutoff = checkedAt.minusSeconds(clearingGraceSeconds);
		ClearingAuditSnapshot snapshot = executeInReadOnlyRepeatableRead(() -> readClearingAuditSnapshot(cutoff));

		if (snapshot.staleIds().isEmpty() && snapshot.openKeyByTxId().isEmpty()) {
			return 0;
		}

		int opened = 0;
		for (UUID txId : snapshot.staleIds()) {
			long actualNet = snapshot.ledgerNetByTx().getOrDefault(txId, 0L);
			TransferSagaSummary saga = snapshot.sagaByTx().get(txId);
			if (saga != null
					&& (saga.status() == TransferStatus.COMPLETED || saga.status() == TransferStatus.REVERSED)
					&& saga.updatedAt().isAfter(cutoff)) {
				continue;
			}
			long expectedNet = expectedClearingAmount(saga);
			if (actualNet != expectedNet) {
				String sagaStatus = (saga != null) ? saga.status().name() : "MISSING";
				if (openIssue(ReconciliationIssueType.CLEARING_NON_ZERO, CLEARING_TX_KEY_PREFIX + txId,
						Map.of("transactionId", txId.toString(),
								"clearingBalance", actualNet,
								"expectedInFlightClearing", expectedNet,
								"sagaStatus", sagaStatus),
						checkedAt)) {
					opened++;
				}
			}
		}

		// Auto-resolve OPEN per-tx clearing issues ONLY when explicitly verified clean right now.
		for (Map.Entry<UUID, String> entry : snapshot.openKeyByTxId().entrySet()) {
			UUID txId = entry.getKey();
			long actualNet = snapshot.ledgerNetByTx().getOrDefault(txId, 0L);
			long expectedNet = expectedClearingAmount(snapshot.sagaByTx().get(txId));
			if (actualNet == expectedNet) {
				issueRepository.resolveOpenByDedupeKey(entry.getValue(), BankReconciliationService.AUTO_RESOLVED_BY,
						"Auto-resolved: clearing balance reconciled", checkedAt);
			}
		}
		return opened;
	}

	private ClearingAuditSnapshot readClearingAuditSnapshot(Instant cutoff) {
		List<ClearingTxNet> staleLedger = ledgerQuery.findStaleNonZeroClearingTransactions(CLEARING_ACCOUNT, cutoff);
		List<InFlightClearingSaga> staleSagas = sagaStateStore.findStaleInFlightClearingSagas(cutoff);

		Set<UUID> staleIds = new LinkedHashSet<>();
		for (ClearingTxNet row : staleLedger) {
			staleIds.add(row.transactionId());
		}
		for (InFlightClearingSaga saga : staleSagas) {
			staleIds.add(saga.transferId());
		}

		Set<UUID> candidateIds = new LinkedHashSet<>(staleIds);
		List<String> openClearingKeys = issueRepository.findOpenDedupeKeysByType(ReconciliationIssueType.CLEARING_NON_ZERO);
		Map<UUID, String> openKeyByTxId = new LinkedHashMap<>();
		for (String key : openClearingKeys) {
			if (key != null && key.startsWith(CLEARING_TX_KEY_PREFIX)) {
				String rawId = key.substring(CLEARING_TX_KEY_PREFIX.length());
				try {
					UUID txId = UUID.fromString(rawId);
					openKeyByTxId.put(txId, key);
					candidateIds.add(txId);
				} catch (IllegalArgumentException ignored) {
					// Ignore non-UUID legacy dedupe keys such as CLEARING_NON_ZERO:GLOBAL.
				}
			}
		}

		if (candidateIds.isEmpty()) {
			return new ClearingAuditSnapshot(Set.of(), Map.of(), Map.of(), Map.of());
		}

		Map<UUID, Long> ledgerNetByTx = ledgerQuery.accountNetCreditMinusDebitByTransactions(CLEARING_ACCOUNT,
				candidateIds);
		Map<UUID, TransferSagaSummary> sagaByTx = sagaStateStore.findByIds(candidateIds);
		return new ClearingAuditSnapshot(staleIds, openKeyByTxId, ledgerNetByTx, sagaByTx);
	}

	private static long expectedClearingAmount(TransferSagaSummary saga) {
		if (saga != null && (saga.status() == TransferStatus.DEBITED || saga.status() == TransferStatus.REVERSING)) {
			return saga.amount();
		}
		return 0L;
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
