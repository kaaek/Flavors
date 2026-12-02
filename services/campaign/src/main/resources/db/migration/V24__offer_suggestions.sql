-- Offer owns these rows. Campaign owns the shared-schema migration.
-- Deploy only after EEC-59's V23 is in the Campaign Flyway migration chain.
CREATE TABLE offer_suggestion (
    campaign_id bigint PRIMARY KEY,
    creator_id bigint NOT NULL,
    suggestion_text varchar(1000) NOT NULL CHECK (char_length(suggestion_text) > 0),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);
