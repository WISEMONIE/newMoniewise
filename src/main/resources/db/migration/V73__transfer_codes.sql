-- One row per transfer a customer asks for. The app gives every transfer its
-- own code; a second request with the same code finds this row and is refused
-- instead of paying again. The row is saved in the same transaction that takes
-- the money, so it exists exactly when the money was taken.
--
-- details  a fingerprint of who, from where, how much and to whom. Never the
--          PIN, a name or an account number.
-- log_id   the transaction_logs row that says what happened to the transfer.
-- closed   the app gave up before the transfer reached us, so a request that
--          arrives late with this code must not be sent.
CREATE TABLE IF NOT EXISTS transfer_codes (
    id         BIGSERIAL   PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    code       VARCHAR(64) NOT NULL,
    details    VARCHAR(64),
    log_id     BIGINT,
    closed     BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP   NOT NULL,
    CONSTRAINT uq_transfer_codes_user_code UNIQUE (user_id, code)
);

CREATE INDEX IF NOT EXISTS idx_transfer_codes_recent ON transfer_codes (user_id, details, created_at);

-- The savings pot a transfer came from, so one that fails later goes back to
-- the right pot.
ALTER TABLE transaction_logs ADD COLUMN IF NOT EXISTS savings_goal_id BIGINT;
