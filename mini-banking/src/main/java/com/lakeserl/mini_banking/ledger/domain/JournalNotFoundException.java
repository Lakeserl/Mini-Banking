package com.lakeserl.mini_banking.ledger.domain;

import java.util.UUID;

public class JournalNotFoundException extends RuntimeException {

	private final UUID journalId;

	public JournalNotFoundException(UUID journalId) {
		super("Journal entry not found: " + journalId);
		this.journalId = journalId;
	}

	public UUID journalId() {
		return journalId;
	}
}
