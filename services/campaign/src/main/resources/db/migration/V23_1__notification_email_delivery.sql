-- Flyway 23.1 follows the unchanged V23 and precedes the reserved V24 and V25.
ALTER TABLE notification
    DROP CONSTRAINT notification_email_status_ck,
    ADD CONSTRAINT notification_email_status_ck
        CHECK (email_status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED', 'UNRESOLVED')),
    ADD COLUMN email_delivery_key text,
    ADD COLUMN email_delivery_payload jsonb,
    ADD COLUMN email_first_attempt_at timestamptz,
    ADD COLUMN email_lease_token uuid,
    ADD COLUMN email_lease_until timestamptz,
    ADD COLUMN email_ambiguous boolean NOT NULL DEFAULT false;

-- Earlier workers had no provider idempotency key. Previously attempted pending mail needs manual reconciliation.
UPDATE notification SET email_status = 'UNRESOLVED'
WHERE email_status = 'PENDING' AND email_attempts > 0;
