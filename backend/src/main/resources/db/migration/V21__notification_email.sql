-- Email delivery of in-app notifications (UC-F18.1, FR-F18.1, EX-F18.1.1).
-- The notification service emails each PENDING row and retries failures with a growing delay.
-- Rows that existed before this migration are SKIPPED: nobody should receive old events by email.
ALTER TABLE notification
    ADD COLUMN email_status          varchar(10) NOT NULL DEFAULT 'SKIPPED'
        CONSTRAINT notification_email_status_ck CHECK (email_status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    ADD COLUMN email_attempts        integer     NOT NULL DEFAULT 0,
    ADD COLUMN email_next_attempt_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN email_sent_at         timestamptz;

-- From now on every new row waits for its email.
ALTER TABLE notification ALTER COLUMN email_status SET DEFAULT 'PENDING';

CREATE INDEX notification_email_due_idx ON notification (email_next_attempt_at) WHERE email_status = 'PENDING';