package com.lakeserl.mini_banking.transfer.saga;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.ledger.application.CurrencyCatalogService;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.CurrencyNotEnabledException;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.shared.eventsourcing.DuplicateEventException;
import com.lakeserl.mini_banking.shared.eventsourcing.EventStore;
import com.lakeserl.mini_banking.shared.eventsourcing.OptimisticConcurrencyException;
import com.lakeserl.mini_banking.transfer.domain.Transfer;
import com.lakeserl.mini_banking.transfer.domain.TransferStatus;
import com.lakeserl.mini_banking.transfer.domain.TransferType;
import com.lakeserl.mini_banking.transfer.domain.exceptions.InvalidTransferStateException;
import com.lakeserl.mini_banking.transfer.domain.exceptions.TransferNotFoundException;
import com.lakeserl.mini_banking.transfer.domain.exceptions.TransferPolicyViolationException;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferRepository;
import com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore;
import com.lakeserl.mini_banking.wallet.command.WalletCommandHandler;
import com.lakeserl.mini_banking.wallet.domain.Wallet;
import com.lakeserl.mini_banking.wallet.domain.WalletStatus;
import com.lakeserl.mini_banking.wallet.domain.exceptions.ConflictingTransactionException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.InsufficientFundsException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.InvalidAmountException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.WalletLockedException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.WalletNotFoundException;
import com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository;

/**
 * Coordinates internal wallet-to-wallet transfers and refunds across three event-sourced aggregates
 * ({@link Transfer}, source {@link Wallet}, and destination {@link Wallet}).
 *
 * <ul>
 *   <li>Pairs {@link TransferSagaStateStore} and {@link TransferRepository#save(Transfer)} inside a single
 *       {@link TransactionTemplate} block at initiation and every state transition so {@code events} and
 *       {@code transfer_saga_state} never drift.</li>
 *   <li>Executes {@link WalletCommandHandler} commands outside the {@link Transfer} transaction in their own
 *       per-aggregate transactions (ADR-006).</li>
 *   <li>Retries transient {@link OptimisticConcurrencyException} contention up to
 *       {@code transfer.orchestrator.max-contention-retries} before leaving the saga non-terminal for
 *       scheduled recovery.</li>
 * </ul>
 */
@Service
public class TransferSagaOrchestrator {

	public static final String TRANSFER_CLEARING_ACCOUNT = "TRANSFER_CLEARING";
	public static final long MAX_SINGLE_TRANSFER_VND = 50_000_000L;
	public static final long MAX_DAILY_OUTGOING_VND = 200_000_000L;
	public static final Map<Currency, Long> DEFAULT_MAX_SINGLE_TRANSFER = Map.of(Currency.VND, MAX_SINGLE_TRANSFER_VND);
	public static final Map<Currency, Long> DEFAULT_MAX_DAILY_OUTGOING = Map.of(Currency.VND, MAX_DAILY_OUTGOING_VND);
	public static final int DEFAULT_MAX_CONTENTION_RETRIES = 12;
	public static final long DEFAULT_CONTENTION_BACKOFF_MIN_MS = 5L;
	public static final long DEFAULT_CONTENTION_BACKOFF_MAX_MS = 25L;
	public static final long DEFAULT_LEASE_SECONDS = 60L;
	private static final int LOCK_STRIPES = 256;

	private static final Logger log = LoggerFactory.getLogger(TransferSagaOrchestrator.class);

	private final TransferRepository transferRepository;
	private final TransferSagaStateStore sagaStateStore;
	private final WalletRepository walletRepository;
	private final WalletCommandHandler walletCommandHandler;
	private final EventStore eventStore;
	private final TransactionTemplate tx;
	private final int maxContentionRetries;
	private final long backoffMinMs;
	private final long backoffMaxMs;
	private final Duration leaseDuration;
	private final ReentrantLock[] transferLocks;
	private final io.micrometer.core.instrument.MeterRegistry meterRegistry;
	private final CurrencyCatalogService currencyCatalog;
	private final Map<Currency, Long> maxSingleByCurrency;
	private final Map<Currency, Long> maxDailyByCurrency;

	public TransferSagaOrchestrator(TransferRepository transferRepository,
			TransferSagaStateStore sagaStateStore,
			WalletRepository walletRepository,
			WalletCommandHandler walletCommandHandler,
			EventStore eventStore,
			TransactionTemplate tx) {
		this(transferRepository, sagaStateStore, walletRepository, walletCommandHandler, eventStore, tx,
				DEFAULT_MAX_CONTENTION_RETRIES, DEFAULT_CONTENTION_BACKOFF_MIN_MS, DEFAULT_CONTENTION_BACKOFF_MAX_MS,
				DEFAULT_LEASE_SECONDS, null, null);
	}

	public TransferSagaOrchestrator(TransferRepository transferRepository,
			TransferSagaStateStore sagaStateStore,
			WalletRepository walletRepository,
			WalletCommandHandler walletCommandHandler,
			EventStore eventStore,
			TransactionTemplate tx,
			int maxContentionRetries,
			long backoffMinMs,
			long backoffMaxMs) {
		this(transferRepository, sagaStateStore, walletRepository, walletCommandHandler, eventStore, tx,
				maxContentionRetries, backoffMinMs, backoffMaxMs, DEFAULT_LEASE_SECONDS, null, null);
	}

	public TransferSagaOrchestrator(TransferRepository transferRepository,
			TransferSagaStateStore sagaStateStore,
			WalletRepository walletRepository,
			WalletCommandHandler walletCommandHandler,
			EventStore eventStore,
			TransactionTemplate tx,
			int maxContentionRetries,
			long backoffMinMs,
			long backoffMaxMs,
			org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
		this(transferRepository, sagaStateStore, walletRepository, walletCommandHandler, eventStore, tx,
				maxContentionRetries, backoffMinMs, backoffMaxMs, DEFAULT_LEASE_SECONDS, meterRegistryProvider, null);
	}

	public TransferSagaOrchestrator(TransferRepository transferRepository,
			TransferSagaStateStore sagaStateStore,
			WalletRepository walletRepository,
			WalletCommandHandler walletCommandHandler,
			EventStore eventStore,
			TransactionTemplate tx,
			int maxContentionRetries,
			long backoffMinMs,
			long backoffMaxMs,
			long leaseSeconds,
			org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
		this(transferRepository, sagaStateStore, walletRepository, walletCommandHandler, eventStore, tx,
				maxContentionRetries, backoffMinMs, backoffMaxMs, leaseSeconds, meterRegistryProvider, null);
	}

	@Autowired
	public TransferSagaOrchestrator(TransferRepository transferRepository,
			TransferSagaStateStore sagaStateStore,
			WalletRepository walletRepository,
			WalletCommandHandler walletCommandHandler,
			EventStore eventStore,
			TransactionTemplate tx,
			@Value("${transfer.orchestrator.max-contention-retries:12}") int maxContentionRetries,
			@Value("${transfer.orchestrator.contention-backoff-min-ms:5}") long backoffMinMs,
			@Value("${transfer.orchestrator.contention-backoff-max-ms:25}") long backoffMaxMs,
			@Value("${transfer.orchestrator.lease-seconds:60}") long leaseSeconds,
			ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider,
			ObjectProvider<CurrencyCatalogService> currencyCatalogProvider) {
		this.transferRepository = Objects.requireNonNull(transferRepository, "transferRepository must not be null");
		this.sagaStateStore = Objects.requireNonNull(sagaStateStore, "sagaStateStore must not be null");
		this.walletRepository = Objects.requireNonNull(walletRepository, "walletRepository must not be null");
		this.walletCommandHandler = Objects.requireNonNull(walletCommandHandler,
				"walletCommandHandler must not be null");
		this.eventStore = Objects.requireNonNull(eventStore, "eventStore must not be null");
		this.tx = Objects.requireNonNull(tx, "tx must not be null");
		if (maxContentionRetries < 0) {
			throw new IllegalArgumentException(
					"transfer.orchestrator.max-contention-retries must be >= 0, got " + maxContentionRetries);
		}
		if (backoffMinMs < 0) {
			throw new IllegalArgumentException(
					"transfer.orchestrator.contention-backoff-min-ms must be >= 0, got " + backoffMinMs);
		}
		if (backoffMaxMs < backoffMinMs) {
			throw new IllegalArgumentException(
					"transfer.orchestrator.contention-backoff-max-ms must be >= backoffMinMs, got "
							+ backoffMaxMs + " < " + backoffMinMs);
		}
		if (leaseSeconds <= 0) {
			throw new IllegalArgumentException(
					"transfer.orchestrator.lease-seconds must be > 0, got " + leaseSeconds);
		}
		this.maxContentionRetries = maxContentionRetries;
		this.backoffMinMs = backoffMinMs;
		this.backoffMaxMs = backoffMaxMs;
		this.leaseDuration = Duration.ofSeconds(leaseSeconds);
		this.meterRegistry = meterRegistryProvider != null
				? meterRegistryProvider.getIfAvailable(io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
				: new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		CurrencyCatalogService catalog = currencyCatalogProvider != null ? currencyCatalogProvider.getIfAvailable() : null;
		this.currencyCatalog = catalog != null ? catalog : CurrencyCatalogService.vndOnlyDefault();
		this.maxSingleByCurrency = DEFAULT_MAX_SINGLE_TRANSFER;
		this.maxDailyByCurrency = DEFAULT_MAX_DAILY_OUTGOING;
		this.transferLocks = new ReentrantLock[LOCK_STRIPES];
		for (int i = 0; i < LOCK_STRIPES; i++) {
			this.transferLocks[i] = new ReentrantLock();
		}
	}

	public Duration leaseDuration() {
		return leaseDuration;
	}

	public Optional<Transfer> findTransfer(UUID transferId) {
		Objects.requireNonNull(transferId, "transferId must not be null");
		return transferRepository.load(transferId);
	}

	public Transfer transfer(UUID transferId, UUID sourceWalletId, UUID destinationWalletId, Money amount) {
		Objects.requireNonNull(transferId, "transferId must not be null");
		Objects.requireNonNull(sourceWalletId, "sourceWalletId must not be null");
		Objects.requireNonNull(destinationWalletId, "destinationWalletId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");

		if (sourceWalletId.equals(destinationWalletId)) {
			throw new TransferPolicyViolationException(
					"Source and destination wallets must be different: " + sourceWalletId);
		}
		if (!amount.isPositive()) {
			throw new InvalidAmountException("Transfer amount must be positive but was " + amount.amount());
		}

		Optional<Transfer> existingOpt = transferRepository.load(transferId);
		if (existingOpt.isPresent()) {
			Transfer existing = existingOpt.get();
			verifyStandardTransferMatch(existing, transferId, sourceWalletId, destinationWalletId, amount);
			if (existing.status().isTerminal()) {
				return existing;
			}
			return advance(existing, 0, Integer.MAX_VALUE);
		}

		currencyCatalog.requireEnabled(amount.currency());
		Long maxSingle = maxSingleByCurrency.get(amount.currency());
		Long maxDaily = maxDailyByCurrency.get(amount.currency());
		if (maxSingle == null || maxDaily == null) {
			throw new CurrencyNotEnabledException(amount.currency());
		}
		if (amount.amount() > maxSingle) {
			throw new TransferPolicyViolationException(
					"Single transfer amount " + amount.amount() + " exceeds maximum " + maxSingle
							+ " " + amount.currency());
		}

		requireActiveWallet(sourceWalletId);
		requireActiveWallet(destinationWalletId);

		Transfer transfer = Objects.requireNonNull(tx.execute(status -> {
			boolean inserted = sagaStateStore.insertInitiated(transferId, sourceWalletId, destinationWalletId, amount,
					TransferType.STANDARD, null, maxDaily);
			if (!inserted) {
				Transfer existing = transferRepository.load(transferId)
						.orElseThrow(() -> new TransferNotFoundException(transferId));
				verifyStandardTransferMatch(existing, transferId, sourceWalletId, destinationWalletId, amount);
				return existing;
			}
			Transfer initiated = Transfer.initiate(transferId, sourceWalletId, destinationWalletId, amount,
					TransferType.STANDARD, null);
			transferRepository.save(initiated);
			return initiated;
		}));

		if (transfer.status().isTerminal()) {
			return transfer;
		}
		return advance(transfer, 0, Integer.MAX_VALUE);
	}

	public Transfer refund(UUID refundTransferId, UUID originalTransferId) {
		Objects.requireNonNull(refundTransferId, "refundTransferId must not be null");
		Objects.requireNonNull(originalTransferId, "originalTransferId must not be null");
		if (refundTransferId.equals(originalTransferId)) {
			throw new IllegalArgumentException("refundTransferId must not equal originalTransferId");
		}

		Optional<Transfer> existingOpt = transferRepository.load(refundTransferId);
		if (existingOpt.isPresent()) {
			Transfer existing = existingOpt.get();
			verifyRefundMatch(existing, refundTransferId, originalTransferId);
			if (existing.status().isTerminal()) {
				return existing;
			}
			return advance(existing, 0, Integer.MAX_VALUE);
		}

		Transfer original = transferRepository.load(originalTransferId)
				.orElseThrow(() -> new TransferNotFoundException(originalTransferId));
		if (original.type() != TransferType.STANDARD) {
			throw new InvalidTransferStateException(
					"Cannot refund non-standard transfer " + originalTransferId + " of type " + original.type());
		}
		if (original.status() != TransferStatus.COMPLETED) {
			throw new InvalidTransferStateException(
					"Cannot refund transfer " + originalTransferId + " in status " + original.status());
		}

		UUID refundSource = original.destinationWalletId();
		UUID refundDest = original.sourceWalletId();
		Money amount = original.amount();

		requireActiveWallet(refundSource);
		requireActiveWallet(refundDest);

		Transfer refundTransfer = Objects.requireNonNull(tx.execute(status -> {
			boolean inserted = sagaStateStore.insertInitiated(refundTransferId, refundSource, refundDest, amount,
					TransferType.REFUND, originalTransferId, MAX_DAILY_OUTGOING_VND);
			if (!inserted) {
				Transfer existing = transferRepository.load(refundTransferId)
						.orElseThrow(() -> new TransferNotFoundException(refundTransferId));
				verifyRefundMatch(existing, refundTransferId, originalTransferId);
				return existing;
			}
			Transfer initiated = Transfer.initiate(refundTransferId, refundSource, refundDest, amount,
					TransferType.REFUND, originalTransferId);
			transferRepository.save(initiated);
			return initiated;
		}));

		if (refundTransfer.status().isTerminal()) {
			return refundTransfer;
		}
		return advance(refundTransfer, 0, Integer.MAX_VALUE);
	}

	public Transfer resume(UUID transferId, int currentRetryCount, int maxRetries) {
		Objects.requireNonNull(transferId, "transferId must not be null");
		ReentrantLock lock = lockFor(transferId);
		lock.lock();
		try {
			Transfer transfer = transferRepository.load(transferId)
					.orElseThrow(() -> new TransferNotFoundException(transferId));
			if (transfer.status().isTerminal()) {
				tx.executeWithoutResult(
						status -> sagaStateStore.updateStatus(transfer.id(), transfer.status(), transfer.failureReason()));
				return transfer;
			}
			Optional<UUID> leaseOpt = sagaStateStore.tryAcquireLease(transferId, leaseDuration);
			if (leaseOpt.isEmpty()) {
				return transferRepository.load(transferId)
						.orElseThrow(() -> new TransferNotFoundException(transferId));
			}
			UUID leaseToken = leaseOpt.get();
			try {
				Transfer latest = transferRepository.load(transferId)
						.orElseThrow(() -> new TransferNotFoundException(transferId));
				if (latest.status().isTerminal()) {
					tx.executeWithoutResult(status -> sagaStateStore.updateStatus(latest.id(), latest.status(),
							latest.failureReason()));
					return latest;
				}
				return advanceUnlocked(latest, currentRetryCount, maxRetries, leaseToken);
			} finally {
				safeReleaseLease(transferId, leaseToken);
			}
		} finally {
			lock.unlock();
		}
	}

	public Transfer resume(UUID transferId, int currentRetryCount, int maxRetries, UUID leaseToken) {
		Objects.requireNonNull(transferId, "transferId must not be null");
		Objects.requireNonNull(leaseToken, "leaseToken must not be null");
		ReentrantLock lock = lockFor(transferId);
		lock.lock();
		try {
			try {
				Transfer transfer = transferRepository.load(transferId)
						.orElseThrow(() -> new TransferNotFoundException(transferId));
				if (transfer.status().isTerminal()) {
					tx.executeWithoutResult(status -> sagaStateStore.updateStatus(transfer.id(), transfer.status(),
							transfer.failureReason()));
					return transfer;
				}
				return advanceUnlocked(transfer, currentRetryCount, maxRetries, leaseToken);
			} finally {
				safeReleaseLease(transferId, leaseToken);
			}
		} finally {
			lock.unlock();
		}
	}

	private Transfer advance(Transfer initialTransfer, int currentRetryCount, int maxRetries) {
		UUID transferId = initialTransfer.id();
		ReentrantLock lock = lockFor(transferId);
		lock.lock();
		try {
			Optional<UUID> leaseOpt = sagaStateStore.tryAcquireLease(transferId, leaseDuration);
			if (leaseOpt.isEmpty()) {
				return transferRepository.load(transferId)
						.orElseThrow(() -> new TransferNotFoundException(transferId));
			}
			UUID leaseToken = leaseOpt.get();
			try {
				Transfer transfer = transferRepository.load(transferId)
						.orElseThrow(() -> new TransferNotFoundException(transferId));
				if (transfer.status().isTerminal()) {
					tx.executeWithoutResult(status -> sagaStateStore.updateStatus(transfer.id(), transfer.status(),
							transfer.failureReason()));
					return transfer;
				}
				return advanceUnlocked(transfer, currentRetryCount, maxRetries, leaseToken);
			} finally {
				safeReleaseLease(transferId, leaseToken);
			}
		} finally {
			lock.unlock();
		}
	}

	private void safeReleaseLease(UUID transferId, UUID leaseToken) {
		try {
			sagaStateStore.releaseLease(transferId, leaseToken);
		} catch (RuntimeException ex) {
			log.warn("Failed to release saga lease for transfer {} (will expire automatically): {}",
					transferId, ex.getMessage());
		}
	}

	private ReentrantLock lockFor(UUID transferId) {
		return transferLocks[Math.floorMod(transferId.hashCode(), LOCK_STRIPES)];
	}

	private static String failureCodeFor(RuntimeException ex) {
		if (ex instanceof InsufficientFundsException) {
			return "INSUFFICIENT_FUNDS";
		}
		if (ex instanceof WalletLockedException) {
			return "WALLET_LOCKED";
		}
		if (ex instanceof WalletNotFoundException) {
			return "WALLET_NOT_FOUND";
		}
		return "TRANSFER_FAILED";
	}

	private Transfer advanceUnlocked(Transfer transfer, int currentRetryCount, int maxRetries, UUID leaseToken) {
		if (transfer.status() == TransferStatus.INITIATED) {
			if (eventStore.findEvent(Wallet.debitEventId(transfer.id(), transfer.sourceWalletId())).isPresent()) {
				transfer = saveTransition(transfer, TransferStatus.INITIATED, Transfer::markDebitCompleted, leaseToken);
			} else {
				if (!sagaStateStore.isLeaseHeld(transfer.id(), leaseToken)) {
					return reloadTransfer(transfer.id());
				}
				try {
					UUID sourceWalletId = transfer.sourceWalletId();
					UUID txId = transfer.id();
					Money amount = transfer.amount();
					runWithContentionRetry(() -> walletCommandHandler.debit(sourceWalletId, txId, amount,
							TRANSFER_CLEARING_ACCOUNT, AccountType.CLEARING));
					transfer = saveTransition(transfer, TransferStatus.INITIATED, Transfer::markDebitCompleted,
							leaseToken);
				} catch (InsufficientFundsException | WalletLockedException | WalletNotFoundException ex) {
					return saveTransition(transfer, TransferStatus.INITIATED, t -> t.fail(failureCodeFor(ex)),
							leaseToken);
				} catch (RuntimeException ex) {
					log.warn("Transient failure during debit for transfer {} (status={}, retry={}/{}): {}",
							transfer.id(), transfer.status(), currentRetryCount, maxRetries, ex.getMessage(), ex);
					if (eventStore.findEvent(Wallet.debitEventId(transfer.id(), transfer.sourceWalletId()))
							.isPresent()) {
						transfer = saveTransition(transfer, TransferStatus.INITIATED, Transfer::markDebitCompleted,
								leaseToken);
					} else if (currentRetryCount >= maxRetries) {
						return saveTransition(transfer, TransferStatus.INITIATED,
								t -> t.fail("DEBIT_FAILED"), leaseToken);
					} else {
						return transfer;
					}
				}
			}
			if (transfer.status() == TransferStatus.DEBITED) {
				currentRetryCount = 0;
			}
		}

		if (transfer.status() == TransferStatus.DEBITED) {
			if (!sagaStateStore.isLeaseHeld(transfer.id(), leaseToken)) {
				return reloadTransfer(transfer.id());
			}
			try {
				UUID destWalletId = transfer.destinationWalletId();
				UUID txId = transfer.id();
				Money amount = transfer.amount();
				runWithContentionRetry(() -> walletCommandHandler.credit(destWalletId, txId, amount,
						TRANSFER_CLEARING_ACCOUNT, AccountType.CLEARING));
				return saveTransition(transfer, TransferStatus.DEBITED, Transfer::markCreditAndComplete, leaseToken);
			} catch (WalletLockedException | WalletNotFoundException ex) {
				transfer = saveTransition(transfer, TransferStatus.DEBITED,
						t -> t.startCompensation(failureCodeFor(ex)), leaseToken);
			} catch (RuntimeException ex) {
				log.warn("Transient failure during credit for transfer {} (status={}, retry={}/{}): {}",
						transfer.id(), transfer.status(), currentRetryCount, maxRetries, ex.getMessage(), ex);
				if (eventStore.findEvent(Wallet.creditEventId(transfer.id(), transfer.destinationWalletId()))
						.isPresent()) {
					return saveTransition(transfer, TransferStatus.DEBITED, Transfer::markCreditAndComplete,
							leaseToken);
				} else if (currentRetryCount >= maxRetries) {
					transfer = saveTransition(transfer, TransferStatus.DEBITED,
							t -> t.startCompensation("CREDIT_FAILED"), leaseToken);
				} else {
					return transfer;
				}
			}
		}

		if (transfer.status() == TransferStatus.REVERSING) {
			if (!sagaStateStore.isLeaseHeld(transfer.id(), leaseToken)) {
				return reloadTransfer(transfer.id());
			}
			try {
				UUID sourceWalletId = transfer.sourceWalletId();
				UUID txId = transfer.id();
				Money amount = transfer.amount();
				runWithContentionRetry(() -> walletCommandHandler.creditCompensation(sourceWalletId, txId, amount,
						TRANSFER_CLEARING_ACCOUNT, AccountType.CLEARING));
				return saveTransition(transfer, TransferStatus.REVERSING, Transfer::markCompensated, leaseToken);
			} catch (RuntimeException ex) {
				log.error("Compensation credit failed for transfer {} (status={}, retry={}/{}): {}",
						transfer.id(), transfer.status(), currentRetryCount, maxRetries, ex.getMessage(), ex);
				if (eventStore.findEvent(Wallet.creditEventId(transfer.id(), transfer.sourceWalletId()))
						.isPresent()) {
					return saveTransition(transfer, TransferStatus.REVERSING, Transfer::markCompensated, leaseToken);
				}
				return transfer;
			}
		}

		return transfer;
	}

	private Transfer reloadTransfer(UUID transferId) {
		return transferRepository.load(transferId)
				.orElseThrow(() -> new TransferNotFoundException(transferId));
	}

	private Transfer saveTransition(Transfer current, TransferStatus expectedStatus, Consumer<Transfer> mutator,
			UUID leaseToken) {
		try {
			return Objects.requireNonNull(tx.execute(status -> {
				Transfer latest = transferRepository.load(current.id())
						.orElseThrow(() -> new TransferNotFoundException(current.id()));
				if (latest.status() != expectedStatus) {
					return latest;
				}
				mutator.accept(latest);
				transferRepository.save(latest);
				boolean updated = sagaStateStore.updateStatusIfLeaseHeld(latest.id(), leaseToken, latest.status(),
						latest.failureReason(), leaseDuration);
				if (!updated) {
					throw new OptimisticConcurrencyException("Lost saga lease for transfer " + current.id());
				}
				recordTerminalOutcome(latest.status());
				return latest;
			}));
		} catch (OptimisticConcurrencyException | DuplicateEventException ex) {
			return reloadTransfer(current.id());
		}
	}

	private void recordTerminalOutcome(TransferStatus status) {
		if (status == TransferStatus.COMPLETED || status == TransferStatus.FAILED || status == TransferStatus.REVERSED) {
			io.micrometer.core.instrument.Counter.builder("mini_banking.transfer.outcome")
					.description("Count of transfer sagas reaching a terminal outcome")
					.tag("status", status.name())
					.register(meterRegistry)
					.increment();
		}
	}

	private <T> T runWithContentionRetry(Supplier<T> action) {
		for (int attempt = 0;; attempt++) {
			try {
				return action.get();
			} catch (OptimisticConcurrencyException ex) {
				if (attempt >= maxContentionRetries) {
					throw ex;
				}
				sleepBackoff();
			}
		}
	}

	private void sleepBackoff() {
		if (backoffMaxMs <= 0) {
			return;
		}
		long delayMs = backoffMaxMs == backoffMinMs
				? backoffMinMs
				: ThreadLocalRandom.current().nextLong(backoffMinMs, backoffMaxMs + 1);
		if (delayMs <= 0) {
			return;
		}
		try {
			Thread.sleep(delayMs);
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
		}
	}

	private void requireActiveWallet(UUID walletId) {
		Wallet wallet = walletRepository.load(walletId)
				.orElseThrow(() -> new WalletNotFoundException(walletId));
		if (wallet.status() == WalletStatus.LOCKED) {
			throw new WalletLockedException("Wallet " + walletId + " is locked");
		}
	}

	private static void verifyStandardTransferMatch(Transfer existing, UUID transferId, UUID sourceWalletId,
			UUID destinationWalletId, Money amount) {
		if (existing.type() != TransferType.STANDARD
				|| !existing.sourceWalletId().equals(sourceWalletId)
				|| !existing.destinationWalletId().equals(destinationWalletId)
				|| !existing.amount().equals(amount)) {
			throw new ConflictingTransactionException(transferId,
					"Transfer " + transferId + " already exists with different parameters");
		}
	}

	private static void verifyRefundMatch(Transfer existing, UUID refundTransferId, UUID originalTransferId) {
		if (existing.type() != TransferType.REFUND || !originalTransferId.equals(existing.originalTransferId())) {
			throw new ConflictingTransactionException(refundTransferId,
					"Refund transfer " + refundTransferId + " already exists with different parameters");
		}
	}
}
