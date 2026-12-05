-- Rollover carried leftovers from the budget's creation and with today's limit, so switching
-- it on, or raising the limit, rewrote the past. Now carry starts when rollover was switched
-- on, and each past period counts with the limit it had.

ALTER TABLE user_budgets ADD COLUMN rollover_since date;

-- Budgets that already roll over start fresh at the beginning of the current period: no
-- surprise carry from before this release.
UPDATE user_budgets
SET rollover_since = CASE period
    WHEN 'DAILY' THEN current_date
    WHEN 'WEEKLY' THEN date_trunc('week', current_date)::date
    WHEN 'YEARLY' THEN date_trunc('year', current_date)::date
    ELSE CASE
        WHEN extract(day FROM current_date) >= least(greatest(start_day, 1), 28)
            THEN date_trunc('month', current_date)::date + (least(greatest(start_day, 1), 28) - 1)
        ELSE (date_trunc('month', current_date) - interval '1 month')::date + (least(greatest(start_day, 1), 28) - 1)
    END
END
WHERE rollover;

-- The limit from valid_from on; a period uses the newest row valid on its last day.
CREATE TABLE budget_limits (
    id         uuid PRIMARY KEY,
    budget_id  uuid           NOT NULL REFERENCES user_budgets (id) ON DELETE CASCADE,
    amount     numeric(14, 2) NOT NULL,
    valid_from date           NOT NULL,
    UNIQUE (budget_id, valid_from)
);

INSERT INTO budget_limits (id, budget_id, amount, valid_from)
SELECT gen_random_uuid(), id, max_amount, created_at::date FROM user_budgets;
