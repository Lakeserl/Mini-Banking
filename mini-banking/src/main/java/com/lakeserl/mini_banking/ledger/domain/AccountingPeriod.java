package com.lakeserl.mini_banking.ledger.domain;

import java.time.Instant;
import java.time.LocalDate;

public record AccountingPeriod(
		String periodCode,
		LocalDate startDate,
		LocalDate endDate,
		Status status,
		Instant closedAt,
		String closedBy,
		String notes) {

	public enum Status {
		OPEN,
		SOFT_CLOSED,
		CLOSED
	}

	public static class AccountingPeriodNotFoundException extends RuntimeException {
		private final String periodCode;

		public AccountingPeriodNotFoundException(String periodCode) {
			super("Accounting period not found: " + periodCode);
			this.periodCode = periodCode;
		}

		public String periodCode() {
			return periodCode;
		}
	}
}
