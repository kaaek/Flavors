-- Offer owns this projection. Bootstrap existing campaigns once while both services share PostgreSQL.
-- There are no foreign keys to campaign, and the storefront reads only this table for campaign eligibility.
CREATE TABLE offer_campaign_status (
    campaign_id      bigint      PRIMARY KEY,
    brand_id         bigint      NOT NULL,
    creator_id       bigint,
    status           varchar(30) NOT NULL,
    campaign_version bigint      NOT NULL,
    changed_at       timestamptz NOT NULL
);

CREATE INDEX offer_campaign_status_live_creator_idx ON offer_campaign_status (creator_id) WHERE status = 'ACTIVE';

INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
SELECT id, brand_id, creator_id, status, state_version, updated_at
FROM campaign;
