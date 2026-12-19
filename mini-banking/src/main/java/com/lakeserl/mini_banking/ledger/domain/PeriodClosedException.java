package com.lakeserl.mini_banking.ledger.domain;

public class PeriodClosedException extends RuntimeException {

	private final String periodCode;

	public PeriodClosedException(String periodCode, String message) {
		super(message);
		this.periodCode = periodCode;
	}

	public String periodCode() {
		return periodCode;
	}
}
