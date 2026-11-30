-- An invalid or foreign branch cannot be referenced by a failed scan.
ALTER TABLE scan_failure ALTER COLUMN branch_id DROP NOT NULL;
ALTER TABLE scan_failure ADD COLUMN brand_id bigint REFERENCES brand (user_id);

ALTER TABLE scan_failure DROP CONSTRAINT scan_failure_reason_check;
ALTER TABLE scan_failure ADD CONSTRAINT scan_failure_reason_check
    CHECK (reason IN ('INVALID_TOKEN', 'OFFER_NOT_LIVE', 'OFFER_EXPIRED', 'OUTSIDE_VALID_TIME',
                      'ALREADY_USED', 'PERSON_LIMIT_REACHED', 'WRONG_BRANCH', 'BELOW_MINIMUM',
                      'OFFER_FULL', 'INVALID_BILL'));

-- New rows store a SHA-256 fingerprint in the existing qr_token column.
COMMENT ON COLUMN scan_failure.qr_token IS 'SHA-256 hex fingerprint for new scans; older rows may contain the scanned value';
