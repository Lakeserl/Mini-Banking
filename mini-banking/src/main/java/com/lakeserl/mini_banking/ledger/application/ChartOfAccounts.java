package com.lakeserl.mini_banking.ledger.application;

import java.util.Objects;
import java.util.Set;

import com.lakeserl.mini_banking.shared.domain.AccountType;

/** Canonical Chart of Accounts constants and sub-ledger routing for the General Ledger. */
public final class ChartOfAccounts {

	public static final String CASH_SETTLEMENT = "1010";
	public static final String SETTLEMENT_RECEIVABLE = "1020";
	public static final String LOANS_RECEIVABLE = "1030";
	public static final String ACCRUED_INTEREST_RECEIVABLE = "1040";
	public static final String FX_POSITION_ASSET_CLEARING = "1095";
	public static final String CUSTOMER_WALLETS = "2010";
	public static final String SAVINGS_DEPOSITS = "2011";
	public static final String TRANSFER_CLEARING = "2020";
	public static final String PAYOUT_CLEARING = "2030";
	public static final String SUSPENSE = "2090";
	public static final String FX_POSITION_LIABILITY_CLEARING = "2095";
	public static final String ACCRUED_INTEREST_PAYABLE = "2110";
	public static final String RETAINED_EARNINGS = "3010";
	public static final String FEE_INCOME = "4010";
	public static final String LOAN_INTEREST_INCOME = "4020";
	public static final String INTEREST_EXPENSE = "5010";

	private static final Set<String> CONTROL_ACCOUNTS = Set.of(
			LOANS_RECEIVABLE,
			CUSTOMER_WALLETS,
			SAVINGS_DEPOSITS);

	private ChartOfAccounts() {
	}

	public record ResolvedAccount(String glAccountCode, AccountType subledgerAccountType, String subledgerAccountId) {
	}

	public static ResolvedAccount resolveLineAccount(AccountType accountType, String accountId) {
		Objects.requireNonNull(accountType, "accountType");
		String glAccountCode = switch (accountType) {
			case USER_WALLET -> CUSTOMER_WALLETS;
			case SETTLEMENT -> CASH_SETTLEMENT;
			case CLEARING -> TRANSFER_CLEARING;
			case FEE_INCOME -> FEE_INCOME;
			case INTEREST_EXPENSE -> INTEREST_EXPENSE;
			case SUSPENSE -> SUSPENSE;
			case RETAINED_EARNINGS -> RETAINED_EARNINGS;
		};
		if (isControlAccount(glAccountCode) && (accountId == null || accountId.isBlank())) {
			throw new IllegalArgumentException("Control GL account " + glAccountCode + " requires non-blank subledgerAccountId");
		}
		return new ResolvedAccount(glAccountCode, accountType, accountId);
	}

	public static boolean isControlAccount(String glAccountCode) {
		return glAccountCode != null && CONTROL_ACCOUNTS.contains(glAccountCode);
	}
}
