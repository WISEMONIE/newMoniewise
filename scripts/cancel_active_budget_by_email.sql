-- ============================================================================
-- Cancel (soft-delete) a user's ACTIVE budget, looked up by email.
--
-- Mirrors BudgetService.deleteBudget -> BudgetLifeCycleManager.refundUnusedBudgetBalance
--   1. delete the envelopes' scheduled tasks
--   2. refund each envelope's safe refundable balance (calculateSafeRefundableAmount)
--      as BUDGET_COMPLETION_REFUND logs, then zero the envelopes
--   3. credit the wallet + write the WALLET_DEPOSIT log (WalletService.fundWallet)
--   4. release the budget's fee reserve to the wallet (FeeReserveService.releaseForBudget)
--   5. mark the budget CANCELLED, remaining_amount = 0
-- The creation fee is NOT refunded: the app only refunds it for SCHEDULED budgets.
--
-- Usage (dry run by default - everything is rolled back at the end):
--   psql "$DATABASE_URL" -v email='user@example.com' -f scripts/cancel_active_budget_by_email.sql
-- Apply for real:
--   psql "$DATABASE_URL" -v email='user@example.com' -v dry_run=false -f scripts/cancel_active_budget_by_email.sql
-- If the user has more than one ACTIVE budget, pick one:
--   ... -v budget_id=123
--
-- After a real run the app may show the old wallet balance for up to 30s (Redis TTL).
-- Optional, to refresh instantly: DEL wallet:snapshot:<user_id> total_holdings:<user_id>
-- ============================================================================

\set ON_ERROR_STOP on
\if :{?email}
\else
  \echo 'ERROR: pass the user email with  -v email=someone@example.com'
  \quit
\endif
\if :{?dry_run}
\else
  \set dry_run true
\endif
\if :{?budget_id}
\else
  \set budget_id 0
\endif

BEGIN;

SELECT set_config('cancel.email', :'email', true),
       set_config('cancel.budget_id', :'budget_id', true);

-- ── 1. Resolve user + budget, lock the budget ──────────────────────────────
DO $$
DECLARE
    v_email      TEXT   := lower(trim(current_setting('cancel.email')));
    v_wanted     BIGINT := current_setting('cancel.budget_id')::BIGINT;
    v_user_count INT;
    v_user_id    BIGINT;
    v_budget_id  BIGINT;
    v_count      INT;
    v_status     TEXT;
    v_name       TEXT;
    v_inflight   INT;
BEGIN
    SELECT count(*) INTO v_user_count FROM users WHERE lower(email) = v_email;
    IF v_user_count = 0 THEN
        RAISE EXCEPTION 'No user with email %', v_email;
    ELSIF v_user_count > 1 THEN
        RAISE EXCEPTION '% users share email % - resolve manually', v_user_count, v_email;
    END IF;
    SELECT id INTO v_user_id FROM users WHERE lower(email) = v_email;

    IF v_wanted > 0 THEN
        SELECT id, status, name INTO v_budget_id, v_status, v_name
          FROM budgets WHERE id = v_wanted AND user_id = v_user_id FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Budget % does not belong to user % (%)', v_wanted, v_user_id, v_email;
        END IF;
        IF v_status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Budget % is %, not ACTIVE', v_budget_id, v_status;
        END IF;
    ELSE
        SELECT count(*) INTO v_count FROM budgets WHERE user_id = v_user_id AND status = 'ACTIVE';
        IF v_count = 0 THEN
            RAISE EXCEPTION 'User % (%) has no ACTIVE budget', v_user_id, v_email;
        ELSIF v_count > 1 THEN
            RAISE EXCEPTION 'User % has % ACTIVE budgets (ids: %) - rerun with -v budget_id=<id>',
                v_user_id, v_count,
                (SELECT string_agg(id::TEXT, ', ') FROM budgets WHERE user_id = v_user_id AND status = 'ACTIVE');
        END IF;
        SELECT id, status, name INTO v_budget_id, v_status, v_name
          FROM budgets WHERE user_id = v_user_id AND status = 'ACTIVE' FOR UPDATE;
    END IF;

    -- Refuse while money is in flight: a held VAS spend or a pending/processing
    -- transfer could still settle back into an envelope after we zero it.
    SELECT count(*) INTO v_inflight
      FROM envelopes e
     WHERE e.budget_id = v_budget_id AND COALESCE(e.held_amount, 0) > 0;
    IF v_inflight > 0 THEN
        RAISE EXCEPTION 'Budget % has % envelope(s) with held funds - wait for them to settle', v_budget_id, v_inflight;
    END IF;
    SELECT count(*) INTO v_inflight
      FROM transaction_logs t
     WHERE t.source_envelope_id IN (SELECT id FROM envelopes WHERE budget_id = v_budget_id)
       AND t.status IN ('PENDING', 'PROCESSING');
    IF v_inflight > 0 THEN
        RAISE EXCEPTION 'Budget % has % pending/processing transaction(s) - wait for them to settle', v_budget_id, v_inflight;
    END IF;

    PERFORM set_config('cancel.user_id', v_user_id::TEXT, true);
    PERFORM set_config('cancel.target_budget', v_budget_id::TEXT, true);
    PERFORM set_config('cancel.budget_name', v_name, true);
    RAISE NOTICE 'Cancelling budget % (%) for user % (%)', v_budget_id, v_name, v_user_id, v_email;
END $$;

-- ── 2-5. Refund, release reserve, cancel ───────────────────────────────────
DO $$
DECLARE
    v_user_id      BIGINT := current_setting('cancel.user_id')::BIGINT;
    v_budget_id    BIGINT := current_setting('cancel.target_budget')::BIGINT;
    v_budget_name  TEXT   := current_setting('cancel.budget_name');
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
BEGIN
    PERFORM 1 FROM wallets WHERE user_id = v_user_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'User % has no wallet', v_user_id;
    END IF;

    DELETE FROM scheduled_tasks
     WHERE envelope_id IN (SELECT id FROM envelopes WHERE budget_id = v_budget_id);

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

    -- Fee reserve release (skipped if the feature's tables are absent)
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'fee_reserve_estimates') THEN
        SELECT id, balance INTO v_reserve_id, v_reserve_bal FROM fee_reserves WHERE user_id = v_user_id FOR UPDATE;
        IF FOUND THEN
            SELECT COALESCE(SUM(estimated_total), 0) INTO v_estimate_sum
              FROM fee_reserve_estimates WHERE budget_id = v_budget_id AND active = TRUE;
            UPDATE fee_reserve_estimates SET active = FALSE WHERE budget_id = v_budget_id AND active = TRUE;

            v_release_amt := LEAST(v_estimate_sum, v_reserve_bal);
            IF v_release_amt > 0 THEN
                UPDATE fee_reserves SET balance = balance - v_release_amt, updated_at = v_now WHERE id = v_reserve_id;
                UPDATE wallets SET balance = balance + v_release_amt, updated_at = v_now WHERE user_id = v_user_id;
                INSERT INTO fee_reserve_transactions (fee_reserve_id, type, amount, balance_after, reference, description, created_at)
                VALUES (v_reserve_id, 'RELEASE', v_release_amt, v_reserve_bal - v_release_amt,
                        'budget:' || v_budget_id, format('Budget #%s ended — released to wallet', v_budget_id), v_now);
            ELSE
                v_release_amt := 0;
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

    UPDATE budgets SET status = 'CANCELLED', remaining_amount = 0 WHERE id = v_budget_id;

    RAISE NOTICE 'Envelope refund ₦%, fee reserve released ₦%, total to wallet ₦%',
        v_total_refund, v_release_amt, v_total_refund + v_release_amt;
END $$;

-- ── Verify ─────────────────────────────────────────────────────────────────
SELECT b.id AS budget_id, b.name, b.status, w.user_id, w.balance AS wallet_balance
  FROM budgets b JOIN wallets w ON w.user_id = b.user_id
 WHERE b.id = current_setting('cancel.target_budget')::BIGINT;

\if :dry_run
  ROLLBACK;
  \echo '*** DRY RUN - rolled back. Rerun with -v dry_run=false to apply. ***'
\else
  COMMIT;
  \echo '*** Committed. Now clear Redis: DEL wallet:snapshot:<user_id> total_holdings:<user_id> ***'
\endif
