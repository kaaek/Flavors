-- EEC-95 P2b: the columns the money-flow sagas need (docs/EEC-95-money-flow-design.md, section 1.1 and 2).
-- Still one database: campaign, proof and payment now talk through the outbox and inbox (V14) instead of one transaction,
-- but each keeps its own columns. No new campaign status: decisions and money progress live in columns.

-- ---- campaign: what campaign decided, so payment only has to execute ------------------------------------------------
ALTER TABLE campaign
    -- +1 on every status change and every money-intent change. Commands carry it, so payment can drop a stale one.
    ADD COLUMN state_version            bigint      NOT NULL DEFAULT 0,
    -- The charge whose payment activated the campaign (activation is idempotent per charge, and a second paid charge is
    -- refused with OTHER_CHARGE_ACTIVATED).
    ADD COLUMN activated_charge_txn_id  bigint,
    -- Release authorization is irrevocable (design section 1.1, marked with a double dagger): once set, campaign refuses
    -- every transition except COMPLETED.
    ADD COLUMN release_authorized_at    timestamptz,
    ADD COLUMN release_source           varchar(20),
    ADD COLUMN release_review_id        bigint,
    ADD COLUMN release_submission_id    bigint,
    -- The final proof campaign accepted (saga S2): what Timer C and the review decide on, without asking proof or payment.
    ADD COLUMN current_submission_id    bigint,
    ADD COLUMN current_submission_round smallint,
    -- Set once the money is final.
    ADD COLUMN money_outcome            varchar(20),
    ADD CONSTRAINT campaign_release_source_check CHECK (release_source IN ('APPROVAL', 'TIMER_C')),
    ADD CONSTRAINT campaign_release_consistent_check CHECK (
        (release_authorized_at IS NULL) = (release_source IS NULL)
        AND (release_authorized_at IS NULL) = (release_submission_id IS NULL)
        AND (release_source = 'APPROVAL') = (release_review_id IS NOT NULL)),
    ADD CONSTRAINT campaign_money_outcome_check CHECK (money_outcome IN ('RELEASED', 'REFUNDED', 'SPLIT'));

-- The one-time recovery the design calls for (it replaces the old "recover approved reviews" job): campaigns that already
-- have a proof or a release operation get the new columns from them.
UPDATE campaign c
SET current_submission_id = s.id, current_submission_round = s.round
FROM (SELECT DISTINCT ON (campaign_id) id, campaign_id, round
      FROM proof_submission WHERE status = 'SUBMITTED' ORDER BY campaign_id, round DESC) s
WHERE s.campaign_id = c.id;

UPDATE campaign c
SET release_authorized_at = o.authorized_at, release_source = o.authorization_source,
    release_review_id = o.review_id, release_submission_id = o.submission_id,
    state_version = state_version + 1
FROM escrow_release_operation o
JOIN escrow_payment e ON e.id = o.escrow_id
WHERE e.campaign_id = c.id;

UPDATE campaign c
SET activated_charge_txn_id = t.charge_id
FROM (SELECT e.campaign_id, min(t.id) AS charge_id
      FROM escrow_payment e JOIN payment_transaction t ON t.escrow_id = e.id
      WHERE t.type = 'CHARGE' AND t.status = 'SUCCEEDED' AND e.status IN ('HELD', 'FROZEN', 'RELEASED')
      GROUP BY e.campaign_id) t
WHERE t.campaign_id = c.id;

UPDATE campaign SET money_outcome = 'RELEASED' WHERE status = 'COMPLETED' AND release_authorized_at IS NOT NULL;

CREATE INDEX campaign_activated_charge_idx ON campaign (activated_charge_txn_id) WHERE activated_charge_txn_id IS NOT NULL;

-- ---- payment: what payment remembers about campaign's decisions ---------------------------------------------------------
ALTER TABLE escrow_payment
    -- Commands are level-triggered and versioned: payment applies one only when its campaignVersion is higher than this.
    ADD COLUMN last_campaign_version bigint NOT NULL DEFAULT 0;

ALTER TABLE payment_transaction
    -- Campaign's answer to "this charge was paid" (design S1, step 3). Null until asked; written once, never re-asked.
    ADD COLUMN activation_outcome        varchar(20),
    ADD COLUMN activation_refused_reason varchar(40),
    ADD CONSTRAINT payment_transaction_activation_outcome_check CHECK (activation_outcome IN ('ACTIVATED', 'REFUSED')),
    ADD CONSTRAINT payment_transaction_activation_reason_check CHECK (
        (activation_outcome = 'REFUSED') = (activation_refused_reason IS NOT NULL));

-- Charges that were already settled before this migration: held ones were activated, the others were refused.
UPDATE payment_transaction t
SET activation_outcome = CASE WHEN e.status IN ('HELD', 'FROZEN', 'RELEASED') THEN 'ACTIVATED' ELSE 'REFUSED' END,
    activation_refused_reason = CASE WHEN e.status IN ('HELD', 'FROZEN', 'RELEASED') THEN NULL
                                     ELSE 'NOT_AWAITING_PAYMENT' END
FROM escrow_payment e
WHERE e.id = t.escrow_id AND t.type = 'CHARGE' AND t.status = 'SUCCEEDED';
