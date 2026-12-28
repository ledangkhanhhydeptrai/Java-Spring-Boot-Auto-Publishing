-- No guessed attribution for existing accounts. Only a newly verified OAuth grant sets this column.
ALTER TABLE social_accounts ADD COLUMN threads_oauth_app_id VARCHAR(64),
    ADD COLUMN threads_oauth_grant_started_at TIMESTAMPTZ;
ALTER TABLE social_accounts ADD CONSTRAINT chk_threads_oauth_app_id
    CHECK ((threads_oauth_app_id IS NULL AND threads_oauth_grant_started_at IS NULL) OR
        (platform='THREADS' AND threads_oauth_app_id IS NOT NULL
         AND threads_oauth_app_id ~ '^[0-9]{1,64}$' AND threads_oauth_grant_started_at IS NOT NULL));
CREATE INDEX threads_oauth_subject_idx ON social_accounts(threads_oauth_app_id,external_account_id)
    WHERE platform='THREADS' AND threads_oauth_app_id IS NOT NULL;

-- Requests retain only the signed subject identifier required for review, not raw signed_request or tokens.
CREATE TABLE threads_privacy_requests (
    confirmation_code UUID PRIMARY KEY,
    app_id VARCHAR(64) NOT NULL CHECK (app_id ~ '^[0-9]{1,64}$'),
    external_user_id VARCHAR(255) NOT NULL CHECK (external_user_id ~ '^[0-9]{1,255}$'),
    event_kind VARCHAR(20) NOT NULL CHECK(event_kind IN ('DEAUTHORIZE','DATA_DELETION')),
    fingerprint CHAR(64) NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    outcome VARCHAR(40) NOT NULL CHECK(outcome IN ('REVIEW_REQUIRED','TOKEN_REVOKED')),
    disconnected_count INTEGER NOT NULL DEFAULT 0 CHECK(disconnected_count>=0),
    UNIQUE(app_id,event_kind,fingerprint)
);
CREATE INDEX threads_privacy_subject_idx ON threads_privacy_requests(app_id,external_user_id,event_kind,issued_at);
