# Flavors architecture

This is how Flavors is built and why. Each section says whether it is **built** or still **planned**;
planned parts are the agreed design for EEC-27 (project foundation) and later stories.

## 1. Overview

```mermaid
flowchart LR
    subgraph Browser
        SPA["React SPA<br/>(creator portal, brand dashboard,<br/>admin console, public diner pages)"]
    end
    subgraph Railway["Railway (staging / production)"]
        APP["Spring Boot app<br/>serves the SPA + /api/**"]
        DB[("PostgreSQL 17")]
    end
    SPA -- "same origin: HTTPS, JWT cookies" --> APP
    APP -- JDBC --> DB
```

- **One deployable.** The Spring Boot jar serves the built React files *and* the JSON API from the
  same origin. So there is no CORS, the browser sends the login cookies on its own, and each
  environment is one service plus one database.
- **Monorepo:** `services/campaign/` (Maven), `frontend/` (Vite), `docs/`, with one `Dockerfile` at the root
  that builds both.

| Layer | Choice | Why |
|---|---|---|
| Language/runtime | Java 25 (LTS) | Agreed by the team; current LTS |
| Framework | Spring Boot 4.1 (Maven) | Agreed stack; Maven is the most familiar build tool for the team |
| Database | PostgreSQL 17 | Agreed stack; triggers make the append-only audit log possible |
| Migrations | Flyway (SQL files) | The schema is reviewable SQL, versioned in git |
| Frontend | React + TypeScript + Vite | Lighter than Angular for a forms-and-dashboards app |
| Hosting | Railway | Docker deploys, managed Postgres, built-in environments, low cost |
| CI/CD | GitHub Actions | Lives next to the code; free for this use |

## 2. Environments and branches

| Environment | Runs | Deployed when | Database |
|---|---|---|---|
| local | `./mvnw spring-boot:run` (profile `dev`) + `npm run dev` | — | Docker Compose Postgres, or Testcontainers |
| staging | Railway `staging` | Every push to `develop` (after CI passes) | Railway Postgres (staging) |
| production | Railway `production` | Push to `main` (a release PR was merged), after a reviewer approves the deployment | Railway Postgres (production) |

Branch model: `main` ← `release/sprint-N` ← `develop` ← `EEC-NN-short-name`. Details are in
[README.md](README.md#branch-conventions).

## 3. Backend

### 3.1 Package layout (n-layered)

Code is grouped by **layer**, not by feature: every story puts its classes in the same named packages.

```
com.flavors
├── FlavorsApplication
├── controller/     REST endpoints (@RestController): MeController, PortfolioController, BrandCampaignController
├── service/        service interfaces (the business-logic contract): AuditLogger, IdempotencyService, PortfolioService, CampaignService
│   └── impl/       @Service implementations: AuditLoggerImpl, IdempotencyServiceImpl, AppUserDetailsServiceImpl, PortfolioServiceImpl, CampaignServiceImpl
├── repository/     Spring Data repositories: AppUserRepository, AuditLogRepository, CreatorProfileRepository, SocialAccountRepository, CampaignRepository, NotificationRepository, PortfolioFeatureRepository
├── entity/         JPA entities, one per table: AppUser, AuditLogEntry, CreatorProfile, SocialAccount, Campaign, CampaignDeliverable, Notification, PortfolioFeature
├── enums/          enum types shared by entities and DTOs: Role, UserStatus, VerificationStatus, SocialAccountStatus, CampaignStatus, DeliverablePlatform, DeliverableType
├── dto/            API request/response objects and the session principal: MeResponse, CurrentUser, PortfolioResponse, UpdatePortfolioRequest
├── mapper/         entity/principal <-> DTO converters: MeMapper, PortfolioMapper
├── config/         Spring configuration and startup wiring: SecurityConfig, SpaForwardingConfig, AdminSeeder, SchedulingConfig
├── exception/      domain exceptions and the @RestControllerAdvice (GlobalExceptionHandler): IdempotencyConflictException, InvalidPortfolioException, PortfolioNotAvailableException, AlreadyFeaturedException, FeatureNotFoundException
└── util/           helpers and value objects: Money
```

The package is `enums`, not `enum`, because `enum` is a reserved word in Java.

**Rules** (who may call whom):

- A request flows `controller` → `service` → `repository`. A controller never touches a repository, and a
  repository never calls up into a service.
- Controllers and services depend on service **interfaces** (`service/`); the implementation lives in
  `service/impl/` and is named `<Interface>Impl`. A class Spring already defines the contract for
  (`UserDetailsService`) only needs the `impl` class.
- **Entities are never sent to or read from the browser directly.** Controllers accept and return `dto/`
  objects and `mapper/` converts, so a table change can't leak into the API by accident (and a password hash
  can't be serialized). A mapper is a plain `@Component`.
- `@Transactional` goes on service implementations, not on controllers or repositories.
- `entity/` holds only `@Entity` classes. Their enums go in `enums/`.
- `util/` and `exception/` depend on nothing else in the app, so any layer may use them.
- `config/` holds Spring wiring and startup runners (`@Configuration`, `ApplicationRunner`); no business rules.
- Tests mirror the main packages (`service/impl/AuditLoggerImplIT` tests `service/impl/AuditLoggerImpl`);
  the schema tests live in `db/`.

### 3.2 Configuration — built

- `application.yml` holds the shared settings. Profiles `dev`, `staging` and `prod` override them, selected with
  `SPRING_PROFILES_ACTIVE`.
- The datasource is built from the variables Railway exposes (`PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`,
  `PGPASSWORD`). The base file has **no defaults**, so a misconfigured environment fails at startup; only
  `application-dev.yml` has local defaults.
- `ddl-auto: validate`: Flyway owns the schema, and Hibernate only checks that entities match it.
- `open-in-view: false`; timestamps are read and written in UTC.
- `server.forward-headers-strategy: framework`: Railway terminates HTTPS at its proxy, so the app reads
  `X-Forwarded-*` to know the original request was HTTPS.
- Actuator exposes only `/actuator/health` (Railway's health check and the CI smoke test poll it).
- The full list of environment variables is in [README.md](README.md#environment-variables).

### 3.3 Testing — built

- **Unit tests** (`*Test`) run in `mvn test` (Surefire). **Integration tests** (`*IT`) run in `mvn verify`
  (Failsafe).
- Tests that touch the database import `TestcontainersConfiguration`, which starts a throwaway
  `postgres:17-alpine`; `@ServiceConnection` points the datasource at it. Tests therefore run the real
  migrations against real Postgres, so the triggers, constraints and SQL behave as they do in production.
- `TestFlavorsApplication` runs the app locally against a Testcontainers database.

## 4. Data model — built

### 4.1 Conventions

| Topic | Rule | Why |
|---|---|---|
| Schema changes | Only through Flyway files `services/campaign/src/main/resources/db/migration/V<n>__<name>.sql`. **Never edit a migration that is already merged**; add a new one | Flyway checksums applied files; staging/prod already ran them |
| Primary keys | `bigint generated always as identity` | Simple and compact; public-facing identifiers (storefront slug, QR token) are separate random values |
| Time | `timestamptz`, stored in UTC | No time-zone ambiguity; the UI formats for display |
| Money | `bigint` columns named `*_cents`, USD only | No floating-point rounding errors in fees and ROI |
| Status/enum columns | `varchar` + `CHECK (col IN (...))` | Easier to evolve and to map with JPA than Postgres enum types |
| Foreign keys | Always indexed; **no `ON DELETE CASCADE` on business data** | NF-8: campaign records are kept 5 years, and nothing is hard-deleted by accident |
| JPA entities | Written by the story that first uses a table | The schema is agreed up front; code arrives with the behaviour |

### 4.2 Tables by migration

The full MVP model is created in EEC-27 so that every story builds on one agreed schema.

**V1 — foundation** (built: `V1__foundation.sql`, tested by `AuditLogImmutabilityIT` and `FoundationSchemaIT`)
- `app_user`: email (unique, case-insensitive), password_hash, role ∈ {CREATOR, BRAND, ADMIN},
  status ∈ {ACTIVE, SUSPENDED}, created_at, updated_at
- `password_reset_token`: user_id, token_hash, expires_at, used_at (UC-F19.3)
- `audit_log`: append-only, see §6
- `idempotency_key`: see §7
- Spring Session JDBC tables (`spring_session`, `spring_session_attributes`)

**V2 — accounts** (built: `V2__accounts.sql`, tested by `AccountsSchemaIT`; the `campaign_id` foreign keys
of `social_post_metric` and `profile_warning` are added in V3, once `campaign` exists)
- `creator_profile`: user_id (PK/FK), display_name, bio, food_category, location, price_min_cents,
  price_max_cents (CHECK min ≤ max), verification_status ∈ {PENDING_APPROVAL, APPROVED, REJECTED},
  rejection_reason, reviewed_by, reviewed_at, storefront_slug (unique)
- `social_account`: creator_id, platform, external_id, access_token_enc, status ∈ {CONNECTED,
  NEEDS_RECONNECTION}, followers, engagement_rate, last_pulled_at
- `social_post_metric`: social_account_id, external_post_id, campaign_id (nullable), views, likes,
  comments, shares, pulled_at
- `brand`: user_id (PK/FK), business_name, contact_person, phone
- `branch`: brand_id, name, location
- `profile_warning`: user_id, campaign_id, reason, created_at (F9 cancellation warnings)

**V3 — campaigns** (built: `V3__campaigns.sql`, tested by `CampaignsSchemaIT`; also adds the `campaign_id`
foreign keys left open in V2. A draft may be incomplete; a CHECK requires creator, price and dates once it leaves `DRAFT`)
- `campaign`: brand_id, creator_id, name, status ∈ {DRAFT, AWAITING_CREATOR_RESPONSE, COUNTERED,
  REJECTED, DECLINED, EXPIRED, AWAITING_PAYMENT, ACTIVE, PROOF_SUBMITTED, CORRECTIONS_REQUESTED,
  DISPUTED, COMPLETED, CANCELLED, REMOVED}, price_offered_cents, agreed_price_cents, start_date,
  last_posting_date, posting_extension_used, content_requirements, sent_at,
  response_deadline (Timer A), accepted_at, payment_deadline (Timer B),
  proof_review_deadline (Timer C), correction_rounds_used (CHECK ≤ 2), removed_reason,
  created_at, updated_at
- `campaign_branch`, `campaign_deliverable` (platform, type, count)
- `counter_offer`: campaign_id (**unique**, so there is only one counter-offer), price_cents, deliverables (jsonb),
  status, decided_at
- `cancellation`: campaign_id, cancelled_by, stage, outcome, created_at
- `review`: campaign_id (unique), rating (CHECK 1–5), text, created_at

**V4 — offers and redemptions** (built: `V4__offers_redemptions.sql`, tested by `OffersSchemaIT`; a partial
unique index allows one `UNUSED` claim per phone per offer, and `phone_hash` is a keyed HMAC)
- `offer`: campaign_id (unique), discount_percent (CHECK 1–100), expires_at, valid_days (bitmask),
  valid_from / valid_to (time), all_branches, min_purchase_cents, max_redemptions,
  per_person_limit (default 1)
- `offer_branch`
- `offer_claim`: offer_id, phone_enc (bytea), phone_hash (for lookups, NF-14), consent_at,
  qr_token (unique), status ∈ {UNUSED, REDEEMED}, created_at
- `redemption`: claim_id (**unique**, so a double scan registers once, FR-F11.7), offer_id,
  campaign_id, creator_id, brand_id, branch_id, bill_cents, discount_cents, redeemed_at
- `scan_failure`: qr_token, branch_id, bill_cents, reason, created_at (FR-F11.5)

**V5 — payments, proof, disputes, notifications** (built: `V5__payments_proof_disputes.sql`, tested by
`PaymentsProofDisputesSchemaIT`; proof rounds are 1–3, i.e. the first submission plus up to 2 corrections)
- `escrow_payment`: campaign_id (unique), status ∈ {PENDING, HELD, RELEASED, FROZEN, REFUNDED},
  amount_cents, fee_cents, creator_net_cents, refunded_cents, provider, provider_payment_id (unique),
  held_at, released_at
- `payment_transaction`: escrow_id, type ∈ {CHARGE, RELEASE, REFUND}, status, amount_cents,
  provider_ref (unique), idempotency_key, created_at (history for F23)
- `proof_submission`: campaign_id, round, status ∈ {DRAFT, SUBMITTED}, submitted_at; unique
  (campaign_id, round) for submitted rows
- `proof_link`, `proof_file` (storage_key, content_type, size_bytes)
- `proof_review`: submission_id, decision ∈ {APPROVED, CORRECTIONS_REQUESTED, REJECTED}, reason,
  decided_by, decided_at
- `dispute`: campaign_id (unique), origin ∈ {REJECTION, CANCELLATION}, opened_at, evidence_deadline,
  status ∈ {OPEN, DECIDED}, creator_share_percent (CHECK 0–100), decided_by, decided_at
- `dispute_evidence`, `notification` (user_id, campaign_id, type, message, read_at, created_at)

**V6 — portfolio features** (built: `V6__portfolio_features.sql`, tested by `PortfolioFeatureIT`)
- `portfolio_feature`: campaign_id (PK and FK, so a campaign is featured at most once), creator_id (FK to
  `creator_profile`), created_at. The rules that span tables (the campaign must be COMPLETED and must belong to the
  creator) are enforced by `PortfolioServiceImpl`, not by the database.

**V9 — screenshots required** (built: `V9__campaign_screenshots_required.sql`, EEC-46)
- `campaign.screenshots_required`: boolean, default false. Part of the terms the brand sets on the campaign form; when
  true, a final delivery proof needs at least one screenshot (FR-F5.1, §18).

**V10 — escrow release operations** (EEC-45, tested by `EscrowReleaseOperationIT`)
- `escrow_release_operation`: unique escrow/operation identity, proof/review authorization evidence,
  immutable original/fee/net snapshot, payout state, pinned provider/destination/transaction references,
  timestamps, worker leases and attempt metadata. Constraints and a trigger protect money, identity,
  legal transitions and terminal confirmation. Cross-table eligibility is rechecked under the campaign lock.
  V1–V9 are unchanged. No dispute schema is introduced (see section 20 for the execution model).

### 4.3 ER diagram

Tables and their foreign keys (columns are listed in §4.2 and in the migrations). `||--o{` reads
"one to many", `||--o|` "one to at most one". Left out for readability: the Spring Session tables,
`idempotency_key` (no foreign keys), the `reviewed_by`/`decided_by`/`cancelled_by` links to `app_user`,
and the ids `redemption` copies from its claim.

```mermaid
erDiagram
    app_user ||--o{ password_reset_token : "resets password with"
    app_user ||--o{ audit_log : "acts in"
    app_user ||--o| creator_profile : "is a"
    app_user ||--o| brand : "is a"
    app_user ||--o{ profile_warning : "receives"
    app_user ||--o{ notification : "receives"

    creator_profile ||--o{ social_account : connects
    social_account ||--o{ social_post_metric : "has posts"
    brand ||--o{ branch : has

    brand ||--o{ campaign : creates
    creator_profile ||--o{ campaign : "is hired for"
    campaign ||--o{ campaign_branch : "runs at"
    branch ||--o{ campaign_branch : "listed in"
    campaign ||--o{ campaign_deliverable : requires
    campaign ||--o| counter_offer : "may get"
    campaign ||--o{ cancellation : "may have"
    campaign ||--o| review : "may get"
    creator_profile ||--o{ portfolio_feature : features
    campaign ||--o| portfolio_feature : "may be featured as"
    campaign ||--o{ social_post_metric : "is promoted by"
    campaign ||--o{ profile_warning : "caused"

    campaign ||--o| offer : has
    offer ||--o{ offer_branch : "valid at"
    branch ||--o{ offer_branch : "listed in"
    offer ||--o{ offer_claim : "claimed as"
    offer_claim ||--o| redemption : "redeemed as"
    branch ||--o{ redemption : "happens at"
    branch ||--o{ scan_failure : "logs"

    campaign ||--o| escrow_payment : "paid through"
    escrow_payment ||--o{ payment_transaction : "moves money by"
    escrow_payment ||--o| escrow_release_operation : "authorizes full release through"
    proof_submission ||--o{ escrow_release_operation : "provides authorization evidence"
    campaign ||--o{ proof_submission : "proven by"
    proof_submission ||--o{ proof_link : contains
    proof_submission ||--o{ proof_file : contains
    proof_submission ||--o| proof_review : "decided by"
    campaign ||--o| dispute : "may have"
    dispute ||--o{ dispute_evidence : collects
    campaign ||--o{ notification : "is about"
```

### 4.4 Which story uses which table

Each story writes the JPA entities for its tables (§4.1). Story IDs are from the spec.

| Tables | Stories |
|---|---|
| `app_user`, `audit_log`, `idempotency_key`, Spring Session | TECH-1 (EEC-27); then UC-F19.1–F19.3, F21.1 |
| `password_reset_token` | UC-F19.3 |
| `creator_profile` | UC-F19.1, F20.1, F1.1, F1.2, F2.1, F17.1 |
| `social_account`, `social_post_metric` | UC-F19.4, F1.3, F13.1, F14.1 |
| `brand`, `branch` | UC-F19.2 |
| `campaign`, `campaign_branch`, `campaign_deliverable` | UC-F3.1, F4.1, F22.1 |
| `counter_offer` | UC-F4.1 |
| `cancellation`, `profile_warning` | UC-F9.1 |
| `review` | UC-F1.4 |
| `portfolio_feature` | UC-F1.2, F1.1 |
| `offer`, `offer_branch` | UC-F10.1, F17.1 |
| `offer_claim` | UC-F10.2 |
| `redemption`, `scan_failure` | UC-F11.1, F12.1, F13.1, F14.1 |
| `escrow_payment`, `payment_transaction` | UC-F7.1, F7.2, F23.1, F25.1 |
| `escrow_release_operation` | UC-F7.2 (EEC-45); simulated execution only until real provider confirmation |
| `proof_submission`, `proof_link`, `proof_file` | UC-F5.1 |
| `proof_review` | UC-F6.1 |
| `dispute`, `dispute_evidence` | UC-F8.1 |
| `notification` | UC-F18.1 |

Entities written so far: `app_user`, `audit_log` (EEC-27); `creator_profile`, `social_account`, `portfolio_feature` and a
read-only `campaign` (EEC-36); `campaign` (now with its price, dates, branches and deliverables), `campaign_deliverable` and
`notification` (write only) in EEC-40; `proof_submission`, `proof_link`, `proof_file` (EEC-46, which also lets `campaign`
record a proof submission and Timer C); `proof_review` (EEC-47 review core). Later stories add columns and methods to these
classes instead of writing second copies.

## 5. Security — built

- **Roles:** `CREATOR`, `BRAND`, `ADMIN` (Spring authorities `ROLE_*`). Diners and cashiers have
  no account: diner pages are *public* (unauthenticated), and the cashier's scan page runs inside
  the restaurant's BRAND session.
- **URL rules** (`SecurityFilterChain`):

  | Path | Access |
  |---|---|
  | `/api/public/**` | everyone (storefront, offer claim, QR page) |
  | `/api/creator/**` | CREATOR |
  | `/api/brand/**` | BRAND |
  | `/api/admin/**` | ADMIN |
  | other `/api/**` | any logged-in user |
  | `/actuator/health` | everyone |
  | other `/actuator/**` | nobody (not exposed anyway; denied in case one is exposed by mistake) |
  | everything else (SPA files and routes) | everyone |

- **Finer checks** use method security (`@PreAuthorize`) inside features, e.g. "this campaign
  belongs to the current brand" (NF-1).
- **Errors:** JSON `ProblemDetail`. **401** means not logged in, **403** means logged in with the wrong role.
  There are no redirects to a login page; the SPA decides what to show.
- **Logins:** a short-lived JWT access token (5 minutes) issued by the identity service and sent in the
  HttpOnly, Secure (staging/prod), SameSite=Lax cookie `flavors_access`, plus a rotated refresh token. There is no
  server-side session any more; see §21 for the flow. The role rules above are unchanged in meaning: the user and
  `ROLE_ADMIN_MFA` are rebuilt from the token's claims on every request.
- **CSRF:** on, using Spring Security's SPA mode. The token travels in the `XSRF-TOKEN` cookie (readable by
  JavaScript) that the frontend echoes back in the `X-XSRF-TOKEN` header on every POST/PUT/PATCH/DELETE.
  `<AuthProvider>`'s initial `GET /api/me` forces Spring's SPA support to write that cookie before the first login.
- **No request cache, form login, HTTP Basic or default logout:** they are for server-rendered pages. The
  request cache would also create a session row for every anonymous 401.
- **Passwords:** BCrypt (delegating encoder, hashes stored as `{bcrypt}...`). `AppUserDetailsServiceImpl` loads
  accounts case-insensitively by email; a suspended user loads as disabled, so login is refused (FR-F19.12).
- **Logged-in user:** `CurrentUser` (id, email, role), injected with `@AuthenticationPrincipal`. It is rebuilt
  from the access token's claims on every request and never stored, so its fields can change freely.
- **Tests:** `RoleGuardTest` (every role × area, 401/403 bodies, CSRF), `SecurityIT` (health public, no session on
  401), `JwtResourceServerIT` (real signed tokens, role rules, revoked logins). Login, `/api/me`, password reset and
  admin MFA moved to `services/identity` with their tests (§21).
- **Authentication endpoints** (now served by the identity service, §21): UC-F19.3 adds login and logout plus one-use, SHA-256-hashed password-reset
  tokens that expire after one hour. A newer request invalidates all earlier unused tokens. A successful reset
  invalidates all of that user's sessions. Reset mail is sent only after the token transaction commits; mail
  failures are logged without changing the generic public response, which is identical whether the email exists.
- **MVP login-abuse limit:** failed logins are audited, but automated rate limiting and account lockout are not
  included in the MVP. They must be added before exposing the application to unrestricted public traffic.

## 6. Audit log (NF-7) — built

"Every important action stores user, date and time; these records cannot be edited or deleted."

- **Table** `audit_log`: id, occurred_at (DB clock, `now()`), actor_user_id (nullable),
  actor_label (e.g. email or `system`), action, entity_type, entity_id, details (jsonb).
- **Guarantee at the database level:** a `BEFORE UPDATE OR DELETE` row trigger and a `BEFORE TRUNCATE`
  statement trigger raise an exception. This holds even if application code tries, through JPA,
  JDBC or a mistaken bulk query.
- **App level:** `AuditLogEntry` is `@Immutable` with no setters. `AuditLogRepository` extends Spring's
  bare `Repository` and exposes only `save` and finders, so there is no delete or update to call.
- **API:** `AuditLogger.record(action, entityType, entityId, details)` takes the actor from the security
  context (or `system` for jobs and the seeder). It joins the caller's transaction, so the audit row
  and the business change commit or roll back together; it uses `Propagation.MANDATORY`, so calling it
  outside a transaction fails instead of auditing something that may roll back. `details` is a
  `Map<String, Object>` stored as jsonb.
- **Tests:** `AuditLogImmutabilityIT` (database triggers block UPDATE/DELETE/TRUNCATE) and `AuditLoggerImplIT`
  (actor, `system`, rollback together, no transaction, JPA cannot change an entry, no delete methods).

## 7. Idempotency (NF-6) — built

"A failed payment or decision is retried without creating a duplicate."

`IdempotencyService.execute(scope, key, requestFingerprint, action, resultType)`:

1. `INSERT ... ON CONFLICT DO NOTHING` an `IN_PROGRESS` row for (scope, key), then
   `SELECT ... FOR UPDATE`. The row lock makes concurrent retries wait for each other.
2. If the row is `COMPLETED` with the same fingerprint, return the stored response without running the action.
3. If the fingerprint differs (same key reused for a different request), reject with a conflict.
4. Otherwise run the action, store its response as JSON and mark the row `COMPLETED`, all in one
   transaction. If the action throws, everything rolls back and a later retry can run it again.

Notes: the service uses plain SQL (`JdbcTemplate`), not JPA, because it relies on `ON CONFLICT` and `FOR UPDATE`;
the request fingerprint is stored as a SHA-256 hash; and the action runs in the same transaction, so it must only
do database work (an external call inside it cannot be rolled back). Mapping `IdempotencyConflictException` to an
HTTP 409 comes with the global exception handler. **Tests:** `IdempotencyServiceImplIT` (repeat, conflict, other scope,
retry after failure, 8 concurrent retries).

Used by the Pay button (`Idempotency-Key` header, UC-F7.1, §17). Still planned: release, refund and dispute
decisions (UC-F7.2, F8.1). QR double scans are handled by the `redemption.claim_id` unique constraint instead.

## 8. Admin account seeding — built

- `AdminSeeder` runs at startup when `FLAVORS_SEED_ADMIN_ENABLED=true`. It reads
  `FLAVORS_ADMIN_EMAIL` / `FLAVORS_ADMIN_PASSWORD`, and creates the ADMIN user (BCrypt hash) plus an
  `ADMIN_SEEDED` audit entry **only if that email doesn't exist yet**, so it is safe to run on every start.
  It fails fast if enabled without credentials.
- No password is ever in git or in a migration.
- Since EEC-95 P1a the seeder lives in the identity service (`services/identity`), with the same variables.
- It uses the Spring property names `flavors.seed.admin.enabled`, `flavors.admin.email` and `flavors.admin.password`
  (the environment variables above, by Spring's relaxed binding). The account and its audit entry are created in one
  transaction, and a startup race with another instance is tolerated (the unique email index decides).
- **Tests:** `AdminSeederIT` (account + BCrypt hash + `ADMIN_SEEDED` entry, running again changes nothing, fails fast
  without credentials).

## 9. Money and language — built

- The API exchanges **integer cents** only. The backend `Money` value object (long cents, HALF_UP percentage
  maths) is used for fees (15%), refunds and ROI.
- `Money.percent(n)` rounds HALF_UP to the cent. To split an amount, compute one part with `percent` and the other
  with `minus`, so the parts always add up to the total (tested for fee + net). Overflow throws. Test: `MoneyTest`.
- The frontend formats with `Intl.NumberFormat('en-US', {style: 'currency', currency: 'USD'})`, e.g.
  `formatUSD(123450)` → `$1,234.50`. Locale and currency constants live in `frontend/src/lib/locale.ts`; `money.ts` is tested by `money.test.ts`.
- The UI is English only, with no i18n framework yet; Arabic is out of the MVP (NF-16).

## 10. Frontend — built

- Vite + React + TypeScript, React Router, Vitest + Testing Library, Prettier. The linter is **oxlint**, not ESLint:
  it is what the current Vite template ships with, and it needs no config files for our rules.
  Run from `frontend/`: `npm run lint`, `npm test`, `npm run format:check`, `npm run build`.
- `api/client.ts`: a fetch wrapper that sends credentials and the CSRF header and parses ProblemDetail errors.
- `<AuthProvider>` asks `GET /api/me` once; `useMe()` returns `{ state, refresh }` (`loading`, `anonymous`, `authenticated`,
  `error`). `<RequireRole role="...">` redirects to `/login` on 401 and shows "Not allowed" for the wrong role (403). A
  server failure is its own state, so an outage never looks like being logged out.
- **App shell and navigation (EEC-86):** every logged-in page lives inside `layout/AppShell.tsx`, the top bar of `design/screens.html`
  (logo to the role's home, one link per page, the role chip, the email, Log out) plus the page. `App.tsx` mounts one shell per
  role area (`<RoleArea role="...">` = `RequireRole` + `AppShell`), so the bar is only ever shown to the right role.
  **`layout/navItems.ts` is the single list of top bar links**: a new page is a `<Route>` in `App.tsx` and, if it belongs in
  the bar, one line there. Only pages that exist are listed, so no link leads to a dead end. `auth/homeByRole.ts` says where each
  role lands (login, the logo, "Go to my home", and `/` for someone already logged in).

  | Role | Pages (top bar) | Also reachable |
  |---|---|---|
  | Creator | Home `/creator`, Portfolio `/creator/portfolio`, Social accounts `/creator/social`, Profile status `/creator/status` | Connect Instagram returns to `/creator/social?instagram=<result>` |
  | Brand | Home `/brand`, Find creators `/brand/creators`, Campaigns `/brand/campaigns`, Account `/brand/account` | New campaign `/brand/campaigns/new` (optionally `?creator=<id>`), a draft `/brand/campaigns/:id/edit`, a sent campaign `/brand/campaigns/:id` |
  | Admin | Home `/admin`, Approvals `/admin/creators` (with the pending count) | |
  | Public | `/`, `/login`, `/forgot-password`, `/reset-password`, `/register`, `/register/brand`, `/register/creator` | `/s/:slug` (storefront) and `/claim/:token` (diner QR page) are placeholders |

  Each role has a home page built from endpoints that exist (`CreatorHome`, `BrandHome`, `AdminHome`). An unknown address inside a
  role's area shows "Page not found" inside the bar; elsewhere it shows it alone. `linkAudit.test.tsx` starts at each role's home,
  follows every link on every page it reaches and fails on a dead end or a top bar page that cannot be reached.
- In dev, Vite proxies `/api` to `localhost:8080`. In production, `SpaForwardingConfig` answers non-API,
  non-file paths with `index.html` so client-side routes work on reload. It is a fallback inside the static-file
  handler, not a `@GetMapping` controller: controllers are matched before static files, so a catch-all controller
  would also swallow `/assets/*.js`. A missing file (a path with a dot) or a missing `/api/**` path stays a 404.
  Tested by `SpaForwardingIT` against a placeholder `static/index.html` in the test resources.
- **Brand and styling (EEC-86):** no UI framework; the design system in `design/` is the UI kit. `index.css` imports
  `styles/tokens.css` (semantic tokens) and `styles/components.css` (`fl-` classes), and styles bare elements as a safety
  net. These two files and the logo/icons in `public/` are **copies** made by `design/sync-to-frontend.sh`, because the
  Docker build context is `frontend/` only. Fonts (Lato, Marcellus) load from Google Fonts in `index.html`; offline they fall
  back to system fonts. Usage rules: `docs/README.md`, "Styling pages".
- **Money input:** `lib/money.ts` formats integer cents for display; `lib/moneyInput.ts` goes the other way, reading dollars
  typed by a person into integer cents by string maths (never `* 100`, which gives 19.99 * 100 = 1998.9999...) and back.
- Pages that exist: auth, both registrations, the three role homes, brand account, creator status, Social accounts, Manage Portfolio
  (`creator/PortfolioPage.tsx`, see §12) and admin approvals. All use the design's `fl-` components; page layout helpers
  (`fl-page`, `fl-stack`, `fl-row`, `fl-stats`, `fl-kv`, `fl-pagehead`) and the one cream background are in `layout/layout.css`.
  Icons: `<Icon name="plus"/>` draws from `public/icons.svg` (copied from `design/icons`).
- **Tests:** `AppShell.test.tsx` and `linkAudit.test.tsx` (navigation), `RequireRole.test.tsx` (loading, right role, 401, wrong role, server error), `client.test.ts` (CSRF header,
  ProblemDetail errors), `money.test.ts`, `moneyInput.test.ts`, `PortfolioPage.test.tsx`. When a test mocks `apiFetch`, write
  `beforeEach(() => { mock.mockReset() })` with braces: Vitest runs a function returned from `beforeEach` as a cleanup, and
  `mockReset()` returns the mock.

## 11. Build, deploy and CI/CD — built (Railway and GitHub setup is manual)

- **Dockerfile** (multi-stage): `node:22` builds the frontend → Maven (Temurin 25) packages the jar
  with the SPA in `static/` → `eclipse-temurin:25-jre` runs it as a non-root user on `$PORT`.
- **`docker-compose.yml`**: local Postgres 17 only (built). **`railway.json`** (built): Dockerfile build, health check `/actuator/health`.
  The image build skips tests (`-DskipTests`); CI runs them separately.
- **`.github/workflows/ci.yml`**, on PRs and pushes to `develop` and `release/**` (pushes to `main` run it through `deploy-production.yml`, so it doesn't run twice):
  `backend` (`./mvnw -B verify`), `frontend` (lint, test, build) and `docker` (image builds).
  `deploy-staging` runs only on push to `develop`, after all three pass: it runs `railway up` to staging and then a health smoke test.
- **`.github/workflows/deploy-production.yml`**: on push to `main`, plus `workflow_dispatch` as a
  manual fallback. It re-runs CI, then waits for the GitHub `production` environment's required reviewer
  before running `railway up` to production and a health smoke test.
- **Railway** (manual setup): project `flavors` with environments `staging` and `production`, each with a
  Postgres service and an `app` service (Dockerfile build, health check `/actuator/health`). GitHub
  secrets `RAILWAY_TOKEN_STAGING` and `RAILWAY_TOKEN_PRODUCTION` hold the deploy tokens.

## 12. Creator portfolio (UC-F1.2) — built

The creator's Manage Portfolio page and API (EEC-36). Only an **approved** creator has a portfolio (FR-F20.4); every call below
returns 409 before approval.

| Method and path | Who | What |
|---|---|---|
| `GET /api/creator/portfolio` | CREATOR | Her profile (bio, category, location, price range in cents), connected social accounts with followers, engagement and "last updated", and her COMPLETED campaigns with a `featured` flag |
| `PUT /api/creator/portfolio` | CREATOR | Full replace of bio, category, location and price range. Never touches the featured campaigns |
| `PATCH /api/creator/portfolio` | CREATOR | Partial edit: only the fields sent change, and the merged result is validated |
| `POST /api/creator/portfolio/featured` | CREATOR | Body `{campaignId}`. Features one of her COMPLETED campaigns: 201, 400 if not completed or not hers (EX-F1.2.1), 409 if already featured |
| `DELETE /api/creator/portfolio/featured/{campaignId}` | CREATOR | Stops featuring one campaign: 204, 404 if she does not feature it |

- The creator is always the logged-in user (`@AuthenticationPrincipal`), never an id from the request, so she can only change her own portfolio.
- **Featured campaigns are never removed by an edit.** Removal only happens through DELETE. Details are atomic: an invalid PUT or PATCH saves nothing (EX-F1.2.2), and TC-F1.2.1 is two calls (edit, then feature).
- **PATCH** is bound to a map, so a field that is left out (keeps its value) differs from one sent as null (sets null; only the bio may be empty). Unknown fields and an empty body are refused with 400.
- **Rules:** minimum price can't be above the maximum or negative; category and location are required; lengths are limited (bio 1000, category 50, location 100, enforced by `CreatorProfile`, because the bio column has no database limit).
- **Errors** are JSON `ProblemDetail` from `GlobalExceptionHandler`: **400** "Invalid portfolio" (detail has the message), **404** "Not featured", **409** "Portfolio not available", "Already featured" or "Conflict". "Conflict" comes from a database constraint, for example two parallel requests featuring the same campaign; the database message is not sent.
- `PortfolioFeature` implements `Persistable`, so saving a new row is a plain INSERT and a duplicate fails on the primary key instead of being mistaken for an update.
- The social-account token is never mapped by `SocialAccount` and never sent.
- "Verified" (completed **and** at least one redemption, FR-F1.3) is not stored; the brand's view of a portfolio (EEC-35) works it out when it is read.
- **Page** `/creator/portfolio` (`frontend/src/creator/PortfolioPage.tsx`, API calls in `creator/portfolioApi.ts`), creators only (`RequireRole`):
  - A details form (bio, category, location, minimum and maximum price). Prices are typed in dollars and converted to integer cents by `lib/moneyInput.ts` (string maths, no `* 100`). Save sends PUT; an empty bio is sent as `null`; when an edit is refused (400) the server's message is shown.
  - The connected accounts, read-only (connecting is UC-F19.4): followers, engagement, "last updated" and "Needs reconnection".
  - The completed campaigns as checkboxes, each saved immediately (tick = POST, untick = DELETE). A 409 "Already featured", or a 404 on DELETE, only syncs the box with the real state; other errors show the server's message.
  - A 409 on load shows the "available after an admin approves" message instead of the form. There are empty states for no accounts and no completed campaigns.
  - It uses plain markup, styled by the base rules in `index.css` (no `fl-` classes yet).
- **Tests:** `PortfolioServiceImplIT` (TC-F1.2.1 to TC-F1.2.3, PATCH rules, parallel requests), `PortfolioControllerTest` (every verb: 401, 403, CSRF, JSON shape, error bodies), `CreatorProfileTest`, `CreatorProfileIT`, `SocialAccountIT`, `PortfolioFeatureIT`; frontend: `PortfolioPage.test.tsx` (loading, empty and unapproved states, save, refused edit, feature and unfeature) and `moneyInput.test.ts`.
- **Planned:** the brand's read-only view of a portfolio (EEC-35).

## 13. Scheduled jobs and the daily social refresh (UC-F1.3) — built

`SchedulingConfig` turns on `@Scheduled`. The other jobs are described with their features: campaign response expiry (§16),
payment deadline and reconciliation (§17). This section covers `SocialRefreshJob` (`service/impl/`, EEC-37):

- **When:** `flavors.social.refresh-cron` (default `0 0 3 * * *`) in `flavors.social.refresh-zone` (default `Asia/Beirut`);
  `flavors.social.refresh-enabled=false` switches it off. The variables are in [README.md](README.md#daily-social-refresh-eec-37).
- **What:** for every `CONNECTED` account it calls `SocialAccountService.refresh(id)` (FR-F1.2). A failed pull or a revoked
  token keeps the last figures and their time and flags `NEEDS_RECONNECTION` (FR-F1.9, EX-F1.3.1). Disconnected accounts are
  not pulled (TC-F1.3.2). One account's unexpected error is logged (id only, never a token or URL) and the loop goes on.
- **One instance at a time:** `runDaily()` takes a Postgres transaction-level advisory lock (`pg_try_advisory_xact_lock`) on a
  dedicated connection. A second app instance skips the run; the lock disappears with the transaction, even if the app dies.
- **Not configured, not flagged:** where Instagram or `FLAVORS_TOKEN_ENCRYPTION_KEY` isn't set, the run is skipped entirely,
  so a missing setting can't mark every creator "Needs reconnection".
- **No long transaction:** `refresh()` reads in a short transaction, calls Instagram with none, then writes in a short one.
  The write takes `SELECT ... FOR UPDATE` on the account row (`SocialAccountRepository.lockById`), as connect, disconnect and
  remove do, and only writes if the stored token is still the one the pull used. A disconnect or reconnect that happens during a pull
  is never undone by the stale result.
- **Token:** a business system-user token from a Unified Login configuration with expiry "Never" (EEC-88), so nothing is renewed.
  It stops working only if the creator removes the app from her business portfolio or moves the account; the next pull then
  flags `NEEDS_RECONNECTION`. EEC-88 replaced the Instagram-login flow because Meta no longer offers it to new apps, which also
  overturns SPIKE-1's "no Facebook Page or business portfolio" assumption: a business portfolio is required (a Page is not).
- **Tests:** `SocialRefreshJobTest`, `SocialRefreshJobIT` (TC-F1.3.1, TC-F1.3.2, failure isolation, the lock),
  `SocialAccountServiceImplIT` (disconnect/reconnect during a pull), `InstagramClientImplTest` (login URL, code exchange, account
  list and pull against a local stand-in for graph.facebook.com). A real pull against Instagram can only be checked with a Meta app and a tester account.
- **Removing an old account:** `DELETE /api/creator/social/{id}/remove` (CREATOR, 204) deletes an account that is already
  `NEEDS_RECONNECTION`, so an old card can leave her Social accounts page. It also deletes that account's rows in
  `social_post_metric` (the token column goes with the row) and writes `SOCIAL_ACCOUNT_REMOVED` to the audit log. It answers
  409 (`SocialAccountRemovalNotAllowedException`) if the account is still connected, or if any of its posts has a
  `campaign_id`, because those figures feed that campaign's results. Someone else's account is 404 (NF-1). The page
  (`SocialAccountsPage`) shows a "Remove" button, with an "are you sure?" step, only on cards that need reconnection.
  Connecting the same Instagram account again afterwards creates a new row. Tests: `SocialAccountServiceImplIT`,
  `SocialAccountControllerTest`, `SocialAccountsPage.test.tsx`.
  **Locking:** `remove()` and `disconnect()` lock the account (`lockById`) before they read its status or owner, so the
  status they check is the committed one (a reconnect committed just before is seen, and the account is kept). A
  daily pull that finds the account already removed skips it and does not count it as an error.
  **Invariant for campaign links:** any future writer that sets `social_post_metric.campaign_id` (EEC-46) must take
  `accounts.lockById` for that account first. `remove()` checks for campaign links and then deletes, in two statements,
  and relies on that lock; without it a link committed in between would be deleted silently.
- **Planned:** FR-F1.8 needs a separate, explicit post-link matching contract. EEC-46 stores proof links but does not guess
  which Instagram metric row they identify, because the current `PostFigures` contract exposes no permalink.

## 14. Search (UC-F2.1, plus brand search) — built

Brands search creators (EEC-39); creators search brands (added at the team's request, no Jira story yet). Migration `V8__search.sql`.

- **Endpoints:** `GET /api/brand/creators/search`, `GET /api/brand/creators/facets` (locations and categories for dropdown suggestions),
  `GET /api/creator/brands/search`. The role guard is the existing `/api/brand/**` and `/api/creator/**` rule, so anonymous gets 401 and the
  wrong role 403 (TC-F2.1.3). Brands also got `GET`/`PATCH /api/brand/profile` for the new `cuisine` and `description` fields.
- **Plain search (`q`):** the text is split into words (`util/SearchText`); **every word must match some field**. A word matches by
  case-insensitive substring or by `word_similarity >= 0.3` (`pg_trgm`), so "burgers beirut" finds Burgers creators in Beirut and
  "burgr" still matches. Creator fields: name, food category, location, bio. Brand fields: name, cuisine, description, branch name and
  location. Results are ranked by relevance (category and location above name, bio lowest), then by name.
- **Advanced filters** (AND with `q`): location, category, platform, followers, engagement, price range, previous ROI, redemptions.
  The price filter matches when the ranges **overlap** (FR-F2.5). Only `APPROVED` creators with an active user are returned (TC-F2.1.4).
- **ROI and redemptions** are always `null` until the campaign and redemption stories exist; using those filters returns nothing (FR-F2.5).
- **Social figures** come from the creator's highest-follower connected account. Creators without one still appear with "—"; a social
  filter leaves them out. Until the Instagram connection works (Sprint 2 fix), these figures are empty.
- **Privacy:** brand results never include phone or contact person.
- **SQL:** the search repositories use `NamedParameterJdbcTemplate` (ranking and `pg_trgm` don't fit JPQL). Only fixed fragments are
  concatenated; all user text is bound as parameters, with `%` and `_` escaped.
- **Deployment:** `pg_trgm` is a trusted extension on PostgreSQL 13+, so the database owner can create it; not yet checked on Railway.
- **Tests:** `SearchTextTest`, `CreatorSearchControllerTest`, `BrandSearchControllerTest`, `BrandProfileControllerTest`,
  `CreatorSearchServiceImplIT`, `BrandSearchServiceImplIT`, `BrandProfileServiceImplIT`, `SearchSchemaIT`; frontend
  `CreatorSearchPage.test.tsx`, `BrandSearchPage.test.tsx`.
- **Planned:** search by Instagram handle (needs the handle stored, with the Instagram fix); results link to `/s/:slug`, still a
  placeholder. The "Start a campaign" button on a result opens the campaign form (§15).

## 15. Create a campaign and send it (UC-F3.1) — built

A brand writes a campaign for **one** creator, saves it as a draft as often as it likes, and sends it (EEC-40). All endpoints are
under `/api/brand/campaigns`, so the existing BRAND guard applies; the brand is always the logged-in user, and a campaign of another
brand is "not found" (404), never "forbidden".

| Method and path | What |
|---|---|
| `GET /api/brand/campaigns` | The brand's campaigns, most recently changed first (name, creator, status, price offered, agreed price) |
| `GET /api/brand/campaigns/{id}` | One campaign in full, including the agreed price, payment deadline and accepted-at once the creator has agreed (EEC-43) |
| `GET /api/brand/campaigns/creators/{creatorId}` | The approved, active creator a form opens with (404 otherwise) |
| `POST /api/brand/campaigns` | Saves a new **draft** (201) |
| `PUT /api/brand/campaigns/{id}` | Replaces the details of a draft |
| `POST /api/brand/campaigns/send` | Creates the campaign and sends it in one step (201): the form was never saved |
| `POST /api/brand/campaigns/{id}/send` | Saves the given details into a draft and sends it |

- **One body for all of them** (`CampaignRequest`): name, `creatorId`, `branchIds`, `priceOfferedCents` (the budget, integer USD cents),
  `startDate`, `lastPostingDate`, `deliverables` (`platform`, `type`, `count`) and `contentRequirements`. Every field may be missing; the
  service decides what is required. The follower offer (UC-F10.1) is not part of it: it has its own endpoint (section 18).
- **Draft vs send.** A draft needs only a **name**; whatever else it contains must still be sensible (a price above 0, a last posting date
  not before the start, own branches only, an approved creator, deliverables with a known type and a count of 1 or more). **Send** also
  needs a creator, at least one branch, a price, both dates (start today or later, **"today" in `flavors.campaign.zone`, default
  `Asia/Beirut`**) and at least one deliverable. Content requirements are always optional. Name: up to 150 characters.
- **Deliverables:** platform `INSTAGRAM` only; types `REEL`, `POST`, `STORY`, `CAROUSEL` (`DeliverablePlatform`, `DeliverableType`).
  The database leaves both open (V3), so another platform is a new enum value.
- **Field errors:** a wrong or missing field returns **400** `ProblemDetail` titled "Invalid campaign" with `errors`, a map from the field
  name to its message, for example `{"startDate": "Pick a start date.", "deliverables[0].count": "Enter 1 or more."}`. All wrong fields come
  back together, and the form highlights each one.
- **Send** runs in **one transaction**: the draft is updated, the status becomes `AWAITING_CREATOR_RESPONSE`, `sent_at` is set,
  `response_deadline` = `sent_at` + 3 days (Timer A; section 16 expires it), a `CAMPAIGN_REQUEST` row is written to `notification` for the
  creator (in-app only, no email) and a `CAMPAIGN_SENT` audit entry is recorded. A refused send saves nothing, not even the new details
  of an existing draft. The row is locked while it is sent, so two parallel sends notify once and the second gets 409.
- **A draft is private.** Only the brand's endpoints can read it, no notification exists until Send, and the creator-side listing of
  campaigns (EEC-43, section 16) shows `status <> 'DRAFT'` only. Drafts and sends are audited (`CAMPAIGN_DRAFT_SAVED`, `CAMPAIGN_DRAFT_UPDATED`,
  `CAMPAIGN_SENT`).
- **Other refusals:** **409** "No branch" when the brand has none (EX-F3.1.3; checked on every write); **409** "Campaign already sent" when
  a sent campaign is changed or sent again.
- **Pages:** the list `/brand/campaigns` (name, creator, price offered, agreed price, status; Edit on drafts; New campaign), the form
  `/brand/campaigns/new[?creator=<id>]` and `/brand/campaigns/:id/edit` (sections Basics, Offer and dates, Deliverables, Content requirements;
  invalid fields get a message under them and a banner on top; Save draft and Send to creator), and the read-only `/brand/campaigns/:id`
  with the creator's deadline and, once agreed, the agreed price, "Pay by" and "Accepted" (EEC-43). "Start a campaign" on a creator search result opens the form with that creator chosen; without one, the form
  has a small creator search. Enter in a field never sends. The price is typed in dollars and sent as cents (`lib/moneyInput.ts`).
- **Tests:** `CampaignServiceImplIT` (TC-F3.1.1 to TC-F3.1.4, EX-F3.1.1 to EX-F3.1.3, every field rule, other brands, parallel sends),
  `BrandCampaignControllerTest` (roles, CSRF, JSON, error bodies); frontend `CampaignFormPage.test.tsx` (send, refused send, draft, reopen
  and edit, no branch, creator picking, deliverables, read-only view), `CampaignListPage.test.tsx`, plus the link audit and
  `CreatorSearchPage.test.tsx`.
- The follower offer is in section 18, payment in section 17.

## 16. Respond to a campaign request (UC-F4.1) — built

- **Endpoints** (`CampaignResponseController`, `CreatorCampaignController`). Answers are `POST` and return `204`. Creator:
  `/api/creator/campaigns/{id}/accept`, `/reject`, `/counter-offer` (body `{priceCents?, deliverables?}`). Brand:
  `/api/brand/campaigns/{id}/counter-offer/approve` and `/decline`. Reads are `GET`: `/api/creator/campaigns` (the creator's requests, never
  drafts), `/api/creator/campaigns/{id}`, and `/api/creator/campaigns/{id}/counter-offer` and `/api/brand/campaigns/{id}/counter-offer`
  (the counter-offer on a campaign). The URL prefix decides the role (SecurityConfig), and the caller is always the logged-in user.
  The campaign responses carry `agreedPriceCents`, `paymentDeadline` and `acceptedAt`.
- **Visibility:** someone else's campaign, an unknown id, and a draft that names the creator all answer `404` (NF-1), so nobody can tell them apart.
  A campaign that exists but can't take this answer (already answered, expired, past the deadline) answers `409`.
- **Rules** (`CampaignResponseServiceImpl`): initial creator responses need `AWAITING_CREATOR_RESPONSE`, brand decisions need `COUNTERED`,
  and final creator decisions need `AWAITING_CREATOR_RECONFIRMATION`. Each action uses its phase deadline and is refused at that instant or later.
  A counter-offer must change the price (above 0), the deliverables, or both. It holds the full proposed terms.
  The unique `counter_offer.campaign_id` is the final guard for one counter-offer per campaign.
- **Locking:** every answer loads the campaign row with `findByIdForUpdate` (`PESSIMISTIC_WRITE`) and checks the status and deadline only after
  that, so two calls on the same campaign never both succeed. The two counter-offer reads run in read-only transactions, where PostgreSQL
  refuses `FOR UPDATE`, so they use a plain `findById` with the same visibility filter and no lock.
- **Outcomes:** direct acceptance starts Timer B and moves to `AWAITING_PAYMENT`. Rejection moves to `REJECTED`.
  Brand approval applies the proposed terms and waits for creator re-confirmation. The creator confirms those terms through
  `POST /api/creator/campaigns/{id}/counter-offer/confirm`, which requires a connected account and starts Timer B.
  Brand decline or creator refusal (`POST /api/creator/campaigns/{id}/counter-offer/refuse`) closes the request as `DECLINED` with no charge.
- **Connected account (FT-68):** a creator with no social account in status `CONNECTED` can't accept a campaign request. `CampaignResponseServiceImpl.acceptCampaign` answers **409** "Account disconnected" (`SocialAccountDisconnectedException`) until she reconnects, after the status and deadline checks. Reject and counter-offer are not blocked, and the campaign stays `AWAITING_CREATOR_RESPONSE` on a refused accept. Tests: `CampaignResponseServiceImplTest` and `CampaignResponseServiceImplIT`.
- **Timer A covers three phases:** the initial response gets 3 days from send, the brand gets 3 days from counter-offer submission,
  and the creator gets 3 days from brand approval to re-confirm. `CampaignResponseExpirationJob` runs every minute
  (`flavors.campaign.response-expiration-cron`, zone `Asia/Beirut`) and rechecks each candidate under the campaign row lock.
  The campaign expires in one transaction per row. Timer B continues to run for 3 days from final acceptance.
- **EEC-73 migration and rollout:** V25 copies the original cutoff into the brand deadline of existing `COUNTERED` campaigns
  and leaves existing phases and payment timestamps intact. Apply V22, V23, V23.1 and EEC-70's V24 in order
  before V25. Merge and deploy EEC-70 before EEC-73.
  Roll out compatible Offer, Proof, Payment, and web builds first. Drain requests and stop all old Campaign instances and their Timer A jobs
  before applying V25. Run the migration and start the new Campaign build before restoring Campaign traffic.
  Old instances can create counters without the new deadline, apply the old cutoff, or open payment at brand approval.
  The follower offer and advisory suggestion remain read-only during creator re-confirmation. Existing suggestions stay
  visible to authorized participants. Existing offers report `NOT_LIVE_YET` and are unavailable for claims and redemption.
- **Notifications** (constants in `Notification`): the brand receives direct responses, counter-offer submissions,
  creator confirmations and refusals, and negotiation expiries. Approval prompts the creator to re-confirm.
  The confirmation notice tells the brand payment is available. Both parties receive notices when the brand response
  or creator re-confirmation window expires.
- **Audit:** every answer and every expiry is audited (`CAMPAIGN_ACCEPTED`, `CAMPAIGN_REJECTED`, `COUNTER_OFFER_SUBMITTED`,
  `COUNTER_OFFER_APPROVED`, `COUNTER_OFFER_DECLINED`, `CAMPAIGN_RESPONSE_EXPIRED`).
- **Pages:** creator `/creator/campaigns` (list of requests) and `/creator/campaigns/:id` (terms, Accept, Reject, counter-offer form, agreed
  price and payment deadline once agreed). Brand: the existing `/brand/campaigns/:id` shows the counter-offer with Approve and Decline while the
  campaign is `COUNTERED`, and the agreed price, "Pay by" and "Accepted" once agreed; the list `/brand/campaigns` has an "Agreed price" column.
- **Tests:** `CampaignResponseServiceImplTest` (the rules, TC-F4.1.1 to TC-F4.1.6, the deadline boundary, the COUNTERED expiry),
  `CampaignResponseControllerTest` (roles, CSRF, status codes and error bodies), `CreatorCampaignControllerTest` (the creator's list and
  detail reads), `CampaignResponseServiceImplIT` (the same flow on the real database, the counter-offer reads, plus concurrent accept/reject,
  approve/decline, counters and expiry runs); frontend `CampaignDetailPage.test.tsx` and `CampaignListPage.test.tsx`.

## 17. Pay and hold the campaign payment (UC-F7.1) — built

The brand pays for a campaign that the creator accepted (`AWAITING_PAYMENT`). The money is held in escrow (`HELD`), and
the campaign goes `ACTIVE`. Timer B (3 days from acceptance) expires the request if nobody paid. EEC-44. Whish Money is the
provider; its setup is in [README.md](README.md#whish-money-payments-eec-44).

| Method and path | What |
|---|---|
| `POST /api/brand/campaigns/{id}/payment` (BRAND, `Idempotency-Key` header required) | Starts the payment. Answers 200 with `checkoutUrl` (where the payer goes) |
| `GET /api/brand/campaigns/{id}/escrow` (BRAND) | The escrow status: `PENDING`, `HELD`, `RELEASED`, `FROZEN` or `REFUNDED` (FR-F7.7) |
| `GET /api/creator/campaigns/{id}/escrow` (CREATOR) | The same, for the creator |
| `GET /api/creator/payments?page=0&size=20` (CREATOR) | One payment-tracking row per received campaign, with `content`, `page`, `size`, `totalElements` and `totalPages` |
| `GET /api/creator/payments/{campaignId}` (CREATOR) | A single payment-tracking row, including campaign context before escrow exists |
| `GET /api/public/payments/callback?externalId=…` | The provider's callback. It only asks for the status (see below) |
| `GET /api/public/payments/return?externalId=…` | The payer's return. Checks the status, then `302` to `/brand/campaigns/{id}?payment=held\|received\|failed\|pending` (`received` is a payment confirmed after the window: not held) |

Non-party and unknown ids answer 404 (NF-1). A campaign that can't be paid now (not `AWAITING_PAYMENT`, window passed) answers
409. The provider being unreachable answers 502, and nothing has changed. Payments switched off answer 503.

### Creator payment tracking (EEC-53)

Payment owns both creator tracking reads. The authenticated creator determines campaign visibility and the
`escrow_payment.creator_id` filter. V18 backfills the escrow owner from the agreed campaign, and new escrows
store it at creation. The existing creator escrow route checks both campaign visibility and escrow ownership.
Anonymous requests return 401, brand and admin requests return 403, and out-of-scope details return 404.

The list covers the creator's non-draft campaigns, newest campaign ID first. `page` is zero based and `size`
is limited to 1–100. Payment asks the campaign read boundary for the current page of names, brand display
names, agreed prices, campaign states, cancellation refund decisions and dispute decisions. It loads escrow
and operation snapshots for that page in a single payment query. Campaigns without escrow carry `escrow: null`.
`AWAITING_PAYMENT` displays **Awaiting payment**, while other campaigns without payment activity display
**No payment**. A checkout already started has a pending or failed charge state. A confirmed late charge that
never entered escrow displays **Payment received outside escrow**.

Amounts are USD integer cents. Escrow carries the original amount and finalized totals. The release operation
supplies the authorized creator gross, fee and net while the payout is in progress. An authorized refund amount
and operation state are separate from `refundedCents`, which records confirmed movement. A dispute can have one
confirmed leg while the settlement remains pending. The finalized split reconciles as
`amountCents = refundedCents + creatorNetCents + feeCents`. The fee applies to the creator's gross allocation.
Payout review, refund retry and simulation flags are safe summaries for the creator. Cancellation and removal
refunds display as pending while the escrow is held. EEC-57 confirms supported demo refunds through a persisted
refund transaction and the resulting escrow state.

- **Provider port** (`PaymentProvider`, `payment/provider/`): `name()` (stored in `escrow_payment.provider`, `WHISH`),
  `startHostedPayment(...)` (returns the hosted checkout URL) and `queryStatus(...)` (`PAID`, `PENDING` or `FAILED`).
  Real card data is entered on the provider's page (FR-F7.2). Adapters are chosen by `flavors.whish.mode`:
  `SimulatedPaymentProvider` (`mock`, the default for dev and tests: no network and no money; its checkout is the return URL, and
  tests set outcomes in code, so no HTTP path can mark a payment paid),
  `WhishPaymentProvider` (`sandbox` or `live`: calls Whish with the credentials from the environment, `RestClient`), and
  `UnavailablePaymentProvider` (`disabled`, the production default), or `DemoPaymentProvider` (`demo`, see below). In the prod profile the mock is not created, so
  `mock` there fails at startup instead of taking fake money.
- **Starting a payment** (`PaymentServiceImpl.startPayment`): the call is idempotent per key (scope
  `brand-payment:{brandId}`, fingerprint = campaign id; the same key for another campaign is refused). Inside the idempotency
  transaction the campaign row is locked, the status and window are checked, the escrow row is created (`PENDING`, the agreed
  price in cents) or reused, and an open `CHARGE` attempt is reused or created. The attempt's `provider_ref` is a random UUID
  (prefixed with `demo:` for demo charges). The provider call comes after that transaction, because an external call can't be rolled back.
  Calling it again for the same attempt is safe. An open attempt is reused, so a second Pay click never opens a second charge.
  **Before a reused attempt (or the attempt of a replayed key) is opened again, the provider is asked for its status** through
  the same `reconcile` path as the callback, because the payer may have paid and closed the tab before the return or the
  callback was processed: `PAID` in the window is held and the click answers 409 "Already paid" (no new checkout); `PENDING`
  reopens the same checkout; `FAILED` opens a fresh attempt; a provider error answers 502 and opens nothing, so a second charge
  can't follow. An attempt created by this very call is not asked about. A replayed key is also re-checked under the lock
  (campaign still `AWAITING_PAYMENT`, window open, attempt still `PENDING`) before the provider is called, so a replay after
  expiry is refused (409). Timer B is unchanged: it never calls the provider.
- **Confirming a payment** (`reconcile`): the callback, the return and the sweep only ask Flavors to check the status. The
  provider's answer is what counts. A payment that is already `SUCCEEDED` needs no provider call. Otherwise the status is queried
  outside any transaction, then applied. **Since EEC-95 P2b payment never changes the campaign and takes no campaign lock** (saga S1
  of [EEC-95-money-flow-design.md](EEC-95-money-flow-design.md)): for a `PAID` answer it asks campaign to activate
  (`CampaignFacade.activate`, `POST /internal/campaigns/{id}/activation`), and **campaign decides under its own row lock** (the same
  lock as EEC-43, `findByIdForUpdate`): `ACTIVATED`, `ALREADY_ACTIVATED` (idempotent per charge) or `REFUSED` (not awaiting payment,
  window closed, another charge already activated it, amount mismatch). Payment then records the answer once on the charge
  (`payment_transaction.activation_outcome`, V15), under its own lock on the escrow row. `ACTIVATED` marks the attempt `SUCCEEDED`,
  the escrow `HELD` (`held_at`) and publishes `payment.escrow-held`, from which the notification service tells both sides
  (`ESCROW_HELD`, EEC-107); campaign has become `ACTIVE`
  and wrote `campaign.activated`, which also lets payment repair a hold whose commit was lost. If campaign does not answer, the
  charge stays `PENDING`, the callback still answers 200, the return page says "pending" and the sweep asks again. `FAILED` marks the attempt `FAILED` and leaves the campaign `AWAITING_PAYMENT` (EX-F7.1.1: the brand retries with
  a new key). A repeat or a concurrent answer finds the payment already recorded and changes nothing (TC-F7.1.4, EX-F7.1.3).
- **Timer B** (`PaymentDeadlineExpirationJob` → `expireOverduePayments`, `flavors.payment.deadline-expiration-cron`, default every
  minute, zone `Asia/Beirut`): expires `AWAITING_PAYMENT` campaigns whose `payment_deadline` has passed. It is campaign's own
  decision (P2b): it works strictly on the deadline and never asks the provider, so it runs even when Whish is down. Both sides get
  `CAMPAIGN_PAYMENT_EXPIRED`, the audit log has `PAYMENT_WINDOW_EXPIRED`, and the `ClosePaymentWindow` command tells payment to mark
  the open attempts `FAILED`. Each campaign runs in its own transaction, under the campaign row lock that activation also takes, so
  a payment and Timer B can't both win: a charge paid after Timer B is refused at activation (below), and one activated before it
  makes Timer B leave the campaign alone.
- **Reconciliation sweep** (`PaymentReconciliationJob`, every 5 minutes): asks the provider about charges still `PENDING`, once
  they are two minutes old (and younger than ten days: Timer B's `ClosePaymentWindow` fails the abandoned ones). It no longer joins
  the campaign (P2b). This covers a callback that never arrived, and a campaign that was down when it did.
- **Late charges:** a payment confirmed at or after the deadline (or on a campaign that is no longer waiting) is refused by campaign
  at activation, recorded as `SUCCEEDED` and logs `PAYMENT_NOT_HELD` (with the refusal reason; event
  `payment.charge-received-not-held`). In demo mode, the same transaction records a full `REFUND` and `PAYMENT_REFUNDED`
  and marks the escrow `REFUNDED` without activating the campaign. Timer B can still expire it. For Whish, the escrow stays
  `PENDING` and the payer is told the charge was received without being held (`payment=received`).
- **Escrow is a Flavors ledger state.** The current Whish integration is collection-only; it implements no hold, refund or payout API. `HELD` means Flavors has recorded
  money that Whish collected. Creator payout capability is unconfirmed while the virtual account application is pending.
  EEC-45's proposed release/payout design is in section 20; account approval alone will not establish payout API access.
- **Schema:** `escrow_payment` and `payment_transaction` (V5) hold it all: the provider reference is unique, so one
  confirmation matches one payment. V15 (EEC-95 P2b) adds `payment_transaction.activation_outcome` and `activation_refused_reason`
  (campaign's decision about a paid charge, written once) and `escrow_payment.last_campaign_version` (commands from campaign are
  applied only if newer than the last one).
- **Pages:** brand `/brand/campaigns/:id` shows **Awaiting payment** with the time left (TC-F7.1.5), the Pay button (a new
  `Idempotency-Key` per click, then a redirect to the checkout), the escrow status, and the return notices. Creator
  `/creator/campaigns/:id` shows the escrow status and that she is waiting for the brand. Both pages check again every 30 seconds
  while the campaign is `AWAITING_PAYMENT`, so the status shows well inside the 1-minute target (NF-3). The escrow block is hidden
  for an expired campaign that was never paid (`PENDING` is not shown then); no escrow status was added for it.
- **Audit:** `PAYMENT_STARTED`, `PAYMENT_FAILED`, `ESCROW_HELD`, `CAMPAIGN_ACTIVATED`, `PAYMENT_WINDOW_EXPIRED`,
  `PAYMENT_NOT_HELD`, and `PAYMENT_REFUNDED` for demo refunds.
- **Tests:** `PaymentServiceImplIT` (TC-F7.1.1 to TC-F7.1.5, EX-F7.1.1 to EX-F7.1.3, idempotent start, concurrent confirmations,
  payment vs Timer B race, sweep, visibility), `WhishPaymentProviderTest` (the adapter against a mocked HTTP server: headers,
  paid only on exact `success`, pending on `status: false`, provider errors), `PaymentControllerTest` (roles, the key header,
  callback and return, already-paid and provider-error answers), `PaymentRestartIT` and `PaymentStartActionTest` (a Pay click on an
  attempt that may already be paid: paid at the provider with the tab closed, still waiting, ended, provider error, paid after the
  window), frontend `CampaignPayment.test.tsx` and `timeLeft.test.ts`.

#### Built-in demo gateway (EEC-95 Part 1)

Use a dedicated local demo database. Set `WHISH_MODE=demo` (`flavors.whish.mode`) for collection,
`FLAVORS_PAYOUT_MODE=simulated` (`flavors.payout.mode`) for creator payouts, and
`FLAVORS_APP_BASE_URL=http://localhost:8088` for the local Compose gateway. From the repository root, run
`docker compose -f deploy/compose/docker-compose.yml up -d --build`. Use the gateway port in the base URL if
you override `GATEWAY_PORT`. For a backend served through Vite, use `http://localhost:5173` as the base URL.
The demo adapter is rejected under `prod` and `production`. Whish is disabled by default under `prod`.

Open a campaign awaiting payment as its brand, select **Pay**, and choose a displayed test card.

- `4242424242424242` approves the payment. If still within the window, the campaign activates and escrow shows **Held**.
  Submit proof as the creator and approve it as the brand. The existing payout job runs the simulated transfer.
- `4000000000000002` declines the attempt. Select **Pay** again to start a new attempt within the window.
- For the late refund, leave checkout open until the campaign's payment deadline, then select the approving card.
  The return shows the refund, and the ledger records the full refund without holding the funds.

The demo checkout accepts only the fixed card choices. The payment and payout adapters use local memory and require
no external payment API, account, or credentials. Use one backend instance for the demo. A backend restart clears
open checkout outcomes and simulated payout provider state. Committed escrow, transactions, and audits remain in PostgreSQL.
- **Not built here:** the real Whish merchant integration. The paths and answer fields come from unofficial notes and are
  configurable (`flavors.whish.create-path`, `status-path`). See the README for what the merchant account must provide.
  Amount and currency must be verified once the official Whish spec is available: the status check does not compare them today.

## EEC-35 — Brand view of a creator's verified portfolio

A logged-in **BRAND** opens `/brand/creators/:creatorId/portfolio` from the creator search results.
`App.tsx` guards this route using `RequireRole` and `AppShell`. The read-only React page
`brand/CreatorPortfolioPage.tsx` loads `GET /api/brand/creators/{creatorId}/portfolio` through
`apiFetch`/`useFetch` (same-origin login cookies). The backend `CreatorPortfolioController` delegates
to `PortfolioViewService` / `PortfolioViewServiceImpl`, which assembles a
`CreatorPortfolioResponse` DTO from the approved creator, connected social accounts, featured
campaigns, tracked redemptions, and reviews. The browser never receives JPA entities.

- **Access:** only logged-in brands may view approved creators; authorization and approval checks
  are enforced server-side, not inferred from frontend labels.
- **Verification:** a campaign result is verified only when its status is `COMPLETED` and it has
  at least one tracked redemption. Unverified results are never given a verified badge. ROI is
  displayed only when returned by the backend; null is shown as unavailable.
- **Metrics:** each connected account's follower count, engagement rate and `lastPulledAt`
  are shown together, so stale figures remain visibly dated. Monetary amounts are integer USD cents.
- **Empty states:** no featured campaigns, no reviews and no social accounts each have an
  explicit message; other portfolio sections remain visible. Failed requests show an error state.
- **Tests:** frontend `CreatorPortfolioPage.test.tsx`; backend `CreatorPortfolioControllerTest`,
  `PortfolioViewServiceImplIT` and `RoiTest`.

## 18. Campaign delivery proof (UC-F5.1, EEC-46) - built

> **Since EEC-95 P2a this section describes the proof service (`services/proof`), no longer a package of the monolith**
> (`docs/Microservices-Proof.md`). Same endpoints, rules and class names; what changed: campaign is another service, so the
> final submit is no longer one transaction with the campaign, and the campaign row lock is not held while editing. **Since
> P2b the final submit is saga S2 of the money-flow design**: proof commits the submission together with the outbox event
> `proof.submission-submitted`, campaign accepts or refuses it under its own lock and answers with an event, and proof
> compensates a refusal.

The creator can prepare one draft for the campaign's current round, replace its links/screenshots, and submit it once.
The campaign must be `ACTIVE`, or `CORRECTIONS_REQUESTED` for a later round. Submitting commits the submission in the
proof service together with the event `proof.submission-submitted`; campaign consumes it under its row lock, re-checks the state
and round, moves to `PROOF_SUBMITTED` and sets Timer C to five days from its acceptance (a few seconds after the submit), then
answers with `campaign.proof-submission-accepted`. The creator's request waits up to three seconds for that answer, so her page
normally shows the result at once; if campaign or the broker is slow or down the event simply waits (nothing is lost, no 503,
sending again is not needed). If campaign refuses (it moved on), the submission goes back to a draft. A proof holds at most 10 links. Screenshots are optional unless the
brand ticked **Ask for screenshots with the proof** on the campaign form (`campaign.screenshots_required`, V9, frozen with
the other terms when the campaign is sent); then a final submission needs at least one (FR-F5.1). There may be at most
five, each at most 5 MiB; the declared content type must match a PNG, JPEG, GIF or WebP signature, and the file must be
a complete, undamaged image of at most 25 megapixels (see image checks below). SVG is deliberately refused.

| Method and path | Who | What |
|---|---|---|
| `GET /api/creator/campaigns/{campaignId}/proof` | assigned CREATOR | All submitted versions plus her current draft |
| `PUT /api/creator/campaigns/{campaignId}/proof/draft` | assigned CREATOR | Save multipart `proof` JSON and optional `files`; null fields keep existing values and empty lists clear them |
| `POST /api/creator/campaigns/{campaignId}/proof/submit` | assigned CREATOR | Validate and freeze the current round as a submitted version; returns 201 |
| `GET /api/brand/campaigns/{campaignId}/proof` | owning BRAND | Submitted versions only; never the draft |
| `GET /api/admin/campaigns/{campaignId}/proof` | ADMIN | Submitted versions only |
| `GET /api/proof-files/{fileId}` | authorized CREATOR, BRAND or ADMIN | Proxy one private screenshot after ownership/state checks |

- **Who sees what:** a creator sees a campaign's proof only once it is sent to her: like her campaign pages (§16), a
  campaign still in `DRAFT` that already names her answers 404 on every creator proof endpoint (read, save, submit,
  screenshot download), exactly like someone else's campaign or an unknown id (NF-1).
- Draft saves and final submission take the campaign row lock (`CampaignRepository.findByIdForUpdate`), the same lock the
  request answers and payments use, so they run one after the other. Database partial unique indexes still enforce one
  draft and one submitted version per round if two app instances receive the same operation.
- A final submission requires at least one absolute HTTP(S) link, and every row must be one: a blank row next to a valid
  link is refused, not dropped (EX-F5.1.2). Drafts may be incomplete. Every submitted row is immutable through this API
  and later correction rounds create new rows, so earlier versions are retained.
- **Image checks** (`ProofImageIntegrity`, after the signature check). A valid signature says nothing about the rest of
  the file, so: PNG chunks are walked to `IEND` with every CRC checked, then the image is decoded; JPEG is decoded and
  any decoder warning (a missing end marker, a short data segment) counts as damage; GIF blocks are walked to the trailer
  and the first frame is decoded; WebP has no JDK decoder, so its RIFF size, every chunk length and the VP8/VP8L/VP8X
  header are checked, and the data the header announces must follow it (a VP8 frame's first partition and token data,
  VP8L image data, the image inside each animation frame), so a header-only file is refused. Damage that still decodes
  cleanly cannot be seen (JPEG has no checksums, and WebP data is not
  decoded). Resource limits: the size is read from the header and refused above 25 megapixels before any decoding;
  decoding subsamples to at most 1024 pixels per side, skips metadata (compressed text chunks are never inflated),
  reads from memory (no temporary files), and at most two uploads are decoded at a time.
- `DeliveryProofMapper` converts the proof rows into `DeliveryProofResponse` (the mapper rule in §3); the service only
  decides which versions each role may see.
- `PROOF_DRAFT_SAVED` and `PROOF_SUBMITTED` are written through the append-only audit log in the same transaction as the
  change in the proof service; `PROOF_SUBMISSION_REVERTED` records a compensation (campaign refused the submission).
- Screenshot metadata is transactional PostgreSQL data. Bytes use `ProofFileStorage`: filesystem under the `dev` and test
  profiles, and a private S3-compatible Railway Bucket elsewhere. New objects are removed after a database rollback; replaced
  draft objects are removed only after commit. An unknown commit outcome keeps the objects to avoid losing evidence.
  Submitted objects have no delete endpoint.
- API responses expose an authenticated download URL, never the storage key. Downloads use `Cache-Control: no-store`,
  `Content-Disposition: inline` and `X-Content-Type-Options: nosniff`.
- **Pages:** both campaign pages show the proof from `ACTIVE` on (`showsProof` in `api/proof.ts`), as their own components
  so the pages only gain one block each. The creator's `CreatorProofSection` edits the round's draft: up to 10 link rows
  and a dropzone for screenshots, checked in the browser first (type, 5 MB, at most 5). A screenshot is saved as soon as
  it is uploaded, as the design's dropzone says; every save also sends the links on screen, so nothing typed is lost.
  **Send proof** asks for a confirmation inline, like the admin's reject form, then shows Timer C (`ReviewTimer`,
  redrawn every minute until it ends). Before that it
  refuses an empty or invalid row and marks it, and asks for a screenshot when the campaign requires one. A correction
  round starts from the last version's links (screenshots are uploaded again). The brand's `BrandProofSection` is
  read-only and checks for a new version every 30 seconds while one can arrive (`ACTIVE`, `CORRECTIONS_REQUESTED`), so
  a sent version shows within a minute without a reload (FR-F5.5); when the status changes the page reloads its header.
  Both list the sent rounds newest first with `ProofRounds`; only the newest starts open. `apiFetch` sends a `FormData`
  body unchanged so the browser sets the multipart boundary.
- **One campaign at a time:** both sections are keyed by the campaign id, so opening another campaign (same route,
  new id) starts them from scratch, and an answer that arrives after leaving (a save, a send, a check) is ignored
  instead of being shown on, or reported to, the next campaign. The brand page also drops a `campaignOverride` that
  belongs to another campaign.
- Since P2a these tests run in `services/proof` against a stand-in for campaign (`FakeCampaignConfiguration`), plus
  `ProofSubmissionSagaIT` (success, campaign unreachable then replay, campaign refuses then proof compensates, duplicate
  accept), `RestCampaignFacadeTest`, `InternalProofApiIT`; campaign's side is `InternalCampaignApiIT` and
  `CampaignEventHandlersIT`, and campaign's client is `RestProofFacadeTest`; the saga itself is `ProofSubmissionSagaIT`.
- Tests: `DeliveryProofControllerTest`, `DeliveryProofServiceImplTest` (including required and optional screenshots),
  `ProofImageValidatorTest` (real images of each type; cut off anywhere, damaged chunks, damaged data with valid
  checksums, broken WebP headers, header-only WebP files, too many pixels, the 25-megapixel edge),
  `FileSystemProofFileStorageTest`, `S3ProofFileStorageTest`, and `DeliveryProofServiceImplIT` (draft privacy, final
  submission/Timer C, invalid and blank links, required screenshots, version retention, ownership, transactional
  object cleanup, concurrent submission, limits and content validation, a cut-off screenshot leaves nothing stored);
  `BrandCampaignControllerTest` and `CampaignServiceImplIT` for the campaign setting; `CreatorProofVisibilityIT` (a
  draft naming the creator answers on every creator proof and review endpoint exactly like an unknown campaign).
  Frontend `CreatorProofSection.test.tsx` (blank rows, required screenshots, a clean form and ignored late answers
  after switching campaigns), `BrandProofSection.test.tsx` (the 30-second check, navigating between campaigns, a late
  check), `CampaignFormPage.test.tsx` (the checkbox), `ReviewTimer.test.tsx` (the countdown moves while the page is
  open), `client.test.ts` (FormData) and `timeLeft.test.ts`.
  `CampaignPayment.test.tsx` and `CreatorCampaignDetailPage.test.tsx` stub the proof section, since they test payment
  and the request answer only.

## 19. Campaign delivery review (UC-F6.1, EEC-47) - built, payment follow-ups deferred

This increment depends on EEC-46. It implements review decisions and correction rounds, backend and pages, not the
payment/dispute stories. V5 already owns `proof_review`, so no new migration is required.

| Method and path | Who | What |
|---|---|---|
| `POST /api/brand/campaigns/{campaignId}/proof/{submissionId}/review` | owning BRAND | JSON `{decision, reason}`; decision is `APPROVED`, `CORRECTIONS_REQUESTED` or `REJECTED`; returns 200 including on an identical retry |
| `GET /api/brand/campaigns/{campaignId}/proof/reviews` | owning BRAND | Agreement (dates, content requirements, screenshots required, platform/type/count), decision history and available decisions for the latest final submission |
| `GET /api/creator/campaigns/{campaignId}/proof/reviews` | assigned CREATOR | Read-only agreement/history, including correction/rejection reasons |
| `GET /api/admin/campaigns/{campaignId}/proof/reviews` | ADMIN | Read-only agreement/history |

- Proof links/images remain at the EEC-46 endpoints. The brand checks them manually against the agreement; this API
  does not claim to verify posts on an external platform. The agreement is read from the `Campaign` entity (dates,
  content requirements, the screenshot setting, deliverables) and converted by `ProofReviewMapper.toAgreement`, like
  every other response (the mapper rule in §3); this story does not edit campaign terms.
- The decision loads the campaign with `CampaignRepository.findByIdAndBrandIdForUpdate`, which filters by the owning brand,
  so another brand cannot lock the campaign. It is the same row lock as EEC-46 and the request answers, and a new decision
  is accepted only on the latest submitted version while its campaign is `PROOF_SUBMITTED` and the current time is
  strictly before Timer C.
- A correction request increments `correction_rounds_used`, sets `CORRECTIONS_REQUESTED`, and clears the old deadline.
  EEC-46 then accepts a new final submission and starts a fresh five-day deadline. After two correction requests, only
  approve/reject remain available. Every review and submitted version is retained.
- A rejection requires a non-blank reason. Reasons are trimmed and limited to 2000 characters. Correction reasons are
  optional under the current acceptance criteria. Missing decisions and oversized reasons return field errors (400);
  inaccessible proofs return 404; a stale/expired/contradictory decision returns 409.
- One review per submission is enforced by V5's unique constraint. Identical retries return the original row, even after
  its deadline or a later round, without repeating the audit or consuming another correction round. A different decision
  or reason for the same submission is refused. Audit actions (`PROOF_APPROVED`, `PROOF_CORRECTIONS_REQUESTED`,
  `PROOF_REJECTED`) commit with the review and campaign change.
- Decision timestamps are normalized to PostgreSQL microseconds before persistence, so an identical retry returns the
  same timestamp. The deciding user's id stays in the database and audit log; review responses do not expose it.
- **Pages:** the brand's `BrandProofSection` also loads the reviews. `ProofReviewPanel` shows only while the backend lists
  decisions: Timer C, the agreement to check against, and Approve / Request corrections / Reject, each confirmed
  inline (a rejection needs a reason; a correction note is optional). After a decision the section and the page header
  reload. Both sides show the decision on the newest version with `ProofOutcome`, matched against the versions on screen
  so a version sent a moment ago never shows an older decision, and `ProofRounds` marks each round with its decision and
  reason. Because the campaign stays `PROOF_SUBMITTED` after approve/reject, `ProofOutcome` says what happened and that
  release or a dispute is not available yet, instead of relying on the status chip. If the creator's reviews can't be
  loaded, the proof form still works without them.
- **Kept current:** with reviews, the brand's view also changes from outside the page: a decision made in another tab
  or session can ask for corrections, which leads to a new version. So `BrandProofSection` checks every 30 seconds while
  the campaign is `ACTIVE`, `PROOF_SUBMITTED` or `CORRECTIONS_REQUESTED` (not only while a version can arrive, as in
  §18), and stops once nothing can change (`COMPLETED`, `DISPUTED` and the other end states).
- **Creators:** the reviews endpoint follows the same rule as the proof (§18): a campaign still in `DRAFT` answers 404
  to the creator it names, so its agreement is not shown before it is sent.
- **Per version, per campaign:** `BrandProofSection` keys `ProofReviewPanel` by the version under review, so its
  state (the choice, the reason, "decided") belongs to that version: when the creator sends a corrected version, the
  controls come back for it. The section itself is keyed by the campaign (§18). Its reloads (the 30-second check from
  §18, and the one after a decision) are numbered and only the newest answer is shown, so an older answer that arrives
  late can't replace a newer one. A decision that finishes after the brand has left is not reported to the page.

**Deferred integration, not a completed financial workflow:** approval/rejection clears Timer C but leaves the campaign
`PROOF_SUBMITTED` while the required follow-up is pending. `ProofReviewResponse.requiredFollowUp` is `RELEASE_PAYMENT`,
`FREEZE_PAYMENT_AND_OPEN_DISPUTE`, or `RESUBMIT_PROOF`. The saved `proof_review` is the durable decision record; it is
not a successful payout/dispute. EEC-45 Step 3 now creates a durable release operation and authorization audit atomically
with approval (see section 20), and identical approval retries repair legacy missing operations. Step 5
freezes escrow atomically with rejection. Step 6 can confirm explicitly simulated payouts and complete campaigns.
There is no real payout adapter or dispute creation/`DISPUTED` transition. Real payout capability and EEC-54
dispute processing remain pending before this flow is complete end to end with real funds.

`ProofReviewService.findOverdueCampaignIds()` supplies at most 100 unanswered, overdue current submissions for the
Timer C authorization job (section 20). It excludes reviewed versions, existing operations, ineligible escrow,
historical rejections, and campaigns in `CORRECTIONS_REQUESTED`, even if an old deadline remains.
Each candidate must be locked and rechecked; this method is only a read snapshot. Step 4 authorizes release
automatically but does not transfer funds. The financial/dispute portions of TC-F6.1.1/TC-F6.1.4 remain pending.

Tests: `ProofReviewServiceImplTest` and `ProofReviewControllerTest` cover the decision rules, retry behavior, privacy,
role/CSRF guards, validation and deadline boundaries without Docker. `ProofReviewQueryTest` validates Hibernate query
translation without a database. `ProofReviewServiceImplIT` covers PostgreSQL mappings,
persisted decisions/audit, the complete correction/resubmission cycle, concurrent decisions, agreement reads (including
the screenshot setting), overdue filtering, and approval and rejection each recorded within five seconds (FR-F6.6).
`ProofReviewApiIT` times both decisions through the whole HTTP stack (security, JSON, controller, PostgreSQL). CI must
run the integration suite; test timings alone do not establish NF-4 in production. Frontend: `BrandProofSection.test.tsx`
(agreement, each decision and its confirmation, reason rules, the last round, an expired review time, fresh controls
for a corrected version, a decision that finishes after navigating, an open page kept current while corrections are
requested in another session and the creator resends) and `CreatorProofSection.test.tsx` (correction
reason and rounds left, approval and rejection notes, missing reviews).

## 18. Follower offer (UC-F10.1) — built

The brand sets up the discount the creator's followers get at the restaurant (EEC-41). There is **one offer per campaign**
(`offer.campaign_id` is unique, V4), linked to the campaign and, through it, to the creator.

| Method and path | What |
|---|---|
| `GET /api/brand/campaigns/{id}/offer` | The offer, or **204** when none has been set up yet |
| `PUT /api/brand/campaigns/{id}/offer` | Sets up the offer, or replaces all its conditions (the same call does both) |

Both are under `/api/brand/**` (BRAND only, CSRF on the PUT). Another brand's campaign is 404, as in section 15.
The gateway and Kubernetes Service route these paths to `services/offer` (EEC-102).

- **Body** (`OfferRequest`): `discountPercent`, `expiresOn` (the last day it works, `"2030-02-01"`), `validDays` (`["MONDAY", ...]`),
  `validFrom` and `validTo` (`"14:30"`), `allBranches`, `branchIds`, `minPurchaseCents`, `maxRedemptions`, `perPersonLimit`.
  The four numbers are bound as `BigDecimal`, so they reach the checks exactly as sent: as `Integer`, Jackson would cut `100.9` down
  to `100` before the range check. Only whole numbers are accepted (`20` or `20.0`); a fraction gets a field error.
- **Creator first (FR-F10.1):** the offer is linked to the campaign and its creator. A draft can be saved with a name only, so a
  campaign without a creator answers **409** "Creator required", and the page shows "Choose the creator first" with a link to the
  draft. The draft form shows the offer link only once a creator is chosen.
- **Rules** (`OfferServiceImpl`). Required: a discount from 1 to 100 (EX-F10.1.3) and an expiry that is today or later ("today" in
  `flavors.campaign.zone`, default `Asia/Beirut`). Everything else has a default: every day; all day (both hours empty; one alone is
  refused, and the end must be after the start, so hours past midnight are not supported yet; whole minutes only, since the page shows
  hours and minutes and seconds would be lost on the next save); all branches (or one or more of the
  brand's **own** branches, EX-F10.1.2); no minimum bill (0 or more); no maximum (1 or more); **one use per person** when no limit is
  given (EX-F10.1.1; at most 100).
- **Expiry:** the offer works through the whole expiry day, so `expires_at` = the next midnight in `Asia/Beirut`.
- **Field errors:** **400** `ProblemDetail` titled "Invalid offer" with `errors` (field name → message), every wrong field at once,
  like "Invalid campaign". Nothing is saved.
- **When it can change:** while the campaign is `DRAFT`, `AWAITING_CREATOR_RESPONSE`, `COUNTERED` or `AWAITING_PAYMENT`. After that
  diners may hold QR codes for it, so a change answers **409** "Offer locked". The save locks the campaign row (`findByIdAndBrandIdForUpdate`,
  the lock the payment takes to activate it), so an offer change and the activation can't overlap: a change that waited for the
  activation then sees `ACTIVE` and is refused. The same lock makes two first saves run one after the other, so the second updates the
  offer instead of inserting a second one.
- **Optional at send:** a campaign can be sent without an offer. Whether Send should require one is an open question for the team.
- **Is it live (FR-F10.4)?** Worked out on every read, never stored (`OfferState`), in this order: `ENDED` (the campaign is completed,
  cancelled, removed, rejected, declined or expired), `EXPIRED` (past `expires_at`), `FULL` (redemptions reached the maximum), `LIVE`
  (campaign `ACTIVE` only, as FR-F10.4 and V4 say), `IN_REVIEW` (campaign `PROOF_SUBMITTED` or `CORRECTIONS_REQUESTED`: the creator
  has posted, the campaign never goes back to `ACTIVE`, so the offer has stopped), `PAUSED` (campaign `DISPUTED`), otherwise
  `NOT_LIVE_YET`.
  The response also carries `redemptions` (rows in `redemption`) and `editable`. Claims check this same state, the
  restaurant-local schedule and the per-person limit. Redemption also checks the branch and minimum bill.
- **Code:** `Offer` (entity, `@ElementCollection` for `offer_branch`; `valid_days` is the V4 bitmask, Monday = 1 ... Sunday = 64, every
  day = 127), `OfferRepository`, `OfferMapper`, `BrandOfferController`, and `OfferExceptionHandler` (its own advice, so it does not touch
  `GlobalExceptionHandler`). No migration: V4 already has the tables.
- **Audit:** `OFFER_CREATED`, `OFFER_UPDATED` (entity `campaign`, with the offer id and discount).
- **Page:** `/brand/campaigns/:id/offer` (`OfferPage`): discount, last day, days, hours, branches, minimum bill (typed in dollars, sent
  as cents), maximum uses and uses per person, with the server's messages under each field. Read-only once the campaign is active or
  over, with the live state and how often it was used. Linked from the campaign page and from a saved draft. Each load is marked with
  its campaign, so moving to another campaign's offer shows "loading" until that campaign's offer arrives, never the previous one;
  the fields are locked while a save is on its way. An open page reads the offer again every minute and when the brand comes back
  to the tab, so its state stays current; only the status is refreshed, never what the brand is typing.
- **Tests:** `OfferServiceImplIT` (TC-F10.1.1 to TC-F10.1.4, EX-F10.1.1 to EX-F10.1.3, every field rule, fractions refused, a
  name-only draft, saving again, the lock after `ACTIVE`, two first saves at once, a change during activation, other brands, and
  the live states on the real database), `OfferServiceImplTest` (the state for every campaign status, the day bits),
  `BrandOfferControllerTest` (roles, CSRF, JSON, raw `100.9` reaching the checks uncut, 204, error bodies); frontend
  `OfferPage.test.tsx` (including moving between two campaigns' offers, the fields locked while saving, no creator yet, and the
  status refreshed on an open page).

### EEC-102 · Offer service extraction

The offer service owns `offer`, `offer_branch`, `offer_claim`, `redemption` and `scan_failure`. It uses the monolith's
Postgres database with Flyway off. The existing V4 migration owns the schema, including its existing foreign keys.
This extraction adds neither a migration nor a foreign key.

- The brand's offer GET and PUT moved to the offer service with their tests. Identity issues the JWTs the service
  validates. The claim, public offer and scan prefixes route to the service so those stories can add their handlers
  there. On this base, there were no handlers to move for these prefixes.
- Until EEC-101 moves the storefront to the creator service, the monolith checks whether it can be shown and reads offers through
  `GET /internal/offers/v1/storefront/{creatorId}` (`InternalOffersV1`, for Khalil's review). The endpoint requires
  the shared internal key and is reachable only directly from the internal network. The gateway does not forward it.
  The storefront response fields stay the same. At the EEC-101 cutover, keep creator's storefront and remove the
  monolith storefront and its temporary client together.
- Brand offer reads, storefront listings, and diner claims use the same expiry and redemption-cap rules. Storefronts
  and diner claims get campaign eligibility from offer's `offer_campaign_status` projection. Offer applies
  `campaign.status-changed` through its RabbitMQ inbox and only accepts newer campaign versions. The brand's offer view
  also reads committed removals from the projection. The storefront shows valid days and hours as restrictions. The
  offer service checks the schedule at claim time (EEC-42), and EEC-49 must enforce it at redemption time.

| Temporary cross-domain access | Purpose |
|---|---|
| Offer service reads `campaign.id`, `brand_id`, `creator_id`, `status` | Scope brand requests, link offers to creators and preserve pre-activation offer editing. The brand save locks the campaign row to serialize with activation and concurrent saves. |
| Offer service reads `branch.id`, `brand_id`, `name`, `location` | Validate selected branches and show public locations in the storefront. Name the branches in the brand's redemption details (EEC-51). |
| Offer service reads `brand.user_id`, `business_name` | Display the restaurant name in the storefront. |
| Offer service reads `creator_profile.user_id`, `verification_status`, `storefront_slug` and `app_user.id`, `status` (EEC-42) | Issue and show diner claims only while the creator's storefront is public: approved, active and with a slug. |
| Offer service appends to the shared `audit_log` | Keep the existing offer audit events in the offer transaction. Audit identifies the caller from the JWT. |
| Monolith reads `redemption.campaign_id`, `bill_cents`, `discount_cents` | Keep portfolio redemption counts and ROI using read-only SQL until the creator service owns that view. |

Start the Compose stack with `docker compose -f deploy/compose/docker-compose.yml up -d --build`. It starts the offer
service by default. The [Minikube setup](../deploy/k8s/README.md) lists the app images to build.
Backend Flyway migration V17 creates and seeds `offer_campaign_status` during the shared-schema phase. Offer owns the
projection at runtime. Backend and offer declare the same durable `offer.events-in` subscription so it can accumulate
events while offer is down. Offer readiness checks PostgreSQL and RabbitMQ.
Outside Compose and Minikube, set `FLAVORS_OFFER_URL` on the monolith and supply the same `FLAVORS_INTERNAL_KEY`
to it and the offer service. A deployment of the monolith alone cannot serve the extracted offer API or load storefront offers.

### EEC-42 · Personal offer claims (UC-F10.2)

- An anonymous diner submits a phone number and consent to `POST /api/public/offers/{offerId}/claims`. The
  offer service checks that the creator has an active public storefront, the offer is live and within its valid
  local day and hours, and the phone has remaining uses. It returns the existing unused code on retry. Completed
  redemptions count against the phone's limit. Issuing a code does not reserve a redemption.
- The claim transaction locks offer's campaign projection row before checking availability or looking up an unused
  code. This serializes concurrent claims with each other and with the consumer's status updates. An offer with no
  projection cannot issue a claim. EEC-49 should use the same offer-side lock before applying a redemption. V4's
  partial unique index also prevents two unused codes for one normalized phone and offer. The claim links to the
  campaign and creator through the offer.
- Phone input normalizes to E.164, defaulting to Lebanon for national numbers. V4 stores an AES-GCM ciphertext
  (12-byte nonce followed by ciphertext and tag), a per-offer HMAC-SHA256 lookup, and the consent timestamp.
  Neither creator nor public responses contain the phone. Any brand-facing display added with redemption must mask it.
- The QR encodes a random token only. The page keeps it in `/claim#<token>` so it does not enter request URLs.
  The page sends `X-Claim-Token` to `GET /api/public/claims`, which returns the claim state and public offer
  terms with `Cache-Control: no-store`. Once offer consumes `REMOVED`, new claims and claim retries are refused and
  existing unused claims return `UNAVAILABLE`. Redeemed claims keep their status. A used or unavailable claim hides
  the QR.
- Two distinct Base64-encoded 32-byte keys go to the offer service as `FLAVORS_CLAIM_ENCRYPTION_KEY` and
  `FLAVORS_CLAIM_LOOKUP_KEY`. Compose and the Kubernetes base ship throwaway values; every real environment sets
  its own and keeps them stable. Missing keys disable new claims while the existing offer routes stay available.
  See the [local setup](README.md#offer-claim-keys-eec-42).
- Claims add one temporary cross-domain read (listed in the EEC-102 table): the creator's storefront must be public
  (approved, active, with a slug), the same rule the storefront page applies.

## 20. Escrow release and creator payout (UC-F7.2, EEC-45) — simulation built, real payouts blocked

> **Since EEC-95 P2b the release is a saga between campaign and payment** ([EEC-95-money-flow-design.md](EEC-95-money-flow-design.md)
> S3 to S5; `docs/package-boundaries.md` §2.4). *Campaign decides, payment executes.* The steps below describe how it was built;
> read them with these changes: `EscrowReleaseService` is gone. **Approval** (in the review's transaction) and **Timer C**
> (`ProofReviewService.authorizeOverdue`, campaign-local) now authorize the release *on the campaign row* (V15: `release_*`
> columns, `state_version`), irrevocably, and write the `AuthorizeRelease` command to the outbox; **payment executes it**
> (`EscrowCommandService`, under its own escrow lock) by creating the same V10 operation with the same 15% snapshot. A
> **rejection** writes `FreezeEscrow`, and payment freezes. Payment checks with campaign (`CampaignFacade.releaseAuthorization`)
> right before it dispatches a payout, records every confirmed transfer unconditionally (the old drop of a confirmation when
> eligibility lapsed is fixed), and tells campaign with `payment.payout-confirmed`, which completes the campaign once. Campaign
> and payment no longer share a transaction: a release is visible in payment (and the campaign `COMPLETED`) a few seconds
> after the decision. The recovery of legacy approved reviews is SQL in V15 plus the replay of an approval. The test classes named below
> as `EscrowReleaseTimerCTest`, `EscrowReleaseServiceImplTest` and `EscrowReleaseServiceImplIT` became
> `ProofReviewServiceImplTest` (Timer C rules), `EscrowCommandServiceImplTest` and `ReleaseSagaIT`; `EscrowReleaseTimerCIT`
> and `EscrowFreezingIT` run the same scenarios through the message flow.

The updated sprint boundary and implementation contract are documented in
[EEC-45-release-payout-design.md](EEC-45-release-payout-design.md). Step 2 adds V10's durable release
operation, entity/repository, and persistence tests. Step 3 adds `EscrowReleaseService` / implementation,
approval authorization in the review transaction, and explicit recovery of legacy approved reviews.
Step 4 adds automatic deadline authorization; Step 5 freezes escrow after rejection. Step 6 executes
and reconciles explicitly simulated payouts. Production payouts remain disabled.

- Approval or an unanswered five-day deadline authorizes a durable release operation. Both paths use
  the same campaign lock, immutable fee/net snapshot, and one-operation-per-escrow identity.
- `RELEASED` retains its V5 meaning: confirmed creator payment. Authorization and provider acceptance
  leave escrow `HELD`, with separate payout status; only authoritative confirmation completes payout.
- EEC-45 is Sprint 2; EEC-54 is Sprint 3. Step 5 records rejection and freezes escrow atomically.
  The existing persisted rejection review is EEC-54's input. No dispute-opening service, handoff table,
  dispute migration, evidence, or resolution is added. Dispute creation and the `DISPUTED` campaign
  transition are deferred to EEC-54; Sprint 2 leaves the rejected campaign `PROOF_SUBMITTED` with frozen funds.
- Payout submission/status calls run outside database transactions. Unknown outcomes require reconciliation
  before retry; database idempotency alone cannot guarantee an external transfer occurs only once.
- Whish virtual account approval is pending. Payout/transfer/refund/status-query capabilities and the
  two-business-day settlement target are unconfirmed. Collection settings must not enable payouts.
- Development and tests may explicitly enable the separate simulated payout adapter; production payouts remain disabled.
  V10 adds `escrow_release_operation` only, with unique escrow/operation keys, immutable fee/net snapshots,
  source/review checks, provider references, timestamps/leases/counters, and guarded payout-state transitions.
  It never changes escrow itself. Step 3 uses the campaign lock and unique operation identity to prevent
  duplicate authorizations; review, authorization and audits commit or roll back together. Recovery scans
  eligible legacy approvals in keyset batches and rechecks each under the campaign lock in its own transaction.
  No provider, worker, API change, or freezing orchestration is implemented in Step 3.

Step 4 adds `EscrowReleaseDeadlineJob`, `EscrowReleaseProcessingService` / implementation, and
`EscrowReleaseService.authorizeOverdue`. The job runs every minute by default in `Asia/Beirut`, using
`flavors.escrow.release-deadline-cron` / `flavors.escrow.release-deadline-zone` (cron `-` disables it).
Each invocation handles at most 100 candidates from the existing overdue query. The batch holds no
transaction; each candidate runs in a separate `REQUIRES_NEW` transaction through the release-service
proxy. Failure rolls back only that campaign and leaves it discoverable for a later run.

Timer C locks the same campaign row as reviews/submissions, then checks the latest current submitted
round, deadline <= current time, no current decision or historical rejection, `HELD` escrow with the
agreed amount, and no existing release. Approval and Timer C share authorization creation, the entity's
15% fee/net snapshot, and `ESCROW_RELEASE_AUTHORIZED` audit (source `APPROVAL` or `TIMER_C`). Timer C
atomically clears the completed deadline and stores no brand review. Concurrent scans serialize under
the campaign lock; unique escrow/operation keys provide the persistence backstop. Corrections cancel
the old cycle; resubmission retains its fresh five-day window. No payout, escrow transition, freezing,
dispute, API, or frontend change belongs to Step 4.

`EscrowReleaseTimerCTest`, `EscrowReleaseDeadlineJobTest`, and PostgreSQL `EscrowReleaseTimerCIT`
cover deadline boundaries, correction/resubmission cycles, repeated and concurrent runs, approval races,
ineligible escrow, bounded batches, audit rollback, failure isolation, and restart recovery.

Step 5 adds `EscrowReleaseService.freezeForRejection`, invoked by the existing review endpoint for a
new rejection and an identical retry. The method requires the review transaction (`MANDATORY`),
reuses the campaign lock, verifies latest/current proof and the owning brand's persisted rejection,
and refuses any existing release operation. It uses the existing escrow lookup after locking and
the guarded `EscrowPayment.freeze` transition. Review, deadline clearing, `PROOF_REJECTED` audit,
escrow `HELD` -> `FROZEN`, and `ESCROW_FROZEN` audit commit or roll back together.

Frozen retries change neither timestamps nor audit; retrying a legacy rejection can repair held
escrow without duplicating its review. New rejections retain existing endpoint ownership and deadline
checks. Timer C and rejection serialize on the campaign lock: a committed rejection prevents
authorization, and a committed expiry closes manual review. Release guards exclude rejected/frozen
escrow. No payout execution, dispute creation, frontend, API display, or migration change is added.
The persisted rejection and frozen escrow remain discoverable by EEC-54; campaign stays
`PROOF_SUBMITTED`. `EscrowFreezingIT` covers rollback on audit/update failures, idempotency, ownership,
history, and Timer C races; entity/service tests and the existing HTTP test verify freezing too.

Step 6 adds a separate `PayoutProvider` port, `PayoutRequest`/`PayoutResult`, `PayoutConfig`,
`SimulatedPayoutProvider`, `UnavailablePayoutProvider`, `EscrowPayoutService` / implementation,
and `EscrowPayoutJob`. Collection settings cannot enable payouts. `FLAVORS_PAYOUT_MODE` defaults to
`disabled`; explicit `simulated` requires dev/test and is rejected in prod/production, including mixed
profiles. No real adapter or beneficiary onboarding exists. FR-F7.12 remains pending verified external
payout capability and confirmation of the two-business-day SLA. Simulation never transfers real money.

The worker selects up to 100 due operations per minute (cron/zone `flavors.payout.processing-cron` /
`flavors.payout.processing-zone`, default `Asia/Beirut`, cron `-` disables it). It prepares in one short
transaction, invokes the provider without a transaction, and applies results in another transaction.
Preparation uses database idempotency then campaign/operation locks, checks eligibility, pins the
destination/provider and one net `RELEASE` transaction, and persists `UNKNOWN` with a two-minute UUID
lease before dispatch. The external reference remains the immutable operation key across attempts.
Fees/net are copied from the stored snapshot, never recalculated.

Pending acknowledgement does not release funds. Unknown/expired-lease work only queries; a query timeout
or ambiguous missing result never permits resubmission. Backoff is one minute. Only definitive failure
explicitly safe to retry can dispatch again, using the same logical operation/transaction. Results must
match the request identity and active lease token. Confirmation atomically marks operation `CONFIRMED`,
transaction `SUCCEEDED`, escrow `RELEASED` with snapshot amounts/timestamp, campaign `COMPLETED`, and audits.
Each candidate is isolated; rollback after provider acceptance leaves the durable unknown claim for
reconciliation. Payout audits and references explicitly identify simulation. No API/frontend change or
notification is added in Step 6.

The simulator ledger is in memory. A worker interruption can reconcile an accepted simulation while
the ledger survives; losing that ledger leaves unknown operations held for inspection, without a blind
retry or fabricated success. Production needs a verified durable provider lookup contract, credentials,
destination onboarding, and SLA agreement before real payouts can be enabled.

Step 7 extends the existing ownership-checked brand/creator escrow GET responses through `EscrowMapper`.
It retains the old escrow fields and adds nullable snapshot fee/net, payout status, authorization source,
authorization/submission/confirmation timestamps, simulation labelling, and a non-sensitive availability
flag. Read-only repeatable-read transactions give one coherent escrow/operation snapshot. No provider
reference/destination, operation key, lease, transaction ID, credential, or internal error is returned.
There is no new public release endpoint or expansion of role/ownership access.

Both campaign detail pages render the shared `EscrowPanel`: held funds without an operation, authorized,
submitted, unknown/reconciling, failed, confirmed/released, frozen, and refunded states remain distinct.
Fee/net are stored snapshot values; simulation is explicitly labelled as no real transfer. Review approval
now says release authorized, and rejection says frozen with dispute handling deferred to Sprint 3 EEC-54.
`showsEscrow` retains terminal/frozen records. No provider behavior or production enablement changes.

Campaign pages remount on campaign ID changes; the panel also keys state by viewer/campaign. Late answers
are ignored on unmount or changed refresh dependencies. Visible unfinished escrow refreshes every 30
seconds and on focus/visibility, without overlapping calls; released/refunded network polling stops.
Review actions refresh immediately and job-driven escrow status changes refresh the campaign header.
Errors preserve last-known data with a stale-data warning. The UI never equates authorization with receipt.

## EEC-75 — Admin TOTP two-step verification (implementation candidate)

- **Requirement:** FT-71/NF-10. Admins must complete a second factor before accessing admin functions.
- **Password stage:** `POST /api/public/auth/login` validates credentials. For ADMIN accounts it returns
  `{ "mfaRequired": true, "enrolled": boolean }` and stores an unprivileged, five-minute challenge
  in a signed, HttpOnly challenge cookie (since EEC-95 P1a, §21; it was the server-side session before); it does
  **not** issue a fully authenticated session.
- **Enrollment:** `POST /api/public/auth/mfa/enroll/start` returns a one-time TOTP secret in manual/Base32
  and `otpauth://` form. `POST /api/public/auth/mfa/enroll/confirm` validates a six-digit code,
  encrypts the secret using AES-256-GCM and stores ten randomly generated recovery-code hashes.
  Recovery codes are displayed **once**. The enrollment session is password-verified but not admin-authenticated.
- **Authentication:** `POST /api/public/auth/mfa/verify` checks a TOTP code in a narrow ±1-step
  clock-skew window and atomically advances `last_used_step`, rejecting reuse.
  `POST /api/public/auth/mfa/recovery` atomically consumes a single-use recovery code.
- **Authorization:** A fully authenticated admin's access token has the `mfa` claim, which gives
  `ROLE_ADMIN_MFA` in addition to `ROLE_ADMIN`. All `/api/admin/**` endpoints require `ROLE_ADMIN_MFA`; a
  password-only admin token cannot bypass this check.
- **Brute-force defense:** A pending challenge expires in five minutes and permits up to five
  local verification attempts. A PostgreSQL-backed attempt counter additionally limits guesses
  across sessions to five per fifteen minutes per admin. The normal password login's rate limits
  should be reviewed separately before staging rollout.
- **Storage:** Flyway V13 creates `admin_mfa`, `admin_mfa_recovery_code`, and
  `admin_mfa_attempt`. Existing migrations remain unchanged. The AES encryption key must
  be supplied through `FLAVORS_ADMIN_MFA_ENCRYPTION_KEY` (32 random bytes, Base64-encoded).
  Never include the key, TOTP secret, or recovery codes in source control or logs.
- **Deployment safety:** Activate in staging with a tested administrator and stored recovery codes;
  confirm password-only admin sessions get 403, normal brand/creator login still works, and
  invalid/replayed codes fail. Do not roll out to production until recovery and account-lockout
  procedures are approved. An admin who loses both authenticator and codes needs an independently
  authorized, audited manual recovery process, not a password-only bypass.


### EEC-48 · Public creator storefront (UC-F17.1)

- `GET /api/public/storefronts/{slug}` is anonymous and only serves approved, active creator accounts with an issued storefront slug. Missing, suspended, or unapproved profiles return 404.
- `GET /api/creator/storefront` gives an authenticated creator their own shareable link information; non-approved creators cannot publish a storefront.
- The storefront gets offers from the offer service: campaign **ACTIVE**, offer not expired (restaurant-local end-of-expiry day), and successful redemption count strictly below `maxRedemptions` when set. Valid days and hours remain visible restrictions. No data is cached, so each request reflects expiry and caps.
- The public DTO includes only creator display information, restaurant name, branch names/locations, and offer conditions. It never exposes diner identifiers, private campaign budgets, internal IDs for users, or redemption details.
- `/s/:slug` is the public SPA route; creators copy the link from `/creator/storefront`. Diners can claim an offer and
  open its QR page (EEC-42). Cashier scanning and redemption are part of EEC-49.

## 21. Identity service and the JWT login (EEC-95 P1a) — built

The identity service (`services/identity`, image `flavors-identity`) is the first domain service cut out of the
monolith (plan: `EEC-95`, section 1.1 "identity"). It owns accounts and logins; every other service, including the
monolith, only *validates* the tokens it issues.

**What it owns.** The tables `app_user`, `password_reset_token`, `admin_mfa`, `admin_mfa_recovery_code`,
`admin_mfa_attempt` and the new `refresh_token` (migration `V14`). In Phase 1 it connects to the **same Postgres
database as the monolith**: its own Flyway is off, and schema changes go into `services/campaign/src/main/resources/db/migration`. It writes
audit rows (`AuditLogger`), uses `IdempotencyService` and the outbox from `libs/platform`.

**Endpoints** (same paths as before; the gateway routes them, see `deploy/gateway/nginx.conf`):

| Path | What |
|---|---|
| `POST /api/public/auth/login` | email + password; sets the cookies below. An admin gets `{mfaRequired, enrolled}` and a challenge cookie instead |
| `POST /api/public/auth/mfa/{enroll/start, enroll/confirm, verify, recovery}` | admin second factor (EEC-75); success starts the real login with `mfa=true` |
| `POST /api/auth/refresh` | new access token + new refresh token (the old refresh token is spent) |
| `POST /api/auth/logout` | works without a valid access token (it is permitted, CSRF-protected): revokes the login's refresh-token family named by the refresh cookie, audits, clears the cookies |
| `GET /api/me` | who is logged in, from the token's claims (no database read) |
| `POST /api/public/auth/password-reset/{request, confirm}` | one-use tokens; a reset ends every login of the user |
| `GET /.well-known/jwks.json` | the public keys every service validates tokens with |
| `GET /api/admin/users?q=&role=&status=&page=&size=` | an MFA-verified admin lists every account with its role and status (FR-F21.1), sorted by email; `q` matches part of the email, any case |
| `POST /api/admin/users/{id}/suspend` | an MFA-verified admin suspends an active creator or brand after entering a reason |
| `POST /internal/users`, `POST /internal/users/{id}/activate`, `DELETE /internal/users/{id}/pending` | registration (below). **Not routed by the gateway**; they need the `X-Flavors-Internal-Key` header |

**Token flow.**

```text
browser                      gateway                identity                     any service (monolith, ...)
  | POST /api/public/auth/login  |------------------->|  check password (BCrypt), status ACTIVE
  |                              |                    |  issue access token (RS256, 5 min) + refresh token
  |<-- Set-Cookie flavors_access (HttpOnly, Secure, SameSite=Lax, Path=/)         claims: sub, role, mfa, email
  |<-- Set-Cookie flavors_refresh (HttpOnly, Secure, SameSite=Lax, Path=/api/auth) opaque, stored hashed
  | GET /api/brand/... (cookie)  |---------------------------------------------------->| validate signature against
  |                              |                    |<-- GET /.well-known/jwks.json  | identity's JWKS (cached),
  |                              |                    |                                | expiry, issuer, claims, deny-list
  | 401 (access token expired)   |                                                     | CurrentUser from the claims
  | POST /api/auth/refresh ----->|------------------->|  rotate: old refresh token spent, new pair issued
  | retry the call               |
```

- **Access token:** a JWT signed with RS256, 5 minutes. Claims: `sub` (user id), `role`, `mfa`, plus `email` (shown
  as the actor in audit rows) and the usual `iss`, `iat`, `exp`, `jti`. `ROLE_ADMIN_MFA` is granted only when an
  `ADMIN` token has `mfa=true`. The signing key comes from `FLAVORS_JWT_PRIVATE_KEY` (a PKCS#8 PEM, shared by all
  replicas); the dev profile generates a throw-away one (every restart then logs everyone out).
- **Cookies:** the access cookie goes to every API path; the refresh cookie only to `/api/auth/**`, so no other
  service ever receives it. A stale access cookie never blocks `/api/public/**` or the refresh call (the platform's
  `CookieTokenFilter` ignores it there). CSRF is unchanged (the double-submit `XSRF-TOKEN` cookie); a request that
  carries an `Authorization: Bearer` header (service-to-service) skips it.
- **Refresh tokens:** random 256 bits, only the SHA-256 hash is stored (`refresh_token`). One login is one *family*.
  Each use rotates the token. Presenting an already spent token means it was copied, so the whole family is revoked
  (`REFRESH_TOKEN_REUSE` is audited). A suspended user cannot refresh. Known limitation: a second browser tab that
  replays a spent refresh token revokes the whole family, so multi-tab sessions can be logged out together; a short
  grace window is a possible follow-up.
- **Revocation:** a password reset (and, with EEC-56, a suspension) deletes the user's refresh tokens and publishes
  `UserSessionsRevoked` (`libs/contracts`) through the outbox. Every service keeps a short in-memory **deny-list**
  keyed by user id and token issue time (`RevocationDenyList`, fed from RabbitMQ): a token issued at or before the
  revocation is refused at once instead of living out its 5 minutes. `iat` has one-second resolution, so a login in
  the very second of a reset is refused too. Logging out ends this login's refresh tokens only; its access token
  stays valid until it expires (at most 5 minutes).
- **Admin second factor:** the password step answers with a signed challenge cookie (`flavors_mfa_challenge`, 5
  minutes, only sent to `/api/public/auth/mfa/**`) that holds the user id, the failed tries and, during first-time
  enrollment, the encrypted TOTP secret; it replaces the server session the monolith used. The database attempt
  counter (`admin_mfa_attempt`) stays the real brake on guessing.
- **Registration:** the brand and creator registration flows (still in the monolith) no longer write `app_user`.
  They call `POST /internal/users` (status `PENDING_PROFILE`), write the profile in one local transaction,
  call `activate` only after that transaction has committed, and call `DELETE .../pending` if anything fails before. A sweeper in identity deletes
  pending users nobody finished. A `PENDING_PROFILE` user cannot log in.
- **Suspension (EEC-56):** the admin console links to Manage users, which lists the accounts. A suspension stores the actor and reason
  in `audit_log` and queues `UserStatusChangedV1` and `UserSessionsRevokedV1` in the same transaction.
  Repeating a suspension returns 409. Admin accounts and incomplete registrations cannot be suspended.
  An affected user sees the existing suspension message at sign-in. `UserStatusChangedV1` carries the account's
  email (added as an optional field), so the notification service (EEC-103) can tell the user without calling identity.

**The monolith** is now a JWT resource server: `SecurityConfig` builds the platform's rules (`libs/platform`)
with a `CurrentUser` rebuilt from the claims. Spring Session JDBC, mail, login, logout, reset and MFA code were
removed (the V1 session tables stay in the schema). It needs `FLAVORS_JWKS_URI` and `FLAVORS_IDENTITY_URL` (they default to the service
name `identity:8080` on the compose and Kubernetes networks; anywhere else, such as Railway, they must be set, and
until identity is reachable every protected call answers 401 and registration answers 503) and, for the
deny-list, RabbitMQ with `FLAVORS_REVOCATION_ENABLED=true`.
**Everyone is logged out once at the cutover.**

**Running it.** `docker compose -f deploy/compose/docker-compose.yml up -d --build` starts identity next to the
monolith; the gateway (`http://localhost:8088`) routes the identity paths to it and everything else to the monolith.
A local admin is seeded (`admin@flavors.local` / `dev-admin-password`; log in, then enroll an authenticator). On
Kubernetes (`deploy/k8s`) identity is one replica until its signing key is shared through the Secret key
`jwt-private-key`.

**Tests.** `services/identity`: `AuthFlowIT` (cookies and claims, JWKS, refresh rotation and reuse, logout, password
reset ending logins, admin MFA with the `mfa` claim, the internal registration API), `RoleGuardTest`, `SecurityIT`,
`AuthControllerTest`, `MeControllerTest`, `AdminMfaServiceIT`, `PasswordResetServiceImplIT`, and the others moved from
the monolith. Its tests build the schema from the monolith's migrations. `backend`: `JwtResourceServerIT`,
`RestIdentityClientTest`, and the registration ITs, which use a stand-in for identity.


## 22. Messaging between campaign, proof and payment (EEC-95 P2b) — built

The money flow no longer runs in one transaction. Each service decides under its own lock, writes what it decided to its own
`outbox` table in the same transaction, and a relay publishes it to RabbitMQ; each consumer applies a message once, through its
own `inbox` table. The sagas, the states and the 28 design tests are in
[EEC-95-money-flow-design.md](EEC-95-money-flow-design.md); the message list and who executes each one is in
[package-boundaries.md](package-boundaries.md) §2.4. Code: `libs/contracts` (the versioned records, `Exchanges`, `MessageIds`)
and `libs/platform` (`outbox`, `inbox`, `messaging`).

**Topology** (`MessagingTopology`; declared by each service on its first connection, so nothing is set up by hand):

| Exchange | Type | Carries |
|---|---|---|
| `flavors.events` | topic | facts that happened; the routing key is the type, for example `payment.escrow-held` |
| `flavors.commands` | topic | requests to the one service that executes them: `payment.cmd.authorize-release`, `.freeze-escrow`, `.close-payment-window`, `.refund-escrow`, `.settle-dispute`. The relay sends a type containing `.cmd.` here |
| `flavors.retry` | direct | parks a message in a TTL queue (`<queue>.retry.5s`, `.30s`, `.2m`) that expires back into its queue: retry with backoff |
| `flavors.dlx` | direct | where a message ends after `flavors.platform.messaging.max-attempts` (default 10) deliveries: `<queue>.dlq` |

Queues, all quorum and durable: `payment.commands` and `payment.events-in` and `campaign.events-in` (each read by one consumer at
a time, so a campaign's messages are applied in the order they were written), and `proof.events-in`. A consumer
(`EventConsumer`) decodes the envelope, sets the correlation id (`x-correlation-id`, the gateway's request id) so the audit rows
and the messages it writes carry it, runs the handler inside the inbox transaction, and on a failure or a "not yet" parks the
message in the retry queue and acknowledges the original, so one stuck message never blocks a queue. A command that cannot be
applied *yet* (a release for an escrow whose hold lags) throws `RetryLaterException`; after the attempts it is in the DLQ and
the log line `ALERT:` says so.

**Guarantees.** At-least-once delivery from the outbox (a row is marked published only after the broker's confirm, in order,
under an advisory lock so replicas take turns), exactly-once effect through the inbox (`(consumer, message_id)`), deterministic
ids for commands (`MessageIds.commandId`, a UUIDv5 of campaign, type and version) so writing the same command twice writes it
once, and a `state_version` on every command (`campaign.state_version`, `escrow_payment.last_campaign_version`) so payment drops a
stale one. Nothing is lost while the broker is down: the rows wait in `outbox` (`SELECT count(*) FROM outbox WHERE published_at
IS NULL`) and drain in order afterwards (design T28, `MessagingIT`).

**Operating it.** RabbitMQ is **required** for payments, proof submission and payouts to complete (without it every decision is
still recorded and its message waits, but nothing is held, released or completed). Compose and Kubernetes have it
(`deploy/compose/docker-compose.yml`, `deploy/k8s/base/rabbitmq.yaml`, management UI on 15672); the root `docker-compose.yml`
has one for `./mvnw spring-boot:run`; Railway needs a RabbitMQ service and the `RABBITMQ_*` variables. Look at the dead-letter
queues (`rabbitmqctl list_queues name messages | grep dlq`) and at unpublished outbox rows. Tests do not need a broker: the
monolith's and the proof service's tests carry the outbox rows to the consumers with `InProcessBus`
(`libs/platform`, `messaging.testing`); `MessagingIT`, `MoneyFlowRabbitIT` and `deploy/compose/e2e/money_flow_e2e.py` use the real thing. The race and contract tests that prove what the row lock used to guarantee are mapped to the design's T1 to T28 in [EEC-95-race-tests.md](EEC-95-race-tests.md).

**Schema (V15).** `campaign`: `state_version`, `activated_charge_txn_id`, `release_authorized_at`, `release_source`,
`release_review_id`, `release_submission_id` (the irrevocable authorization), `current_submission_id`, `current_submission_round`,
`money_outcome`; `escrow_payment.last_campaign_version`; `payment_transaction.activation_outcome` and
`activation_refused_reason`. No new campaign status. The migration also fills them for existing rows (the one-time recovery the
design asks for).

**Behaviour that changed on purpose.** The proof submit and the payment, release and freeze steps are eventually consistent: a few
seconds after a click the other side catches up (the proof request waits up to three seconds for the answer; campaign's status
trails the escrow by seconds after a payout). A rejection opens a dispute and moves the campaign to `DISPUTED` (EEC-54, section 24); the `FreezeEscrow` command carries
the dispute's id.
A paid charge that campaign refuses is recorded as received and not held. EEC-108 authorizes a
`NOT_HELD_RETURN` in the same transaction and publishes the existing refusal event. Only the demo gateway can
confirm the return (design decision Q2).

### Campaign review eligibility (EEC-96, FR-F1.10)

`Campaign.isReviewEligible()` is true only when the campaign status is `COMPLETED`. That covers normal completion and
every settled dispute, whatever the split, because settlement completes the campaign. `CANCELLED` (for any reason, refunded
or not) and `REMOVED` campaigns are never eligible, and neither are open disputes or any other non-final state.

The rule is deliberately narrow. A brand that was refunded after cancelling a campaign, or after an admin removed it, must
not be able to rate the creator for a campaign that did not complete. The
money outcome therefore plays no part in eligibility.

The campaign details response exposes `reviewEligible` for the brand's review form.
`POST /api/brand/campaigns/{id}/review` checks brand ownership and the same eligibility rule under the
campaign row lock. The database enforces one review per campaign. The API accepts ratings from 1 to 5
and provides no edit endpoint for submitted reviews.

### Payment service (EEC-104, EEC-95 payment cutover)

`services/payment` executes every money action from its own process: the Pay, demo checkout, callback and return routes, the
payout review route, the escrow reads on the public URLs, the payout, dispute refund and reconciliation jobs, the
`payment.commands` and `payment.events-in` consumers and the outbox relay for what it writes. Its execution sources live in `services/payment`. It validates the shared PostgreSQL schema with Flyway off and reads
campaign through the internal HTTP contract. Campaign owns the schema migrations, decisions, timers, commands and
the shared-schema escrow reads (`PaymentFacade` and `PaymentMonitoring`). The gateway and the Ingress route the unchanged public payment URLs to the service.
The creator's payment tracking (EEC-53, `/api/creator/payments`) reads campaign data in-process and stays in campaign: the
gateway and the Ingress route it to campaign, and moving it to the payment service needs the bounded campaign metadata contract
or a `campaign_ref` replica (including campaigns awaiting their first payment), which belongs to P3.
[Payment service, configuration and tests](Microservices-Payment.md); [the cutover runbook](EEC-95-payment-cutover-runbook.md)

## Creator service (EEC-101)

`services/creator` owns creator registration and status, admin creator review, creator discovery and
portfolios, social accounts, and both storefront endpoints. It writes `creator_profile`, `social_account`,
`social_post_metric` and `portfolio_feature` in the shared PostgreSQL database. Campaign Flyway continues to
manage the schema and creator's runtime Flyway is disabled. Campaign retains read-only profile
and account mappings for creator display, approval checks, and connected-account eligibility.

### Temporary shared-database reads

| Source tables | Caller | Read and purpose |
| --- | --- | --- |
| `app_user` | `RegistrationActivation` | `IdentityRegistrationReadRepository.statusOf` checks whether identity activated the user after two unsuccessful activation responses. User creation, activation and pending-user deletion use identity's internal API. |
| `app_user` | `CreatorReviewServiceImpl` | `IdentityReviewReadRepository.findEmail` looks up the email shown with creator-review details. |
| `app_user`, `saved_creator` | `CreatorSearchServiceImpl.search` | `CreatorSearchRepository.search` filters for active accounts and checks the requesting brand's saved flag. Both joins also apply to pagination totals. |
| `app_user` | `CreatorSearchServiceImpl.facets` | `CreatorSearchRepository.facets` filters for active accounts before selecting distinct, ordered categories and locations. |
| `campaign` | `PortfolioServiceImpl.featureCampaign` | `PortfolioReadRepository.findCompletedCampaign` checks that the completed campaign belongs to the creator and reads its name. |
| `campaign` | `PortfolioServiceImpl` portfolio reads and updates | `PortfolioReadRepository.completedCampaignsForCreator` lists eligible completed campaigns in descending ID order. |
| `campaign` | `PortfolioViewServiceImpl` | `PortfolioReadRepository.completedCampaignsById` loads completed featured campaigns with agreed prices in descending ID order. |
| `redemption` | `PortfolioViewServiceImpl` | `PortfolioReadRepository.totalsByCampaign` groups redemption counts, pre-discount bill totals, and discount totals by featured campaign for verified results and ROI. |
| `review`, `campaign` | `PortfolioViewServiceImpl` | `PortfolioReadRepository.reviewsForCreator` returns reviews of the creator's campaigns newest first, including reviews of unfeatured campaigns. |
| `app_user` | `StorefrontService` | `IdentityRegistrationReadRepository.statusOf` checks the account is active before serving a storefront. |
Creator no longer reads `offer`, `offer_branch`, `redemption`, `campaign`, `branch`,
or `brand` for storefront eligibility or display. Instead, `StorefrontOfferClient`
calls the approved EEC-102 `InternalOffersV1` API using the shared internal key;
the offer service alone applies live-offer rules. The profile and account-status
checks remain in creator, and the public storefront JSON is unchanged. Creator
returns 503 if offer is unavailable. Merge/cutover depends on EEC-102 being live.
When offer consumes a campaign's `REMOVED` transition, creator reflects the change on its next storefront fetch.


Backend's development OpenAPI document lists backend endpoints only after extraction. Creator currently
provides neither its own OpenAPI document nor an aggregated document.

## 23. Cancel a campaign (UC-F9.1, EEC-55) — built; refund execution pending

The brand or the creator cancels a campaign; the brand may move its last posting date once. Campaign decides under its row
lock; the money is a command (saga S6 of [EEC-95-money-flow-design.md](EEC-95-money-flow-design.md)), never a call.

| Route | Who | What |
|---|---|---|
| `POST /api/brand/campaigns/{id}/cancel`, `POST /api/creator/campaigns/{id}/cancel` | the campaign's own brand, or the creator it was sent to (anyone else: 404) | Cancels by the stage rules below. Needs an `Idempotency-Key` header; a retry with the same key returns the same answer. |
| `GET /api/brand/campaigns/{id}/cancellation`, `GET /api/creator/campaigns/{id}/cancellation` | same | What a cancel would do now (stage, outcome, warning, why not), whether the posting date can be extended, and how a cancelled campaign ended. A plain read. |
| `POST /api/brand/campaigns/{id}/posting-extension` `{lastPostingDate}` | brand | FR-F9.4: once, only while `ACTIVE`, with no accepted proof, after the last posting date. The new date is after today and at most 14 days from today (the card gives no length). |
| `GET /api/brand/warnings`, `GET /api/creator/warnings` | the caller | The warnings on the caller's profile (table `profile_warning`, V2). |

**Stage rules** (`CancellationRules`; the Beirut date is `flavors.campaign.zone`, default `Asia/Beirut`):

| Campaign | Who | Result | Money | Warning |
|---|---|---|---|---|
| `DRAFT`, `AWAITING_CREATOR_RESPONSE`, `COUNTERED` | brand | `CANCELLED`, stage `BEFORE_ACCEPTANCE`, `NO_CHARGE` | none | no |
| the same | creator | 409: she rejects or counters instead | | |
| `AWAITING_PAYMENT` | either | `CANCELLED`, `BEFORE_WORK`, `NO_CHARGE` | `ClosePaymentWindow(CANCELLED)` | canceller |
| `ACTIVE`, start date not passed, no accepted proof | either | `CANCELLED`, `BEFORE_WORK`, `FULL_REFUND` | `RefundEscrow(CANCELLED_BEFORE_WORK)`, the whole escrow | canceller |
| `ACTIVE`, past the last posting date, no accepted proof | brand | `CANCELLED`, `NO_PROOF_BY_DEADLINE`, `FULL_REFUND` | `RefundEscrow(NO_PROOF_BY_DEADLINE)` | no |
| work started: the Beirut date is after the start date, or a proof was accepted (`ACTIVE`, `PROOF_SUBMITTED`, `CORRECTIONS_REQUESTED`) | either | opens a dispute instead of cancelling (EEC-54, section 24): `DISPUTED`, cancellation recorded `WORK_STARTED` / `DISPUTE_OPENED` | `FreezeEscrow(CANCELLATION)`, no refund | no |
| release authorized (approval or Timer C), `DISPUTED`, `COMPLETED`, `CANCELLED`, `REMOVED`, `REJECTED`, `DECLINED`, `EXPIRED` | either | 409 | none | no |

Every cancellation writes a `cancellation` row (V3: who, stage, outcome) and the audit entry `CAMPAIGN_CANCELLED`; a warning
adds a `profile_warning` row and `PROFILE_WARNING_ISSUED`. Both sides are notified (`CAMPAIGN_CANCELLED`). The status change,
the rows, the audit entries and the command commit in one transaction (the outbox), and `state_version` goes up by one, so
payment can drop a stale command. When payment confirms the refund (`payment.escrow-refunded`, reason
`CANCELLED_BEFORE_WORK` or `NO_PROOF_BY_DEADLINE`), campaign sets `money_outcome = REFUNDED` once, audits
`CAMPAIGN_REFUND_CONFIRMED` and notifies both sides; a confirmation it cannot apply (a wrong amount, a campaign that was not
cancelled) goes to the dead-letter queue with an alert, because the money has moved.

**The hook to the dispute process.** A cancel after work started calls `CancellationDisputeGateway`. Its implementation
(`DisputeOpener`, EEC-54) opens the dispute, moves the campaign to `DISPUTED` and writes `FreezeEscrow(CANCELLATION)` under the
lock the caller holds; the service then records the cancellation as `WORK_STARTED` / `DISPUTE_OPENED` and the audit entry
`CAMPAIGN_CANCELLATION_DISPUTED`. A gateway that cannot take the request (none today) leaves the old behaviour: the request is
recorded as `CAMPAIGN_CANCELLATION_REQUESTED_AFTER_WORK_STARTED` and answered 409 (`CancellationRequiresDisputeException`);
`CancellationDisputeHookIT` covers both answers. The read `GET .../cancellation` says "cancelling opens a dispute" with
`canCancel = true` for such a campaign.

EEC-108 authorizes `CANCELLED_BEFORE_WORK`, `NO_PROOF_BY_DEADLINE`, and `REMOVED_BY_ADMIN` in
`escrow_refund_operation`. The escrow remains held while the operation is authorized. `EscrowRefundJob` runs in payment
and commits the refund transaction, escrow update, audit and confirmation event together. The frontend shows the Cancel
action, the extension and the stage messages on the brand's and the creator's campaign page.

## 24. Resolve a campaign dispute (UC-F8.1, EEC-54) — built

A rejection of the delivered work, or a cancellation after work started, opens a dispute. The payment stays frozen while it is
open; both sides add evidence for three days; an admin decides the creator's share once; payment pays it and returns the rest.
Campaign decides under its row lock; payment executes (sagas S5 and S8 of [EEC-95-money-flow-design.md](EEC-95-money-flow-design.md)).
No new campaign status: `DISPUTED` was already in the V3 check, and the end state is `COMPLETED` with a `money_outcome`.

```
brand rejects  ─┐                                                          admin decides 0-100
                ├─► dispute OPEN, campaign DISPUTED, FreezeEscrow ─► ... ─► dispute DECIDED, SettleDispute(percent)
cancel after    ─┘   (3 days of evidence, admin target 7 days)                  │
work started                                                                    ▼ payment, under the escrow lock
              COMPLETED + money_outcome  ◄── payment.dispute-settled ◄── release share (-15% fee) + refund the rest
              SPLIT (1-99) | RELEASED (100) | REFUNDED (0)                  (the last half to confirm settles the escrow once)
```

| Route | Who | What |
|---|---|---|
| `GET /api/brand/campaigns/{id}/dispute`, `GET /api/creator/campaigns/{id}/dispute` | the campaign's own brand, or the creator it was sent to (anyone else: 404) | The dispute: origin, the brand's reason, deadlines, both sides' evidence, `canAddEvidence`, and once decided the share and what it moves. |
| `POST /api/brand/campaigns/{id}/dispute/evidence`, `POST /api/creator/campaigns/{id}/dispute/evidence` `{text, link}` | same | One piece of evidence for the caller's side (text, an http(s) link, or both; text at most 2,000 characters, at most 20 per side). Refused with a 409 after the three days and after the decision. |
| `GET /api/admin/disputes` | admin with the second factor (`ROLE_ADMIN_MFA`, like every `/api/admin/**` route) | FR-F8.4: open disputes, the oldest first, each with `overdue` (past the admin's seven days). |
| `GET /api/admin/disputes/{id}` | same | The dispute with both sides' evidence, the agreed terms and the payment's status. The proof itself is the proof service's `GET /api/admin/campaigns/{campaignId}/proof`. |
| `POST /api/admin/disputes/{id}/decision` `{creatorSharePercent}` | same | FR-F8.5, FR-F8.6: 0 to 100, once. The same decision again returns it (a retried call); a different one is a 409 (TC-F8.1.4). |

**Rules.**
- *Evidence window.* Three days from the opening (`dispute.evidence_deadline`, V5). A side that adds nothing does not stop the admin
  (EX-F8.1.2).
- *The admin's seven days* are a target the list shows, not a timer (design section 1.4: no timer acts when either deadline passes).
  A decision after day seven is allowed; the dispute stays open and the payment frozen until someone decides. This was not
  changed by this story and needs a product decision only if a deadline outcome is wanted.
- *Money.* `S = escrow x percent` rounded half up to the cent; `fee = 15% of S` rounded half up (the fee applies to the creator's
  share only, FR-F8.5); `net = S - fee`; `refund = escrow - S`. They add up to the escrow. Payment computes them once
  (`escrow_dispute_settlement`, V16) from the escrow it holds and never again. 60% of $200.00: share $120.00, fee $18.00, net
  $102.00, refund $80.00. The preview in the admin's screen uses the same arithmetic.
- *Execution.* `SettleDispute` creates a release operation of the share (`escrow_release_operation`, source `DISPUTE_DECISION`,
  its `original_amount_cents` is the share, so V10's fee CHECK holds as it is) and, when something goes back, a refund operation
  (`escrow_refund_operation`, reason `DISPUTE_REMAINDER`). A `HELD` escrow is frozen first in the same transaction (the freeze may
  still be in flight, design T14). The payout runs on the existing payout worker, which asks campaign before it sends
  (`GET /internal/campaigns/{id}/release-authorization` answers `source = DISPUTE_DECISION` with `disputeId` and
  `creatorSharePercent`). The refund runs on `EscrowRefundJob`. Whichever half confirms last settles the escrow (`FROZEN` to
  `RELEASED`, or `REFUNDED` at 0%), under the escrow lock, once.
- *Refund provider.* Only the demo gateway can return money today (Whish is collection-only, design Q2), exactly as for the refund
  of a charge that never entered escrow. With another provider the refund stays `AUTHORIZED`, visibly (`last_error_code =
  REFUND_PROVIDER_UNSUPPORTED`, an `attempts` count), and the dispute is not settled until a refund provider exists (EEC-100).
- *Final.* `Dispute.decide` refuses a second time; the escrow's settlement row is unique, so payment answers a different second
  command with `payment.command-rejected(DIFFERENT_SETTLEMENT_EXISTS)`. Cancel and removal of a `DISPUTED` campaign are refused
  (409), and approval, Timer C and corrections cannot happen: the campaign is no longer waiting for a review.
- *Release is irrevocable.* After an approval or Timer C no dispute can open (design Q5): the rejection and the cancel are 409s.
- *Admin removal (EEC-57)* returns 409 for a `DISPUTED` campaign (design Q3).

**Messages.** `campaign.dispute-opened` and `campaign.dispute-decided` of the design are not published: nobody consumes them and
the two sides are notified directly (`DISPUTE_OPENED`, `DISPUTE_EVIDENCE_ADDED`, `DISPUTE_DECIDED`, `DISPUTE_SETTLED`). Payment
publishes `payment.payout-confirmed` (kind `DISPUTE_SHARE`, which campaign acknowledges), `payment.dispute-settled` (which completes
the campaign) and `payment.escrow-released`. It does not publish `payment.escrow-refunded` for a dispute's refund: campaign parks a
refund reason it has no handler for, and `payment.dispute-settled` already carries the refunded cents.

**Migration V16.** `dispute.settled_at`, `review_id`, `opened_by`; `escrow_release_operation` gets `dispute_id`, a nullable
`submission_id` and the `DISPUTE_DECISION` source (the CHECKs and V10's guard trigger are replaced, with `dispute_id` as immutable
as the rest of the authorization); the new tables `escrow_refund_operation` (two statuses so far, `AUTHORIZED` and `CONFIRMED`) and
`escrow_dispute_settlement`.

**Frontend.** The brand's and the creator's campaign pages show the dispute (why, deadlines, both sides' evidence, an evidence
form while the three days last, and the decision once made). The admin has "Disputes" in the top bar: the list, and a review page
with the terms, the proof, the evidence, the share input with a live preview and a two-step confirmation (the decision is final).

### Unified refund operations (EEC-108)

Payment serializes authorization and execution on the escrow row. Release and dispute commands respect an existing
authorization against the held charge. The worker rechecks the operation under the escrow and operation locks before
running the demo simulation. The unique charge ID and `escrow-refund:<chargeTransactionId>` key are shared by the
operation, demo receipt and refund ledger entry. Scheduled retries use the same key. The demo provider has no external
side effects, so replay reconstructs the same receipt even when the checkout is gone. Whish leaves an authorized row
with an error visible to operators.

A failed attempt keeps the operation authorized and retries it after five minutes. After 10 failed attempts, or at the
first attempt when the provider cannot refund at all (`REFUND_PROVIDER_UNSUPPORTED`), the shared `StuckOperationAlert`
helper (`com.flavors.service`, reused by EEC-110) logs one `ALERT: stuck refund` ERROR line with the campaign, escrow
and operation ids, the attempts and the last error. It repeats at most once a day (`stuck_alerted_at`, V20). The admin
payment-monitoring view lists the escrow under "Needs manual review" and shows the attempts, authorization time and
last error. Retries continue after the alert.

Returning a refused charge preserves the accepted charge, its escrow allocation, the campaign money outcome and review
eligibility. Payment closes an unheld escrow only after a definitive window refusal and confirmation of all recorded
returns for it. Dispute completion requires its own refund operation. V20 preserves correlation IDs across confirmation
and keeps existing financial data intact.

## 25. Admin payment monitoring (UC-F23.1, EEC-58)

The Payments navigation item opens a read-only view for admins who have completed MFA. It includes one row per
escrow-backed campaign and includes campaigns currently awaiting payment even when no attempt has been recorded.
It shows charge failures, incomplete attempts, the recorded escrow amount, and the expected campaign amount when no
escrow exists. An unpaid campaign in `AWAITING_PAYMENT` still shows "Awaiting payment" after a failed attempt, with
the charge failure shown separately. Campaign decisions and confirmed money outcomes appear alongside the escrow and operation states,
so an open dispute, an approved but unfinished settlement, and a completed split stay distinguishable. Confirmed
creator payouts and refunds are shown separately from the original escrow and the authorized amounts.

| Route | Result |
|---|---|
| `GET /api/admin/payments?page=0&size=20&status=REFUND_PENDING` | A page of campaign rows, sorted by descending campaign ID. The status filter is optional. |
| `GET /api/admin/payments/{campaignId}?page=0&size=20` | The current row and a transaction page sorted by descending transaction ID, including failed attempts. A campaign outside the list's scope returns 404. |

Both pages use zero-based indices, cap size at 100, and return `content`, `page`, `size`, `totalElements` and `totalPages`.
The browser refreshes the selected list page, filter and open history page every 30 seconds. See
[package boundaries](package-boundaries.md#paymentapipaymentmonitoring-eec-58) for the composition and filtering design.
A cancellation can request a refund before payment executes its command. EEC-58 displays that request as pending and
shows the confirmed refund and transaction history after the EEC-57 handler commits.

## 26. Creator campaign analytics (UC-F14.1, EEC-52)

The creator portal's Analytics page reads `GET /api/creator/campaigns/analytics` and
`GET /api/creator/campaigns/{id}/analytics` from campaign. Both enforce creator ownership and exclude
private brand drafts. The selected campaign and list refresh every 30 seconds while the tab is visible.
Campaign reads the latest totals on each request:

- `InternalOffersV1.REDEMPTION_TOTALS_PATH` returns the count of recorded redemptions, the pre-discount
  bill total and the total discounts. Campaign uses the shared `Roi.campaignPercent` helper. EEC-51
  can reuse this offer contract and the same calculation.
- ROI uses an adjusted cost: `(agreed price - cents refunded to the brand) + discounts`. Refunded cents
  come from `money_outcome`: `REFUNDED` is the full agreed price, `SPLIT` is the agreed price minus the
  creator's decided dispute share (`dispute.creator_share_percent`, rounded half up), and `RELEASED` or no
  outcome is zero. When the whole price was refunded the ROI is `null` (a dash) and `results.refunded`
  is `true`, because discounts alone are not a cost to measure against. A campaign that is only frozen
  keeps its normal cost. The creator portfolio uses the same `Roi` methods.
- `InternalCreatorsV1.ENGAGEMENT_PATH` sums views, likes, comments and shares separately from the latest
  stored metrics linked to that campaign and to the creator's social accounts. Unlinked posts do not count.

The shared internal key guards both service reads. Campaign uses `FLAVORS_OFFER_URL` and
`FLAVORS_CREATOR_URL` (defaulting to the Compose and Kubernetes service names).
The creator response exposes the status and aggregate figures. Rejected, declined and cancelled campaigns
expose engagement only. With zero redemptions, attributed revenue is zero, ROI is `null`, and the page shows a dash.

## 27. Notification service (EEC-103)

`services/notification` owns the write side of the shared `notification` table (same database, Flyway off:
campaign still applies the shared schema): the table, the entity, the repository with its "newest first" query,
the write port and an event consumer. It has no endpoints: reading notifications, marking them as read, the
unread count, the `/api/notifications/**` route (still the monolith in the gateway and Kubernetes) and the
screen are EEC-59.

The service consumes the committed `CampaignStatusChangedV1` transition to `PROOF_SUBMITTED` and writes a
notification for the brand. RabbitMQ redeliveries are deduplicated in the shared `inbox` table. Its queue,
`notification.events-in`, is defined once in `MessagingTopology` and declared by campaign as well as by notification
(like offer's), so an event published before notification first starts, or while it is down, waits in the queue
instead of being dropped (`MoneyFlowRabbitIT.aProofSubmittedWhileNotificationIsOfflineWaitsInTheNotificationQueue`).

Campaign keeps writing its existing notifications in its own transactions, through `NotificationWritePort`
(the same repository implements it, so nothing it writes changes). EEC-59 moves those writers to events.

**"Payment held" (EEC-107).** Payment no longer writes a notification: it only publishes `payment.escrow-held`,
which carries no names or user ids (a money contract: campaign decides, payment executes). The notification
service keeps its own copy of each campaign in `notification_campaign` (V21: campaign id, brand and creator
user ids, name), fed by `campaign.status-changed` with the campaign version, so a late older event never
overwrites a newer row; it was bootstrapped from `campaign` once, like `offer_campaign_status`. When
`payment.escrow-held` arrives it joins it with the copy and writes `ESCROW_HELD` for the brand and the creator
with the same text payment used. `notification_escrow_held` (V21) claims the escrow id first, so repairs that
republish the hold and redeliveries write nothing more; escrows held before EEC-107 were recorded there by the
migration, because payment had already notified them, and a hold whose campaign already has `ESCROW_HELD`
notifications (an older payment still running during the rollout writes them with the event) gets no more. The
rollout order for the notification service is in `docs/EEC-95-payment-cutover-runbook.md`. If the copy has no
row yet, the handler throws `RetryLaterException` and the message comes back through the retry queues instead
of a notification without names. Payment declares `notification.events-in` too (like campaign), so a hold published before notification
first starts waits in the queue. No contract changed, and no runtime call to campaign is needed. EEC-59 reuses
the copy.

## 28. Brand campaign performance and ROI (UC-F13.1, EEC-51)

The brand portal reads `GET /api/brand/campaigns/analytics` and `GET /api/brand/campaigns/{id}/analytics` from
campaign (`BrandCampaignAnalyticsController`, `BrandCampaignAnalyticsService`). Both are under `/api/brand/**`
(BRAND only). They filter by the logged-in brand in the query, so another brand's campaign answers 404, and drafts
are neither listed nor readable. Campaign reads the figures on each request and caches nothing, so a redemption shows
at the page's next refresh (FR-F13.5).

- **List:** every campaign of the brand except drafts, most recently changed first, as
  `{id, name, status, creatorName, past, updatedAt}`. `past` is true once the payment was released (`COMPLETED`)
  or refunded, the dispute was decided, or the campaign is `CANCELLED`, `EXPIRED`, `REJECTED`, `DECLINED` or
  `REMOVED`. A campaign with an open dispute is never past. The query reuses the `PAYMENT_CONTEXT` joins of EEC-53
  and EEC-58 (dispute and latest cancellation) and joins `CreatorProfile` for the name.
- **Results:** `InternalOffersV1.REDEMPTION_TOTALS_PATH` (the EEC-52 read) gives the count, the bills before
  discount (attributed revenue, FR-F13.1) and the discounts. All the cost arithmetic is in the shared
  `libs/platform` `Roi`, the same as the creator's view (EEC-52), so both sides always show the same numbers:
  cost = `Roi.cost` = (agreed price - refunded) + discounts (FR-F13.2, adjusted as decided on 2026-11-30); the refund
  comes from `Roi.refundedCents` (money outcome `REFUNDED` = the whole price, `SPLIT` = the price minus the dispute's
  creator share, otherwise 0). A frozen campaign has no money outcome yet, so it keeps its normal cost until the
  dispute is settled. A price not agreed yet counts as 0. ROI is `Roi.campaignPercent`; cost per redemption is
  `Roi.costPerRedemptionCents` (rounded half up to the cent). With no redemption, the count and revenue are 0 and cost
  per redemption and ROI are `null` (EX-F13.1.1). A fully refunded campaign has `refunded: true` and no ROI, and the
  page says so.
- **Per branch:** each branch with at least one redemption gets its redemptions, revenue, discounts, cost, cost per
  redemption and ROI (`Roi.percent`). The creator's price is paid once for the whole campaign, so the price paid
  (agreed - refunded) is **split across the branches in proportion to their redemptions**: branch cost = branch
  discounts + price paid x branch redemptions / all redemptions, rounded half up (`Roi.branchCostCents`). The shares
  can add up to a few cents more or less than the price. A branch has no ROI without a redemption or when the
  campaign was fully refunded. Branches without a redemption are not listed.
- **Engagement:** campaign-level only (posts are not tied to a branch). `InternalCreatorsV1.ENGAGEMENT_PATH` gives the
  sums (FR-F13.6); the new `ENGAGEMENT_FRESHNESS_PATH` gives `lastUpdatedAt` (the latest pull of the campaign's
  posts, `null` while none is linked) and `accountConnected` (every account behind the posts is still connected; with
  no linked post, the creator has a connected account). A disconnected creator keeps the last figures with their time
  (EX-F13.1.3).
- **Redemption details:** the new `InternalOffersV1.REDEMPTION_DETAILS_PATH` returns `RedemptionDetails`: the QR codes
  issued for the campaign's offer (claims, used or not), one `BranchTotal` per branch with redemptions, and the latest
  50 redemptions (`RedemptionRow`), newest first. Offer names the branches through `OfferBrandReader` (the temporary
  `branch` read in the EEC-102 table) and reads the totals, the list and the claim count in one repeatable-read
  transaction. The two offer reads (totals, details) are separate requests, so a redemption that lands between them can
  show in the totals one refresh before it shows in the branch rows.
- **Phone privacy (FR-F13.8, NF-14):** `ClaimPhonePrivacy.masked` decrypts the claim's phone inside offer and returns
  only the country code and the last two digits (`+961 *****56`). A number that cannot be read (no key, wrong key)
  comes back fully hidden (`********`). The full number never leaves the offer service; campaign passes the masked
  string through as `phone`.
- **Rejected attempts (EX-F13.1.2):** only accepted redemptions are in `redemption`; refused scans go to
  `scan_failure`, which no figure reads.
- **Errors:** if the offer or creator service cannot be reached, the detail answers 503, like EEC-52, never zeros.

The shared internal key guards the two new reads, as it does the EEC-52 ones. Campaign keeps the EEC-52 contracts
(`RedemptionTotals`, `Engagement`) unchanged.

- **Tests:** `BrandCampaignAnalyticsIT` (fakes offer and creator over HTTP like `CreatorCampaignAnalyticsIT`:
  TC-F13.1.1 exactly, the next refresh, the uneven branch split, a full refund, a dispute split, a frozen campaign,
  zero redemptions, a price not agreed yet, a
  disconnected creator, the list with drafts and other brands left out and the past rules including an open versus a
  decided dispute, cancelled and expired campaigns, 404, 401/403, 503, masked phones passed through unchanged);
  `BrandCampaignAnalyticsServiceTest` (TC-F13.1.1 and the past rules); `RoiTest` (cost per redemption and the branch
  cost, including after a refund); offer `OfferClaimServiceIT` (branch totals,
  newest first, the limit of 50, masked phones only, a refused scan not counted) and `InternalOfferControllerTest`
  (key guard, JSON); `OfferClaimServiceTest` (the mask, an unreadable number); creator `InternalCreatorAnalyticsIT`
  (freshness with and without a disconnected account); and the frozen contract samples for `RedemptionDetails`,
  `BranchTotal`, `RedemptionRow` and `EngagementFreshness`.

## 29. Money-flow safeguards (EEC-110)

- Payment records consecutive rejected or unavailable pre-dispatch authorization checks per payout operation. From ten
  the shared `StuckOperationAlert` (EEC-108) logs an ERROR line and an audit event, at most once a day, and the admin
  payment-monitoring view flags the payout for manual review. A valid check that prepares dispatch resets the streak. The existing provider retry, query, and lease behavior applies.
- Campaign Timers B and C each take a distinct PostgreSQL transaction-level advisory lock for the scheduled batch.
  The lock holder borrows a connection until the batch ends. Per-campaign work uses its own transactions and row-lock
  rechecks. Allow pool capacity for both the lock holder and the job work.
- The campaign consistency job runs at 03:00 Asia/Beirut by default (`flavors.escrow.consistency-cron` and
  `flavors.escrow.consistency-zone`). It compares bounded batches of campaign facts and `PaymentMonitoring` snapshots
  within repeatable-read transactions in the shared database. It reports expired campaigns with held, frozen or released
  escrow and contradictions with a recorded final money outcome. Missing escrow is a contradiction for a recorded final
  outcome. A split requires a settled partial decision in payment. Earlier activation, freeze, payout and refund states
  can legitimately lag across domains, and the design specifies no lag deadline. Each reported campaign produces an ERROR log
  line, an audit and an in-app alert for every active admin per scan. Financial records are read-only for this job.
