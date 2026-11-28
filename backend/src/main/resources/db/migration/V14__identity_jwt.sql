-- EEC-95 P1a: the identity service and the switch from server sessions to JWT.
-- Identity owns app_user, password_reset_token, admin_mfa, admin_mfa_recovery_code, admin_mfa_attempt and the
-- new refresh_token below. In Phase 1 it shares this database (and this migration history) with the monolith.
-- Older migrations stay unchanged.

-- A registration in progress: identity creates the user first (PENDING_PROFILE), the brand or creator service
-- creates the profile, then activates the user. See docs/Architecture.md, "Identity service".
ALTER TABLE app_user DROP CONSTRAINT IF EXISTS app_user_status_check;
ALTER TABLE app_user ADD CONSTRAINT app_user_status_check
    CHECK (status IN ('ACTIVE', 'SUSPENDED', 'PENDING_PROFILE'));

-- Opaque refresh tokens (only the SHA-256 hash is stored). One login is one family: each use of a token
-- marks it rotated and issues the next one in the same family; presenting a rotated token revokes the family.
CREATE TABLE refresh_token (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    bigint      NOT NULL REFERENCES app_user (id),
    family_id  uuid        NOT NULL,
    token_hash varchar(64) NOT NULL UNIQUE,
    -- An admin session that passed the second factor; the refreshed access token keeps the mfa claim.
    mfa        boolean     NOT NULL DEFAULT false,
    issued_at  timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    rotated_at timestamptz,
    revoked_at timestamptz
);

CREATE INDEX refresh_token_user_id_idx ON refresh_token (user_id);
CREATE INDEX refresh_token_family_id_idx ON refresh_token (family_id);

-- The transactional outbox and the inbox (libs/platform/src/main/resources/db/templates/outbox_inbox.sql).
-- IF NOT EXISTS: in Phase 1 every service shares this database, and the first one to ship creates them.
CREATE TABLE IF NOT EXISTS outbox (
    seq            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id     uuid         NOT NULL UNIQUE,
    type           varchar(100) NOT NULL,
    version        integer      NOT NULL CHECK (version >= 1),
    correlation_id varchar(100),
    aggregate_type varchar(64)  NOT NULL,
    aggregate_id   varchar(100) NOT NULL,
    state_version  bigint,
    occurred_at    timestamptz  NOT NULL,
    payload        jsonb        NOT NULL,
    created_at     timestamptz  NOT NULL DEFAULT now(),
    published_at   timestamptz,
    attempts       integer      NOT NULL DEFAULT 0,
    last_error     text
);

CREATE INDEX IF NOT EXISTS outbox_unpublished_idx ON outbox (seq) WHERE published_at IS NULL;

CREATE TABLE IF NOT EXISTS inbox (
    consumer     varchar(100) NOT NULL,
    message_id   uuid         NOT NULL,
    type         varchar(100),
    processed_at timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, message_id)
);
