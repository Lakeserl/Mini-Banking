package com.lakeserl.mini_banking.ledger.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.shared.domain.Currency;

/** Validated, balanced double-entry journal posting request (integer minor units, single currency). */
public record JournalEntryRequest(
		UUID journalId,
		UUID transactionId,
		UUID sourceEventId,
		String sourceEventType,
		EntryCategory entryCategory,
		Currency currency,
		Instant occurredAt,
		UUID reversesJournalId,
		String description,
		String createdBy,
		UUID correlationId,
		LocalDate targetBookingDate,
		List<JournalLineSpec> lines) {

	public JournalEntryRequest {
		Objects.requireNonNull(journalId, "journalId");
		Objects.requireNonNull(transactionId, "transactionId");
		Objects.requireNonNull(entryCategory, "entryCategory");
		Objects.requireNonNull(currency, "currency");
		Objects.requireNonNull(occurredAt, "occurredAt");
		if (createdBy == null || createdBy.isBlank()) {
			throw new IllegalArgumentException("createdBy must not be blank");
		}
		Objects.requireNonNull(lines, "lines");
		lines = List.copyOf(lines);

		if (lines.size() < 2) {
			throw new UnbalancedJournalException("Journal must contain at least 2 lines, got " + lines.size());
		}

		long debitSum = 0L;
		long creditSum = 0L;
		for (JournalLineSpec line : lines) {
			Objects.requireNonNull(line, "line");
			if (ChartOfAccounts.isControlAccount(line.glAccountCode())
					&& (line.subledgerAccountId() == null || line.subledgerAccountId().isBlank())) {
				throw new IllegalArgumentException(
						"Control GL account " + line.glAccountCode() + " requires non-blank subledgerAccountId");
			}
			if (line.entryType() == EntryType.DEBIT) {
				debitSum = Math.addExact(debitSum, line.amount());
			} else {
				creditSum = Math.addExact(creditSum, line.amount());
			}
		}

		if (debitSum <= 0 || debitSum != creditSum) {
			throw new UnbalancedJournalException(
					"Journal is unbalanced: debit=" + debitSum + " credit=" + creditSum);
		}
	}

	public long totalDebit() {
		long sum = 0L;
		for (JournalLineSpec line : lines) {
			if (line.entryType() == EntryType.DEBIT) {
				sum = Math.addExact(sum, line.amount());
			}
		}
		return sum;
	}

	public long totalCredit() {
		long sum = 0L;
		for (JournalLineSpec line : lines) {
			if (line.entryType() == EntryType.CREDIT) {
				sum = Math.addExact(sum, line.amount());
			}
		}
		return sum;
	}

	public static class UnbalancedJournalException extends IllegalArgumentException {
		public UnbalancedJournalException(String message) {
			super(message);
		}
	}
}
