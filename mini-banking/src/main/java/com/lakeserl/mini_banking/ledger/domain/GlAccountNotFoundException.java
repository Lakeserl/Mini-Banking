package com.lakeserl.mini_banking.ledger.domain;

public class GlAccountNotFoundException extends RuntimeException {

	private final String accountCode;

	public GlAccountNotFoundException(String accountCode) {
		super("GL account not found: " + accountCode);
		this.accountCode = accountCode;
	}

	public String accountCode() {
		return accountCode;
	}
}
