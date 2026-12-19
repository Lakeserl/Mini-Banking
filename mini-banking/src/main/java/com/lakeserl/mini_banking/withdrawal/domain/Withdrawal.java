package com.lakeserl.mini_banking.withdrawal.domain;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.lakeserl.mini_banking.shared.domain.AggregateRoot;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.CurrencyNotEnabledException;
import com.lakeserl.mini_banking.shared.domain.DeterministicIds;
import com.lakeserl.mini_banking.shared.domain.DomainEvent;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.shared.domain.TransactionLimitExceededException;
import com.lakeserl.mini_banking.shared.eventsourcing.StoredEvent;
import com.lakeserl.mini_banking.wallet.domain.exceptions.InvalidAmountException;
import com.lakeserl.mini_banking.withdrawal.domain.events.WithdrawalConfirmed;
import com.lakeserl.mini_banking.withdrawal.domain.events.WithdrawalDebited;
import com.lakeserl.mini_banking.withdrawal.domain.events.WithdrawalFailed;
import com.lakeserl.mini_banking.withdrawal.domain.events.WithdrawalRequested;

/** Event-sourced cash-out lifecycle: PENDING -> CONFIRMED | FAILED. */
public final class Withdrawal extends AggregateRoot {

	public static final long MAX_SINGLE_WITHDRAWAL_VND = 50_000_000L;
	public static final Map<Currency, Long> DEFAULT_MAX_SINGLE_WITHDRAWAL = Map.of(Currency.VND,
			MAX_SINGLE_WITHDRAWAL_VND);
	public static final int MIN_BANK_ACCOUNT_LENGTH = 4;
	public static final int MAX_BANK_ACCOUNT_LENGTH = 64;
	public static final int MIN_PEPPER_BYTES = 32;
	public static final String ACCOUNT_HASH_PREFIX = "v1:";

	private static final String HMAC_ALGORITHM = "HmacSHA256";
	private static final String ACCOUNT_HASH_DOMAIN = "withdrawal-account-v1|";
	private static final UUID EVENT_ID_NAMESPACE = UUID.fromString("9c5d3a7e-1b24-4e68-a731-8f2c5d4e9b12");
	private static final UUID REVERSAL_TX_NAMESPACE = UUID.fromString("2b7a9e4c-5f81-4d32-9c64-1a8e3f7b2c50");

	private UUID withdrawalId;
	private UUID walletId;
	private Money amount;
	private String bankAccount;
	private String bankAccountHash;
	private String bankReference;
	private WithdrawalStatus status;
	private boolean walletDebited;
	private String failureReason;

	private Withdrawal() {
	}

	/** Deterministic transaction id for the compensating credit event when a withdrawal fails. */
	public static UUID reversalTransactionId(UUID withdrawalId) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		return DeterministicIds.v5(REVERSAL_TX_NAMESPACE, withdrawalId + "|reversal");
	}

	public static String normalizeBankAccount(String bankAccount) {
		Objects.requireNonNull(bankAccount, "bankAccount must not be null");
		String trimmed = bankAccount.trim();
		if (trimmed.isEmpty()) {
			throw new IllegalArgumentException("bankAccount must not be blank");
		}
		return trimmed;
	}

	public static void validateBankAccountLength(String normalizedAccount) {
		Objects.requireNonNull(normalizedAccount, "normalizedAccount must not be null");
		if (normalizedAccount.length() < MIN_BANK_ACCOUNT_LENGTH
				|| normalizedAccount.length() > MAX_BANK_ACCOUNT_LENGTH) {
			throw new IllegalArgumentException(
					"bankAccount length after trimming must be between " + MIN_BANK_ACCOUNT_LENGTH
							+ " and " + MAX_BANK_ACCOUNT_LENGTH + " characters");
		}
	}

	public static String maskAccount(String bankAccount) {
		String trimmed = normalizeBankAccount(bankAccount);
		if (trimmed.length() <= 4) {
			return "****";
		}
		return "****" + trimmed.substring(trimmed.length() - 4);
	}

	public static void validatePepper(String pepper) {
		if (pepper == null || pepper.isBlank()) {
			throw new IllegalArgumentException("withdrawal.account-hash.pepper must not be blank");
		}
		String trimmed = pepper.trim();
		if (trimmed.startsWith("${") && trimmed.endsWith("}")) {
			throw new IllegalArgumentException(
					"withdrawal.account-hash.pepper must not be an unresolved placeholder");
		}
		if (pepper.getBytes(StandardCharsets.UTF_8).length < MIN_PEPPER_BYTES) {
			throw new IllegalArgumentException(
					"withdrawal.account-hash.pepper must be at least " + MIN_PEPPER_BYTES + " UTF-8 bytes");
		}
	}

	/** Computes a versioned HMAC-SHA256 fingerprint ({@code v1:<hex>}) bound to {@code withdrawalId}. */
	public static String hmacAccount(UUID withdrawalId, String rawBankAccount, String pepper) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		String normalized = normalizeBankAccount(rawBankAccount);
		validatePepper(pepper);
		try {
			Mac mac = Mac.getInstance(HMAC_ALGORITHM);
			mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
			byte[] digest = mac.doFinal((ACCOUNT_HASH_DOMAIN + withdrawalId + "|" + normalized)
					.getBytes(StandardCharsets.UTF_8));
			return ACCOUNT_HASH_PREFIX + HexFormat.of().formatHex(digest);
		} catch (GeneralSecurityException ex) {
			throw new IllegalStateException("Failed to compute HMAC-SHA256 bank account fingerprint", ex);
		}
	}

	public static boolean constantTimeHashEquals(String expected, String actual) {
		if (expected == null || actual == null) {
			return false;
		}
		return MessageDigest.isEqual(
				expected.getBytes(StandardCharsets.UTF_8),
				actual.getBytes(StandardCharsets.UTF_8));
	}

	public static Withdrawal request(UUID withdrawalId, UUID walletId, Money amount, String bankAccount) {
		return requestInternal(withdrawalId, walletId, amount, bankAccount, null, DEFAULT_MAX_SINGLE_WITHDRAWAL);
	}

	public static Withdrawal request(UUID withdrawalId, UUID walletId, Money amount, String bankAccount, String pepper) {
		validatePepper(pepper);
		return requestInternal(withdrawalId, walletId, amount, bankAccount, pepper, DEFAULT_MAX_SINGLE_WITHDRAWAL);
	}

	public static Withdrawal request(UUID withdrawalId, UUID walletId, Money amount, String bankAccount, String pepper,
			Map<Currency, Long> maxSingleByCurrency) {
		if (pepper != null) {
			validatePepper(pepper);
		}
		return requestInternal(withdrawalId, walletId, amount, bankAccount, pepper, maxSingleByCurrency);
	}

	private static Withdrawal requestInternal(UUID withdrawalId, UUID walletId, Money amount, String bankAccount,
			String pepper, Map<Currency, Long> maxSingleByCurrency) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		Objects.requireNonNull(walletId, "walletId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		Objects.requireNonNull(maxSingleByCurrency, "maxSingleByCurrency must not be null");
		String normalizedAccount = normalizeBankAccount(bankAccount);
		validateBankAccountLength(normalizedAccount);
		String maskedAccount = maskAccount(normalizedAccount);
		Long maxSingle = maxSingleByCurrency.get(amount.currency());
		if (maxSingle == null) {
			throw new CurrencyNotEnabledException(amount.currency());
		}
		if (!amount.isPositive()) {
			throw new InvalidAmountException("Withdrawal amount must be positive but was " + amount.amount());
		}
		if (amount.amount() > maxSingle) {
			throw new TransactionLimitExceededException(
					"Withdrawal amount exceeds single-transaction limit of " + maxSingle + " " + amount.currency());
		}
		String accountHash = (pepper != null) ? hmacAccount(withdrawalId, normalizedAccount, pepper) : null;
		Withdrawal withdrawal = new Withdrawal();
		withdrawal.raise(eventId(withdrawalId, WithdrawalRequested.class),
				new WithdrawalRequested(withdrawalId, walletId, amount, maskedAccount, accountHash),
				withdrawalId, null);
		return withdrawal;
	}

	public static Withdrawal fromHistory(Iterable<? extends DomainEvent> history) {
		Objects.requireNonNull(history, "history must not be null");
		Withdrawal withdrawal = new Withdrawal();
		withdrawal.loadFromHistory(history);
		return withdrawal;
	}

	public static Withdrawal fromStoredEvents(List<StoredEvent> events) {
		Withdrawal withdrawal = new Withdrawal();
		withdrawal.loadFromStoredEvents(events);
		return withdrawal;
	}

	@Override
	public void loadFromStoredEvents(List<StoredEvent> events) {
		Objects.requireNonNull(events, "events must not be null");
		for (StoredEvent stored : events) {
			Objects.requireNonNull(stored, "stored event must not be null");
			Objects.requireNonNull(stored.aggregateId(), "stored aggregateId must not be null");
			if (!"Withdrawal".equals(stored.aggregateType())
					|| !stored.aggregateId().equals(withdrawalIdFrom(stored.event()))) {
				throw new IllegalStateException("Stored withdrawal event does not match its aggregate envelope");
			}
		}
		super.loadFromStoredEvents(events);
	}

	private UUID withdrawalIdFrom(DomainEvent event) {
		return switch (event) {
			case WithdrawalRequested e -> e.withdrawalId();
			case WithdrawalDebited e -> e.withdrawalId();
			case WithdrawalConfirmed e -> e.withdrawalId();
			case WithdrawalFailed e -> e.withdrawalId();
			default -> throw new IllegalArgumentException("Unknown withdrawal event: " + event.getClass());
		};
	}

	public void markWalletDebited() {
		if (status == WithdrawalStatus.FAILED) {
			throw new IllegalStateException("Withdrawal " + withdrawalId + " is already in terminal state FAILED");
		}
		if (walletDebited || status == WithdrawalStatus.CONFIRMED) {
			return;
		}
		raise(eventId(withdrawalId, WithdrawalDebited.class), new WithdrawalDebited(withdrawalId), withdrawalId, null);
	}

	public void confirm(String bankReference) {
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		if (bankReference.isBlank()) {
			throw new IllegalArgumentException("bankReference must not be blank");
		}
		requirePending();
		raise(eventId(withdrawalId, WithdrawalConfirmed.class), new WithdrawalConfirmed(withdrawalId, bankReference),
				withdrawalId, null);
	}

	public void failPreDebit(String reason) {
		if (walletDebited) {
			throw new IllegalStateException(
					"Cannot fail pre-debit after wallet debited for withdrawal " + withdrawalId);
		}
		fail(reason);
	}

	public void fail(String reason) {
		Objects.requireNonNull(reason, "reason must not be null");
		if (reason.isBlank()) {
			throw new IllegalArgumentException("reason must not be blank");
		}
		requirePending();
		raise(eventId(withdrawalId, WithdrawalFailed.class), new WithdrawalFailed(withdrawalId, reason), withdrawalId,
				null);
	}

	private void requirePending() {
		if (status != WithdrawalStatus.PENDING) {
			throw new IllegalStateException("Withdrawal " + withdrawalId + " is already in terminal state " + status);
		}
	}

	private static UUID eventId(UUID withdrawalId, Class<? extends DomainEvent> type) {
		return DeterministicIds.v5(EVENT_ID_NAMESPACE, withdrawalId + "|" + type.getSimpleName());
	}

	@Override
	public UUID id() {
		return withdrawalId;
	}

	public UUID walletId() {
		return walletId;
	}

	public Money amount() {
		return amount;
	}

	public String bankAccount() {
		return bankAccount;
	}

	public String bankAccountHash() {
		return bankAccountHash;
	}

	public String bankReference() {
		return bankReference;
	}

	public WithdrawalStatus status() {
		return status;
	}

	public boolean isWalletDebited() {
		return walletDebited;
	}

	public String failureReason() {
		return failureReason;
	}

	@Override
	protected void when(DomainEvent event) {
		Objects.requireNonNull(event, "event must not be null");
		switch (event) {
			case WithdrawalRequested e -> {
				if (withdrawalId != null) {
					throw new IllegalStateException("Withdrawal is already requested: " + withdrawalId);
				}
				Objects.requireNonNull(e.withdrawalId(), "WithdrawalRequested.withdrawalId must not be null");
				Objects.requireNonNull(e.walletId(), "WithdrawalRequested.walletId must not be null");
				Objects.requireNonNull(e.amount(), "WithdrawalRequested.amount must not be null");
				Objects.requireNonNull(e.bankAccount(), "WithdrawalRequested.bankAccount must not be null");
				if (!e.amount().isPositive()) {
					throw new IllegalStateException("WithdrawalRequested amount must be positive");
				}
				withdrawalId = e.withdrawalId();
				walletId = e.walletId();
				amount = e.amount();
				bankAccount = e.bankAccount();
				bankAccountHash = e.bankAccountHash();
				status = WithdrawalStatus.PENDING;
			}
			case WithdrawalDebited e -> {
				requireInitialized(e.withdrawalId());
				requirePending();
				walletDebited = true;
			}
			case WithdrawalConfirmed e -> {
				requireInitialized(e.withdrawalId());
				requirePending();
				Objects.requireNonNull(e.bankReference(), "WithdrawalConfirmed.bankReference must not be null");
				status = WithdrawalStatus.CONFIRMED;
				bankReference = e.bankReference();
			}
			case WithdrawalFailed e -> {
				requireInitialized(e.withdrawalId());
				requirePending();
				Objects.requireNonNull(e.reason(), "WithdrawalFailed.reason must not be null");
				status = WithdrawalStatus.FAILED;
				failureReason = e.reason();
			}
			default -> throw new IllegalArgumentException("Unknown withdrawal event: " + event.getClass());
		}
	}

	private void requireInitialized(UUID eventWithdrawalId) {
		if (withdrawalId == null) {
			throw new IllegalStateException("History must start with WithdrawalRequested");
		}
		if (!withdrawalId.equals(eventWithdrawalId)) {
			throw new IllegalStateException(
					"Event withdrawalId " + eventWithdrawalId + " does not match withdrawal " + withdrawalId);
		}
	}
}
