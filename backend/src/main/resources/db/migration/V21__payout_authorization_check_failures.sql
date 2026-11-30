ALTER TABLE escrow_release_operation
    ADD COLUMN authorization_check_failures integer NOT NULL DEFAULT 0 CHECK (authorization_check_failures >= 0);
