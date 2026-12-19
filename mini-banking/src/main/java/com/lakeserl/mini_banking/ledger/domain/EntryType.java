package com.lakeserl.mini_banking.ledger.domain;

public enum EntryType {
	DEBIT,
	CREDIT;

	public EntryType opposite() {
		return this == DEBIT ? CREDIT : DEBIT;
	}
}
