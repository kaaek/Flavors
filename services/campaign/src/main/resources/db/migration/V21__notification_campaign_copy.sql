-- The notification service owns these two tables (EEC-107). No foreign keys to other services' tables.

-- Its copy of each campaign: who to tell and what the campaign is called. campaign.status-changed keeps it current;
-- an older or repeated event never overwrites a newer row. Bootstrapped once from campaign while the services share
-- PostgreSQL, like offer_campaign_status (V17). EEC-59 reuses it for the other campaign notifications.
CREATE TABLE notification_campaign (
    campaign_id      bigint       PRIMARY KEY,
    brand_id         bigint       NOT NULL,
    creator_id       bigint,
    name             varchar(150) NOT NULL,
    campaign_version bigint       NOT NULL
);

INSERT INTO notification_campaign (campaign_id, brand_id, creator_id, name, campaign_version)
SELECT id, brand_id, creator_id, name, state_version
FROM campaign;

-- One row per escrow whose "payment held" notifications were written, so repairs and redeliveries of
-- payment.escrow-held write them once. Escrows held before EEC-107 already have them: payment wrote them itself.
CREATE TABLE notification_escrow_held (
    escrow_id   bigint      PRIMARY KEY,
    campaign_id bigint      NOT NULL,
    notified_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO notification_escrow_held (escrow_id, campaign_id, notified_at)
SELECT id, campaign_id, held_at
FROM escrow_payment
WHERE held_at IS NOT NULL;
