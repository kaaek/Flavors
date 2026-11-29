-- EEC-54: resolve a campaign dispute (UC-F8.1). docs/EEC-95-money-flow-design.md sections 1.3, 1.4 and S5/S8.
-- V5 already has `dispute` and `dispute_evidence`; this adds what the settlement needs. Never edit this file once merged.

-- ---- campaign side: when the money of a decided dispute was final ---------------------------------------------------
ALTER TABLE dispute
    -- Set when payment reports that both halves of the split are confirmed (payment.dispute-settled). Null while the
    -- decision is still being executed. Campaign refuses cancel and removal of a DISPUTED campaign until it is set.
    ADD COLUMN settled_at timestamptz,
    -- The brand's rejecting review, or null for a dispute that a cancellation opened.
    ADD COLUMN review_id bigint REFERENCES proof_review (id),
    ADD COLUMN opened_by bigint REFERENCES app_user (id),
    ADD CONSTRAINT dispute_settled_after_decision_check CHECK (settled_at IS NULL OR status = 'DECIDED');

-- ---- payment side: a dispute decision is a third way to authorize a release -----------------------------------------
-- The share the creator gets (amount x percent) goes through the same payout operation as a full release, so the
-- 15% fee CHECK of V10 (fee = round(original x 15 / 100)) holds as it is: `original_amount_cents` is the creator's share
-- and the fee applies to the share only (FR-F8.5).
DO $$
DECLARE
    c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint
             WHERE conrelid = 'escrow_release_operation'::regclass AND contype = 'c'
               AND pg_get_constraintdef(oid) LIKE '%authorization_source%'
    LOOP
        EXECUTE format('ALTER TABLE escrow_release_operation DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE escrow_release_operation
    ADD COLUMN dispute_id bigint UNIQUE REFERENCES dispute (id),
    -- A dispute that a cancellation opened may have no proof at all.
    ALTER COLUMN submission_id DROP NOT NULL,
    ADD CONSTRAINT escrow_release_source_check
        CHECK (authorization_source IN ('APPROVAL', 'TIMER_C', 'DISPUTE_DECISION')),
    ADD CONSTRAINT escrow_release_identity_check CHECK (
        (authorization_source = 'APPROVAL' AND review_id IS NOT NULL AND submission_id IS NOT NULL
            AND dispute_id IS NULL)
        OR (authorization_source = 'TIMER_C' AND review_id IS NULL AND submission_id IS NOT NULL
            AND dispute_id IS NULL)
        OR (authorization_source = 'DISPUTE_DECISION' AND review_id IS NULL AND submission_id IS NULL
            AND dispute_id IS NOT NULL));

-- V10's guard, with the dispute identity as immutable as the rest of the authorization. Everything else is unchanged.
CREATE OR REPLACE FUNCTION guard_escrow_release_operation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'AUTHORIZED' OR NEW.payout_provider IS NOT NULL
            OR NEW.payment_transaction_id IS NOT NULL OR NEW.provider_ref IS NOT NULL
            OR NEW.submitted_at IS NOT NULL OR NEW.confirmed_at IS NOT NULL
            OR NEW.dispatch_attempts <> 0 OR NEW.query_attempts <> 0
            OR NEW.last_attempt_at IS NOT NULL OR NEW.lease_token IS NOT NULL THEN
            RAISE EXCEPTION 'A release operation must start authorized and undispatched' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF ROW(NEW.escrow_id, NEW.submission_id, NEW.review_id, NEW.dispute_id, NEW.authorization_source,
           NEW.original_amount_cents, NEW.fee_cents, NEW.creator_net_cents, NEW.currency,
           NEW.operation_key, NEW.authorized_at, NEW.created_at)
        IS DISTINCT FROM
       ROW(OLD.escrow_id, OLD.submission_id, OLD.review_id, OLD.dispute_id, OLD.authorization_source,
           OLD.original_amount_cents, OLD.fee_cents, OLD.creator_net_cents, OLD.currency,
           OLD.operation_key, OLD.authorized_at, OLD.created_at) THEN
        RAISE EXCEPTION 'Release authorization and amounts are immutable' USING ERRCODE = '23514';
    END IF;
    IF (OLD.payout_provider IS NOT NULL AND
        ROW(NEW.payout_provider, NEW.destination_ref, NEW.payment_transaction_id)
        IS DISTINCT FROM ROW(OLD.payout_provider, OLD.destination_ref, OLD.payment_transaction_id))
        OR (OLD.provider_ref IS NOT NULL AND NEW.provider_ref IS DISTINCT FROM OLD.provider_ref)
        OR (OLD.submitted_at IS NOT NULL AND NEW.submitted_at IS DISTINCT FROM OLD.submitted_at)
        OR NEW.dispatch_attempts < OLD.dispatch_attempts OR NEW.query_attempts < OLD.query_attempts
        OR NEW.updated_at < OLD.updated_at THEN
        RAISE EXCEPTION 'Payout identity, history, and counters cannot be rewritten' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CONFIRMED' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'Confirmed payout operations are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'AUTHORIZED' AND NEW.status = 'UNKNOWN')
        OR (OLD.status = 'UNKNOWN' AND NEW.status IN ('SUBMITTED', 'FAILED', 'CONFIRMED'))
        OR (OLD.status = 'SUBMITTED' AND NEW.status IN ('UNKNOWN', 'FAILED', 'CONFIRMED'))
        OR (OLD.status = 'FAILED' AND NEW.status = 'UNKNOWN' AND OLD.retryable)
        -- A late, authoritative success may reconcile a previously failed transfer.
        OR (OLD.status = 'FAILED' AND NEW.status = 'CONFIRMED')
    ) THEN
        RAISE EXCEPTION 'Invalid payout state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- ---- payment side: the refund half (design section 1.3, "new escrow_refund_operation") -------------------------------
-- First slice, used by the dispute remainder only: two statuses (AUTHORIZED, CONFIRMED). Later refund stories add their
-- reasons' executors and, if they need them, the in-flight statuses (a new CHECK in a new migration).
CREATE TABLE escrow_refund_operation (
    id                     bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    escrow_id              bigint       NOT NULL REFERENCES escrow_payment (id),
    -- Each refund returns one charge, so a charge is refunded by one operation only.
    charge_transaction_id  bigint       NOT NULL UNIQUE REFERENCES payment_transaction (id),
    reason                 varchar(30)  NOT NULL CHECK (reason IN ('CANCELLED_BEFORE_WORK', 'NO_PROOF_BY_DEADLINE',
                                                                   'REMOVED_BY_ADMIN', 'DISPUTE_REMAINDER',
                                                                   'NOT_HELD_RETURN')),
    dispute_id             bigint       REFERENCES dispute (id),
    amount_cents           bigint       NOT NULL CHECK (amount_cents > 0),
    currency               varchar(3)   NOT NULL DEFAULT 'USD' CHECK (currency = 'USD'),
    operation_key          varchar(100) NOT NULL UNIQUE CHECK (btrim(operation_key) <> ''),
    status                 varchar(20)  NOT NULL DEFAULT 'AUTHORIZED' CHECK (status IN ('AUTHORIZED', 'CONFIRMED')),
    provider_ref           varchar(100) CHECK (btrim(provider_ref) <> ''),
    payment_transaction_id bigint       UNIQUE REFERENCES payment_transaction (id),
    authorized_at          timestamptz  NOT NULL,
    confirmed_at           timestamptz,
    attempts               integer      NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_error_code        varchar(100),
    next_attempt_at        timestamptz,
    created_at             timestamptz  NOT NULL DEFAULT now(),
    updated_at             timestamptz  NOT NULL,
    CHECK ((status = 'CONFIRMED') = (confirmed_at IS NOT NULL)),
    CHECK (status <> 'CONFIRMED' OR (provider_ref IS NOT NULL AND payment_transaction_id IS NOT NULL)),
    CHECK ((reason = 'DISPUTE_REMAINDER') = (dispute_id IS NOT NULL))
);

CREATE INDEX escrow_refund_escrow_idx ON escrow_refund_operation (escrow_id);
CREATE INDEX escrow_refund_due_idx ON escrow_refund_operation (status, next_attempt_at, id);

-- A confirmed refund and the amounts it returned never change.
CREATE FUNCTION guard_escrow_refund_operation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'AUTHORIZED' OR NEW.provider_ref IS NOT NULL OR NEW.payment_transaction_id IS NOT NULL
            OR NEW.confirmed_at IS NOT NULL OR NEW.attempts <> 0 THEN
            RAISE EXCEPTION 'A refund operation must start authorized and unexecuted' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF ROW(NEW.escrow_id, NEW.charge_transaction_id, NEW.reason, NEW.dispute_id, NEW.amount_cents, NEW.currency,
           NEW.operation_key, NEW.authorized_at, NEW.created_at)
        IS DISTINCT FROM
       ROW(OLD.escrow_id, OLD.charge_transaction_id, OLD.reason, OLD.dispute_id, OLD.amount_cents, OLD.currency,
           OLD.operation_key, OLD.authorized_at, OLD.created_at) THEN
        RAISE EXCEPTION 'Refund authorization and amounts are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CONFIRMED' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'Confirmed refund operations are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER escrow_refund_operation_guard
    BEFORE INSERT OR UPDATE ON escrow_refund_operation
    FOR EACH ROW EXECUTE FUNCTION guard_escrow_refund_operation();

-- ---- payment side: one settlement per escrow -------------------------------------------------------------------------
-- What payment decided from SettleDispute: the amounts are computed once (Money, HALF_UP) and never recomputed, so a
-- replay or a late finalization uses the same numbers. escrow_id UNIQUE makes a second, different decision impossible.
CREATE TABLE escrow_dispute_settlement (
    id                   bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    escrow_id            bigint      NOT NULL UNIQUE REFERENCES escrow_payment (id),
    dispute_id           bigint      NOT NULL UNIQUE REFERENCES dispute (id),
    creator_share_percent smallint   NOT NULL CHECK (creator_share_percent BETWEEN 0 AND 100),
    -- S: the creator's share before the fee. fee = 15% of S, net = S - fee, refunded = amount - S.
    share_cents          bigint      NOT NULL CHECK (share_cents >= 0),
    fee_cents            bigint      NOT NULL CHECK (fee_cents >= 0),
    creator_net_cents    bigint      NOT NULL CHECK (creator_net_cents >= 0),
    refunded_cents       bigint      NOT NULL CHECK (refunded_cents >= 0),
    decided_at           timestamptz NOT NULL,
    settled_at           timestamptz,
    created_at           timestamptz NOT NULL DEFAULT now(),
    CHECK (fee_cents + creator_net_cents = share_cents),
    CHECK (settled_at IS NULL OR settled_at >= decided_at)
);
