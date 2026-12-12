-- A BVN that passed the check but that the customer has not yet said is
-- theirs ("Is this you?"). It stays out of users and kyc_profiles until they
-- say yes, so no bank account can open from it and it does not stop the real
-- owner of the BVN from using it. Rows are deleted on yes, on no, and after
-- a day.
CREATE TABLE IF NOT EXISTS bvn_confirmations (
    user_id         BIGINT      PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    confirmation_id VARCHAR(36) NOT NULL,
    bvn             VARCHAR(11) NOT NULL,
    identity        TEXT        NOT NULL,
    created_at      TIMESTAMP   NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_bvn_confirmations_created_at ON bvn_confirmations (created_at);
