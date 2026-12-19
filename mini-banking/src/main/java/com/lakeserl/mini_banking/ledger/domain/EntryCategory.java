package com.lakeserl.mini_banking.ledger.domain;

public enum EntryCategory {
	DEPOSIT,
	WITHDRAWAL,
	TRANSFER,
	COMPENSATION,
	FEE,
	INTEREST,
	ADJUSTMENT,
	REVERSAL,
	EOD_CLOSING,
	MIGRATION;

	public boolean appliesCutoffAndHolidays() {
		return this == DEPOSIT || this == WITHDRAWAL || this == COMPENSATION;
	}

	public boolean allowedInSoftClosedPeriod() {
		return this == ADJUSTMENT || this == REVERSAL || this == EOD_CLOSING;
	}
}
