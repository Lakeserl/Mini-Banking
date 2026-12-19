package com.lakeserl.mini_banking.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;

class JournalEntryRequestAndChartUnitTest {

	private static final Instant NOW = Instant.parse("2026-05-11T02:00:00Z");

	@Test
	void acceptsBalancedTwoLegAndThreeLegSplitFeeJournals() {
		UUID txId = UUID.randomUUID();
		String walletId = UUID.randomUUID().toString();

		JournalEntryRequest splitFee = new JournalEntryRequest(
				UUID.randomUUID(), txId, UUID.randomUUID(), "WalletDebited",
				EntryCategory.WITHDRAWAL, Currency.VND, NOW, null,
				"Withdrawal with fee", "SYSTEM", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId, EntryType.DEBIT, 105_000L),
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.CREDIT, 100_000L),
						new JournalLineSpec(ChartOfAccounts.FEE_INCOME, AccountType.FEE_INCOME, "FEE_INCOME", EntryType.CREDIT, 5_000L)));

		assertThat(splitFee.totalDebit()).isEqualTo(105_000L);
		assertThat(splitFee.totalCredit()).isEqualTo(105_000L);
		assertThat(splitFee.lines()).hasSize(3);
	}

	@Test
	void rejectsSingleLineUnbalancedOverflowNonPositiveAndMissingControlSubledger() {
		UUID txId = UUID.randomUUID();
		String walletId = UUID.randomUUID().toString();

		// < 2 lines
		assertThatThrownBy(() -> new JournalEntryRequest(
				UUID.randomUUID(), txId, null, null, EntryCategory.ADJUSTMENT, Currency.VND, NOW, null,
				"single", "ADMIN", null, null,
				List.of(new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, 100L))))
				.isInstanceOf(JournalEntryRequest.UnbalancedJournalException.class);

		// unbalanced
		assertThatThrownBy(() -> new JournalEntryRequest(
				UUID.randomUUID(), txId, null, null, EntryCategory.ADJUSTMENT, Currency.VND, NOW, null,
				"unbalanced", "ADMIN", null, null,
				List.of(
						new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, 100L),
						new JournalLineSpec("2090", AccountType.SUSPENSE, "SUSP", EntryType.CREDIT, 99L))))
				.isInstanceOf(JournalEntryRequest.UnbalancedJournalException.class);

		// overflow
		assertThatThrownBy(() -> new JournalEntryRequest(
				UUID.randomUUID(), txId, null, null, EntryCategory.ADJUSTMENT, Currency.VND, NOW, null,
				"overflow", "ADMIN", null, null,
				List.of(
						new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, Long.MAX_VALUE),
						new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, 1L),
						new JournalLineSpec("2090", AccountType.SUSPENSE, "SUSP", EntryType.CREDIT, Long.MAX_VALUE))))
				.isInstanceOf(ArithmeticException.class);

		// non-positive amount
		assertThatThrownBy(() -> new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, 0L))
				.isInstanceOf(IllegalArgumentException.class);

		// control account 2010 missing subledgerAccountId
		assertThatThrownBy(() -> new JournalEntryRequest(
				UUID.randomUUID(), txId, null, null, EntryCategory.ADJUSTMENT, Currency.VND, NOW, null,
				"no subledger", "ADMIN", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, "  ", EntryType.DEBIT, 100L),
						new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.CREDIT, 100L))))
				.isInstanceOf(IllegalArgumentException.class);

		// valid control account passes
		JournalEntryRequest validControl = new JournalEntryRequest(
				UUID.randomUUID(), txId, null, null, EntryCategory.ADJUSTMENT, Currency.KWD, NOW, null,
				"ok", "ADMIN", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId, EntryType.DEBIT, 1000L),
						new JournalLineSpec("1010", AccountType.SETTLEMENT, "BANK", EntryType.CREDIT, 1000L)));
		assertThat(validControl.currency()).isEqualTo(Currency.KWD);
	}

	@Test
	void chartOfAccountsMapsAllAccountTypesDeterministically() {
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.USER_WALLET, "w-1"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("2010", AccountType.USER_WALLET, "w-1"));
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.SETTLEMENT, "BANK_SETTLEMENT"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("1010", AccountType.SETTLEMENT, "BANK_SETTLEMENT"));
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.CLEARING, "TRANSFER_CLEARING"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("2020", AccountType.CLEARING, "TRANSFER_CLEARING"));
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.FEE_INCOME, "TX_FEE"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("4010", AccountType.FEE_INCOME, "TX_FEE"));
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.INTEREST_EXPENSE, "DEPOSIT_INT"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("5010", AccountType.INTEREST_EXPENSE, "DEPOSIT_INT"));
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.SUSPENSE, "RECON_SUSP"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("2090", AccountType.SUSPENSE, "RECON_SUSP"));
		assertThat(ChartOfAccounts.resolveLineAccount(AccountType.RETAINED_EARNINGS, "EOD_RE"))
				.isEqualTo(new ChartOfAccounts.ResolvedAccount("3010", AccountType.RETAINED_EARNINGS, "EOD_RE"));

		assertThat(ChartOfAccounts.isControlAccount(ChartOfAccounts.CUSTOMER_WALLETS)).isTrue();
		assertThat(ChartOfAccounts.isControlAccount(ChartOfAccounts.CASH_SETTLEMENT)).isFalse();
	}
}
