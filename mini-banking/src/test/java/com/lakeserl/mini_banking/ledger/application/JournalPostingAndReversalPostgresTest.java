package com.lakeserl.mini_banking.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.ledger.domain.DuplicateReversalException;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.GlAccountNotFoundException;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.ledger.domain.JournalNotFoundException;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;

@PostgresDataTest
class JournalPostingAndReversalPostgresTest {

	@Autowired
	JournalPostingService postingService;

	@Autowired
	ReversalService reversalService;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PlatformTransactionManager txManager;

	@Test
	void postEventJournalIsIdempotentAndDoesNotDoubleCountDailyBalances() {
		UUID eventId = UUID.randomUUID();
		UUID txId = UUID.randomUUID();
		String walletId = UUID.randomUUID().toString();
		Instant occurredAt = Instant.parse("2026-06-15T03:00:00Z");

		JournalEntryRequest req = new JournalEntryRequest(
				eventId, txId, eventId, "WalletCredited",
				EntryCategory.DEPOSIT, Currency.KWD, occurredAt, null,
				"KWD deposit", "SYSTEM", UUID.randomUUID(), null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.DEBIT, 12_345L),
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId, EntryType.CREDIT, 12_345L)));

		BigInteger beforeDebit = dailyDebit("1010", "KWD", "2026-06-15");

		Optional<JournalPostingService.PostedJournal> first = postingService.postEventJournal(req);
		Optional<JournalPostingService.PostedJournal> duplicate = postingService.postEventJournal(req);

		assertThat(first).isPresent();
		assertThat(duplicate).isEmpty();
		assertThat(dailyDebit("1010", "KWD", "2026-06-15")).isEqualTo(beforeDebit.add(BigInteger.valueOf(12_345L)));

		Integer lineCount = jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_lines WHERE journal_id = ?", Integer.class, eventId);
		assertThat(lineCount).isEqualTo(2);

		// Offset synthetic 2010 credit so shared-container Control 2010 remains aligned with event-sourced wallets
		UUID offsetId = UUID.randomUUID();
		postingService.postEventJournal(new JournalEntryRequest(
				offsetId, UUID.randomUUID(), offsetId, "WalletDebited",
				EntryCategory.WITHDRAWAL, Currency.KWD, occurredAt.plusSeconds(1), null,
				"KWD offset", "SYSTEM", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId, EntryType.DEBIT, 12_345L),
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.CREDIT, 12_345L))));
	}

	@Test
	void concurrentMultiLegPostingsDoNotDeadlockOnGlDailyBalances() throws Exception {
		Instant occurredAt = Instant.parse("2026-07-10T04:00:00Z");
		int threads = 8;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Callable<JournalPostingService.PostedJournal>> tasks = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				boolean reverseOrder = (i % 2 == 0);
				tasks.add(() -> {
					List<JournalLineSpec> lines = reverseOrder
							? List.of(
									new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.DEBIT, 1000L),
									new JournalLineSpec(ChartOfAccounts.FEE_INCOME, AccountType.FEE_INCOME, "FEE", EntryType.CREDIT, 600L),
									new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK", EntryType.CREDIT, 400L))
							: List.of(
									new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, 400L),
									new JournalLineSpec(ChartOfAccounts.FEE_INCOME, AccountType.FEE_INCOME, "FEE", EntryType.DEBIT, 600L),
									new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.CREDIT, 1000L));
					JournalEntryRequest req = new JournalEntryRequest(
							UUID.randomUUID(), UUID.randomUUID(), null, null,
							EntryCategory.ADJUSTMENT, Currency.JPY, occurredAt, null,
							"concurrent stress", "ADMIN", null, null, lines);
					return postingService.postDirectJournal(req);
				});
			}
			List<Future<JournalPostingService.PostedJournal>> futures = pool.invokeAll(tasks);
			for (Future<JournalPostingService.PostedJournal> f : futures) {
				assertThat(f.get().journalNumber()).isPositive();
			}
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void reversalFlipsNonControlDirectJournalAndRejectsControlEventAndDoubleReversals() {
		Instant occurredAt = Instant.parse("2026-08-12T04:00:00Z");

		// 1. Non-control direct adjustment journal -> reversible once
		UUID origId = UUID.randomUUID();
		postingService.postDirectJournal(new JournalEntryRequest(
				origId, UUID.randomUUID(), null, null,
				EntryCategory.ADJUSTMENT, Currency.VND, occurredAt, null,
				"Manual fee adjustment", "ADMIN_A", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.DEBIT, 25_000L),
						new JournalLineSpec(ChartOfAccounts.FEE_INCOME, AccountType.FEE_INCOME, "FEE", EntryType.CREDIT, 25_000L))));

		JournalPostingService.PostedJournal rev = reversalService.reverseJournal(
				origId, UUID.randomUUID(), "wrong fee code", "ADMIN_B", occurredAt);
		assertThat(rev.journalId()).isNotEqualTo(origId);

		// Verify reversed legs flipped DEBIT <-> CREDIT
		String suspEntryType = jdbc.queryForObject(
				"SELECT entry_type FROM journal_lines WHERE journal_id = ? AND gl_account_code = '2090'",
				String.class, rev.journalId());
		String feeEntryType = jdbc.queryForObject(
				"SELECT entry_type FROM journal_lines WHERE journal_id = ? AND gl_account_code = '4010'",
				String.class, rev.journalId());
		assertThat(suspEntryType).isEqualTo("CREDIT");
		assertThat(feeEntryType).isEqualTo("DEBIT");

		// 2. Double reversal rejected with DuplicateReversalException
		assertThatThrownBy(() -> reversalService.reverseJournal(
				origId, UUID.randomUUID(), "second attempt", "ADMIN_B", occurredAt))
				.isInstanceOf(DuplicateReversalException.class);

		// 3. Reversing a REVERSAL journal rejected with InvalidJournalReversalException
		assertThatThrownBy(() -> reversalService.reverseJournal(
				rev.journalId(), UUID.randomUUID(), "reverse reversal", "ADMIN_B", occurredAt))
				.isInstanceOf(ReversalService.InvalidJournalReversalException.class);

		// 4. Reversing a Control 2010 or event-sourced journal rejected with InvalidJournalReversalException
		UUID eventJournalId = UUID.randomUUID();
		String controlWalletId = UUID.randomUUID().toString();
		postingService.postEventJournal(new JournalEntryRequest(
				eventJournalId, UUID.randomUUID(), eventJournalId, "WalletCredited",
				EntryCategory.DEPOSIT, Currency.VND, occurredAt, null,
				"Customer deposit", "SYSTEM", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK", EntryType.DEBIT, 10_000L),
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, controlWalletId, EntryType.CREDIT, 10_000L))));
		assertThatThrownBy(() -> reversalService.reverseJournal(
				eventJournalId, UUID.randomUUID(), "try reverse wallet", "ADMIN_B", occurredAt))
				.isInstanceOf(ReversalService.InvalidJournalReversalException.class);
		UUID offsetVndId = UUID.randomUUID();
		postingService.postEventJournal(new JournalEntryRequest(
				offsetVndId, UUID.randomUUID(), offsetVndId, "WalletDebited",
				EntryCategory.WITHDRAWAL, Currency.VND, occurredAt.plusSeconds(1), null,
				"Customer deposit offset", "SYSTEM", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, controlWalletId, EntryType.DEBIT, 10_000L),
						new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK", EntryType.CREDIT, 10_000L))));

		// 5. Unknown journal -> JournalNotFoundException
		assertThatThrownBy(() -> reversalService.reverseJournal(
				UUID.randomUUID(), UUID.randomUUID(), "missing", "ADMIN_B", occurredAt))
				.isInstanceOf(JournalNotFoundException.class);

		// 6. Unknown GL account -> GlAccountNotFoundException
		assertThatThrownBy(() -> postingService.postDirectJournal(new JournalEntryRequest(
				UUID.randomUUID(), UUID.randomUUID(), null, null,
				EntryCategory.ADJUSTMENT, Currency.VND, occurredAt, null,
				"bad account", "ADMIN_A", null, null,
				List.of(
						new JournalLineSpec("9999", AccountType.SUSPENSE, "X", EntryType.DEBIT, 100L),
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "Y", EntryType.CREDIT, 100L)))))
				.isInstanceOf(GlAccountNotFoundException.class);
	}

	@Test
	void recomputeDailyBalancesRebuildsExactRollupsUsingDeleteAndSupportsReentrantRebuildLock() {
		postingService.recomputeDailyBalances();

		// Must also succeed when invoked inside an outer transaction already holding the exclusive rebuild advisory lock.
		new TransactionTemplate(txManager).executeWithoutResult(status -> {
			Boolean acquired = jdbc.queryForObject(
					"SELECT pg_try_advisory_xact_lock(?)",
					Boolean.class,
					JournalPostingService.GL_REBUILD_ADVISORY_LOCK_KEY);
			assertThat(acquired).isTrue();
			postingService.recomputeDailyBalances();
		});

		Long mismatched = jdbc.queryForObject("""
				WITH line_agg AS (
				    SELECT gl_account_code, currency, booking_date,
				           COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0) AS dr,
				           COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0) AS cr,
				           COUNT(*) AS cnt
				    FROM journal_lines
				    GROUP BY 1, 2, 3
				)
				SELECT COUNT(*)
				FROM line_agg l
				FULL OUTER JOIN gl_daily_balances d
				  ON l.gl_account_code = d.gl_account_code
				 AND l.currency = d.currency
				 AND l.booking_date = d.booking_date
				WHERE COALESCE(l.dr, -1) <> COALESCE(d.debit_turnover, -1)
				   OR COALESCE(l.cr, -1) <> COALESCE(d.credit_turnover, -1)
				   OR COALESCE(l.cnt, -1) <> COALESCE(d.line_count, -1)
				""", Long.class);
		assertThat(mismatched).isZero();
	}

	private BigInteger dailyDebit(String glCode, String currency, String date) {
		List<BigInteger> rows = jdbc.query(
				"SELECT debit_turnover FROM gl_daily_balances WHERE gl_account_code = ? AND currency = ? AND booking_date = ?::date",
				(rs, rowNum) -> rs.getBigDecimal("debit_turnover").toBigIntegerExact(),
				glCode, currency, date);
		return rows.isEmpty() ? BigInteger.ZERO : rows.getFirst();
	}
}
