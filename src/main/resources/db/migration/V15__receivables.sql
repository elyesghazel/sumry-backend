-- Expected repayments ("Rückzahlung erwartet"): part of an expense that someone else pays back.
--
-- The money a user really spent or earned is the transaction's own amount:
--   expense: amount - reimbursable   (what others owe back for it)
--   income:  amount - repayment      (what of it only paid back such a debt)
-- Both columns are kept in sync by ReceivableService from the tables below; every report
-- sums own_base_amount instead of base_amount. Balances keep using amount.
ALTER TABLE transactions
    ADD COLUMN reimbursable numeric(14, 2) NOT NULL DEFAULT 0,
    ADD COLUMN repayment    numeric(14, 2) NOT NULL DEFAULT 0,
    ADD CONSTRAINT transactions_own_amount_check
        CHECK (reimbursable >= 0 AND repayment >= 0 AND (amount IS NULL OR reimbursable + repayment <= amount));

-- The own amount in the base currency. Equal to base_amount whenever nothing is
-- reimbursed, so untouched rows report exactly what they did before.
ALTER TABLE transactions
    ADD COLUMN own_base_amount numeric(14, 2) GENERATED ALWAYS AS (
        CASE
            WHEN reimbursable = 0 AND repayment = 0 THEN base_amount
            ELSE round((coalesce(amount, 0) - reimbursable - repayment) * fx_rate, 2)
        END
    ) STORED;

CREATE TABLE receivables (
    id             uuid PRIMARY KEY,
    user_id        uuid           NOT NULL REFERENCES users (id),
    transaction_id uuid           NOT NULL REFERENCES transactions (id),
    -- Free text as first typed; person_key (trimmed, lower case) merges "mama" and "Mama".
    person         varchar(100)   NOT NULL,
    person_key     varchar(100)   NOT NULL,
    -- In the currency of the expense's account.
    amount         numeric(14, 2) NOT NULL CHECK (amount > 0),
    note           varchar(500),
    created_at     timestamp(6)   NOT NULL DEFAULT now()
);
CREATE INDEX idx_receivables_user ON receivables (user_id, person_key);
CREATE INDEX idx_receivables_transaction ON receivables (transaction_id);

-- A (partial) payback. transaction_id is the incoming transaction that brought the money;
-- null when it was settled outside Sumry (cash handed over, forgiven).
CREATE TABLE receivable_settlements (
    id             uuid PRIMARY KEY,
    receivable_id  uuid           NOT NULL REFERENCES receivables (id) ON DELETE CASCADE,
    transaction_id uuid REFERENCES transactions (id),
    amount         numeric(14, 2) NOT NULL CHECK (amount > 0),
    date           date           NOT NULL,
    note           varchar(500),
    created_at     timestamp(6)   NOT NULL DEFAULT now()
);
CREATE INDEX idx_receivable_settlements_receivable ON receivable_settlements (receivable_id);
CREATE INDEX idx_receivable_settlements_transaction ON receivable_settlements (transaction_id);

-- "Alaa Ismail is always for Mama": a pattern over the note that marks a share of a new
-- expense as owed by a person.
CREATE TABLE receivable_rules (
    id         uuid PRIMARY KEY,
    user_id    uuid          NOT NULL REFERENCES users (id),
    pattern    varchar(255)  NOT NULL,
    match_type varchar(16)   NOT NULL DEFAULT 'CONTAINS',
    person     varchar(100)  NOT NULL,
    share      numeric(5, 4) NOT NULL DEFAULT 1 CHECK (share > 0 AND share <= 1),
    is_active  boolean       NOT NULL DEFAULT true,
    hits       integer       NOT NULL DEFAULT 0,
    created_at timestamp(6)  NOT NULL DEFAULT now()
);
CREATE INDEX idx_receivable_rules_user ON receivable_rules (user_id) WHERE is_active;

-- Who a payer in a bank note is: "TWINT VON TELEFON-NR. ... BARGELLESI, CLAUDIA" is Mama.
-- Learnt from settlements with an incoming transaction (AUTO) or set by hand (MANUAL);
-- alias is normalised (lower case, letters and digits only, single spaces).
CREATE TABLE receivable_aliases (
    id         uuid PRIMARY KEY,
    user_id    uuid         NOT NULL REFERENCES users (id),
    person_key varchar(100) NOT NULL,
    alias      varchar(100) NOT NULL,
    source     varchar(8)   NOT NULL DEFAULT 'AUTO',
    created_at timestamp(6) NOT NULL DEFAULT now(),
    UNIQUE (user_id, alias)
);
