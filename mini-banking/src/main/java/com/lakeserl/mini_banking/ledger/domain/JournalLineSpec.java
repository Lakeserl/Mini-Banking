package com.lakeserl.mini_banking.ledger.domain;

import java.util.Objects;

import com.lakeserl.mini_banking.shared.domain.AccountType;

public record JournalLineSpec(
		String glAccountCode,
		AccountType subledgerAccountType,
		String subledgerAccountId,
		EntryType entryType,
		long amount) {

	public JournalLineSpec {
		if (glAccountCode == null || glAccountCode.isBlank()) {
			throw new IllegalArgumentException("glAccountCode must not be blank");
		}
		Objects.requireNonNull(entryType, "entryType");
		if (amount <= 0) {
			throw new IllegalArgumentException("amount must be positive");
		}
	}
}
