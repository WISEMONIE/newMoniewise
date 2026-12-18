-- ============================================================================
-- The "What's new" message: the new jars and the new Monnie.
--
-- WHEN TO RUN
--   Before the app update that brings this message back. Each person sees the
--   message once. Those who see it before this has run miss the new Monnie.
--
-- HOW TO USE
--   Open the Query Tool in pgAdmin, paste this whole file, press F5.
--   It takes effect within 30 seconds. No restart is needed.
--   It is safe to run again, also if you ran the version without Monnie.
-- ============================================================================

BEGIN;

INSERT INTO system_config (config_key, config_value) VALUES
    ('app.whats_new.title', 'What''s new in Wisemonie'),
    ('app.whats_new.items', '[
  {"title": "New balance card", "body": "four jars show your money in budgets, savings, available and for fees."},
  {"title": "Meet the new Monnie", "body": "your money helper is now a friendly robot on your home screen."},
  {"title": "Fees ready in time", "body": "with a running budget, your next transaction fee is set aside when you have enough available."},
  {"title": "Faster and steadier", "body": "home opens quicker, even on a slow network."}
]')
ON CONFLICT (config_key) DO UPDATE SET config_value = EXCLUDED.config_value;

COMMIT;

-- Shows the message as it is now. It should list four rows.
SELECT item ->> 'title' AS title, item ->> 'body' AS body
FROM system_config, json_array_elements(config_value::json) AS item
WHERE config_key = 'app.whats_new.items';


-- ============================================================================
-- UNDO: puts the old text back. Select the lines between /* and */, press F5.
-- ============================================================================
/*
UPDATE system_config SET config_value = '[
  {"title": "Budget Templates", "body": "save your envelope setup and reuse it anytime."},
  {"title": "Auto Envelope Transfer", "body": "automatically send released envelope money to your chosen bank account."},
  {"title": "Stability improvements", "body": "budgets, envelopes, and transfers are smoother now."}
]' WHERE config_key = 'app.whats_new.items';
*/
