package com.lakeserl.mini_banking.ledger.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.lakeserl.mini_banking.ledger.domain.DuplicateReversalException;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.ledger.domain.JournalNotFoundException;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;

/**
 * Posts immutable reversing journals linked via reverses_journal_id.
 * Protects Control 2010 <-> wallet_balances parity by blocking direct reversals of
 * event-sourced journals, control-account journals, and existing reversal journals.
 */
@Service
public class ReversalService {

	public static class InvalidJournalReversalException extends RuntimeException {
		private final UUID journalId;

		public InvalidJournalReversalException(UUID journalId, String message) {
			super(message);
			this.journalId = journalId;
		}

		public UUID journalId() {
			return journalId;
		}
	}

	private record OriginalHeader(UUID journalId, UUID sourceEventId, EntryCategory category, Currency currency) {
	}

	private record OriginalLine(
			String glAccountCode,
			boolean controlAccount,
			AccountType subledgerAccountType,
			String subledgerAccountId,
			EntryType entryType,
			long amount) {
	}

	private final JdbcTemplate jdbc;
	private final JournalPostingService postingService;

	public ReversalService(JdbcTemplate jdbc, JournalPostingService postingService) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
		this.postingService = Objects.requireNonNull(postingService, "postingService");
	}

	public JournalPostingService.PostedJournal reverseJournal(
			UUID originalJournalId,
			UUID reversalTransactionId,
			String reason,
			String actor,
			Instant occurredAt) {
		Objects.requireNonNull(originalJournalId, "originalJournalId");
		Objects.requireNonNull(reversalTransactionId, "reversalTransactionId");
		Objects.requireNonNull(occurredAt, "occurredAt");
		if (reason == null || reason.isBlank()) {
			throw new IllegalArgumentException("reason must not be blank");
		}
		if (actor == null || actor.isBlank()) {
			throw new IllegalArgumentException("actor must not be blank");
		}

		OriginalHeader header = loadHeader(originalJournalId);

		Integer existingReversals = jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entries WHERE reverses_journal_id = ?",
				Integer.class,
				originalJournalId);
		if (existingReversals != null && existingReversals > 0) {
			throw new DuplicateReversalException(originalJournalId);
		}

		if (header.category() == EntryCategory.REVERSAL) {
			throw new InvalidJournalReversalException(
					originalJournalId,
					"Cannot reverse a REVERSAL journal: " + originalJournalId);
		}
		if (header.sourceEventId() != null) {
			throw new InvalidJournalReversalException(
					originalJournalId,
					"Event-sourced journal " + originalJournalId
							+ " cannot be reversed directly in GL; use domain refund/compensation flow");
		}

		List<OriginalLine> originalLines = loadLines(originalJournalId);
		List<JournalLineSpec> reversedLines = new ArrayList<>(originalLines.size());
		for (OriginalLine line : originalLines) {
			if (line.controlAccount()) {
				throw new InvalidJournalReversalException(
						originalJournalId,
						"Journal " + originalJournalId + " touches control GL account " + line.glAccountCode()
								+ " and cannot be reversed directly without sub-ledger event");
			}
			reversedLines.add(new JournalLineSpec(
					line.glAccountCode(),
					line.subledgerAccountType(),
					line.subledgerAccountId(),
					line.entryType().opposite(),
					line.amount()));
		}

		JournalEntryRequest reversalRequest = new JournalEntryRequest(
				UUID.randomUUID(),
				reversalTransactionId,
				null,
				null,
				EntryCategory.REVERSAL,
				header.currency(),
				occurredAt,
				originalJournalId,
				"Reversal of " + originalJournalId + ": " + reason.trim(),
				actor.trim(),
				null,
				null,
				reversedLines);

		return postingService.postDirectJournal(reversalRequest);
	}

	private OriginalHeader loadHeader(UUID journalId) {
		List<OriginalHeader> rows = jdbc.query("""
				SELECT journal_id, source_event_id, entry_category, currency
				FROM journal_entries
				WHERE journal_id = ?
				""", (rs, rowNum) -> new OriginalHeader(
				rs.getObject("journal_id", UUID.class),
				rs.getObject("source_event_id", UUID.class),
				EntryCategory.valueOf(rs.getString("entry_category")),
				Currency.valueOf(rs.getString("currency"))), journalId);
		if (rows.isEmpty()) {
			throw new JournalNotFoundException(journalId);
		}
		return rows.getFirst();
	}

	private List<OriginalLine> loadLines(UUID journalId) {
		return jdbc.query("""
				SELECT jl.gl_account_code, ga.is_control_account,
				       jl.subledger_account_type, jl.subledger_account_id,
				       jl.entry_type, jl.amount
				FROM journal_lines jl
				JOIN gl_accounts ga ON ga.account_code = jl.gl_account_code
				WHERE jl.journal_id = ?
				ORDER BY jl.line_number ASC
				""", (rs, rowNum) -> {
			String rawSubType = rs.getString("subledger_account_type");
			return new OriginalLine(
					rs.getString("gl_account_code"),
					rs.getBoolean("is_control_account"),
					rawSubType == null ? null : AccountType.valueOf(rawSubType),
					rs.getString("subledger_account_id"),
					EntryType.valueOf(rs.getString("entry_type")),
					rs.getLong("amount"));
		}, journalId);
	}
}
