package com.lakeserl.mini_banking.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.ledger.application.AccountingCalendarService;
import com.lakeserl.mini_banking.ledger.application.AccountingPeriodRepository;
import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.application.ReversalService;
import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.ledger.projection.LedgerProjector;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;

@PostgresDataTest
class AdminGlIntegrationTest {

	@Autowired
	GlAdminQueryRepository glAdminQuery;

	@Autowired
	LedgerQueryRepository ledgerQuery;

	@Autowired
	AccountingPeriodRepository periodRepository;

	@Autowired
	AccountingCalendarService calendarService;

	@Autowired
	JournalPostingService postingService;

	@Autowired
	ReversalService reversalService;

	@Autowired
	LedgerProjector ledgerProjector;

	@Autowired
	JdbcTemplate jdbc;

	private AdminGlController controller(Instant now) {
		return new AdminGlController(
				glAdminQuery, ledgerQuery, periodRepository, calendarService,
				reversalService, ledgerProjector, Clock.fixed(now, ZoneOffset.UTC));
	}

	private static Jwt adminJwt() {
		return Jwt.withTokenValue("tok")
				.header("alg", "none")
				.subject("ops-admin-gl")
				.build();
	}

	private static TestingAuthenticationToken adminAuth() {
		return new TestingAuthenticationToken("ops-admin-gl", null, "ROLE_ADMIN");
	}

	@Test
	void trialBalanceCursorPaginationReversalAndPeriodSafetyGateWorkEndToEndOnPostgres16() {
		Instant now = Instant.parse("2026-10-15T04:00:00Z");
		AdminGlController ctrl = controller(now);

		UUID tx1 = UUID.randomUUID();
		UUID j1 = UUID.randomUUID();
		UUID j2 = UUID.randomUUID();
		postingService.postDirectJournal(new JournalEntryRequest(
				j1, tx1, null, null, EntryCategory.ADJUSTMENT, Currency.VND, now, null,
				"Admin GL test #1", "OPS", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.DEBIT, 11_000L),
						new JournalLineSpec(ChartOfAccounts.FEE_INCOME, AccountType.FEE_INCOME, "FEE", EntryType.CREDIT, 11_000L))));
		postingService.postDirectJournal(new JournalEntryRequest(
				j2, tx1, null, null, EntryCategory.ADJUSTMENT, Currency.VND, now.plusSeconds(10), null,
				"Admin GL test #2", "OPS", null, null,
				List.of(
						new JournalLineSpec(ChartOfAccounts.SUSPENSE, AccountType.SUSPENSE, "SUSP", EntryType.DEBIT, 22_000L),
						new JournalLineSpec(ChartOfAccounts.FEE_INCOME, AccountType.FEE_INCOME, "FEE", EntryType.CREDIT, 22_000L))));

		// 1. Trial Balance balances per currency
		var tb = ctrl.getTrialBalance(LocalDate.of(2026, 12, 31), adminJwt(), adminAuth());
		BigInteger vndDr = tb.stream().filter(r -> "VND".equals(r.currency()))
				.map(LedgerQueryRepository.TrialBalanceRow::debitTurnover).reduce(BigInteger.ZERO, BigInteger::add);
		BigInteger vndCr = tb.stream().filter(r -> "VND".equals(r.currency()))
				.map(LedgerQueryRepository.TrialBalanceRow::creditTurnover).reduce(BigInteger.ZERO, BigInteger::add);
		assertThat(vndDr).isEqualTo(vndCr).isGreaterThanOrEqualTo(BigInteger.valueOf(33_000L));

		// 2. Cursor pagination filtered by transactionId returns j2 then j1
		var page1 = ctrl.listJournals(null, tx1, null, 1, adminJwt(), adminAuth());
		assertThat(page1.items()).hasSize(1);
		assertThat(page1.items().getFirst().journalId()).isEqualTo(j2);
		assertThat(page1.hasMore()).isTrue();
		assertThat(page1.nextCursor()).isNotBlank();

		var page2 = ctrl.listJournals(null, tx1, page1.nextCursor(), 1, adminJwt(), adminAuth());
		assertThat(page2.items()).hasSize(1);
		assertThat(page2.items().getFirst().journalId()).isEqualTo(j1);
		assertThat(page2.hasMore()).isFalse();

		// 3. Journal detail & reversal via controller
		var detail = ctrl.getJournal(j1, adminJwt(), adminAuth());
		assertThat(detail.lines()).hasSize(2);
		var revResp = ctrl.reverseJournal(j1, new AdminGlController.ReverseJournalRequest("audit fix"),
				adminJwt(), adminAuth());
		assertThat(revResp.getStatusCode().value()).isEqualTo(201);
		assertThat(revResp.getBody().journalId()).isNotEqualTo(j1);

		// 4. Open future period 2098-06 and close isolated historical period 2020-04 cleanly
		var opened = ctrl.openPeriod(new AdminGlController.OpenPeriodRequest("2098-06", "future"),
				adminJwt(), adminAuth());
		assertThat(opened.getStatusCode().value()).isEqualTo(201);

		// Insert an unpublished outbox row in 2020-04 -> blocks close unless force=true + notes
		UUID fakeOutboxEvent = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO outbox (event_id, aggregate_id, aggregate_type, event_type, payload, created_at)
				VALUES (?, ?, 'Wallet', 'WalletOpened', '{}'::jsonb, '2020-04-10T02:00:00Z'::timestamptz)
				""", fakeOutboxEvent, UUID.randomUUID());
		try {
			assertThatThrownBy(() -> ctrl.closePeriod("2020-04",
					new AdminGlController.ClosePeriodRequest(AccountingPeriod.Status.CLOSED, false, null),
					adminJwt(), adminAuth()))
					.isInstanceOf(AdminGlController.PeriodCloseBlockedException.class);

			// Forced close with non-blank notes succeeds
			AccountingPeriod closed = ctrl.closePeriod("2020-04",
					new AdminGlController.ClosePeriodRequest(AccountingPeriod.Status.CLOSED, true, "ops override"),
					adminJwt(), adminAuth());
			assertThat(closed.status()).isEqualTo(AccountingPeriod.Status.CLOSED);
		} finally {
			jdbc.update("DELETE FROM outbox WHERE event_id = ?", fakeOutboxEvent);
		}
	}
}
