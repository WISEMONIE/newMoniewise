-- ============================================================================
-- pgAdmin: delete ONE user for good, with everything linked to them.
-- Only for someone who has NOT verified a BVN and has never had money here.
--
-- HOW TO USE
--   1. Type the user's email in v_email below.
--   2. Open the Query Tool, paste this whole file, press F5, read "Messages".
--        v_dry_run := TRUE  -> shows what would go, then undoes everything.
--                              It ends with a red "DRY RUN" error. That is
--                              expected: it is what undoes the changes.
--        v_dry_run := FALSE -> really deletes. Messages ends with "DONE".
--   3. Take a backup first. There is NO UNDO after a real run.
--
-- IT STOPS, AND CHANGES NOTHING, IF THE PERSON
--   - has a BVN saved or verified, or a bank account number
--   - has money, or any record of money (transfers, savings, fees, holds...)
--   - is not an ordinary user (for example an admin)
--   - shares the email with another row (then set v_user_id)
--
-- Everything happens in one go: if any step fails, nothing is deleted.
-- A BVN they typed but never confirmed ("Is this you?") is deleted too.
-- A profile picture kept in file storage is not in the database, so it stays.
-- ============================================================================

DO $$
DECLARE
    -- ┌─────────────────────── EDIT THESE ───────────────────────┐
    v_email    TEXT    := 'user@example.com';  -- the user's email
    v_dry_run  BOOLEAN := TRUE;                -- FALSE to really delete
    v_user_id  BIGINT  := NULL;                -- only if two rows share the email
    -- └──────────────────────────────────────────────────────────┘

    v_count     BIGINT;
    v_role      TEXT;
    v_bvn       TEXT;
    v_why       TEXT := '';
    v_where     TEXT;
    v_budgets   TEXT[];
    v_envelopes TEXT[];
    v_wallets   TEXT[];
    v_reserves  TEXT[];
    v_total     BIGINT := 0;
    v_left      INT;
    v_before    INT;
    v_blocked   TEXT;
    r           RECORD;
BEGIN
    v_email := lower(trim(v_email));

    -- ── 1. Find exactly one person, and hold their row ──────────────────────
    SELECT count(*) INTO v_count FROM users
     WHERE lower(trim(email)) = v_email AND (v_user_id IS NULL OR id = v_user_id);
    IF v_count = 0 THEN
        RAISE EXCEPTION 'No user with that email%. Nothing was changed.',
            CASE WHEN v_user_id IS NULL THEN '' ELSE ' and id ' || v_user_id END;
    ELSIF v_count > 1 THEN
        RAISE EXCEPTION '% users share that email (ids: %). Set v_user_id to the one to delete. Nothing was changed.',
            v_count, (SELECT string_agg(id::TEXT, ', ' ORDER BY id) FROM users WHERE lower(trim(email)) = v_email);
    END IF;
    SELECT id, role::TEXT, bvn INTO v_user_id, v_role, v_bvn FROM users
     WHERE lower(trim(email)) = v_email AND (v_user_id IS NULL OR id = v_user_id) FOR UPDATE;

    -- ── 2. Stop if this is not a person this script is for ──────────────────
    IF v_role IS DISTINCT FROM 'USER' THEN
        v_why := v_why || E'\n  - their role is ' || coalesce(v_role, 'not set');
    END IF;
    IF coalesce(trim(v_bvn), '') <> '' THEN
        v_why := v_why || E'\n  - they have a BVN';
    END IF;
    IF EXISTS (SELECT 1 FROM kyc_profiles WHERE user_id = v_user_id
                AND (bvn_verified OR coalesce(trim(bvn), '') <> '')) THEN
        v_why := v_why || E'\n  - their identity record has a BVN';
    END IF;
    IF EXISTS (SELECT 1 FROM wallets WHERE user_id = v_user_id
                AND (coalesce(trim(account_number), '') <> ''
                  OR coalesce(trim(provider_wallet_ref), '') <> '')) THEN
        v_why := v_why || E'\n  - they have a bank account number';
    END IF;
    IF EXISTS (SELECT 1 FROM wallets WHERE user_id = v_user_id AND coalesce(balance, 0) <> 0) THEN
        v_why := v_why || E'\n  - their wallet is not empty';
    END IF;
    IF EXISTS (SELECT 1 FROM fee_reserves WHERE user_id = v_user_id AND coalesce(balance, 0) <> 0) THEN
        v_why := v_why || E'\n  - they have money set aside for fees';
    END IF;
    IF EXISTS (SELECT 1 FROM envelopes e JOIN budgets b ON b.id = e.budget_id
                WHERE b.user_id = v_user_id
                  AND (coalesce(e.remaining_amount, 0) <> 0 OR coalesce(e.total_remaining_amount, 0) <> 0)) THEN
        v_why := v_why || E'\n  - they have money in a budget';
    END IF;
    IF EXISTS (SELECT 1 FROM referral_rewards WHERE referred_user_id = v_user_id AND status <> 'PENDING') THEN
        v_why := v_why || E'\n  - someone earned a referral reward for inviting them';
    END IF;
    -- Any row here means money has moved, or was meant to. Those records must be kept.
    FOR r IN
        SELECT c.table_name, c.column_name
          FROM information_schema.columns c
         WHERE c.table_schema = 'public'
           AND c.table_name IN ('transaction_logs', 'transaction_requests', 'withdrawals', 'savings_goals',
                                'revenue_logs', 'aml_holds', 'aml_inflows', 'vas_payables',
                                'payeelord_vas_transactions', 'transfer_codes', 'admin_budget_cancellations')
           AND c.column_name IN ('user_id', 'counterparty_user_id')
         ORDER BY 1, 2
    LOOP
        EXECUTE format('SELECT count(*) FROM public.%I WHERE %I::TEXT = $1', r.table_name, r.column_name)
           INTO v_count USING v_user_id::TEXT;
        IF v_count > 0 THEN
            v_why := v_why || format(E'\n  - %s row(s) about them in %s', v_count, r.table_name);
        END IF;
    END LOOP;
    IF v_why <> '' THEN
        RAISE EXCEPTION E'User % cannot be deleted with this script:%\nNothing was changed.', v_user_id, v_why;
    END IF;

    -- ── 3. List every table and column that points to them ──────────────────
    SELECT coalesce(array_agg(id::TEXT), '{}') INTO v_budgets   FROM budgets      WHERE user_id = v_user_id;
    SELECT coalesce(array_agg(id::TEXT), '{}') INTO v_envelopes FROM envelopes    WHERE budget_id::TEXT = ANY (v_budgets);
    SELECT coalesce(array_agg(id::TEXT), '{}') INTO v_wallets   FROM wallets      WHERE user_id = v_user_id;
    SELECT coalesce(array_agg(id::TEXT), '{}') INTO v_reserves  FROM fee_reserves WHERE user_id = v_user_id;

    DROP TABLE IF EXISTS pg_temp.to_delete;
    CREATE TEMP TABLE to_delete (tab TEXT, cond TEXT, done BOOLEAN DEFAULT FALSE) ON COMMIT DROP;

    INSERT INTO to_delete (tab, cond)
    SELECT c.table_name, format('%I::TEXT = ANY (%L::TEXT[])', c.column_name,
           CASE WHEN c.column_name LIKE '%user_id'     THEN ARRAY[v_user_id::TEXT]
                WHEN c.column_name LIKE '%budget_id'   THEN v_budgets
                WHEN c.column_name LIKE '%envelope_id' THEN v_envelopes
                WHEN c.column_name = 'wallet_id'       THEN v_wallets
                ELSE v_reserves END)
      FROM information_schema.columns c
      JOIN information_schema.tables t
        ON t.table_schema = c.table_schema AND t.table_name = c.table_name AND t.table_type = 'BASE TABLE'
     WHERE c.table_schema = 'public'
       AND c.table_name NOT IN ('users', 'admin_broadcasts')
       AND (c.column_name IN ('user_id', 'beneficiary_user_id', 'referrer_user_id', 'referred_user_id',
                              'wallet_id', 'fee_reserve_id')
         OR c.column_name LIKE '%budget_id' OR c.column_name LIKE '%envelope_id');

    -- Codes for a forgotten password or PIN are kept by email.
    INSERT INTO to_delete (tab, cond)
    SELECT c.table_name, format('lower(trim(email)) = %L', v_email)
      FROM information_schema.columns c
     WHERE c.table_schema = 'public' AND c.column_name = 'email'
       AND c.table_name IN ('password_resets', 'transaction_pin_resets')
       -- another row with the same email may still need its codes
       AND NOT EXISTS (SELECT 1 FROM users WHERE lower(trim(email)) = v_email AND id <> v_user_id);

    -- ── 4. Delete. Some rows wait for others to go first, so go round again ─
    LOOP
        SELECT count(*) INTO v_before FROM to_delete WHERE NOT done;
        EXIT WHEN v_before = 0;
        FOR r IN SELECT ctid AS row_id, tab, cond FROM to_delete WHERE NOT done ORDER BY tab, cond LOOP
            BEGIN
                EXECUTE format('DELETE FROM public.%I WHERE %s', r.tab, r.cond);
                GET DIAGNOSTICS v_count = ROW_COUNT;
                IF v_count > 0 THEN
                    RAISE NOTICE '  % row(s) from %', v_count, r.tab;
                    v_total := v_total + v_count;
                END IF;
                UPDATE to_delete SET done = TRUE WHERE ctid = r.row_id;
            EXCEPTION WHEN foreign_key_violation THEN
                GET STACKED DIAGNOSTICS v_blocked = MESSAGE_TEXT;
            END;
        END LOOP;
        SELECT count(*) INTO v_left FROM to_delete WHERE NOT done;
        IF v_left = v_before THEN
            RAISE EXCEPTION 'Stopped: %. Nothing was changed.', v_blocked;
        END IF;
    END LOOP;

    -- People they invited stay. They just no longer point to this person.
    UPDATE users SET referred_by_user_id = NULL WHERE referred_by_user_id = v_user_id;
    GET DIAGNOSTICS v_count = ROW_COUNT;
    IF v_count > 0 THEN
        RAISE NOTICE '  % invited user(s) kept, their link to this person removed', v_count;
    END IF;

    DELETE FROM users WHERE id = v_user_id;
    GET DIAGNOSTICS v_count = ROW_COUNT;
    IF v_count <> 1 THEN
        RAISE EXCEPTION 'Expected to delete 1 user, got %. Nothing was changed.', v_count;
    END IF;

    -- ── 5. Look again: nothing may still point to them ──────────────────────
    FOR r IN SELECT tab, cond FROM to_delete LOOP
        EXECUTE format('SELECT count(*) FROM public.%I WHERE %s', r.tab, r.cond) INTO v_count;
        IF v_count > 0 THEN
            RAISE EXCEPTION 'Stopped: % still has % row(s) about them. Nothing was changed.', r.tab, v_count;
        END IF;
    END LOOP;

    IF v_dry_run THEN
        RAISE EXCEPTION 'DRY RUN: user % and % linked row(s) would be deleted. Everything was put back. Set v_dry_run := FALSE to really delete.',
            v_user_id, v_total;
    END IF;
    RAISE NOTICE 'DONE: user % and % linked row(s) are deleted.', v_user_id, v_total;
END $$;
