package com.lakeserl.mini_banking.shared.domain;

/** ISO 4217 currency with integer minor-unit exponent (never use floats for money). */
public enum Currency {
	VND("704", 0, 1L),
	USD("840", 2, 100L),
	JPY("392", 0, 1L),
	EUR("978", 2, 100L),
	GBP("826", 2, 100L),
	SGD("702", 2, 100L),
	KWD("414", 3, 1000L);

	private final String isoNumericCode;
	private final int minorUnitExponent;
	private final long minorUnitsPerMajor;

	Currency(String isoNumericCode, int minorUnitExponent, long minorUnitsPerMajor) {
		this.isoNumericCode = isoNumericCode;
		this.minorUnitExponent = minorUnitExponent;
		this.minorUnitsPerMajor = minorUnitsPerMajor;
	}

	public String isoNumericCode() {
		return isoNumericCode;
	}

	public int minorUnitExponent() {
		return minorUnitExponent;
	}

	public long minorUnitsPerMajor() {
		return minorUnitsPerMajor;
	}
}
