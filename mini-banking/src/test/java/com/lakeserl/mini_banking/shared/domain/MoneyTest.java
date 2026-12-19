package com.lakeserl.mini_banking.shared.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.lakeserl.mini_banking.wallet.domain.events.WalletCredited;

import tools.jackson.databind.json.JsonMapper;

class MoneyTest {

	@Test
	void plusAndMinusAreExact() {
		assertThat(Money.vnd(100).plus(Money.vnd(50))).isEqualTo(Money.vnd(150));
		assertThat(Money.vnd(100).minus(Money.vnd(150))).isEqualTo(Money.vnd(-50));
	}

	@Test
	void differentCurrenciesAreRejected() {
		Money vnd = Money.vnd(100);
		Money usd = new Money(100, Currency.USD);
		assertThatThrownBy(() -> vnd.plus(usd)).isInstanceOf(CurrencyMismatchException.class);
		assertThatThrownBy(() -> vnd.minus(usd)).isInstanceOf(CurrencyMismatchException.class);
		assertThatThrownBy(() -> vnd.compareTo(usd)).isInstanceOf(CurrencyMismatchException.class);
	}

	@Test
	void additionOverflowThrowsInsteadOfWrappingAround() {
		assertThatThrownBy(() -> Money.vnd(Long.MAX_VALUE).plus(Money.vnd(1))).isInstanceOf(ArithmeticException.class);
	}

	@Test
	void subtractionOverflowThrowsInsteadOfWrappingAround() {
		assertThatThrownBy(() -> Money.vnd(Long.MIN_VALUE).minus(Money.vnd(1))).isInstanceOf(ArithmeticException.class);
	}

	@Test
	void requiresCurrency() {
		assertThatThrownBy(() -> new Money(1, null)).isInstanceOf(NullPointerException.class);
	}

	@Test
	void currenciesExposeIso4217MetadataAndExactMinorUnitFactors() {
		assertThat(Currency.VND.isoNumericCode()).isEqualTo("704");
		assertThat(Currency.VND.minorUnitExponent()).isZero();
		assertThat(Currency.VND.minorUnitsPerMajor()).isEqualTo(1L);

		assertThat(Currency.USD.isoNumericCode()).isEqualTo("840");
		assertThat(Currency.USD.minorUnitExponent()).isEqualTo(2);
		assertThat(Currency.USD.minorUnitsPerMajor()).isEqualTo(100L);

		assertThat(Currency.JPY.isoNumericCode()).isEqualTo("392");
		assertThat(Currency.JPY.minorUnitExponent()).isZero();
		assertThat(Currency.JPY.minorUnitsPerMajor()).isEqualTo(1L);

		assertThat(Currency.EUR.isoNumericCode()).isEqualTo("978");
		assertThat(Currency.EUR.minorUnitExponent()).isEqualTo(2);

		assertThat(Currency.GBP.isoNumericCode()).isEqualTo("826");
		assertThat(Currency.GBP.minorUnitExponent()).isEqualTo(2);

		assertThat(Currency.SGD.isoNumericCode()).isEqualTo("702");
		assertThat(Currency.SGD.minorUnitExponent()).isEqualTo(2);

		assertThat(Currency.KWD.isoNumericCode()).isEqualTo("414");
		assertThat(Currency.KWD.minorUnitExponent()).isEqualTo(3);
		assertThat(Currency.KWD.minorUnitsPerMajor()).isEqualTo(1000L);
	}

	@Test
	void majorMinorConversionsAndNegationAreExactWithoutFloats() {
		assertThat(Money.ofMinor(50_000L, Currency.VND)).isEqualTo(Money.vnd(50_000L));
		assertThat(Money.ofMajor(new BigDecimal("12.34"), Currency.USD)).isEqualTo(new Money(1234L, Currency.USD));
		assertThat(Money.ofMajor(new BigDecimal("12.345"), Currency.KWD)).isEqualTo(new Money(12_345L, Currency.KWD));
		assertThat(Money.ofMajor(new BigDecimal("50000"), Currency.VND)).isEqualTo(Money.vnd(50_000L));

		assertThat(new Money(12_345L, Currency.KWD).toMajorDecimal()).isEqualByComparingTo("12.345");
		assertThat(new Money(1234L, Currency.USD).toMajorDecimal()).isEqualByComparingTo("12.34");
		assertThat(Money.vnd(50_000L).toMajorDecimal()).isEqualByComparingTo("50000");

		assertThat(Money.vnd(100L).negated()).isEqualTo(Money.vnd(-100L));
		assertThatThrownBy(() -> Money.vnd(Long.MIN_VALUE).negated()).isInstanceOf(ArithmeticException.class);
		assertThatThrownBy(() -> Money.ofMajor(new BigDecimal("12.34"), Currency.VND))
				.isInstanceOf(ArithmeticException.class);
		assertThatThrownBy(() -> Money.ofMajor(new BigDecimal("1.2345"), Currency.KWD))
				.isInstanceOf(ArithmeticException.class);
	}

	@Test
	void accountTypesAndCurrencyNotEnabledAndWalletCreditedCompatibility() {
		assertThat(AccountType.values()).containsExactly(
				AccountType.USER_WALLET,
				AccountType.SETTLEMENT,
				AccountType.CLEARING,
				AccountType.FEE_INCOME,
				AccountType.INTEREST_EXPENSE,
				AccountType.SUSPENSE,
				AccountType.RETAINED_EARNINGS);

		CurrencyNotEnabledException ex = new CurrencyNotEnabledException(Currency.USD);
		assertThat(ex).isInstanceOf(IllegalArgumentException.class);
		assertThat(ex.currency()).isEqualTo(Currency.USD);
		assertThat(ex.getMessage()).contains("USD");

		UUID walletId = UUID.randomUUID();
		UUID txId = UUID.randomUUID();
		WalletCredited legacyCtor = new WalletCredited(walletId, Money.vnd(100L), txId, "BANK_SETTLEMENT",
				AccountType.SETTLEMENT);
		assertThat(legacyCtor.compensation()).isNull();

		WalletCredited compCtor = new WalletCredited(walletId, Money.vnd(100L), txId, "BANK_SETTLEMENT",
				AccountType.SETTLEMENT, Boolean.TRUE);
		assertThat(compCtor.compensation()).isTrue();

		JsonMapper mapper = JsonMapper.builder().build();
		String legacyJson = """
				{"walletId":"%s","amount":{"amount":100,"currency":"VND"},"transactionId":"%s","counterpartAccountId":"BANK_SETTLEMENT","counterpartAccountType":"SETTLEMENT"}
				""".formatted(walletId, txId);
		WalletCredited parsed = mapper.readValue(legacyJson, WalletCredited.class);
		assertThat(parsed.compensation()).isNull();
		assertThat(parsed.walletId()).isEqualTo(walletId);
	}
}
