-- V14: Core Banking Currencies, Business Calendar, Accounting Periods, General Ledger & Three-Balance Wallet Projections

CREATE TABLE IF NOT EXISTS currencies (
    code                 VARCHAR(3) PRIMARY KEY CHECK (code ~ '^[A-Z]{3}$'),
    iso_numeric_code     CHAR(3) NOT NULL UNIQUE CHECK (iso_numeric_code ~ '^[0-9]{3}$'),
    name                 VARCHAR(100) NOT NULL,
    minor_unit_exponent  SMALLINT NOT NULL CHECK (minor_unit_exponent BETWEEN 0 AND 4),
    is_enabled           BOOLEAN NOT NULL DEFAULT FALSE,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO currencies (code, iso_numeric_code, name, minor_unit_exponent, is_enabled) VALUES
    ('VND', '704', 'Vietnamese Dong', 0, TRUE),
    ('USD', '840', 'US Dollar', 2, FALSE),
    ('JPY', '392', 'Japanese Yen', 0, FALSE),
    ('EUR', '978', 'Euro', 2, FALSE),
    ('GBP', '826', 'British Pound Sterling', 2, FALSE),
    ('SGD', '702', 'Singapore Dollar', 2, FALSE),
    ('KWD', '414', 'Kuwaiti Dinar', 3, FALSE)
ON CONFLICT (code) DO NOTHING;

CREATE TABLE IF NOT EXISTS business_calendar_configs (
    calendar_code        VARCHAR(32) PRIMARY KEY,
    timezone             VARCHAR(64) NOT NULL,
    default_cutoff_time  TIME NOT NULL DEFAULT TIME '16:30:00',
    weekend_days         SMALLINT[] NOT NULL DEFAULT ARRAY[6, 7]::SMALLINT[],
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS business_calendar (
    calendar_code    VARCHAR(32) NOT NULL REFERENCES business_calendar_configs(calendar_code),
    calendar_date    DATE NOT NULL,
    is_business_day  BOOLEAN NOT NULL,
    day_type         VARCHAR(20) NOT NULL CHECK (day_type IN ('HOLIDAY', 'WORKING_OVERRIDE', 'SPECIAL_CUTOFF', 'WEEKEND_OVERRIDE')),
    cutoff_time      TIME,
    description      VARCHAR(200),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (calendar_code, calendar_date)
);

INSERT INTO business_calendar_configs (calendar_code, timezone, default_cutoff_time, weekend_days)
VALUES ('VN_CORE', 'Asia/Ho_Chi_Minh', TIME '16:30:00', ARRAY[6, 7]::SMALLINT[])
ON CONFLICT (calendar_code) DO NOTHING;

INSERT INTO business_calendar (calendar_code, calendar_date, is_business_day, day_type, description) VALUES
    ('VN_CORE', DATE '2025-01-01', FALSE, 'HOLIDAY', 'New Year Day'),
    ('VN_CORE', DATE '2025-04-30', FALSE, 'HOLIDAY', 'Reunification Day'),
    ('VN_CORE', DATE '2025-05-01', FALSE, 'HOLIDAY', 'International Labour Day'),
    ('VN_CORE', DATE '2025-09-02', FALSE, 'HOLIDAY', 'National Day'),
    ('VN_CORE', DATE '2026-01-01', FALSE, 'HOLIDAY', 'New Year Day'),
    ('VN_CORE', DATE '2026-04-30', FALSE, 'HOLIDAY', 'Reunification Day'),
    ('VN_CORE', DATE '2026-05-01', FALSE, 'HOLIDAY', 'International Labour Day'),
    ('VN_CORE', DATE '2026-09-02', FALSE, 'HOLIDAY', 'National Day'),
    ('VN_CORE', DATE '2027-01-01', FALSE, 'HOLIDAY', 'New Year Day'),
    ('VN_CORE', DATE '2027-04-30', FALSE, 'HOLIDAY', 'Reunification Day'),
    ('VN_CORE', DATE '2027-05-01', FALSE, 'HOLIDAY', 'International Labour Day'),
    ('VN_CORE', DATE '2027-09-02', FALSE, 'HOLIDAY', 'National Day')
ON CONFLICT (calendar_code, calendar_date) DO NOTHING;

CREATE OR REPLACE FUNCTION gl_is_business_day(p_calendar_code VARCHAR, p_date DATE)
RETURNS BOOLEAN
LANGUAGE plpgsql STABLE AS $$
DECLARE
    v_override BOOLEAN;
    v_weekend_days SMALLINT[];
BEGIN
    SELECT is_business_day
    INTO v_override
    FROM business_calendar
    WHERE calendar_code = p_calendar_code
      AND calendar_date = p_date;

    IF FOUND THEN
        RETURN v_override;
    END IF;

    SELECT weekend_days
    INTO v_weekend_days
    FROM business_calendar_configs
    WHERE calendar_code = p_calendar_code;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown business calendar: %', p_calendar_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    RETURN NOT (EXTRACT(ISODOW FROM p_date)::SMALLINT = ANY(v_weekend_days));
END;
$$;

CREATE OR REPLACE FUNCTION gl_resolve_value_date(
    p_occurred_at TIMESTAMPTZ,
    p_calendar_code VARCHAR,
    p_apply_cutoff BOOLEAN
) RETURNS DATE
LANGUAGE plpgsql STABLE AS $$
DECLARE
    v_tz VARCHAR(64);
    v_default_cutoff TIME;
    v_override_cutoff TIME;
    v_cutoff TIME;
    v_local_ts TIMESTAMP;
    v_local_date DATE;
    v_local_time TIME;
    v_candidate DATE;
    v_steps INT := 0;
BEGIN
    SELECT timezone, default_cutoff_time
    INTO v_tz, v_default_cutoff
    FROM business_calendar_configs
    WHERE calendar_code = p_calendar_code;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown business calendar: %', p_calendar_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    v_local_ts := p_occurred_at AT TIME ZONE v_tz;
    v_local_date := v_local_ts::DATE;
    v_local_time := v_local_ts::TIME;

    IF NOT p_apply_cutoff THEN
        RETURN v_local_date;
    END IF;

    SELECT cutoff_time
    INTO v_override_cutoff
    FROM business_calendar
    WHERE calendar_code = p_calendar_code
      AND calendar_date = v_local_date;

    v_cutoff := COALESCE(v_override_cutoff, v_default_cutoff);
    v_candidate := v_local_date;

    IF NOT gl_is_business_day(p_calendar_code, v_candidate) OR v_local_time >= v_cutoff THEN
        v_candidate := v_candidate + 1;
        WHILE NOT gl_is_business_day(p_calendar_code, v_candidate) LOOP
            v_steps := v_steps + 1;
            IF v_steps > 30 THEN
                RAISE EXCEPTION 'No business day found within 30 days after % in calendar %', v_local_date, p_calendar_code
                    USING ERRCODE = 'integrity_constraint_violation';
            END IF;
            v_candidate := v_candidate + 1;
        END LOOP;
    END IF;

    RETURN v_candidate;
END;
$$;

CREATE TABLE IF NOT EXISTS accounting_periods (
    period_code  VARCHAR(7) PRIMARY KEY CHECK (period_code ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
    start_date   DATE NOT NULL,
    end_date     DATE NOT NULL,
    status       VARCHAR(20) NOT NULL CHECK (status IN ('OPEN', 'SOFT_CLOSED', 'CLOSED')),
    closed_at    TIMESTAMPTZ,
    closed_by    VARCHAR(255),
    notes        TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_accounting_period_start CHECK (
        start_date = make_date(substr(period_code, 1, 4)::INT, substr(period_code, 6, 2)::INT, 1)
    ),
    CONSTRAINT chk_accounting_period_end CHECK (
        end_date = (
            make_date(
                CASE WHEN substr(period_code, 6, 2)::INT = 12 THEN substr(period_code, 1, 4)::INT + 1 ELSE substr(period_code, 1, 4)::INT END,
                CASE WHEN substr(period_code, 6, 2)::INT = 12 THEN 1 ELSE substr(period_code, 6, 2)::INT + 1 END,
                1
            ) - 1
        )
    )
);

CREATE INDEX IF NOT EXISTS idx_accounting_periods_status_start
    ON accounting_periods (status, start_date);

CREATE OR REPLACE FUNCTION gl_guard_accounting_periods() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP IN ('DELETE', 'TRUNCATE') THEN
        RAISE EXCEPTION 'accounting_periods cannot be deleted or truncated'
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF TG_OP = 'INSERT' THEN
        IF NEW.status = 'CLOSED' THEN
            RAISE EXCEPTION 'accounting_periods cannot be inserted directly as CLOSED'
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
        RETURN NEW;
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF OLD.status = 'CLOSED' AND NEW IS DISTINCT FROM OLD THEN
            RAISE EXCEPTION 'CLOSED accounting period % is immutable', OLD.period_code
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;

        IF NEW.period_code <> OLD.period_code
           OR NEW.start_date <> OLD.start_date
           OR NEW.end_date <> OLD.end_date THEN
            RAISE EXCEPTION 'accounting_periods code and date bounds are immutable'
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;

        IF OLD.status = 'SOFT_CLOSED' AND NEW.status = 'OPEN' THEN
            RAISE EXCEPTION 'SOFT_CLOSED accounting period % cannot revert to OPEN', OLD.period_code
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_accounting_periods_guard ON accounting_periods;
CREATE TRIGGER trg_accounting_periods_guard
    BEFORE INSERT OR UPDATE OR DELETE ON accounting_periods
    FOR EACH ROW EXECUTE FUNCTION gl_guard_accounting_periods();

DROP TRIGGER IF EXISTS trg_accounting_periods_no_truncate ON accounting_periods;
CREATE TRIGGER trg_accounting_periods_no_truncate
    BEFORE TRUNCATE ON accounting_periods
    FOR EACH STATEMENT EXECUTE FUNCTION gl_guard_accounting_periods();

DO $$
DECLARE
    v_min_events DATE;
    v_min_ledger DATE;
    v_start DATE;
    v_end DATE;
    v_cur DATE;
BEGIN
    SELECT DATE_TRUNC('month', MIN(occurred_at) AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE INTO v_min_events FROM events;
    SELECT DATE_TRUNC('month', MIN(occurred_at) AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE INTO v_min_ledger FROM ledger_entries;

    v_start := LEAST(COALESCE(v_min_events, DATE '2020-01-01'), COALESCE(v_min_ledger, DATE '2020-01-01'), DATE '2020-01-01');
    v_end := (DATE_TRUNC('month', now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::DATE + INTERVAL '12 months')::DATE;
    v_cur := v_start;

    WHILE v_cur <= v_end LOOP
        INSERT INTO accounting_periods (period_code, start_date, end_date, status)
        VALUES (
            to_char(v_cur, 'YYYY-MM'),
            v_cur,
            (v_cur + INTERVAL '1 month - 1 day')::DATE,
            'OPEN'
        )
        ON CONFLICT (period_code) DO NOTHING;
        v_cur := (v_cur + INTERVAL '1 month')::DATE;
    END LOOP;
END $$;

CREATE TABLE IF NOT EXISTS gl_accounts (
    account_code          VARCHAR(20) PRIMARY KEY CHECK (account_code ~ '^[0-9A-Z_-]{2,20}$'),
    name                  VARCHAR(120) NOT NULL,
    account_class         VARCHAR(20) NOT NULL CHECK (account_class IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    normal_balance        VARCHAR(6) NOT NULL CHECK (normal_balance IN ('DEBIT', 'CREDIT')),
    parent_code           VARCHAR(20) REFERENCES gl_accounts(account_code),
    is_control_account    BOOLEAN NOT NULL DEFAULT FALSE,
    allow_direct_posting  BOOLEAN NOT NULL DEFAULT TRUE,
    currency              VARCHAR(3) REFERENCES currencies(code),
    status                VARCHAR(20) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    description           TEXT,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO gl_accounts (account_code, name, account_class, normal_balance, parent_code, is_control_account, allow_direct_posting, description) VALUES
    ('1000', 'Assets', 'ASSET', 'DEBIT', NULL, FALSE, FALSE, 'Asset group header'),
    ('1010', 'Cash at Settlement Bank', 'ASSET', 'DEBIT', '1000', FALSE, TRUE, 'Settlement bank cash account'),
    ('1020', 'Settlement Receivable', 'ASSET', 'DEBIT', '1000', FALSE, TRUE, 'Reserved settlement receivable'),
    ('1030', 'Loans Receivable', 'ASSET', 'DEBIT', '1000', TRUE, TRUE, 'Reserved customer loans receivable control'),
    ('1040', 'Accrued Interest Receivable', 'ASSET', 'DEBIT', '1000', FALSE, TRUE, 'Reserved loan interest receivable'),
    ('1095', 'FX Position Asset Clearing', 'ASSET', 'DEBIT', '1000', FALSE, TRUE, 'Reserved FX position asset clearing'),
    ('2000', 'Liabilities', 'LIABILITY', 'CREDIT', NULL, FALSE, FALSE, 'Liability group header'),
    ('2010', 'Customer Wallet Deposits', 'LIABILITY', 'CREDIT', '2000', TRUE, TRUE, 'Customer wallet liability control account'),
    ('2011', 'Savings Deposits', 'LIABILITY', 'CREDIT', '2000', TRUE, TRUE, 'Reserved savings product liability control'),
    ('2020', 'Transfer Clearing', 'LIABILITY', 'CREDIT', '2000', FALSE, TRUE, 'In-flight internal transfer clearing'),
    ('2030', 'Payout Clearing', 'LIABILITY', 'CREDIT', '2000', FALSE, TRUE, 'Reserved withdrawal payout clearing'),
    ('2090', 'Suspense Account', 'LIABILITY', 'CREDIT', '2000', FALSE, TRUE, 'Temporary reconciliation suspense account'),
    ('2095', 'FX Position Liability Clearing', 'LIABILITY', 'CREDIT', '2000', FALSE, TRUE, 'Reserved FX position liability clearing'),
    ('2110', 'Accrued Interest Payable', 'LIABILITY', 'CREDIT', '2000', FALSE, TRUE, 'Reserved accrued deposit interest payable'),
    ('3000', 'Equity', 'EQUITY', 'CREDIT', NULL, FALSE, FALSE, 'Equity group header'),
    ('3010', 'Retained Earnings', 'EQUITY', 'CREDIT', '3000', FALSE, TRUE, 'Accumulated retained earnings'),
    ('4000', 'Operating Income', 'INCOME', 'CREDIT', NULL, FALSE, FALSE, 'Income group header'),
    ('4010', 'Fee Income', 'INCOME', 'CREDIT', '4000', FALSE, TRUE, 'Transaction and service fee income'),
    ('4020', 'Loan Interest Income', 'INCOME', 'CREDIT', '4000', FALSE, TRUE, 'Reserved loan interest income'),
    ('5000', 'Operating Expenses', 'EXPENSE', 'DEBIT', NULL, FALSE, FALSE, 'Expense group header'),
    ('5010', 'Interest Expense', 'EXPENSE', 'DEBIT', '5000', FALSE, TRUE, 'Customer deposit interest expense')
ON CONFLICT (account_code) DO NOTHING;

CREATE TABLE IF NOT EXISTS journal_entries (
    journal_id           UUID PRIMARY KEY,
    journal_number       BIGSERIAL NOT NULL UNIQUE,
    transaction_id       UUID NOT NULL,
    source_event_id      UUID UNIQUE,
    source_event_type    VARCHAR(100),
    entry_category       VARCHAR(30) NOT NULL CHECK (entry_category IN (
        'DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'COMPENSATION', 'FEE',
        'INTEREST', 'ADJUSTMENT', 'REVERSAL', 'EOD_CLOSING', 'MIGRATION'
    )),
    currency             VARCHAR(3) NOT NULL REFERENCES currencies(code),
    booking_date         DATE NOT NULL,
    value_date           DATE NOT NULL,
    period_code          VARCHAR(7) NOT NULL REFERENCES accounting_periods(period_code),
    occurred_at          TIMESTAMPTZ NOT NULL,
    posted_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    reverses_journal_id  UUID REFERENCES journal_entries(journal_id),
    description          TEXT,
    created_by           VARCHAR(255) NOT NULL DEFAULT 'SYSTEM',
    approved_by          VARCHAR(255),
    approved_at          TIMESTAMPTZ,
    correlation_id       UUID,
    CONSTRAINT chk_journal_not_self_reversal CHECK (reverses_journal_id IS NULL OR reverses_journal_id <> journal_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_journal_single_reversal
    ON journal_entries (reverses_journal_id)
    WHERE reverses_journal_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_journal_entries_tx_id
    ON journal_entries (transaction_id);

CREATE INDEX IF NOT EXISTS idx_journal_entries_booking_cursor
    ON journal_entries (booking_date DESC, journal_number DESC);

CREATE INDEX IF NOT EXISTS idx_journal_entries_posted_cursor
    ON journal_entries (posted_at DESC, journal_number DESC);

CREATE TABLE IF NOT EXISTS journal_lines (
    line_id                 BIGSERIAL PRIMARY KEY,
    journal_id              UUID NOT NULL REFERENCES journal_entries(journal_id),
    line_number             SMALLINT NOT NULL CHECK (line_number >= 1),
    gl_account_code         VARCHAR(20) NOT NULL REFERENCES gl_accounts(account_code),
    subledger_account_type  VARCHAR(30) CHECK (subledger_account_type IS NULL OR subledger_account_type ~ '^[A-Z0-9_]{2,30}$'),
    subledger_account_id    VARCHAR(64),
    entry_type              VARCHAR(6) NOT NULL CHECK (entry_type IN ('DEBIT', 'CREDIT')),
    amount                  BIGINT NOT NULL CHECK (amount > 0),
    currency                VARCHAR(3) NOT NULL REFERENCES currencies(code),
    booking_date            DATE NOT NULL,
    value_date              DATE NOT NULL,
    occurred_at             TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_journal_line_number UNIQUE (journal_id, line_number)
);

CREATE INDEX IF NOT EXISTS idx_journal_lines_journal_id
    ON journal_lines (journal_id);

CREATE INDEX IF NOT EXISTS idx_journal_lines_control_subledger
    ON journal_lines (gl_account_code, currency, subledger_account_id);

CREATE INDEX IF NOT EXISTS idx_journal_lines_subledger_valuedate
    ON journal_lines (gl_account_code, subledger_account_id, value_date);

CREATE INDEX IF NOT EXISTS idx_journal_lines_clearing
    ON journal_lines (occurred_at, journal_id)
    WHERE gl_account_code = '2020';

CREATE TABLE IF NOT EXISTS gl_daily_balances (
    gl_account_code  VARCHAR(20) NOT NULL REFERENCES gl_accounts(account_code),
    currency         VARCHAR(3) NOT NULL REFERENCES currencies(code),
    booking_date     DATE NOT NULL,
    debit_turnover   NUMERIC(38, 0) NOT NULL DEFAULT 0 CHECK (debit_turnover >= 0),
    credit_turnover  NUMERIC(38, 0) NOT NULL DEFAULT 0 CHECK (credit_turnover >= 0),
    line_count       BIGINT NOT NULL DEFAULT 0 CHECK (line_count >= 0),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (gl_account_code, currency, booking_date)
);

CREATE INDEX IF NOT EXISTS idx_gl_daily_balances_date
    ON gl_daily_balances (booking_date, currency);

CREATE OR REPLACE FUNCTION gl_reject_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is immutable: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

DROP TRIGGER IF EXISTS trg_journal_entries_no_update_delete ON journal_entries;
CREATE TRIGGER trg_journal_entries_no_update_delete
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION gl_reject_mutation();

DROP TRIGGER IF EXISTS trg_journal_entries_no_truncate ON journal_entries;
CREATE TRIGGER trg_journal_entries_no_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION gl_reject_mutation();

DROP TRIGGER IF EXISTS trg_journal_lines_no_update_delete ON journal_lines;
CREATE TRIGGER trg_journal_lines_no_update_delete
    BEFORE UPDATE OR DELETE ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION gl_reject_mutation();

DROP TRIGGER IF EXISTS trg_journal_lines_no_truncate ON journal_lines;
CREATE TRIGGER trg_journal_lines_no_truncate
    BEFORE TRUNCATE ON journal_lines
    FOR EACH STATEMENT EXECUTE FUNCTION gl_reject_mutation();

CREATE OR REPLACE FUNCTION gl_validate_journal_entry_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_period RECORD;
    v_orig RECORD;
BEGIN
    SELECT start_date, end_date, status
    INTO v_period
    FROM accounting_periods
    WHERE period_code = NEW.period_code;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown accounting period: %', NEW.period_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF NEW.booking_date < v_period.start_date OR NEW.booking_date > v_period.end_date THEN
        RAISE EXCEPTION 'booking_date % is outside accounting period % (%..%)',
            NEW.booking_date, NEW.period_code, v_period.start_date, v_period.end_date
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_period.status = 'CLOSED' THEN
        RAISE EXCEPTION 'Accounting period % is CLOSED; postings are forbidden', NEW.period_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_period.status = 'SOFT_CLOSED'
       AND NEW.entry_category NOT IN ('ADJUSTMENT', 'REVERSAL', 'EOD_CLOSING') THEN
        RAISE EXCEPTION 'Accounting period % is SOFT_CLOSED; category % is forbidden',
            NEW.period_code, NEW.entry_category
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF NEW.reverses_journal_id IS NOT NULL THEN
        IF NEW.entry_category <> 'REVERSAL' THEN
            RAISE EXCEPTION 'Journal referencing reverses_journal_id must have entry_category REVERSAL'
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;

        SELECT currency, entry_category
        INTO v_orig
        FROM journal_entries
        WHERE journal_id = NEW.reverses_journal_id;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Original journal % not found for reversal', NEW.reverses_journal_id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;

        IF v_orig.entry_category = 'REVERSAL' THEN
            RAISE EXCEPTION 'Cannot reverse another REVERSAL journal %', NEW.reverses_journal_id
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;

        IF v_orig.currency <> NEW.currency THEN
            RAISE EXCEPTION 'Reversal currency % does not match original journal currency %',
                NEW.currency, v_orig.currency
                USING ERRCODE = 'integrity_constraint_violation';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_journal_entries_validate_insert ON journal_entries;
CREATE TRIGGER trg_journal_entries_validate_insert
    BEFORE INSERT ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION gl_validate_journal_entry_insert();

CREATE OR REPLACE FUNCTION gl_validate_journal_line_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_acct RECORD;
    v_header RECORD;
BEGIN
    SELECT status, allow_direct_posting, is_control_account, currency
    INTO v_acct
    FROM gl_accounts
    WHERE account_code = NEW.gl_account_code;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown GL account: %', NEW.gl_account_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_acct.status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'GL account % is not ACTIVE (status=%)', NEW.gl_account_code, v_acct.status
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF NOT v_acct.allow_direct_posting THEN
        RAISE EXCEPTION 'GL account % does not allow direct posting', NEW.gl_account_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_acct.currency IS NOT NULL AND v_acct.currency <> NEW.currency THEN
        RAISE EXCEPTION 'GL account % is restricted to currency %, got %',
            NEW.gl_account_code, v_acct.currency, NEW.currency
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_acct.is_control_account AND (NEW.subledger_account_id IS NULL OR btrim(NEW.subledger_account_id) = '') THEN
        RAISE EXCEPTION 'Control GL account % requires non-blank subledger_account_id', NEW.gl_account_code
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    SELECT currency, booking_date, value_date
    INTO v_header
    FROM journal_entries
    WHERE journal_id = NEW.journal_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Parent journal_entries % not found', NEW.journal_id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF NEW.currency <> v_header.currency
       OR NEW.booking_date <> v_header.booking_date
       OR NEW.value_date <> v_header.value_date THEN
        RAISE EXCEPTION 'Journal line metadata (currency/booking_date/value_date) must match journal header %', NEW.journal_id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_journal_lines_validate_insert ON journal_lines;
CREATE TRIGGER trg_journal_lines_validate_insert
    BEFORE INSERT ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION gl_validate_journal_line_insert();

CREATE OR REPLACE FUNCTION gl_assert_journal_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_line_count INT;
    v_currency_count INT;
    v_debit_sum NUMERIC(38, 0);
    v_credit_sum NUMERIC(38, 0);
BEGIN
    SELECT
        COUNT(*),
        COUNT(DISTINCT currency),
        COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE 0 END), 0)
    INTO v_line_count, v_currency_count, v_debit_sum, v_credit_sum
    FROM journal_lines
    WHERE journal_id = NEW.journal_id;

    IF v_line_count < 2 THEN
        RAISE EXCEPTION 'Journal % is unbalanced: expected at least 2 lines, found %', NEW.journal_id, v_line_count
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_currency_count <> 1 THEN
        RAISE EXCEPTION 'Journal % is unbalanced: mixed currencies (%) not allowed in a single journal', NEW.journal_id, v_currency_count
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    IF v_debit_sum <= 0 OR v_debit_sum <> v_credit_sum THEN
        RAISE EXCEPTION 'Journal % is unbalanced: debit=% credit=%', NEW.journal_id, v_debit_sum, v_credit_sum
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;

    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_journal_entries_assert_balanced ON journal_entries;
CREATE CONSTRAINT TRIGGER trg_journal_entries_assert_balanced
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION gl_assert_journal_balanced();

DROP TRIGGER IF EXISTS trg_journal_lines_assert_balanced ON journal_lines;
CREATE CONSTRAINT TRIGGER trg_journal_lines_assert_balanced
    AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION gl_assert_journal_balanced();

-- Upgrade wallet_balances with derived 3-balance concepts (ledger_balance, hold_amount, available_balance)
ALTER TABLE wallet_balances
    ADD COLUMN IF NOT EXISTS ledger_balance BIGINT,
    ADD COLUMN IF NOT EXISTS hold_amount BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS available_balance BIGINT;

UPDATE wallet_balances
SET ledger_balance = balance,
    available_balance = balance
WHERE ledger_balance IS NULL OR available_balance IS NULL;

ALTER TABLE wallet_balances
    ALTER COLUMN ledger_balance SET NOT NULL,
    ALTER COLUMN available_balance SET NOT NULL;

ALTER TABLE wallet_balances
    ADD CONSTRAINT chk_wallet_balances_ledger_nonneg CHECK (ledger_balance >= 0),
    ADD CONSTRAINT chk_wallet_balances_hold_nonneg CHECK (hold_amount >= 0),
    ADD CONSTRAINT chk_wallet_balances_available_nonneg CHECK (available_balance >= 0),
    ADD CONSTRAINT chk_wallet_balances_three_way CHECK (available_balance = ledger_balance - hold_amount),
    ADD CONSTRAINT chk_wallet_balances_compat CHECK (balance = available_balance);

-- Currency foreign keys across existing banking tables
ALTER TABLE wallet_balances
    ADD CONSTRAINT fk_wallet_balances_currency FOREIGN KEY (currency) REFERENCES currencies(code);
ALTER TABLE transaction_history
    ADD CONSTRAINT fk_transaction_history_currency FOREIGN KEY (currency) REFERENCES currencies(code);
ALTER TABLE daily_reports
    ADD CONSTRAINT fk_daily_reports_currency FOREIGN KEY (currency) REFERENCES currencies(code);
ALTER TABLE transfer_saga_state
    ADD CONSTRAINT fk_transfer_saga_state_currency FOREIGN KEY (currency) REFERENCES currencies(code);
ALTER TABLE deposit_bank_references
    ADD CONSTRAINT fk_deposit_bank_references_currency FOREIGN KEY (currency) REFERENCES currencies(code);
ALTER TABLE mock_bank_transactions
    ADD CONSTRAINT fk_mock_bank_transactions_currency FOREIGN KEY (currency) REFERENCES currencies(code);

-- Production least-privilege role hardening
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'mb_prod_app') THEN
        REVOKE UPDATE, DELETE, TRUNCATE ON TABLE journal_entries, journal_lines FROM mb_prod_app;
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON TABLE currencies, gl_accounts, business_calendar_configs, business_calendar FROM mb_prod_app;
        REVOKE DELETE, TRUNCATE ON TABLE accounting_periods FROM mb_prod_app;
    END IF;
END $$;
