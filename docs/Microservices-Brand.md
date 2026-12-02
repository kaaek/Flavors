# Brand service (EEC-95, Phase 1b)

`services/brand` is the first domain service cut out of the monolith. It is a pure extraction: the code and tests were
moved from `backend/`, and no behaviour changed. This page records what moved, what did not, and every temporary
dependency on the monolith, so the data-ownership phase knows what to replace.

## What the service owns

| | |
|---|---|
| Tables | `brand`, `branch`, `saved_creator` |
| Endpoints | `/api/public/auth/register/brand`, `/api/brand/profile`, `/api/brand/branches/**`, `/api/brand/saved-creators/**`, `/api/creator/brands/search` |
| Package names | unchanged (`com.flavors.controller`, `service`, `entity`, ...) |
| Image | `flavors-brand` (`services/brand/Dockerfile`, built from the repository root) |

The gateway (`deploy/gateway/nginx.conf`), the compose stack and the Kubernetes base route those prefixes to it. The
monolith no longer has a copy of the controllers, services, repositories, DTOs, mappers or tests for them, so exactly
one copy is live.

## Phase 1 database rule

The service connects to the **same Postgres database as the monolith** (`PGHOST`, `PGDATABASE`, ... point at it).
Its Flyway is **off** (`spring.flyway.enabled=false`); the schema belongs to `services/campaign/src/main/resources/db/migration`.
A schema change the service needs is a new versioned migration there, never an edit of a merged one. Hibernate runs
with `ddl-auto: validate`, so a mismatch between an entity and the schema fails startup.

Tests build the same schema by pointing Flyway at the monolith's migration folder
(`services/brand/src/test/resources/application.properties`), so they need a full repository checkout. CI runs them
whenever a monolith migration changes (`.github/workflows/libs.yml`).

`compose` and Kubernetes give each service its own empty database (`brand-db`). The brand service does **not** use it in
Phase 1; its manifests point at the monolith's database instead (`monolith-db`).

## Temporary cross-reads (replace in the data-ownership phase)

Each row is a place where one service reads a table that another service owns. All are read-only unless the note says
otherwise.

| # | Reader | Reads | Why | Replaced by |
|---|---|---|---|---|
| 1 | brand service, `BrandSearchRepository` | `app_user.status` (identity) | the brand search hides suspended brands (`u.status = 'ACTIVE'`) | a `user_status` replica fed by identity's `UserStatusChanged` event (plan §1.1) |
| 2 | brand service, `JdbcCreatorDirectory` (behind the `CreatorDirectory` interface) | `creator_profile.verification_status` (creator) | saving a creator needs "exists and approved" | an HTTP call to the creator service; only the `CreatorDirectory` implementation changes |
| 3 | brand service, audit | writes the monolith's `audit_log` | the platform `AuditLogger` writes `audit_log`; the table is shared in Phase 1 | the service's own `audit_log` (platform template) |
| 4 | monolith, `CampaignServiceImpl`, `OfferServiceImpl`, `StorefrontService`, `CampaignMapper` | `brand`, `branch` through the **read-only copies** `Brand`, `Branch`, `BrandRepository`, `BranchRepository`, `BranchResponse` that stay in `backend/` | campaigns validate and display brand and branch data | API calls to the brand service, or event-fed replicas |
| 5 | monolith, `CreatorSearchRepository` | `saved_creator` (native SQL join) | the "saved" flag on creator search results | a call to the brand service that returns the brand's saved creator ids (plan §1.1) |
| 6 | brand service, `RegistrationActivation` | `app_user.status` (identity) | after a failed activation call, tell "activation landed, answer lost" from "still pending" | an identity API call to read the account's status |

Nothing in the monolith writes `brand`, `branch` or `saved_creator`.

## Registration

`POST /api/public/auth/register/brand` is served by the brand service. The flow is the one identity's PR (#52) put
in the monolith, moved unchanged apart from the pieces that now belong elsewhere:

1. `IdentityClient.createPending` calls identity's `POST /internal/users` (status `PENDING_PROFILE`, idempotency key,
   shared `X-Flavors-Internal-Key`). A taken email is identity's `409`, which becomes `DuplicateEmailException`.
2. The brand and its branches are written in one local transaction (with the `BRAND_REGISTERED` audit row).
   If that fails, `deletePending` removes the account.
3. Only after that transaction has committed, `RegistrationActivation` calls `activate` (safe to repeat; retried once).
   If activation still fails, the account's real status decides: already `ACTIVE` keeps the profile, otherwise the
   committed profile rows are removed and the pending account is deleted.

Registration requires a password of 8 to 72 characters, as for creator registration and password reset. A request
that lists the same branch twice (same name and location, trimmed, ignoring case) is rejected, and so is adding a
branch the brand already has through `/api/brand/branches`.

`IdentityClient`/`RestIdentityClient` are copies of the monolith's (the monolith keeps its own for creator
registration), so the brief's temporary `UserDirectoryClient` stub is not needed. `FLAVORS_IDENTITY_URL` and
`FLAVORS_INTERNAL_KEY` configure it; the gateway and the Ingress do not route `/internal/**`.

The old brand registration code and tests are deleted from `backend/`. The monolith keeps `Brand`, `Branch` and their
repositories as read-only copies for campaigns, so it no longer writes `brand` or `branch`.

## Authentication

The service uses the JWT resource-server setup from `libs/platform` (same path rules as the monolith's former
`SecurityConfig`: `/api/creator/**` needs `CREATOR`, `/api/brand/**` needs `BRAND`, CSRF double-submit for cookie
requests). It validates access tokens against identity's JWKS (`FLAVORS_JWKS_URI`, `FLAVORS_JWT_ISSUER`) and, with
`FLAVORS_REVOCATION_ENABLED=true` (compose and Kubernetes set it), refuses tokens of users whose logins identity
revoked (suspension, password reset) at once.

Tests sign their own tokens with a throwaway key served by a JWKS server inside the test JVM (`BrandServiceIT`, and
`TestUsers` for the controller slice tests); registration tests use a fake identity (`FakeIdentityConfiguration`)
that writes `app_user` like the real one.

## Run it on docker compose

```bash
docker compose -f deploy/compose/docker-compose.yml up -d --build        # identity and brand are in the default stack
```

Log in through identity (`/api/public/auth/login`) and call the brand routes on the gateway with the cookies it sets.

## Behaviour that could not be preserved

- **Sessions.** Brand endpoints need identity's access token, not the monolith's old session cookie (identity replaced it for every service).
- **`CurrentUser`.** Controllers receive the platform's `CurrentUser` (built from the token's claims) instead of the
  monolith's session object. Its `getId()` is the same, so the code is unchanged.
- **Audit actor.** The audit row's `actor_label` is the token's `email` claim when identity includes one, otherwise
  `user:<id>` (the monolith used the session's email). `actor_user_id` is unchanged.
- Everything else (status codes, error bodies, validation messages, SQL) is the monolith's code, moved unchanged.
  The registration's duplicate-email pre-check against `app_user` is gone: identity's `409` is the single source of that answer. `BrandSearchCriteria` carries its own `DEFAULT_SIZE = 20` instead of reading the creator search's constant.
