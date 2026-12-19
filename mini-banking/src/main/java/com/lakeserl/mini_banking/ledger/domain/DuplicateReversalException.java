package com.lakeserl.mini_banking.ledger.domain;

import java.util.UUID;

public class DuplicateReversalException extends RuntimeException {

	private final UUID originalJournalId;

	public DuplicateReversalException(UUID originalJournalId) {
		super("Journal entry has already been reversed: " + originalJournalId);
		this.originalJournalId = originalJournalId;
	}

	public UUID originalJournalId() {
		return originalJournalId;
	}
}
