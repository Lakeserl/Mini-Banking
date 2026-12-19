-- V15: Verified Backfill of legacy ledger_entries into General Ledger & Freeze ledger_entries_legacy

-- 1. Pre-flight validation (fail-closed before writing any GL row)
DO $$
DECLARE
    v_bad_currencies TEXT;
    v_bad_types TEXT;
    v_blank_wallets TEXT;
    v_corrupt_events TEXT;
BEGIN
    SELECT string_agg(DISTINCT le.currency, ', ' ORDER BY le.currency)
    INTO v_bad_currencies
    FROM ledger_entries le
    LEFT JOIN currencies c ON c.code = le.currency
    WHERE c.code IS NULL;

    IF v_bad_currencies IS NOT NULL THEN
        RAISE EXCEPTION 'V15 migration blocked: unknown currencies in ledger_entries: %', v_bad_currencies;
    END IF;

    SELECT string_agg(DISTINCT account_type, ', ' ORDER BY account_type)
    INTO v_bad_types
    FROM ledger_entries
    WHERE account_type NOT IN ('USER_WALLET', 'SETTLEMENT', 'CLEARING');

    IF v_bad_types IS NOT NULL THEN
        RAISE EXCEPTION 'V15 migration blocked: unsupported account_type in ledger_entries: %', v_bad_types;
    END IF;

    SELECT string_agg(id::TEXT, ', ' ORDER BY id)
    INTO v_blank_wallets
    FROM ledger_entries
    WHERE account_type = 'USER_WALLET'
      AND (account_id IS NULL OR btrim(account_id) = '');

    IF v_blank_wallets IS NOT NULL THEN
        RAISE EXCEPTION 'V15 migration blocked: blank USER_WALLET account_id in ledger_entries ids: %', v_blank_wallets;
    END IF;

    SELECT string_agg(event_id::TEXT, ', ' ORDER BY event_id)
    INTO v_corrupt_events
    FROM (
        SELECT event_id
        FROM ledger_entries
        GROUP BY event_id
        HAVING COUNT(*) < 2
            OR COUNT(DISTINCT currency) <> 1
            OR COUNT(DISTINCT transaction_id) <> 1
            OR COUNT(DISTINCT occurred_at) <> 1
            OR COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0)
               <> COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0)
            OR COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0) <= 0
    ) bad;

    IF v_corrupt_events IS NOT NULL THEN
        RAISE EXCEPTION 'V15 migration blocked: unbalanced or corrupted event_id(s) in ledger_entries: %', v_corrupt_events;
    END IF;
END $$;

-- 2. Ensure OPEN accounting periods exist for all historical ledger_entries booking dates
INSERT INTO accounting_periods (period_code, start_date, end_date, status)
SELECT DISTINCT
    to_char(month_start, 'YYYY-MM'),
    month_start,
    (month_start + INTERVAL '1 month - 1 day')::DATE,
    'OPEN'
FROM (
    SELECT DATE_TRUNC('month', occurred_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE AS month_start
    FROM ledger_entries
) m
ON CONFLICT (period_code) DO NOTHING;

-- 3. Backfill journal_entries grouped by event_id
WITH event_groups AS (
    SELECT
        le.event_id,
        MIN(le.transaction_id::TEXT)::UUID AS transaction_id,
        MIN(le.currency) AS currency,
        MIN(le.occurred_at) AS occurred_at,
        BOOL_OR(le.account_type = 'CLEARING') AS has_clearing,
        BOOL_OR(le.account_type = 'SETTLEMENT') AS has_settlement,
        BOOL_OR(le.account_type = 'USER_WALLET' AND le.entry_type = 'CREDIT') AS wallet_credited,
        BOOL_OR(le.account_type = 'USER_WALLET' AND le.entry_type = 'DEBIT') AS wallet_debited,
        MAX(CASE WHEN le.account_type = 'USER_WALLET' THEN le.account_id END) AS wallet_account_id
    FROM ledger_entries le
    GROUP BY le.event_id
),
classified AS (
    SELECT
        eg.event_id,
        eg.transaction_id,
        eg.currency,
        eg.occurred_at,
        COALESCE(ev.event_type, 'LegacyMigrated') AS source_event_type,
        ev.correlation_id,
        CASE
            WHEN eg.has_clearing AND eg.wallet_credited AND EXISTS (
                SELECT 1
                FROM ledger_entries prior
                WHERE prior.transaction_id = eg.transaction_id
                  AND prior.account_type = 'USER_WALLET'
                  AND prior.account_id = eg.wallet_account_id
                  AND prior.entry_type = 'DEBIT'
                  AND prior.event_id <> eg.event_id
            ) THEN 'COMPENSATION'
            WHEN eg.has_clearing THEN 'TRANSFER'
            WHEN eg.has_settlement AND eg.wallet_debited THEN 'WITHDRAWAL'
            WHEN eg.has_settlement AND eg.wallet_credited THEN
                CASE
                    WHEN NOT EXISTS (
                        SELECT 1 FROM deposit_bank_references dbr WHERE dbr.deposit_id = eg.transaction_id
                    ) AND NOT EXISTS (
                        SELECT 1 FROM events d WHERE d.aggregate_id = eg.transaction_id AND d.aggregate_type = 'Deposit'
                    ) THEN 'COMPENSATION'
                    ELSE 'DEPOSIT'
                END
            ELSE 'MIGRATION'
        END AS entry_category,
        (eg.occurred_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE AS booking_date
    FROM event_groups eg
    LEFT JOIN events ev ON ev.event_id = eg.event_id
)
INSERT INTO journal_entries (
    journal_id,
    transaction_id,
    source_event_id,
    source_event_type,
    entry_category,
    currency,
    booking_date,
    value_date,
    period_code,
    occurred_at,
    posted_at,
    description,
    created_by,
    correlation_id
)
SELECT
    c.event_id,
    c.transaction_id,
    c.event_id,
    c.source_event_type,
    c.entry_category,
    c.currency,
    c.booking_date,
    gl_resolve_value_date(
        c.occurred_at,
        'VN_CORE',
        c.entry_category IN ('DEPOSIT', 'WITHDRAWAL', 'COMPENSATION')
    ),
    to_char(c.booking_date, 'YYYY-MM'),
    c.occurred_at,
    now(),
    'Backfilled from ledger_entries (V15)',
    'V15_MIGRATION',
    c.correlation_id
FROM classified c
ORDER BY c.occurred_at ASC, c.event_id ASC;

-- 4. Backfill journal_lines deterministically ordered by legacy id
INSERT INTO journal_lines (
    journal_id,
    line_number,
    gl_account_code,
    subledger_account_type,
    subledger_account_id,
    entry_type,
    amount,
    currency,
    booking_date,
    value_date,
    occurred_at
)
SELECT
    le.event_id,
    ROW_NUMBER() OVER (PARTITION BY le.event_id ORDER BY le.id ASC)::SMALLINT,
    CASE le.account_type
        WHEN 'USER_WALLET' THEN '2010'
        WHEN 'SETTLEMENT' THEN '1010'
        WHEN 'CLEARING' THEN '2020'
    END,
    le.account_type,
    le.account_id,
    le.entry_type,
    le.amount,
    le.currency,
    je.booking_date,
    je.value_date,
    le.occurred_at
FROM ledger_entries le
JOIN journal_entries je ON je.journal_id = le.event_id
ORDER BY le.id ASC;

-- 5. Populate gl_daily_balances
INSERT INTO gl_daily_balances (
    gl_account_code,
    currency,
    booking_date,
    debit_turnover,
    credit_turnover,
    line_count,
    updated_at
)
SELECT
    gl_account_code,
    currency,
    booking_date,
    COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0),
    COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0),
    COUNT(*),
    now()
FROM journal_lines
GROUP BY gl_account_code, currency, booking_date
ORDER BY gl_account_code, currency, booking_date;

-- 6. Post-backfill parity verification
DO $$
DECLARE
    v_legacy_count BIGINT;
    v_gl_count BIGINT;
    v_mismatch TEXT;
    v_daily_mismatch TEXT;
BEGIN
    SELECT COUNT(*) INTO v_legacy_count FROM ledger_entries;
    SELECT COUNT(*) INTO v_gl_count FROM journal_lines;

    IF v_legacy_count <> v_gl_count THEN
        RAISE EXCEPTION 'V15 parity check failed: ledger_entries count=% != journal_lines count=%',
            v_legacy_count, v_gl_count;
    END IF;

    WITH legacy_agg AS (
        SELECT
            CASE account_type
                WHEN 'USER_WALLET' THEN '2010'
                WHEN 'SETTLEMENT' THEN '1010'
                WHEN 'CLEARING' THEN '2020'
            END AS gl_account_code,
            currency,
            COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0) AS dr,
            COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0) AS cr
        FROM ledger_entries
        GROUP BY 1, 2
    ),
    gl_agg AS (
        SELECT
            gl_account_code,
            currency,
            COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0) AS dr,
            COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0) AS cr
        FROM journal_lines
        GROUP BY 1, 2
    )
    SELECT string_agg(
        COALESCE(l.gl_account_code, g.gl_account_code) || ':' || COALESCE(l.currency, g.currency),
        ', '
    )
    INTO v_mismatch
    FROM legacy_agg l
    FULL OUTER JOIN gl_agg g
        ON l.gl_account_code = g.gl_account_code AND l.currency = g.currency
    WHERE COALESCE(l.dr, -1) <> COALESCE(g.dr, -1)
       OR COALESCE(l.cr, -1) <> COALESCE(g.cr, -1);

    IF v_mismatch IS NOT NULL THEN
        RAISE EXCEPTION 'V15 parity check failed between ledger_entries and journal_lines for: %', v_mismatch;
    END IF;

    WITH line_daily AS (
        SELECT
            gl_account_code,
            currency,
            booking_date,
            COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0) AS dr,
            COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0) AS cr,
            COUNT(*) AS cnt
        FROM journal_lines
        GROUP BY 1, 2, 3
    )
    SELECT string_agg(
        COALESCE(l.gl_account_code, d.gl_account_code) || ':' || COALESCE(l.currency, d.currency) || ':' || COALESCE(l.booking_date, d.booking_date),
        ', '
    )
    INTO v_daily_mismatch
    FROM line_daily l
    FULL OUTER JOIN gl_daily_balances d
        ON l.gl_account_code = d.gl_account_code
       AND l.currency = d.currency
       AND l.booking_date = d.booking_date
    WHERE COALESCE(l.dr, -1) <> COALESCE(d.debit_turnover, -1)
       OR COALESCE(l.cr, -1) <> COALESCE(d.credit_turnover, -1)
       OR COALESCE(l.cnt, -1) <> COALESCE(d.line_count, -1);

    IF v_daily_mismatch IS NOT NULL THEN
        RAISE EXCEPTION 'V15 parity check failed between journal_lines and gl_daily_balances for: %', v_daily_mismatch;
    END IF;
END $$;

-- 7. Freeze legacy table
ALTER TABLE ledger_entries RENAME TO ledger_entries_legacy;

DROP TRIGGER IF EXISTS trg_ledger_entries_legacy_no_mutation ON ledger_entries_legacy;
CREATE TRIGGER trg_ledger_entries_legacy_no_mutation
    BEFORE INSERT OR UPDATE OR DELETE ON ledger_entries_legacy
    FOR EACH ROW EXECUTE FUNCTION gl_reject_mutation();

DROP TRIGGER IF EXISTS trg_ledger_entries_legacy_no_truncate ON ledger_entries_legacy;
CREATE TRIGGER trg_ledger_entries_legacy_no_truncate
    BEFORE TRUNCATE ON ledger_entries_legacy
    FOR EACH STATEMENT EXECUTE FUNCTION gl_reject_mutation();

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'mb_prod_app') THEN
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON TABLE ledger_entries_legacy FROM mb_prod_app;
    END IF;
END $$;
