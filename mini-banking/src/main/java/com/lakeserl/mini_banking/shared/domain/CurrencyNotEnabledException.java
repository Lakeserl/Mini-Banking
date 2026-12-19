package com.lakeserl.mini_banking.shared.domain;

import java.util.Objects;

/** Thrown when a customer command requests a currency that is currently disabled in the currency catalog. */
public class CurrencyNotEnabledException extends IllegalArgumentException {

	private final Currency currency;

	public CurrencyNotEnabledException(Currency currency) {
		super("Currency is not enabled: " + Objects.requireNonNull(currency, "currency").name());
		this.currency = currency;
	}

	public Currency currency() {
		return currency;
	}
}
