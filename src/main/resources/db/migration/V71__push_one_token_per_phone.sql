-- One live push token per phone, and at most three phones per customer.
-- Before this, every new token a phone got (reinstall, cleared data, token
-- refresh) was kept active next to the old ones, so one phone could get the
-- same push many times.

-- 1. Same phone (device id): keep only its newest token.
UPDATE user_device_tokens t
SET active = FALSE,
    deactivated_at = now(),
    deactivation_reason = 'REPLACED_ON_DEVICE'
WHERE t.active
  AND t.device_id IS NOT NULL
  AND EXISTS (
      SELECT 1
      FROM user_device_tokens n
      WHERE n.active
        AND n.device_id = t.device_id
        AND n.id <> t.id
        AND (n.last_seen_at > t.last_seen_at
             OR (n.last_seen_at = t.last_seen_at AND n.id > t.id))
  );

-- 2. Same sign-in: keep only its newest token.
UPDATE user_device_tokens t
SET active = FALSE,
    deactivated_at = now(),
    deactivation_reason = 'REPLACED_ON_DEVICE'
WHERE t.active
  AND t.session_id IS NOT NULL
  AND EXISTS (
      SELECT 1
      FROM user_device_tokens n
      WHERE n.active
        AND n.user_id = t.user_id
        AND n.session_id = t.session_id
        AND n.id <> t.id
        AND (n.last_seen_at > t.last_seen_at
             OR (n.last_seen_at = t.last_seen_at AND n.id > t.id))
  );

-- 3. Per customer: keep the newest token always, then up to two more seen in
--    the last 30 days.
WITH ranked AS (
    SELECT id,
           last_seen_at,
           row_number() OVER (PARTITION BY user_id ORDER BY last_seen_at DESC, id DESC) AS rn
    FROM user_device_tokens
    WHERE active
)
UPDATE user_device_tokens t
SET active = FALSE,
    deactivated_at = now(),
    deactivation_reason = 'STALE_OR_OVER_CAP'
FROM ranked r
WHERE t.id = r.id
  AND r.rn > 1
  AND (r.rn > 3 OR r.last_seen_at < now() - INTERVAL '30 days');

CREATE INDEX IF NOT EXISTS idx_user_device_tokens_device_active
    ON user_device_tokens (device_id)
    WHERE active;
