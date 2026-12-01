ALTER TABLE escrow_release_operation
    ADD COLUMN authorization_check_failures integer NOT NULL DEFAULT 0 CHECK (authorization_check_failures >= 0);
-- When the last "stuck pre-dispatch check" alert was logged (StuckOperationAlert: repeated at most once a day).
ALTER TABLE escrow_release_operation ADD COLUMN authorization_check_alerted_at timestamptz;
