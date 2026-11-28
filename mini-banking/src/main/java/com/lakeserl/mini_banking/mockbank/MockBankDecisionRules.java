package com.lakeserl.mini_banking.mockbank;

import java.util.Objects;
import java.util.UUID;

import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankTransaction;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.DepositVerificationResult;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutResult;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.PayoutStatus;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.VerificationStatus;
import com.lakeserl.mini_banking.withdrawal.domain.Withdrawal;

/** Shared deterministic status, reference, and masking rules across mock bank gateway implementations. */
final class MockBankDecisionRules {

	private MockBankDecisionRules() {
	}

	static String payoutBankReference(UUID withdrawalId) {
		Objects.requireNonNull(withdrawalId, "withdrawalId must not be null");
		return "BANK-PAY-" + withdrawalId;
	}

	static boolean isTerminalStatus(String status) {
		return "SUCCESS".equals(status) || "REJECTED".equals(status);
	}

	static DepositVerificationResult depositResult(VerificationStatus status, String bankReference) {
		Objects.requireNonNull(status, "status must not be null");
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		return switch (status) {
			case SUCCESS -> DepositVerificationResult.success(bankReference);
			case REJECTED -> DepositVerificationResult.rejected("Mock bank rejected deposit: " + bankReference);
			case TIMEOUT -> DepositVerificationResult.timeout();
		};
	}

	static DepositVerificationResult toDepositResult(BankTransaction tx) {
		return switch (tx.status()) {
			case "SUCCESS" -> DepositVerificationResult.success(tx.bankReference());
			case "REJECTED" -> DepositVerificationResult.rejected(tx.reason());
			case "TIMEOUT" -> DepositVerificationResult.timeout();
			default -> throw new IllegalStateException("Unexpected bank deposit status: " + tx.status());
		};
	}

	static PayoutResult payoutResult(PayoutStatus status, String bankReference, String bankAccount) {
		Objects.requireNonNull(status, "status must not be null");
		Objects.requireNonNull(bankReference, "bankReference must not be null");
		return switch (status) {
			case SUCCESS -> PayoutResult.success(bankReference);
			case REJECTED -> PayoutResult.rejected("Mock bank rejected payout to " + safeMaskAccount(bankAccount));
			case TIMEOUT -> PayoutResult.timeout();
		};
	}

	static PayoutResult toPayoutResult(BankTransaction tx) {
		return switch (tx.status()) {
			case "SUCCESS" -> PayoutResult.success(tx.bankReference());
			case "REJECTED" -> PayoutResult.rejected(tx.reason());
			case "TIMEOUT" -> PayoutResult.timeout();
			default -> throw new IllegalStateException("Unexpected bank payout status: " + tx.status());
		};
	}

	static String recordedPayoutReason(PayoutStatus status) {
		return switch (status) {
			case SUCCESS -> null;
			case REJECTED -> "Mock bank rejected payout";
			case TIMEOUT -> "Bank payout timeout";
		};
	}

	static String safeMaskAccount(String bankAccount) {
		if (bankAccount == null || bankAccount.isBlank()) {
			return "****";
		}
		return Withdrawal.maskAccount(bankAccount);
	}
}
