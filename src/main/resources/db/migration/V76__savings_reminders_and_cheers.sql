-- "Remind me to save", the saving streak and "Cheer me on" (SavingsNudgeRules).
-- remind_every NULL keeps the old along-the-way reminders for savings made before this.
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS remind_every VARCHAR(20);
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS remind_day INTEGER;
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS remind_amount NUMERIC(19,2);
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS last_save_reminder_date DATE;
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS cheer_marks VARCHAR(40);
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS cheered_up_to INTEGER NOT NULL DEFAULT 0;
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS streak_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE savings_goals ADD COLUMN IF NOT EXISTS streak_period BIGINT;
CREATE INDEX IF NOT EXISTS idx_transaction_logs_savings_goal ON transaction_logs (savings_goal_id);
