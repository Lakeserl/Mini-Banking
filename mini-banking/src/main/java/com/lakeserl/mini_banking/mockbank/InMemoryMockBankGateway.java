package com.lakeserl.mini_banking.mockbank;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.lakeserl.mini_banking.shared.domain.Money;

@Component
@Profile("!prod")
public class InMemoryMockBankGateway implements MockBankGateway {

	private final Clock clock;
	private final Map<String, VerificationStatus> presetDepositStatuses = new ConcurrentHashMap<>();
	private final Map<UUID, PayoutStatus> presetPayoutStatuses = new ConcurrentHashMap<>();
	private final Map<String, BankTransaction> transactions = new ConcurrentHashMap<>();
	private final List<BankStatementEntry> injectedStatementEntries = new CopyOnWriteArrayList<>();

	@Autowired
	public InMemoryMockBankGateway(Clock clock) {
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
	}

	public InMemoryMockBankGateway() {
		this(Clock.systemUTC());
	}

	public void presetDeposit(String bankReference, VerificationStatus status) {
		presetDepositStatuses.put(bankReference, status);
	}

	public void presetPayout(UUID withdrawalId, PayoutStatus status) {
		presetPayoutStatuses.put(withdrawalId, status);
	}

	/** Test helper to record or update a bank-side deposit settlement directly. */
	public void recordDepositTransaction(String bankReference, UUID depositId, Money amount,
			VerificationStatus status, Instant recordedAt) {
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		Objects.requireNonNull(depositId, "depositId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		Objects.requireNonNull(status, "status must not be null");
		Objects.requireNonNull(recordedAt, "recordedAt must not be null");
		DepositVerificationResult result = MockBankDecisionRules.depositResult(status, bankReference);
		transactions.put(bankReference, new BankTransaction(bankReference, "DEPOSIT", depositId, amount,
				result.status().name(), result.reason(), recordedAt));
	}

	/** Test helper to record or update a bank-side payout settlement directly. */
	public void recordPayoutTransaction(UUID withdrawalId, Money amount, PayoutStatus status, Instant recordedAt) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		Objects.requireNonNull(status, "status must not be null");
		Objects.requireNonNull(recordedAt, "recordedAt must not be null");
		String bankReference = MockBankDecisionRules.payoutBankReference(withdrawalId);
		String reason = MockBankDecisionRules.recordedPayoutReason(status);
		transactions.put(bankReference, new BankTransaction(bankReference, "PAYOUT", withdrawalId, amount,
				status.name(), reason, recordedAt));
	}

	/** Test helper to simulate extra, duplicate, or mismatched rows in the bank's daily statement. */
	public void addStatementEntry(BankStatementEntry entry) {
		injectedStatementEntries.add(Objects.requireNonNull(entry, "entry must not be null"));
	}

	public void reset() {
		presetDepositStatuses.clear();
		presetPayoutStatuses.clear();
		transactions.clear();
		injectedStatementEntries.clear();
	}

	@Override
	public DepositVerificationResult verifyDeposit(UUID depositId, Money amount, String bankReference) {
		Objects.requireNonNull(depositId, "depositId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		if (bankReference.isBlank()) {
			throw new IllegalArgumentException("bankReference must not be blank");
		}
		if (MockBankDecisionRules.isReservedPayoutReference(bankReference)) {
			return DepositVerificationResult.rejected(MockBankDecisionRules.CONFLICT_REASON);
		}
		BankTransaction tx = transactions.compute(bankReference, (ref, existing) -> {
			if (existing != null && (MockBankDecisionRules.isTerminalStatus(existing.status())
					|| !MockBankDecisionRules.matchesTransaction(existing, "DEPOSIT", depositId, amount))) {
				return existing;
			}
			VerificationStatus status = presetDepositStatuses.getOrDefault(ref, VerificationStatus.SUCCESS);
			DepositVerificationResult result = MockBankDecisionRules.depositResult(status, ref);
			return new BankTransaction(ref, "DEPOSIT", depositId, amount,
					result.status().name(), result.reason(), clock.instant());
		});
		return MockBankDecisionRules.toDepositResult(tx, depositId, amount);
	}

	@Override
	public PayoutResult payout(UUID withdrawalId, Money amount, String bankAccount) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		Objects.requireNonNull(amount, "amount must not be null");
		String bankReference = MockBankDecisionRules.payoutBankReference(withdrawalId);
		// Freeze terminal outcomes (SUCCESS/REJECTED) and protect existing records for different transactions.
		BankTransaction tx = transactions.compute(bankReference, (ref, existing) -> {
			if (existing != null && (MockBankDecisionRules.isTerminalStatus(existing.status())
					|| !MockBankDecisionRules.matchesTransaction(existing, "PAYOUT", withdrawalId, amount))) {
				return existing;
			}
			PayoutStatus status = presetPayoutStatuses.getOrDefault(withdrawalId, PayoutStatus.SUCCESS);
			PayoutResult result = MockBankDecisionRules.payoutResult(status, ref, bankAccount);
			return new BankTransaction(ref, "PAYOUT", withdrawalId, amount,
					result.status().name(), result.reason(), clock.instant());
		});
		return MockBankDecisionRules.toPayoutResult(tx, withdrawalId, amount);
	}

	@Override
	public Optional<BankTransaction> findPayout(UUID withdrawalId) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		return findTransaction(MockBankDecisionRules.payoutBankReference(withdrawalId))
				.filter(tx -> "PAYOUT".equals(tx.type()));
	}

	@Override
	public Optional<BankTransaction> findTransaction(String bankReference) {
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		return Optional.ofNullable(transactions.get(bankReference));
	}

	@Override
	public List<BankStatementEntry> getDailyStatement(LocalDate date, ZoneId zone) {
		Objects.requireNonNull(date, "date must not be null");
		Objects.requireNonNull(zone, "zone must not be null");
		List<BankStatementEntry> result = new ArrayList<>();
		for (BankTransaction tx : transactions.values()) {
			if (tx.recordedAt().atZone(zone).toLocalDate().equals(date)) {
				result.add(new BankStatementEntry(tx.bankReference(), tx.type(), tx.transactionId(),
						tx.amount(), tx.status(), tx.recordedAt()));
			}
		}
		for (BankStatementEntry extra : injectedStatementEntries) {
			if (extra.recordedAt().atZone(zone).toLocalDate().equals(date)) {
				result.add(extra);
			}
		}
		return result;
	}
}
