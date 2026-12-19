package com.lakeserl.mini_banking.ledger.projection;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;

@PostgresDataTest
class LedgerQueryRepositoryPostgresTest {

	@Autowired
	JournalPostingService postingService;

	@Autowired
	LedgerQueryRepository query;

	@Test
	void trialBalanceAndCurrencyScopedQueriesReturnExactBigIntegerTotals() {
		Instant occurredAt = Instant.parse("2026-09-15T04:00:00Z");
		UUID txId = UUID.randomUUID();
		String walletId = UUID.randomUUID().toString();

		postingService.postEventJournal(new JournalEntryRequest(
				UUID.randomUUID(), txId, UUID.randomUUID(), "WalletCredited",
				EntryCategory.DEPOSIT, Currency.SGD, occurredAt, null,
				"SGD deposit", "SYSTEM", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.DEBIT, 88_00L),
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId, EntryType.CREDIT, 88_00L))));

		Map<String, BigInteger> diffByCurrency = query.totalDebitMinusCreditByCurrency();
		assertThat(diffByCurrency.get("SGD")).isEqualTo(BigInteger.ZERO);

		Map<String, BigInteger> control2010 = query.netCreditMinusDebitByGlAccountAndCurrency("2010");
		assertThat(control2010.get("SGD")).isGreaterThanOrEqualTo(BigInteger.valueOf(88_00L));

		List<LedgerQueryRepository.TrialBalanceRow> tb = query.getTrialBalance(LocalDate.of(2026, 12, 31));
		BigInteger sgdDebits = tb.stream()
				.filter(r -> "SGD".equals(r.currency()))
				.map(LedgerQueryRepository.TrialBalanceRow::debitTurnover)
				.reduce(BigInteger.ZERO, BigInteger::add);
		BigInteger sgdCredits = tb.stream()
				.filter(r -> "SGD".equals(r.currency()))
				.map(LedgerQueryRepository.TrialBalanceRow::creditTurnover)
				.reduce(BigInteger.ZERO, BigInteger::add);
		assertThat(sgdDebits).isEqualTo(sgdCredits).isGreaterThanOrEqualTo(BigInteger.valueOf(88_00L));

		assertThat(query.findGlDailyBalanceMismatches()).isEmpty();

		// Offset synthetic 2010 credit so shared-container Control 2010 remains aligned
		UUID offsetId = UUID.randomUUID();
		postingService.postEventJournal(new JournalEntryRequest(
				offsetId, UUID.randomUUID(), offsetId, "WalletDebited",
				EntryCategory.WITHDRAWAL, Currency.SGD, occurredAt.plusSeconds(1), null,
				"SGD offset", "SYSTEM", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId, EntryType.DEBIT, 88_00L),
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.CREDIT, 88_00L))));
	}
}
