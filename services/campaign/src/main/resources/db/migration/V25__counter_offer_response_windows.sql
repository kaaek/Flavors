-- Apply after the reserved V23 and V24 migrations are in the Campaign Flyway chain.
ALTER TABLE campaign
    ADD COLUMN brand_response_deadline timestamptz,
    ADD COLUMN reconfirmation_deadline timestamptz,
    ALTER COLUMN status TYPE varchar(40),
    DROP CONSTRAINT campaign_status_check,
    ADD CONSTRAINT campaign_status_check CHECK (status IN (
        'DRAFT', 'AWAITING_CREATOR_RESPONSE', 'COUNTERED', 'AWAITING_CREATOR_RECONFIRMATION',
        'REJECTED', 'DECLINED', 'EXPIRED', 'AWAITING_PAYMENT', 'ACTIVE', 'PROOF_SUBMITTED',
        'CORRECTIONS_REQUESTED', 'DISPUTED', 'COMPLETED', 'CANCELLED', 'REMOVED'
    ));

ALTER TABLE offer_campaign_status ALTER COLUMN status TYPE varchar(40);

-- Existing counter-offers keep their original cutoff. No campaign changes phase during migration.
UPDATE campaign
SET brand_response_deadline = response_deadline
WHERE status = 'COUNTERED';
