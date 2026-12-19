package com.lakeserl.mini_banking.ledger.projection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.DomainEvent;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.wallet.domain.events.WalletCredited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletDebited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletLocked;
import com.lakeserl.mini_banking.wallet.domain.events.WalletOpened;

@PostgresDataTest
class LedgerProjectorTest {

	private static final Instant OCCURRED_AT = Instant.parse("2026-11-19T05:00:00Z");

	@Autowired
	LedgerProjector projector;

	@Autowired
	LedgerQueryRepository query;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void unknownWalletAccountQueryReturnsZero() {
		assertThat(query.accountNetCreditMinusDebit(UUID.randomUUID().toString())).isZero();
		assertThat(query.totalDebitMinusCredit()).isZero();
		assertThat(query.unbalancedJournals()).isEmpty();
	}

	@Test
	void depositProjectsDebit1010AndCredit2010BalancedInVndAndMultiCurrencyKwd() {
		UUID walletVnd = UUID.randomUUID();
		UUID eventVnd = UUID.randomUUID();
		long settlementBefore = query.accountNetDebitMinusCredit("1010");

		assertThat(projector.project(
				eventVnd,
				new WalletCredited(walletVnd, Money.vnd(500_000L), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT)).isTrue();

		assertThat(query.totalDebitMinusCredit()).isZero();
		assertThat(query.accountNetCreditMinusDebit(walletVnd.toString())).isEqualTo(500_000L);
		assertThat(query.accountNetDebitMinusCredit("1010") - settlementBefore).isEqualTo(500_000L);
		assertThat(query.unbalancedJournals()).isEmpty();

		List<String> legs = jdbc.query(
				"SELECT gl_account_code || ':' || subledger_account_id || ':' || entry_type || ':' || amount || ':' || currency "
						+ "FROM journal_lines WHERE journal_id = ? ORDER BY line_number",
				(rs, rowNum) -> rs.getString(1),
				eventVnd);
		assertThat(legs).containsExactly(
				"1010:BANK_SETTLEMENT:DEBIT:500000:VND",
				"2010:" + walletVnd + ":CREDIT:500000:VND");

		// Multi-currency KWD (exponent 3 -> 12.345 KWD = 12345 fils)
		UUID walletKwd = UUID.randomUUID();
		UUID eventKwd = UUID.randomUUID();
		assertThat(projector.project(
				eventKwd,
				new WalletCredited(walletKwd, Money.ofMinor(12_345L, Currency.KWD), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT)).isTrue();

		assertThat(query.totalDebitMinusCreditByCurrency().get("KWD")).isEqualTo(BigInteger.ZERO);
		assertThat(query.accountNetCreditMinusDebit(walletKwd.toString())).isEqualTo(12_345L);

		// Balance synthetic 2010 credits via matching withdrawal events so shared-container Control 2010 stays aligned
		projector.project(UUID.randomUUID(),
				new WalletDebited(walletVnd, Money.vnd(500_000L), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT.plusSeconds(1));
		projector.project(UUID.randomUUID(),
				new WalletDebited(walletKwd, Money.ofMinor(12_345L, Currency.KWD), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT.plusSeconds(1));
	}

	@Test
	void withdrawalAndCompensationYieldZeroNetAndCompensationCategory() {
		UUID walletId = UUID.randomUUID();
		UUID withdrawalTxId = UUID.randomUUID();
		UUID compEventId = UUID.randomUUID();

		assertThat(projector.project(
				UUID.randomUUID(),
				new WalletDebited(walletId, Money.vnd(250_000L), withdrawalTxId, "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT)).isTrue();
		assertThat(projector.project(
				compEventId,
				new WalletCredited(walletId, Money.vnd(250_000L), withdrawalTxId, "BANK_SETTLEMENT", AccountType.SETTLEMENT, Boolean.TRUE),
				OCCURRED_AT.plusSeconds(5))).isTrue();

		assertThat(query.accountNetCreditMinusDebit(walletId.toString())).isZero();
		String category = jdbc.queryForObject(
				"SELECT entry_category FROM journal_entries WHERE journal_id = ?", String.class, compEventId);
		assertThat(category).isEqualTo("COMPENSATION");
	}

	@Test
	void transferShowsClearingBalanceMidSagaAndZeroAfterCreditLeg() {
		UUID sourceWalletId = UUID.randomUUID();
		UUID destWalletId = UUID.randomUUID();
		UUID transferId = UUID.randomUUID();
		long amount = 1_000_000L;
		long clearingBefore = query.accountNetCreditMinusDebit("2020");

		assertThat(projector.project(
				UUID.randomUUID(),
				new WalletDebited(sourceWalletId, Money.vnd(amount), transferId, "TRANSFER_CLEARING", AccountType.CLEARING),
				OCCURRED_AT)).isTrue();

		assertThat(query.accountNetCreditMinusDebit("2020") - clearingBefore).isEqualTo(amount);
		assertThat(query.accountNetCreditMinusDebit(sourceWalletId.toString())).isEqualTo(-amount);

		assertThat(projector.project(
				UUID.randomUUID(),
				new WalletCredited(destWalletId, Money.vnd(amount), transferId, "TRANSFER_CLEARING", AccountType.CLEARING),
				OCCURRED_AT.plusSeconds(1))).isTrue();

		assertThat(query.accountNetCreditMinusDebit("2020") - clearingBefore).isZero();
		assertThat(query.accountNetCreditMinusDebit(sourceWalletId.toString())).isEqualTo(-amount);
		assertThat(query.accountNetCreditMinusDebit(destWalletId.toString())).isEqualTo(amount);
	}

	@Test
	void duplicateEventIdReturnsFalseAndNonMonetaryEventsInsertZeroJournals() {
		UUID walletId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		WalletCredited event = new WalletCredited(
				walletId, Money.vnd(100_000L), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT);

		assertThat(projector.project(eventId, event, OCCURRED_AT)).isTrue();
		assertThat(projector.project(eventId, event, OCCURRED_AT)).isFalse();
		assertThat(query.accountNetCreditMinusDebit(walletId.toString())).isEqualTo(100_000L);
		projector.project(UUID.randomUUID(),
				new WalletDebited(walletId, Money.vnd(100_000L), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT.plusSeconds(1));

		UUID openedId = UUID.randomUUID();
		UUID lockedId = UUID.randomUUID();
		assertThat(projector.project(openedId, new WalletOpened(walletId, UUID.randomUUID(), Currency.VND), OCCURRED_AT)).isTrue();
		assertThat(projector.project(lockedId, new WalletLocked(walletId, "compliance hold"), OCCURRED_AT)).isTrue();
		assertThat(projector.project(openedId, new WalletOpened(walletId, UUID.randomUUID(), Currency.VND), OCCURRED_AT)).isFalse();

		Integer openedJournalCount = jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entries WHERE journal_id IN (?, ?)", Integer.class, openedId, lockedId);
		assertThat(openedJournalCount).isZero();

		UUID unknownId = UUID.randomUUID();
		record UnknownTestEvent(UUID id) implements DomainEvent {
		}
		assertThatThrownBy(() -> projector.project(unknownId, new UnknownTestEvent(UUID.randomUUID()), OCCURRED_AT))
				.isInstanceOf(IllegalArgumentException.class);
		Integer unknownProcessed = jdbc.queryForObject(
				"SELECT COUNT(*) FROM processed_events WHERE event_id = ?", Integer.class, unknownId);
		assertThat(unknownProcessed).isZero();
	}
}
