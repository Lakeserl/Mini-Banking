package com.lakeserl.mini_banking.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;

@PostgresDataTest
class V11MigrationPostgresTest {

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void resolvedByAccepts255CharsAndRejects256Chars() {
		Integer maxLen = jdbc.queryForObject("""
				SELECT character_maximum_length
				FROM information_schema.columns
				WHERE table_schema = current_schema()
				  AND table_name = 'reconciliation_issues'
				  AND column_name = 'resolved_by'
				""", Integer.class);
		assertThat(maxLen).isEqualTo(255);

		String okActor = "a".repeat(255);
		jdbc.update("""
				INSERT INTO reconciliation_issues (issue_type, dedupe_key, details, status, detected_at, resolved_at, resolved_by)
				VALUES ('BANK_MISMATCH', ?, '{}'::jsonb, 'RESOLVED', now(), now(), ?)
				""", "V11:TEST:255:" + UUID.randomUUID(), okActor);

		String tooLongActor = "a".repeat(256);
		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO reconciliation_issues (issue_type, dedupe_key, details, status, detected_at, resolved_at, resolved_by)
				VALUES ('BANK_MISMATCH', ?, '{}'::jsonb, 'RESOLVED', now(), now(), ?)
				""", "V11:TEST:256:" + UUID.randomUUID(), tooLongActor))
				.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void allSixReconciliationIndexesExistIncludingCoveringWalletEventsIndex() {
		List<String> expectedIndexes = List.of(
				"idx_tx_history_pending_withdrawal",
				"idx_tx_history_failed_withdrawal",
				"idx_tx_history_settled_bank_ref",
				"idx_recon_dedupe_key_id",
				"idx_events_wallet_agg_version",
				"idx_ledger_clearing_tx");

		List<String> actualIndexes = jdbc.queryForList("""
				SELECT indexname
				FROM pg_indexes
				WHERE schemaname = current_schema()
				  AND indexname IN (
				      'idx_tx_history_pending_withdrawal',
				      'idx_tx_history_failed_withdrawal',
				      'idx_tx_history_settled_bank_ref',
				      'idx_recon_dedupe_key_id',
				      'idx_events_wallet_agg_version',
				      'idx_ledger_clearing_tx'
				  )
				""", String.class);

		assertThat(actualIndexes).containsExactlyInAnyOrderElementsOf(expectedIndexes);

		String walletIndexDef = jdbc.queryForObject("""
				SELECT indexdef
				FROM pg_indexes
				WHERE schemaname = current_schema()
				  AND indexname = 'idx_events_wallet_agg_version'
				""", String.class);
		assertThat(walletIndexDef).containsIgnoringCase("INCLUDE (occurred_at)");
	}

	@Test
	void mockBankTransactionsEnforcesCheckAndUniquePayoutConstraints() {
		UUID payoutId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'PAYOUT', ?, 100000, 'VND', 'SUCCESS', NULL, now())
				""", "BANK-PAY-" + payoutId, payoutId);

		// Partial unique index prevents a second PAYOUT row for the same transaction_id under a different bank_reference
		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'PAYOUT', ?, 100000, 'VND', 'SUCCESS', NULL, now())
				""", "BANK-PAY-ALT-" + payoutId, payoutId))
				.isInstanceOf(DataIntegrityViolationException.class);

		// Invalid amount (<= 0) rejected
		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'DEPOSIT', ?, 0, 'VND', 'SUCCESS', NULL, now())
				""", "BANK-DEP-ZERO-" + UUID.randomUUID(), UUID.randomUUID()))
				.isInstanceOf(DataIntegrityViolationException.class);

		// Invalid status rejected
		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO mock_bank_transactions (bank_reference, tx_type, transaction_id, amount, currency, status, reason, recorded_at)
				VALUES (?, 'DEPOSIT', ?, 50000, 'VND', 'UNKNOWN', NULL, now())
				""", "BANK-DEP-BAD-" + UUID.randomUUID(), UUID.randomUUID()))
				.isInstanceOf(DataIntegrityViolationException.class);
	}
}
