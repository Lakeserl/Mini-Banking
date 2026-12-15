ALTER TABLE transfer_saga_state
    ADD COLUMN IF NOT EXISTS lease_token UUID,
    ADD COLUMN IF NOT EXISTS lease_expires_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_transfer_saga_stuck_lease
    ON transfer_saga_state (lease_expires_at, updated_at)
    WHERE status IN ('INITIATED', 'DEBITED', 'REVERSING');
