package com.lakeserl.mini_banking.ledger.projection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;

@PostgresDataTest
class LedgerSchemaTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate txTemplate;

	private List<String> columns(String table) {
		return jdbc.queryForList(
				"SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ? ORDER BY column_name",
				String.class, table);
	}

	@Test
	void processedEventsHasExpectedColumns() {
		assertThat(columns("processed_events")).containsExactlyInAnyOrder(
				"consumer_group", "event_id", "processed_at");
	}

	@Test
	void coreBankingGlTablesAndLegacyTableHaveExpectedColumns() {
		assertThat(columns("currencies")).containsExactlyInAnyOrder(
				"code", "iso_numeric_code", "name", "minor_unit_exponent", "is_enabled", "created_at");
		assertThat(columns("gl_accounts")).containsExactlyInAnyOrder(
				"account_code", "name", "account_class", "normal_balance", "parent_code",
				"is_control_account", "allow_direct_posting", "currency", "status", "description", "created_at");
		assertThat(columns("journal_entries")).containsExactlyInAnyOrder(
				"journal_id", "journal_number", "transaction_id", "source_event_id", "source_event_type",
				"entry_category", "currency", "booking_date", "value_date", "period_code",
				"occurred_at", "posted_at", "reverses_journal_id", "description",
				"created_by", "approved_by", "approved_at", "correlation_id");
		assertThat(columns("journal_lines")).containsExactlyInAnyOrder(
				"line_id", "journal_id", "line_number", "gl_account_code",
				"subledger_account_type", "subledger_account_id", "entry_type", "amount",
				"currency", "booking_date", "value_date", "occurred_at");
		assertThat(columns("gl_daily_balances")).containsExactlyInAnyOrder(
				"gl_account_code", "currency", "booking_date",
				"debit_turnover", "credit_turnover", "line_count", "updated_at");
		assertThat(columns("ledger_entries_legacy")).containsExactlyInAnyOrder(
				"id", "transaction_id", "account_id", "account_type", "entry_type",
				"amount", "currency", "occurred_at", "event_id");
		assertThat(columns("wallet_balances")).contains(
				"balance", "ledger_balance", "hold_amount", "available_balance");
	}

	@Test
	void balancedJournalWithTwoLinesSucceedsAndIsImmutable() {
		UUID journalId = UUID.randomUUID();
		UUID txId = UUID.randomUUID();
		LocalDate bookingDate = LocalDate.of(2026, 12, 15);
		String periodCode = "2026-12";
		String walletId = UUID.randomUUID().toString();

		txTemplate.executeWithoutResult(status -> {
			jdbc.update("""
					INSERT INTO journal_entries
					    (journal_id, transaction_id, entry_category, currency, booking_date, value_date,
					     period_code, occurred_at, description, created_by)
					VALUES (?, ?, 'ADJUSTMENT', 'VND', ?, ?, ?, now(), 'schema test', 'TEST')
					""", journalId, txId, bookingDate, bookingDate, periodCode);
			jdbc.update("""
					INSERT INTO journal_lines
					    (journal_id, line_number, gl_account_code, subledger_account_type, subledger_account_id,
					     entry_type, amount, currency, booking_date, value_date, occurred_at)
					VALUES (?, 1, '1010', 'SETTLEMENT', 'BANK_SETTLEMENT', 'DEBIT', 50000, 'VND', ?, ?, now())
					""", journalId, bookingDate, bookingDate);
			jdbc.update("""
					INSERT INTO journal_lines
					    (journal_id, line_number, gl_account_code, subledger_account_type, subledger_account_id,
					     entry_type, amount, currency, booking_date, value_date, occurred_at)
					VALUES (?, 2, '2090', 'SUSPENSE', ?, 'CREDIT', 50000, 'VND', ?, ?, now())
					""", journalId, walletId, bookingDate, bookingDate);
		});

		Integer count = jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_lines WHERE journal_id = ?", Integer.class, journalId);
		assertThat(count).isEqualTo(2);

		assertThatThrownBy(() -> jdbc.update(
				"UPDATE journal_entries SET description = 'tampered' WHERE journal_id = ?", journalId))
				.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> jdbc.update(
				"DELETE FROM journal_lines WHERE journal_id = ?", journalId))
				.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void legacyLedgerTableRejectsInserts() {
		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO ledger_entries_legacy
				    (transaction_id, account_id, account_type, entry_type, amount, currency, occurred_at, event_id)
				VALUES (?, 'BANK_SETTLEMENT', 'SETTLEMENT', 'DEBIT', 10000, 'VND', now(), ?)
				""", UUID.randomUUID(), UUID.randomUUID()))
				.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void processedEventsRejectsDuplicateConsumerGroupAndEventId() {
		UUID eventId = UUID.randomUUID();
		String insert = """
				INSERT INTO processed_events (consumer_group, event_id, processed_at)
				VALUES (?, ?, now())
				""";

		jdbc.update(insert, "ledger-projection", eventId);
		assertThatThrownBy(() -> jdbc.update(insert, "ledger-projection", eventId))
				.isInstanceOf(DuplicateKeyException.class);
	}

	@Test
	void processedEventsAllowsSameEventIdForDifferentConsumerGroups() {
		UUID eventId = UUID.randomUUID();
		String insert = """
				INSERT INTO processed_events (consumer_group, event_id, processed_at)
				VALUES (?, ?, now())
				""";

		jdbc.update(insert, "ledger-projection", eventId);
		jdbc.update(insert, "balance-projection", eventId);

		Integer count = jdbc.queryForObject(
				"SELECT COUNT(*) FROM processed_events WHERE event_id = ?", Integer.class, eventId);
		assertThat(count).isEqualTo(2);
	}
}
