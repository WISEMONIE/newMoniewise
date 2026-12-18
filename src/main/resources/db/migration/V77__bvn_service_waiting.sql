-- People who tried to check a BVN while both BVN services were down. The server
-- tries again by itself and tells them once, by notification and email, when a
-- check works (BvnWaitingService). The BVN and name are wiped the moment they
-- are told, when their check works, or after a week.
CREATE TABLE IF NOT EXISTS bvn_service_waiting (
    user_id       BIGINT       PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    bvn           VARCHAR(11),
    first_name    VARCHAR(120),
    last_name     VARCHAR(120),
    date_of_birth VARCHAR(20),
    created_at    TIMESTAMP    NOT NULL,
    tried_at      TIMESTAMP    NOT NULL,
    told_at       TIMESTAMP,
    email_tries   INTEGER      NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_bvn_service_waiting_tried_at ON bvn_service_waiting (tried_at);
