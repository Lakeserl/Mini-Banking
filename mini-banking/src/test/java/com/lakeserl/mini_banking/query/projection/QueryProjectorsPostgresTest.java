package com.lakeserl.mini_banking.query.projection;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.deposit.domain.events.DepositConfirmed;
import com.lakeserl.mini_banking.deposit.domain.events.DepositRequested;
import com.lakeserl.mini_banking.query.api.QueryRepository;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.wallet.domain.events.WalletCredited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletOpened;

@PostgresDataTest
class QueryProjectorsPostgresTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	BalanceProjector balanceProjector;

	@Autowired
	TransactionHistoryProjector txHistoryProjector;

	@Autowired
	QueryRepository queryRepository;

	@BeforeEach
	void clean() {
		jdbc.update("TRUNCATE TABLE wallet_balances, transaction_history, daily_reports, processed_events RESTART IDENTITY");
	}

	@Test
	void projectsBalanceTransactionHistoryAndAsiaHoChiMinhDailyReportIdempotently() {
		UUID walletId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		UUID depositId = UUID.randomUUID();
		Instant t1 = Instant.parse("2026-11-21T17:30:00Z");

		balanceProjector.project(UUID.randomUUID(), new WalletOpened(walletId, ownerId, Currency.VND), 1L, t1);
		UUID creditEventId = UUID.randomUUID();
		WalletCredited credited = new WalletCredited(walletId, Money.vnd(750_000), depositId, "BANK_SETTLEMENT",
				AccountType.SETTLEMENT);
		assertThat(balanceProjector.project(creditEventId, credited, 2L, t1)).isTrue();
		assertThat(balanceProjector.project(creditEventId, credited, 2L, t1)).isFalse();

		Long balance = jdbc.queryForObject("SELECT balance FROM wallet_balances WHERE wallet_id = ?", Long.class,
				walletId);
		Long version = jdbc.queryForObject("SELECT aggregate_version FROM wallet_balances WHERE wallet_id = ?",
				Long.class, walletId);
		assertThat(balance).isEqualTo(750_000L);
		assertThat(version).isEqualTo(2L);

		txHistoryProjector.project(UUID.randomUUID(),
				new DepositRequested(depositId, walletId, Money.vnd(750_000), "REF-PG-1"), t1);
		txHistoryProjector.project(UUID.randomUUID(), new DepositConfirmed(depositId), t1.plusSeconds(5));

		String status = jdbc.queryForObject("SELECT status FROM transaction_history WHERE transaction_id = ?",
				String.class, depositId);
		Long dailyDeposit = jdbc.queryForObject(
				"SELECT total_deposit FROM daily_reports WHERE report_date = DATE '2026-11-22' AND currency = 'VND'",
				Long.class);
		assertThat(status).isEqualTo("CONFIRMED");
		assertThat(dailyDeposit).isEqualTo(750_000L);
	}

	@Test
	void findBalancesByOwnerIsolatesOwnerAndOrdersByCurrencyThenWalletId() {
		UUID ownerA = UUID.randomUUID();
		UUID ownerB = UUID.randomUUID();
		UUID emptyOwner = UUID.randomUUID();
		UUID walletUsd = UUID.fromString("00000000-0000-0000-0000-000000000099");
		UUID walletVnd1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
		UUID walletVnd2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
		UUID walletB1 = UUID.randomUUID();
		Instant t1 = Instant.parse("2026-11-22T08:00:00Z");

		balanceProjector.project(UUID.randomUUID(), new WalletOpened(walletVnd2, ownerA, Currency.VND), 1L, t1);
		balanceProjector.project(UUID.randomUUID(), new WalletOpened(walletVnd1, ownerA, Currency.VND), 1L, t1);
		balanceProjector.project(UUID.randomUUID(), new WalletOpened(walletUsd, ownerA, Currency.USD), 1L, t1);
		balanceProjector.project(UUID.randomUUID(),
				new WalletCredited(walletUsd, Money.ofMinor(2500L, Currency.USD), UUID.randomUUID(),
						"BANK_SETTLEMENT", AccountType.SETTLEMENT),
				2L, t1);
		balanceProjector.project(UUID.randomUUID(), new WalletOpened(walletB1, ownerB, Currency.VND), 1L, t1);

		var ownerAWallets = queryRepository.findBalancesByOwner(ownerA);
		assertThat(ownerAWallets).hasSize(3);
		assertThat(ownerAWallets.get(0).walletId()).isEqualTo(walletUsd);
		assertThat(ownerAWallets.get(0).currency()).isEqualTo("USD");
		assertThat(ownerAWallets.get(0).balance()).isEqualTo(2500L);
		assertThat(ownerAWallets.get(0).ledgerBalance()).isEqualTo(2500L);
		assertThat(ownerAWallets.get(0).availableBalance()).isEqualTo(2500L);
		assertThat(ownerAWallets.get(0).holdAmount()).isZero();
		assertThat(ownerAWallets.get(0).status()).isEqualTo("ACTIVE");
		assertThat(ownerAWallets.get(0).version()).isEqualTo(2L);
		assertThat(ownerAWallets.get(0).updatedAt()).isEqualTo(t1);
		assertThat(ownerAWallets.get(1).walletId()).isEqualTo(walletVnd1);
		assertThat(ownerAWallets.get(2).walletId()).isEqualTo(walletVnd2);
		assertThat(ownerAWallets).allMatch(w -> w.ownerId().equals(ownerA));

		assertThat(queryRepository.findBalancesByOwner(emptyOwner)).isEmpty();
	}

	@Test
	void dailyReportsAccumulateBeyondLongMaxValueWithoutOverflow() {
		UUID walletA = UUID.randomUUID();
		UUID walletB = UUID.randomUUID();
		UUID depositA = UUID.randomUUID();
		UUID depositB = UUID.randomUUID();
		long fiveQuintillion = 5_000_000_000_000_000_000L;
		Instant ts = Instant.parse("2026-11-22T02:00:00Z");

		txHistoryProjector.project(UUID.randomUUID(),
				new DepositRequested(depositA, walletA, Money.vnd(fiveQuintillion), "REF-BIG-1"), ts);
		txHistoryProjector.project(UUID.randomUUID(), new DepositConfirmed(depositA), ts.plusSeconds(1));
		txHistoryProjector.project(UUID.randomUUID(),
				new DepositRequested(depositB, walletB, Money.vnd(fiveQuintillion), "REF-BIG-2"), ts.plusSeconds(2));
		txHistoryProjector.project(UUID.randomUUID(), new DepositConfirmed(depositB), ts.plusSeconds(3));

		LocalDate reportDate = LocalDate.of(2026, 11, 22);
		var reports = queryRepository.findDailyReports(reportDate, reportDate);
		assertThat(reports).hasSize(1);
		assertThat(reports.getFirst().totalDeposit()).isEqualTo(new BigInteger("10000000000000000000"));
		assertThat(reports.getFirst().transactionCount()).isEqualTo(2L);
	}

	@Test
	void outOfOrderTransferEventsNeverRegressTerminalStatusAndMissingRowFailsFast() {
		UUID transferId = UUID.randomUUID();
		UUID sourceId = UUID.randomUUID();
		UUID destId = UUID.randomUUID();
		Instant ts = Instant.parse("2026-11-23T02:00:00Z");

		txHistoryProjector.project(UUID.randomUUID(),
				new com.lakeserl.mini_banking.transfer.domain.events.TransferInitiated(
						transferId, sourceId, destId, Money.vnd(50_000L),
						com.lakeserl.mini_banking.transfer.domain.TransferType.STANDARD, null),
				ts);
		txHistoryProjector.project(UUID.randomUUID(),
				new com.lakeserl.mini_banking.transfer.domain.events.TransferCompleted(transferId),
				ts.plusSeconds(2));
		txHistoryProjector.project(UUID.randomUUID(),
				new com.lakeserl.mini_banking.transfer.domain.events.TransferDebitCompleted(transferId),
				ts.plusSeconds(1));

		var statuses = jdbc.queryForList(
				"SELECT status FROM transaction_history WHERE transaction_id = ?",
				String.class, transferId);
		assertThat(statuses).containsExactly("COMPLETED", "COMPLETED");

		UUID missingId = UUID.randomUUID();
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> txHistoryProjector.project(UUID.randomUUID(),
				new com.lakeserl.mini_banking.transfer.domain.events.TransferCompleted(missingId), ts))
				.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void withdrawalDebitedBarrierEventIsProjectedAsNoOpKeepingPendingStatus() {
		UUID withdrawalId = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		Instant ts = Instant.parse("2026-11-23T03:00:00Z");

		txHistoryProjector.project(UUID.randomUUID(),
				new com.lakeserl.mini_banking.withdrawal.domain.events.WithdrawalRequested(
						withdrawalId, walletId, Money.vnd(200_000L), "****5678", null),
				ts);
		boolean applied = txHistoryProjector.project(UUID.randomUUID(),
				new com.lakeserl.mini_banking.withdrawal.domain.events.WithdrawalDebited(withdrawalId),
				ts.plusSeconds(1));

		assertThat(applied).isTrue();
		String status = jdbc.queryForObject(
				"SELECT status FROM transaction_history WHERE transaction_id = ?",
				String.class, withdrawalId);
		assertThat(status).isEqualTo("PENDING");
	}
}
