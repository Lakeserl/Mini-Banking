package com.lakeserl.mini_banking.ledger.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.lakeserl.mini_banking.PostgresDataTest;

@PostgresDataTest
class GlSchemaAndBackfillPostgresTest {

	@Autowired
	DataSource dataSource;

	private String uniqueSchema(String prefix) {
		return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
	}

	private void dropSchemaQuietly(String schema) {
		try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
			st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
		} catch (SQLException ignored) {
		}
	}

	private void runInSchema(String schema, SqlAction action) throws SQLException {
		try (Connection conn = dataSource.getConnection()) {
			boolean prevAutoCommit = conn.getAutoCommit();
			conn.setAutoCommit(false);
			try {
				try (Statement st = conn.createStatement()) {
					st.execute("SET LOCAL search_path TO " + schema);
				}
				action.run(conn);
				conn.commit();
			} catch (SQLException e) {
				conn.rollback();
				throw e;
			} finally {
				conn.setAutoCommit(prevAutoCommit);
			}
		}
	}

	@FunctionalInterface
	private interface SqlAction {
		void run(Connection conn) throws SQLException;
	}

	@Test
	void v14AndV15BackfillLegacyLedgerWithExactParityAndEnforceAllTriggers() throws Exception {
		String schema = uniqueSchema("gl_ok");
		try {
			Flyway.configure()
					.dataSource(dataSource)
					.schemas(schema)
					.createSchemas(true)
					.target("13")
					.load()
					.migrate();

			UUID walletA = UUID.randomUUID();
			UUID walletB = UUID.randomUUID();
			UUID depositTx = UUID.randomUUID();
			UUID depositEvent = UUID.randomUUID();
			UUID withdrawalTx = UUID.randomUUID();
			UUID withdrawalEvent = UUID.randomUUID();
			UUID withdrawalCompTx = UUID.randomUUID();
			UUID withdrawalCompEvent = UUID.randomUUID();
			UUID transferTx = UUID.randomUUID();
			UUID transferDebitEvent = UUID.randomUUID();
			UUID transferCreditEvent = UUID.randomUUID();
			UUID usdDepositTx = UUID.randomUUID();
			UUID usdDepositEvent = UUID.randomUUID();

			// 2026-04-30 is VN public holiday (Reunification Day), 2026-05-01 is Labour Day,
			// 2026-05-02 Sat, 2026-05-03 Sun -> next business day is 2026-05-04!
			Instant holidayInstant = Instant.parse("2026-04-30T03:00:00Z"); // 10:00 ICT on holiday
			Instant postCutoffFri = Instant.parse("2026-05-08T10:00:00Z");  // 17:00 ICT Friday -> Monday 2026-05-11
			Instant preCutoffMon = Instant.parse("2026-05-11T02:00:00Z");   // 09:00 ICT Monday -> 2026-05-11

			runInSchema(schema, conn -> {
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO wallet_balances (wallet_id, owner_id, currency, balance, status, aggregate_version, updated_at)
						VALUES (?, ?, ?, ?, 'ACTIVE', 1, ?)
						""")) {
					ps.setObject(1, walletA);
					ps.setObject(2, UUID.randomUUID());
					ps.setString(3, "VND");
					ps.setLong(4, 700_000L);
					ps.setTimestamp(5, Timestamp.from(preCutoffMon));
					ps.executeUpdate();
				}

				// Deposit bank reference marks depositTx as a real DEPOSIT (not withdrawal compensation)
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO deposit_bank_references (deposit_id, bank_reference, wallet_id, amount, currency, created_at)
						VALUES (?, 'BANK-DEP-1', ?, 1000000, 'VND', ?),
						       (?, 'BANK-DEP-USD', ?, 2500, 'USD', ?)
						""")) {
					ps.setObject(1, depositTx);
					ps.setObject(2, walletA);
					ps.setTimestamp(3, Timestamp.from(holidayInstant));
					ps.setObject(4, usdDepositTx);
					ps.setObject(5, walletB);
					ps.setTimestamp(6, Timestamp.from(preCutoffMon));
					ps.executeUpdate();
				}

				// Seed events so source_event_type is populated during V15
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO events (event_id, aggregate_id, aggregate_type, version, event_type, schema_version, occurred_at, correlation_id, payload)
						VALUES (?, ?, 'Wallet', ?, ?, 1, ?, ?, '{}'::jsonb)
						""")) {
					insertEvent(ps, depositEvent, walletA, 1, "WalletCredited", holidayInstant);
					insertEvent(ps, withdrawalEvent, walletA, 2, "WalletDebited", postCutoffFri);
					insertEvent(ps, withdrawalCompEvent, walletA, 3, "WalletCredited", preCutoffMon);
					insertEvent(ps, transferDebitEvent, walletA, 4, "WalletDebited", postCutoffFri);
					insertEvent(ps, transferCreditEvent, walletB, 1, "WalletCredited", postCutoffFri);
					insertEvent(ps, usdDepositEvent, walletB, 2, "WalletCredited", preCutoffMon);
				}

				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO ledger_entries (transaction_id, account_id, account_type, entry_type, amount, currency, occurred_at, event_id)
						VALUES (?, ?, ?, ?, ?, ?, ?, ?)
						""")) {
					// 1. Deposit on holiday (2026-04-30) -> value_date must shift to 2026-05-04
					insertLegacy(ps, depositTx, "BANK_SETTLEMENT", "SETTLEMENT", "DEBIT", 1_000_000L, "VND", holidayInstant, depositEvent);
					insertLegacy(ps, depositTx, walletA.toString(), "USER_WALLET", "CREDIT", 1_000_000L, "VND", holidayInstant, depositEvent);
					// 2. Withdrawal post-cutoff Friday (2026-05-08 17:00 ICT) -> value_date 2026-05-11
					insertLegacy(ps, withdrawalTx, walletA.toString(), "USER_WALLET", "DEBIT", 200_000L, "VND", postCutoffFri, withdrawalEvent);
					insertLegacy(ps, withdrawalTx, "BANK_SETTLEMENT", "SETTLEMENT", "CREDIT", 200_000L, "VND", postCutoffFri, withdrawalEvent);
					// 3. Withdrawal compensation (no deposit_bank_references / Deposit event) -> COMPENSATION
					insertLegacy(ps, withdrawalCompTx, "BANK_SETTLEMENT", "SETTLEMENT", "DEBIT", 200_000L, "VND", preCutoffMon, withdrawalCompEvent);
					insertLegacy(ps, withdrawalCompTx, walletA.toString(), "USER_WALLET", "CREDIT", 200_000L, "VND", preCutoffMon, withdrawalCompEvent);
					// 4. Transfer post-cutoff Friday -> T+0 value_date = 2026-05-08
					insertLegacy(ps, transferTx, walletA.toString(), "USER_WALLET", "DEBIT", 300_000L, "VND", postCutoffFri, transferDebitEvent);
					insertLegacy(ps, transferTx, "TRANSFER_CLEARING", "CLEARING", "CREDIT", 300_000L, "VND", postCutoffFri, transferDebitEvent);
					insertLegacy(ps, transferTx, "TRANSFER_CLEARING", "CLEARING", "DEBIT", 300_000L, "VND", postCutoffFri, transferCreditEvent);
					insertLegacy(ps, transferTx, walletB.toString(), "USER_WALLET", "CREDIT", 300_000L, "VND", postCutoffFri, transferCreditEvent);
					// 5. USD Deposit (minor units 2500 = $25.00)
					insertLegacy(ps, usdDepositTx, "BANK_SETTLEMENT", "SETTLEMENT", "DEBIT", 2_500L, "USD", preCutoffMon, usdDepositEvent);
					insertLegacy(ps, usdDepositTx, walletB.toString(), "USER_WALLET", "CREDIT", 2_500L, "USD", preCutoffMon, usdDepositEvent);
				}
			});

			// Apply V14 and V15
			Flyway.configure()
					.dataSource(dataSource)
					.schemas(schema)
					.load()
					.migrate();

			runInSchema(schema, conn -> {
				// 6 events -> 6 journal_entries, 12 journal_lines
				assertThat(queryLong(conn, "SELECT COUNT(*) FROM journal_entries")).isEqualTo(6L);
				assertThat(queryLong(conn, "SELECT COUNT(*) FROM journal_lines")).isEqualTo(12L);
				assertThat(queryLong(conn, "SELECT COUNT(*) FROM ledger_entries_legacy")).isEqualTo(12L);

				// Check categories & value dates
				assertJournalMeta(conn, depositEvent, "DEPOSIT", LocalDate.of(2026, 4, 30), LocalDate.of(2026, 5, 4));
				assertJournalMeta(conn, withdrawalEvent, "WITHDRAWAL", LocalDate.of(2026, 5, 8), LocalDate.of(2026, 5, 11));
				assertJournalMeta(conn, withdrawalCompEvent, "COMPENSATION", LocalDate.of(2026, 5, 11), LocalDate.of(2026, 5, 11));
				assertJournalMeta(conn, transferDebitEvent, "TRANSFER", LocalDate.of(2026, 5, 8), LocalDate.of(2026, 5, 8));
				assertJournalMeta(conn, usdDepositEvent, "DEPOSIT", LocalDate.of(2026, 5, 11), LocalDate.of(2026, 5, 11));

				// Check wallet_balances 3-balance backfill
				try (PreparedStatement ps = conn.prepareStatement(
						"SELECT balance, ledger_balance, hold_amount, available_balance FROM wallet_balances WHERE wallet_id = ?")) {
					ps.setObject(1, walletA);
					try (ResultSet rs = ps.executeQuery()) {
						assertThat(rs.next()).isTrue();
						assertThat(rs.getLong("balance")).isEqualTo(700_000L);
						assertThat(rs.getLong("ledger_balance")).isEqualTo(700_000L);
						assertThat(rs.getLong("hold_amount")).isZero();
						assertThat(rs.getLong("available_balance")).isEqualTo(700_000L);
					}
				}

				// Check gl_daily_balances matches journal_lines exactly
				assertThat(queryBigInt(conn, "SELECT COALESCE(SUM(debit_turnover), 0) FROM gl_daily_balances WHERE currency = 'VND'"))
						.isEqualTo(BigInteger.valueOf(2_000_000L));
				assertThat(queryBigInt(conn, "SELECT COALESCE(SUM(credit_turnover), 0) FROM gl_daily_balances WHERE currency = 'VND'"))
						.isEqualTo(BigInteger.valueOf(2_000_000L));
				assertThat(queryBigInt(conn, "SELECT COALESCE(SUM(debit_turnover), 0) FROM gl_daily_balances WHERE currency = 'USD'"))
						.isEqualTo(BigInteger.valueOf(2_500L));
			});

			// Deferred balance trigger rejects unbalanced journal on COMMIT
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				UUID jid = UUID.randomUUID();
				UUID txId = UUID.randomUUID();
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO journal_entries (journal_id, transaction_id, entry_category, currency, booking_date, value_date, period_code, occurred_at, created_by)
						VALUES (?, ?, 'ADJUSTMENT', 'VND', '2026-05-11', '2026-05-11', '2026-05', now(), 'TEST')
						""")) {
					ps.setObject(1, jid);
					ps.setObject(2, txId);
					ps.executeUpdate();
				}
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO journal_lines (journal_id, line_number, gl_account_code, entry_type, amount, currency, booking_date, value_date, occurred_at)
						VALUES (?, 1, '1010', 'DEBIT', 500, 'VND', '2026-05-11', '2026-05-11', now()),
						       (?, 2, '2090', 'CREDIT', 400, 'VND', '2026-05-11', '2026-05-11', now())
						""")) {
					ps.setObject(1, jid);
					ps.setObject(2, jid);
					ps.executeUpdate();
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("unbalanced");

			// Control account missing subledger_account_id rejected
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				UUID jid = UUID.randomUUID();
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO journal_entries (journal_id, transaction_id, entry_category, currency, booking_date, value_date, period_code, occurred_at, created_by)
						VALUES (?, ?, 'ADJUSTMENT', 'VND', '2026-05-11', '2026-05-11', '2026-05', now(), 'TEST')
						""")) {
					ps.setObject(1, jid);
					ps.setObject(2, UUID.randomUUID());
					ps.executeUpdate();
				}
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO journal_lines (journal_id, line_number, gl_account_code, entry_type, amount, currency, booking_date, value_date, occurred_at)
						VALUES (?, 1, '2010', 'DEBIT', 500, 'VND', '2026-05-11', '2026-05-11', now())
						""")) {
					ps.setObject(1, jid);
					ps.executeUpdate();
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("subledger_account_id");

			// accounting_periods: CLOSED is immutable, SOFT_CLOSED cannot revert to OPEN, INSERT as CLOSED rejected
			runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.executeUpdate("UPDATE accounting_periods SET status = 'CLOSED', closed_at = now(), closed_by = 'ADMIN' WHERE period_code = '2026-01'");
					st.executeUpdate("UPDATE accounting_periods SET status = 'SOFT_CLOSED', closed_at = now(), closed_by = 'ADMIN' WHERE period_code = '2026-02'");
				}
			});
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.executeUpdate("UPDATE accounting_periods SET status = 'OPEN' WHERE period_code = '2026-01'");
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("CLOSED");
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.executeUpdate("UPDATE accounting_periods SET notes = 'tampered', closed_by = 'EVIL' WHERE period_code = '2026-01'");
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("immutable");
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.executeUpdate("UPDATE accounting_periods SET status = 'OPEN' WHERE period_code = '2026-02'");
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("SOFT_CLOSED");
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.executeUpdate("""
							INSERT INTO accounting_periods (period_code, start_date, end_date, status)
							VALUES ('2098-01', '2098-01-01', '2098-01-31', 'CLOSED')
							""");
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("CLOSED");
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.executeUpdate("DELETE FROM accounting_periods WHERE period_code = '2026-01'");
				}
			})).isInstanceOf(SQLException.class);

			// Posting into CLOSED period rejected by trigger
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO journal_entries (journal_id, transaction_id, entry_category, currency, booking_date, value_date, period_code, occurred_at, created_by)
						VALUES (?, ?, 'ADJUSTMENT', 'VND', '2026-01-15', '2026-01-15', '2026-01', now(), 'TEST')
						""")) {
					ps.setObject(1, UUID.randomUUID());
					ps.setObject(2, UUID.randomUUID());
					ps.executeUpdate();
				}
			})).isInstanceOf(SQLException.class)
					.hasMessageContaining("CLOSED");

			// TRUNCATE on journal_entries and ledger_entries_legacy rejected
			assertThatThrownBy(() -> runInSchema(schema, conn -> {
				try (Statement st = conn.createStatement()) {
					st.execute("TRUNCATE TABLE ledger_entries_legacy");
				}
			})).isInstanceOf(SQLException.class);
		} finally {
			dropSchemaQuietly(schema);
		}
	}

	@Test
	void v15FailsClosedWhenLegacyLedgerContainsUnbalancedEvent() throws Exception {
		String schema = uniqueSchema("gl_bad");
		try {
			Flyway.configure()
					.dataSource(dataSource)
					.schemas(schema)
					.createSchemas(true)
					.target("13")
					.load()
					.migrate();

			runInSchema(schema, conn -> {
				UUID txId = UUID.randomUUID();
				UUID badEvent = UUID.randomUUID();
				try (PreparedStatement ps = conn.prepareStatement("""
						INSERT INTO ledger_entries (transaction_id, account_id, account_type, entry_type, amount, currency, occurred_at, event_id)
						VALUES (?, ?, ?, ?, ?, ?, ?, ?)
						""")) {
					insertLegacy(ps, txId, "BANK_SETTLEMENT", "SETTLEMENT", "DEBIT", 50_000L, "VND", Instant.parse("2026-05-11T02:00:00Z"), badEvent);
					insertLegacy(ps, txId, UUID.randomUUID().toString(), "USER_WALLET", "CREDIT", 49_000L, "VND", Instant.parse("2026-05-11T02:00:00Z"), badEvent);
				}
			});

			assertThatThrownBy(() -> Flyway.configure()
					.dataSource(dataSource)
					.schemas(schema)
					.load()
					.migrate())
					.isInstanceOf(FlywayException.class)
					.hasMessageContaining("V15");
		} finally {
			dropSchemaQuietly(schema);
		}
	}

	private void insertEvent(PreparedStatement ps, UUID eventId, UUID aggId, long version, String eventType, Instant occurredAt)
			throws SQLException {
		ps.setObject(1, eventId);
		ps.setObject(2, aggId);
		ps.setLong(3, version);
		ps.setString(4, eventType);
		ps.setTimestamp(5, Timestamp.from(occurredAt));
		ps.setObject(6, UUID.randomUUID());
		ps.executeUpdate();
	}

	private void insertLegacy(PreparedStatement ps, UUID txId, String accountId, String accountType,
			String entryType, long amount, String currency, Instant occurredAt, UUID eventId) throws SQLException {
		ps.setObject(1, txId);
		ps.setString(2, accountId);
		ps.setString(3, accountType);
		ps.setString(4, entryType);
		ps.setLong(5, amount);
		ps.setString(6, currency);
		ps.setTimestamp(7, Timestamp.from(occurredAt));
		ps.setObject(8, eventId);
		ps.executeUpdate();
	}

	private long queryLong(Connection conn, String sql) throws SQLException {
		try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
			rs.next();
			return rs.getLong(1);
		}
	}

	private BigInteger queryBigInt(Connection conn, String sql) throws SQLException {
		try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
			rs.next();
			return rs.getBigDecimal(1).toBigIntegerExact();
		}
	}

	private void assertJournalMeta(Connection conn, UUID sourceEventId, String expectedCategory,
			LocalDate expectedBooking, LocalDate expectedValue) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement(
				"SELECT entry_category, booking_date, value_date FROM journal_entries WHERE source_event_id = ?")) {
			ps.setObject(1, sourceEventId);
			try (ResultSet rs = ps.executeQuery()) {
				assertThat(rs.next()).as("journal for %s", sourceEventId).isTrue();
				assertThat(rs.getString("entry_category")).isEqualTo(expectedCategory);
				assertThat(rs.getObject("booking_date", LocalDate.class)).isEqualTo(expectedBooking);
				assertThat(rs.getObject("value_date", LocalDate.class)).isEqualTo(expectedValue);
			}
		}
	}
}
