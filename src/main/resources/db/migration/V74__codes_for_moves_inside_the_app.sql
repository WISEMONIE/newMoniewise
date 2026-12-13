-- Money that moves inside the app (savings, budgets, envelopes) uses the same
-- codes as transfers. No bank is asked, so such a move is finished the moment
-- its row is saved: done is TRUE. A transfer keeps FALSE, because its log_id
-- says what happened.
ALTER TABLE transfer_codes ADD COLUMN IF NOT EXISTS done BOOLEAN NOT NULL DEFAULT FALSE;
