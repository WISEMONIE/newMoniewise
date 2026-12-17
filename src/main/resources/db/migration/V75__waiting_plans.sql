-- A plan the user has set up but not paid for yet. Nothing is taken from the
-- wallet. When the wallet covers it, the server makes the budget the normal way
-- (WaitingPlanService), even when the app is closed.
CREATE TABLE IF NOT EXISTS waiting_plans (
    id                 BIGSERIAL     PRIMARY KEY,
    user_id            BIGINT        NOT NULL REFERENCES users(id),
    request            JSONB         NOT NULL,
    total_needed       NUMERIC(19,2) NOT NULL,
    status             VARCHAR(20)   NOT NULL DEFAULT 'WAITING',
    started_budget_id  BIGINT,
    last_error         TEXT,
    reminded_at        TIMESTAMP,
    claimed_at         TIMESTAMP,
    created_at         TIMESTAMP     NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMP     NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_waiting_plans_status ON waiting_plans (status);
CREATE INDEX IF NOT EXISTS idx_waiting_plans_user ON waiting_plans (user_id, status);

-- Agreed: a plan can be as small as N500.
UPDATE system_config SET config_value = '500' WHERE config_key = 'budget.min.amount';
