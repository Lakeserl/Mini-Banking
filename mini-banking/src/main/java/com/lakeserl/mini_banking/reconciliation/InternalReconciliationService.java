package com.lakeserl.mini_banking.reconciliation;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.ClearingTxNet;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.query.api.QueryRepository.WalletBalanceRow;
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
	private static final String CLEARING_TX_KEY_PREFIX = "CLEARING_NON_ZERO:TX:";
	private static final Logger log = LoggerFactory.getLogger(InternalReconciliationService.class);
	private static final String CLEARING_ACCOUNT = "TRANSFER_CLEARING";

	public record ReconciliationRunResult(String runType, int issuesOpened, Instant checkedAt) {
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
	private final ObjectProvider<ProjectionRebuildService> rebuildServiceProvider;
	private final JsonMapper mapper = JsonMapper.builder().build();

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
			ObjectProvider<ProjectionRebuildService> rebuildServiceProvider) {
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
		this.schedulerEnabled = schedulerEnabled;
		this.walletBatchSize = walletBatchSize;
		this.clearingGraceSeconds = clearingGraceSeconds;
		this.postRebuildGraceSeconds = postRebuildGraceSeconds;
		this.rebuildServiceProvider = rebuildServiceProvider;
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

		UUID afterWalletId = null;
		while (true) {
			List<WalletBalanceRow> batch = queryRepository.findBalancesBatch(afterWalletId, walletBatchSize);
			if (batch.isEmpty()) {
				break;
			}
			for (WalletBalanceRow projected : batch) {
				Optional<Wallet> replayedOpt = walletRepository.load(projected.walletId());
				if (replayedOpt.isEmpty()) {
					if (openIssue(ReconciliationIssueType.BALANCE_MISMATCH, "BALANCE_MISMATCH:" + projected.walletId(),
							Map.of("walletId", projected.walletId().toString(), "reason", "Missing in event store"),
							checkedAt)) {
						opened++;
					}
					continue;
				}
				Wallet replayed = replayedOpt.get();
				if (projected.version() == replayed.committedVersion()
						&& projected.balance() != replayed.balance().amount()) {
					if (openIssue(ReconciliationIssueType.BALANCE_MISMATCH, "BALANCE_MISMATCH:" + projected.walletId(),
							Map.of("walletId", projected.walletId().toString(),
									"version", projected.version(),
									"projectedBalance", projected.balance(),
									"replayedBalance", replayed.balance().amount()),
							checkedAt)) {
						opened++;
					}
				}
			}
			if (batch.size() < walletBatchSize) {
				break;
			}
			afterWalletId = batch.getLast().walletId();
		}

		log.info("Internal reconciliation completed: issuesOpened={}", opened);
		return new ReconciliationRunResult("INTERNAL", opened, checkedAt);
	}

	private int reconcileClearingTransactions(Instant checkedAt) {
		int opened = 0;
		Instant cutoff = checkedAt.minusSeconds(clearingGraceSeconds);
		List<ClearingTxNet> staleLedger = ledgerQuery.findStaleNonZeroClearingTransactions(CLEARING_ACCOUNT, cutoff);
		List<InFlightClearingSaga> staleSagas = sagaStateStore.findStaleInFlightClearingSagas(cutoff);

		Set<UUID> candidateIds = new LinkedHashSet<>();
		for (ClearingTxNet row : staleLedger) {
			candidateIds.add(row.transactionId());
		}
		for (InFlightClearingSaga saga : staleSagas) {
			candidateIds.add(saga.transferId());
		}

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
			return 0;
		}

		Map<UUID, Long> ledgerNetByTx = ledgerQuery.accountNetCreditMinusDebitByTransactions(CLEARING_ACCOUNT,
				candidateIds);
		Map<UUID, TransferSagaSummary> sagaByTx = sagaStateStore.findByIds(candidateIds);

		Set<UUID> staleIds = new LinkedHashSet<>();
		for (ClearingTxNet row : staleLedger) {
			staleIds.add(row.transactionId());
		}
		for (InFlightClearingSaga saga : staleSagas) {
			staleIds.add(saga.transferId());
		}

		for (UUID txId : staleIds) {
			long actualNet = ledgerNetByTx.getOrDefault(txId, 0L);
			TransferSagaSummary saga = sagaByTx.get(txId);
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
		for (Map.Entry<UUID, String> entry : openKeyByTxId.entrySet()) {
			UUID txId = entry.getKey();
			long actualNet = ledgerNetByTx.getOrDefault(txId, 0L);
			long expectedNet = expectedClearingAmount(sagaByTx.get(txId));
			if (actualNet == expectedNet) {
				issueRepository.resolveOpenByDedupeKey(entry.getValue(), BankReconciliationService.AUTO_RESOLVED_BY,
						"Auto-resolved: clearing balance reconciled", checkedAt);
			}
		}
		return opened;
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
		return issueRepository.openIfAbsent(type, dedupeKey, json, detectedAt);
	}
}
