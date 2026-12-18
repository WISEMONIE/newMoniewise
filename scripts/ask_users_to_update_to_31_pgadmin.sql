-- ============================================================================
-- Ask Android users to update Wisemonie to version 31 (1.0.0+31).
--
-- WHEN TO RUN
--   Only after Google has approved version 31 and the Play Store offers it to
--   everyone. Run it earlier and people are told to get an update that is not
--   there yet.
--
-- HOW TO USE
--   Open the Query Tool in pgAdmin, paste this whole file, press F5.
--   It takes effect within 30 seconds. No restart is needed.
--
-- WHAT PEOPLE SEE
--   Everyone below version 31 sees "Update available", at most once a day,
--   with a button that opens the update. They can still close it and carry on.
--   It also corrects the Play Store link, which pointed to a page that does
--   not exist.
--
-- To FORCE the update, or to UNDO it, see the parts at the bottom.
-- ============================================================================

BEGIN;

INSERT INTO system_config (config_key, config_value) VALUES
    ('app.update.enabled',                'true'),
    ('app.update.android.latest_version', '1.0.0'),
    ('app.update.android.latest_build',   '31'),
    ('app.update.android.store_url',      'https://play.google.com/store/apps/details?id=com.wisemonie'),
    ('app.update.optional_title',         'Update available'),
    ('app.update.optional_message',       'A new version of Wisemonie is ready, with a clearer home screen and a faster, steadier app. Update now to get it.')
ON CONFLICT (config_key) DO UPDATE SET config_value = EXCLUDED.config_value;

COMMIT;

-- Shows the settings as they are now.
SELECT config_key, config_value, updated_at
FROM system_config
WHERE config_key = 'app.update.enabled'
   OR config_key LIKE 'app.update.android.%'
   OR config_key LIKE 'app.update.optional_%'
ORDER BY config_key;


-- ============================================================================
-- FORCE THE UPDATE (optional, use with care)
--   People below version 31 cannot open the app until they update. That also
--   keeps them from their money, so wait until most people have updated.
--   To use it: remove the /* and */ lines, select this part only, press F5.
-- ============================================================================
/*
INSERT INTO system_config (config_key, config_value) VALUES
    ('app.update.android.min_version', '1.0.0'),
    ('app.update.android.min_build',   '31'),
    ('app.update.required_title',      'Please update Wisemonie'),
    ('app.update.required_message',    'This version is no longer supported. Update to carry on. Your money and budgets stay exactly as they are.')
ON CONFLICT (config_key) DO UPDATE SET config_value = EXCLUDED.config_value;
*/


-- ============================================================================
-- UNDO
--   Nobody is asked to update any more, except people below version 17, who
--   already had to. The corrected Play Store link stays.
-- ============================================================================
/*
UPDATE system_config SET config_value = '29' WHERE config_key = 'app.update.android.latest_build';
UPDATE system_config SET config_value = '17' WHERE config_key = 'app.update.android.min_build';
*/
