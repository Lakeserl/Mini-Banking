-- V11: Widen reconciliation_issues.resolved_by for OIDC sub (up to 255 chars),
-- add partial/covering indexes for reconciliation queries, and add durable mock_bank_transactions table.
-- Note: Only ALTER COLUMN resolved_by TYPE VARCHAR(255) is metadata-only; CREATE INDEX acquires SHARE lock
-- during migration (safe because ci-backup.sh stops app before ci-migrate.sh runs Flyway).

ALTER TABLE reconciliation_issues
    ALTER COLUMN resolved_by TYPE VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_tx_history_pending_withdrawal
    ON transaction_history (occurred_at, id)
    WHERE tx_type = 'WITHDRAWAL' AND status = 'PENDING';

CREATE INDEX IF NOT EXISTS idx_tx_history_failed_withdrawal
    ON transaction_history (updated_at, id)
    WHERE tx_type = 'WITHDRAWAL' AND status = 'FAILED';

CREATE INDEX IF NOT EXISTS idx_tx_history_settled_bank_ref
    ON transaction_history (bank_reference)
    WHERE tx_type IN ('DEPOSIT', 'WITHDRAWAL') AND status = 'CONFIRMED' AND bank_reference IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_recon_dedupe_key_id
    ON reconciliation_issues (dedupe_key, id DESC);

CREATE INDEX IF NOT EXISTS idx_events_wallet_agg_version
    ON events (aggregate_id, version DESC)
    INCLUDE (occurred_at)
    WHERE aggregate_type = 'Wallet';

CREATE INDEX IF NOT EXISTS idx_ledger_clearing_tx
    ON ledger_entries (transaction_id, occurred_at)
    WHERE account_id = 'TRANSFER_CLEARING';

CREATE TABLE IF NOT EXISTS mock_bank_transactions (
    bank_reference  VARCHAR(120) PRIMARY KEY,
    tx_type         VARCHAR(20) NOT NULL CHECK (tx_type IN ('DEPOSIT', 'PAYOUT')),
    transaction_id  UUID NOT NULL,
    amount          BIGINT NOT NULL CHECK (amount > 0),
    currency        VARCHAR(3) NOT NULL DEFAULT 'VND',
    status          VARCHAR(20) NOT NULL CHECK (status IN ('SUCCESS', 'REJECTED', 'TIMEOUT')),
    reason          TEXT,
    recorded_at     TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_mock_bank_tx_recorded_at
    ON mock_bank_transactions (recorded_at);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mock_bank_payout_tx_id
    ON mock_bank_transactions (transaction_id)
    WHERE tx_type = 'PAYOUT';
