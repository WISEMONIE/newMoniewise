-- ============================================================================
-- pgAdmin version: cancel (soft-delete) a user's ACTIVE budget, by email.
--
-- HOW TO USE
--   1. Edit the three settings just below (v_email, v_dry_run, v_budget_id).
--   2. Open the Query Tool, paste this whole file, press F5 (Execute).
--   3. Read the "Messages" tab.
--        v_dry_run := TRUE  -> runs everything, then raises "DRY RUN ... rolled back".
--                              That error is expected: it is what undoes the changes.
--        v_dry_run := FALSE -> changes are saved; Messages ends with "DONE".
--
-- Same logic as the psql version (BudgetService.deleteBudget):
--   scheduled tasks deleted, unspent envelope balances refunded to the wallet,
--   fee reserve released, budget marked CANCELLED. Creation fee is NOT refunded
--   (the app only does that for SCHEDULED budgets).
--
-- After a real run the app may show the old wallet balance for up to 30s (Redis TTL).
-- Optional, to refresh instantly: DEL wallet:snapshot:<user_id> total_holdings:<user_id>
-- ============================================================================

DO $$
DECLARE
    -- ┌─────────────────────── EDIT THESE ───────────────────────┐
    v_email     TEXT    := 'user@example.com';   -- the user's email
    v_dry_run   BOOLEAN := TRUE;                 -- FALSE to actually apply
    v_budget_id BIGINT  := NULL;                 -- only needed if they have >1 ACTIVE budget
    -- └──────────────────────────────────────────────────────────┘

    v_user_id      BIGINT;
    v_count        INT;
    v_status       TEXT;
    v_budget_name  TEXT;
    v_now          TIMESTAMP := NOW();
    v_env          RECORD;
    v_stored_avail NUMERIC;
    v_moved_out    NUMERIC;
    v_moved_in     NUMERIC;
    v_left_budget  NUMERIC;
    v_ledger_avail NUMERIC;
    v_refundable   NUMERIC;
    v_total_refund NUMERIC := 0;
    v_reserve_id   BIGINT;
    v_reserve_bal  NUMERIC;
    v_estimate_sum NUMERIC;
    v_release_amt  NUMERIC := 0;
    v_new_est      NUMERIC;
    v_wallet_bal   NUMERIC;
BEGIN
    v_email := lower(trim(v_email));

    -- ── 1. Resolve user ─────────────────────────────────────────────────────
    SELECT count(*) INTO v_count FROM users WHERE lower(email) = v_email;
    IF v_count = 0 THEN
        RAISE EXCEPTION 'No user with email %', v_email;
    ELSIF v_count > 1 THEN
        RAISE EXCEPTION '% users share email % - resolve manually', v_count, v_email;
    END IF;
    SELECT id INTO v_user_id FROM users WHERE lower(email) = v_email;

    -- ── 2. Resolve + lock the budget ────────────────────────────────────────
    IF v_budget_id IS NULL THEN
        SELECT count(*) INTO v_count FROM budgets WHERE user_id = v_user_id AND status = 'ACTIVE';
        IF v_count = 0 THEN
            RAISE EXCEPTION 'User % (%) has no ACTIVE budget', v_user_id, v_email;
        ELSIF v_count > 1 THEN
            RAISE EXCEPTION 'User % has % ACTIVE budgets (ids: %) - set v_budget_id to one of them',
                v_user_id, v_count,
                (SELECT string_agg(id::TEXT, ', ') FROM budgets WHERE user_id = v_user_id AND status = 'ACTIVE');
        END IF;
        SELECT id INTO v_budget_id FROM budgets WHERE user_id = v_user_id AND status = 'ACTIVE';
    END IF;

    SELECT status, name INTO v_status, v_budget_name
      FROM budgets WHERE id = v_budget_id AND user_id = v_user_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Budget % does not belong to user % (%)', v_budget_id, v_user_id, v_email;
    END IF;
    IF v_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Budget % is %, not ACTIVE', v_budget_id, v_status;
    END IF;

    -- ── 3. Refuse while money is in flight ──────────────────────────────────
    SELECT count(*) INTO v_count FROM envelopes
     WHERE budget_id = v_budget_id AND COALESCE(held_amount, 0) > 0;
    IF v_count > 0 THEN
        RAISE EXCEPTION 'Budget % has % envelope(s) with held funds - wait for them to settle', v_budget_id, v_count;
    END IF;
    SELECT count(*) INTO v_count FROM transaction_logs
     WHERE source_envelope_id IN (SELECT id FROM envelopes WHERE budget_id = v_budget_id)
       AND status IN ('PENDING', 'PROCESSING');
    IF v_count > 0 THEN
        RAISE EXCEPTION 'Budget % has % pending/processing transaction(s) - wait for them to settle', v_budget_id, v_count;
    END IF;

    RAISE NOTICE 'Cancelling budget % (%) for user % (%)', v_budget_id, v_budget_name, v_user_id, v_email;

    PERFORM 1 FROM wallets WHERE user_id = v_user_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'User % has no wallet', v_user_id;
    END IF;

    -- ── 4. Stop scheduled releases ──────────────────────────────────────────
    DELETE FROM scheduled_tasks
     WHERE envelope_id IN (SELECT id FROM envelopes WHERE budget_id = v_budget_id);

    -- ── 5. Refund each envelope (calculateSafeRefundableAmount) ─────────────
    FOR v_env IN
        SELECT id, name, total_remaining_amount, held_amount, amount
          FROM envelopes WHERE budget_id = v_budget_id FOR UPDATE
    LOOP
        v_stored_avail := GREATEST(0, COALESCE(v_env.total_remaining_amount, 0) - COALESCE(v_env.held_amount, 0));

        SELECT COALESCE(SUM(ABS(amount)), 0) INTO v_moved_out FROM transaction_logs
         WHERE source_envelope_id = v_env.id AND transaction_type = 'ENVELOPE_TO_ENVELOPE'
           AND status IN ('COMPLETED', 'PROCESSING', 'PENDING');
        SELECT COALESCE(SUM(ABS(amount)), 0) INTO v_moved_in FROM transaction_logs
         WHERE target_envelope_id = v_env.id AND transaction_type = 'ENVELOPE_TO_ENVELOPE'
           AND status IN ('COMPLETED', 'PROCESSING', 'PENDING');
        SELECT COALESCE(SUM(ABS(amount)), 0) INTO v_left_budget FROM transaction_logs
         WHERE source_envelope_id = v_env.id AND transaction_type IN ('ENVELOPE_TO_EXTERNAL', 'ENVELOPE_TO_USER')
           AND status IN ('COMPLETED', 'PROCESSING', 'PENDING');

        v_ledger_avail := GREATEST(0, COALESCE(v_env.amount, 0) + v_moved_in - v_moved_out - v_left_budget);
        v_refundable   := LEAST(v_stored_avail, v_ledger_avail);

        RAISE NOTICE 'Envelope % (%): stored=%, ledger=%, refund=%',
            v_env.id, v_env.name, v_stored_avail, v_ledger_avail, v_refundable;

        IF v_refundable > 0 THEN
            INSERT INTO transaction_logs (user_id, budget_id, source_envelope_id, amount,
                                          transaction_type, status, created_at, reference, description)
            VALUES (v_user_id, v_budget_id, v_env.id, v_refundable,
                    'BUDGET_COMPLETION_REFUND', 'COMPLETED', v_now,
                    'MW-REF-' || gen_random_uuid(),
                    'Unused envelope balance refunded on budget deletion');
            v_total_refund := v_total_refund + v_refundable;
        END IF;
    END LOOP;

    UPDATE envelopes
       SET remaining_amount = 0, total_remaining_amount = 0, held_amount = 0,
           next_disbursement_at = NULL, has_matured = TRUE
     WHERE budget_id = v_budget_id;

    -- ── 6. Credit wallet + deposit log (WalletService.fundWallet) ───────────
    IF v_total_refund > 0 THEN
        UPDATE wallets
           SET balance = balance + v_total_refund, updated_at = v_now, last_balance_sync_at = v_now
         WHERE user_id = v_user_id;
        INSERT INTO transaction_logs (user_id, amount, fee, transaction_type, status, created_at, reference, description)
        VALUES (v_user_id, v_total_refund, 0, 'WALLET_DEPOSIT', 'COMPLETED', v_now,
                'INT-' || (extract(epoch FROM clock_timestamp()) * 1000)::BIGINT || '-' || v_user_id,
                format('Refund of ₦%s from deleted budget: %s | Gross: ₦%s',
                       to_char(v_total_refund, 'FM999,999,999,990.00'), v_budget_name, v_total_refund));
    END IF;

    -- ── 7. Release fee reserve (FeeReserveService.releaseForBudget) ─────────
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'fee_reserve_estimates') THEN
        SELECT id, balance INTO v_reserve_id, v_reserve_bal FROM fee_reserves WHERE user_id = v_user_id FOR UPDATE;
        IF FOUND THEN
            SELECT COALESCE(SUM(estimated_total), 0) INTO v_estimate_sum
              FROM fee_reserve_estimates WHERE budget_id = v_budget_id AND active = TRUE;
            UPDATE fee_reserve_estimates SET active = FALSE WHERE budget_id = v_budget_id AND active = TRUE;

            v_release_amt := GREATEST(0, LEAST(v_estimate_sum, v_reserve_bal));
            IF v_release_amt > 0 THEN
                UPDATE fee_reserves SET balance = balance - v_release_amt, updated_at = v_now WHERE id = v_reserve_id;
                UPDATE wallets SET balance = balance + v_release_amt, updated_at = v_now WHERE user_id = v_user_id;
                INSERT INTO fee_reserve_transactions (fee_reserve_id, type, amount, balance_after, reference, description, created_at)
                VALUES (v_reserve_id, 'RELEASE', v_release_amt, v_reserve_bal - v_release_amt,
                        'budget:' || v_budget_id, format('Budget #%s ended — released to wallet', v_budget_id), v_now);
            END IF;

            SELECT COALESCE(SUM(estimated_total), 0) INTO v_new_est
              FROM fee_reserve_estimates WHERE fee_reserve_id = v_reserve_id AND active = TRUE;
            UPDATE fee_reserves
               SET estimated_total_fees = v_new_est,
                   shortfall = GREATEST(0, v_new_est - (v_reserve_bal - v_release_amt)),
                   updated_at = v_now
             WHERE id = v_reserve_id;
        END IF;
    END IF;

    -- ── 8. Cancel the budget ────────────────────────────────────────────────
    UPDATE budgets SET status = 'CANCELLED', remaining_amount = 0 WHERE id = v_budget_id;

    SELECT balance INTO v_wallet_bal FROM wallets WHERE user_id = v_user_id;
    RAISE NOTICE 'Envelope refund ₦%, fee reserve released ₦%, total to wallet ₦%. New wallet balance ₦%',
        v_total_refund, v_release_amt, v_total_refund + v_release_amt, v_wallet_bal;

    IF v_dry_run THEN
        RAISE EXCEPTION 'DRY RUN - everything above was rolled back. Set v_dry_run := FALSE to apply.';
    END IF;

    RAISE NOTICE 'DONE - budget % cancelled. Now clear Redis: DEL wallet:snapshot:% total_holdings:%',
        v_budget_id, v_user_id, v_user_id;
END $$;
