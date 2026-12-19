package com.lakeserl.mini_banking.ledger.application;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.CurrencyNotEnabledException;

/** Authoritative lookup of ISO 4217 currencies and enablement state from the currencies table. */
@Service
public class CurrencyCatalogService implements InitializingBean {

	private static final String SELECT_ALL_SQL = """
			SELECT code, iso_numeric_code, name, minor_unit_exponent, is_enabled
			FROM currencies
			ORDER BY code ASC
			""";

	private static final String SELECT_ENABLED_SQL = """
			SELECT is_enabled
			FROM currencies
			WHERE code = ?
			""";

	public record CurrencyRow(String code, String isoNumericCode, String name, int minorUnitExponent, boolean enabled) {
	}

	private final JdbcTemplate jdbc;
	private final Set<Currency> staticEnabledFallback;

	@Autowired
	public CurrencyCatalogService(JdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
		this.staticEnabledFallback = null;
	}

	private CurrencyCatalogService(Set<Currency> staticEnabled) {
		this.jdbc = null;
		this.staticEnabledFallback = EnumSet.copyOf(staticEnabled);
	}

	public static CurrencyCatalogService vndOnlyDefault() {
		return new CurrencyCatalogService(EnumSet.of(Currency.VND));
	}

	public static CurrencyCatalogService withEnabledCurrencies(Set<Currency> enabled) {
		Objects.requireNonNull(enabled, "enabled");
		return new CurrencyCatalogService(enabled.isEmpty() ? EnumSet.noneOf(Currency.class) : EnumSet.copyOf(enabled));
	}

	@Override
	public void afterPropertiesSet() {
		if (jdbc != null) {
			verifyEnumAlignment();
		}
	}

	public void verifyEnumAlignment() {
		if (jdbc == null) {
			return;
		}
		Map<String, CurrencyRow> rowsByCode = listCurrencies().stream()
				.collect(Collectors.toMap(CurrencyRow::code, Function.identity()));
		for (Currency currency : Currency.values()) {
			CurrencyRow row = rowsByCode.get(currency.name());
			if (row == null) {
				throw new IllegalStateException("Currency enum " + currency.name() + " missing from currencies table");
			}
			if (row.minorUnitExponent() != currency.minorUnitExponent()
					|| !row.isoNumericCode().equals(currency.isoNumericCode())) {
				throw new IllegalStateException("Currency metadata drift for " + currency.name()
						+ ": db=(" + row.isoNumericCode() + "," + row.minorUnitExponent() + ")"
						+ " enum=(" + currency.isoNumericCode() + "," + currency.minorUnitExponent() + ")");
			}
		}
	}

	public boolean isEnabled(Currency currency) {
		Objects.requireNonNull(currency, "currency");
		if (jdbc == null) {
			return staticEnabledFallback.contains(currency);
		}
		List<Boolean> results = jdbc.query(
				SELECT_ENABLED_SQL,
				(rs, rowNum) -> rs.getBoolean("is_enabled"),
				currency.name());
		return !results.isEmpty() && Boolean.TRUE.equals(results.getFirst());
	}

	public void requireEnabled(Currency currency) {
		if (!isEnabled(currency)) {
			throw new CurrencyNotEnabledException(currency);
		}
	}

	public List<CurrencyRow> listCurrencies() {
		if (jdbc == null) {
			return java.util.Arrays.stream(Currency.values())
					.map(c -> new CurrencyRow(c.name(), c.isoNumericCode(), c.name(), c.minorUnitExponent(),
							staticEnabledFallback.contains(c)))
					.toList();
		}
		return jdbc.query(SELECT_ALL_SQL, (rs, rowNum) -> new CurrencyRow(
				rs.getString("code"),
				rs.getString("iso_numeric_code"),
				rs.getString("name"),
				rs.getInt("minor_unit_exponent"),
				rs.getBoolean("is_enabled")));
	}
}
