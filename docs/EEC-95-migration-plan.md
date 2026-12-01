# EEC-95, full business-domain split: plan

> **Status:** reflects the approved EEC-95 plan. Already merged: Phase 0 (shared platform libs, contracts, service template),
> the identity and brand services, and the campaign/proof/payment package reorganisation ([package-boundaries.md](package-boundaries.md)).
> The companion money-flow design is [EEC-95-money-flow-design.md](EEC-95-money-flow-design.md).
> **P2a, P2b and P2c are done:** the proof service is extracted (P2a), the money flow between campaign, proof and payment is
> RabbitMQ commands and events with a transactional outbox and inbox (P2b: sagas S1 to S5 and the refund and settle command
> contracts; see Architecture.md §22), and the race and contract tests are written (P2c: [EEC-95-race-tests.md](EEC-95-race-tests.md)
> maps T1 to T28 to tests and has the payment cutover checklist). **The payment cutover is done:** `services/payment` executes
> every money action and campaign stays the decision-maker ([Microservices-Payment.md](Microservices-Payment.md),
> [runbook](EEC-95-payment-cutover-runbook.md)). Per-service databases (P3) are not done.

Scout report, 2026-11-28. Companion to `report.md`; §1 of that report ("current architecture") is the evidence base.
Read-only: nothing in the project was changed. Line references are to `origin/develop` @ 2380223.

## Bottom line

- **Recommended target: 8 domain services, each owning its own database.** They are identity, creator, brand, campaign,
  proof, payment, offer and notification. An Ingress routes by path, and a message broker with a transactional outbox carries
  events between services.
- **No separate admin service.** Each admin action lives in the service that owns the data it changes. The reason is in §1.
- **Effort:**
  - About **150-250 work-hours** in total.
  - About **65-90 wall-clock hours** on the critical path, with up to 6 parallel streams.
  - That means **4-6 calendar days** once human review and merge time is included.
  - Sprint 3 ends **2026-12-03 20:00 UTC**, about 5.3 days from now.
- **Verdict:**
  - **Likely by Dec 3, if started today:** all 8 services split by domain and running on Kubernetes, with sagas on every money
    path. Data is in one Postgres cluster with **one schema and one role per service**, plus a short, declared list of
    temporary read-only cross-reads.
  - **Probably slips 1-3 days past the sprint:** strict data ownership (every cross-read replaced by an API call or an event
    replica, and cross-schema grants revoked).
  - This is a judgment from the size of the work, not a measurement.
- **What makes "before teammates add features" work:** a **36-48 h backend freeze** on the code the extraction moves. After
  that, each story is built directly in its target service (§2.3). Almost every Sprint 3 story is still To Do. Only
  https://github.com/kaaek/Flavors/pull/48 (storefront) is in flight; merge it before the freeze starts.
- **Biggest risk: money.** Today, every payment, release, freeze and refund decision is serialized by one Postgres row lock
  on `campaign`. Split across services, that lock becomes a saga. The worst failure is a payout or refund racing against a
  cancel, a dispute or a deadline (§5).

## 1. Service boundaries, data ownership and coupling resolution

### 1.1 Services and the tables each owns

EEC-112 extracts the remaining application into `services/campaign`. Campaign remains the Flyway owner for
the shared `monolith-db`. Compose and Kubernetes route to `campaign:8080`, and the root Dockerfile still builds
the Railway image with React embedded in the jar.

| Service | Owns (tables) | Endpoints (prefixes routed to it) | Jobs | Sprint 3 stories that land here |
|---|---|---|---|---|
| **identity** | `app_user`, `password_reset_token`, `admin_mfa`, `admin_mfa_recovery_code`, `admin_mfa_attempt`, `refresh_token` (new; replaces `SPRING_SESSION*`), own `audit_log`, `idempotency_key` | `/api/me`, `/api/public/auth/login`, `/api/auth/logout`, `/api/public/auth/password-reset/**`, `/api/public/auth/mfa/**`, `/api/admin/users/**` (EEC-56) | — | EEC-56 suspend |
| **creator** | `creator_profile`, `social_account`, `social_post_metric`, `portfolio_feature`; replicas: `campaign_summary`, `review_summary`, `redemption_count` | `/api/public/auth/register/creator`, `/api/creator/status`, `/api/creator/portfolio/**`, `/api/creator/social/**`, `/api/brand/creators/**` (search, facets, portfolio view), `/api/admin/creators/**` (approvals), storefront `/api/public/storefront/**` | `SocialRefreshJob` | EEC-48 storefront, EEC-66 past results, part of EEC-52 |
| **brand** | `brand`, `branch`, `saved_creator` | `/api/public/auth/register/brand`, `/api/brand/profile`, `/api/brand/branches`, `/api/brand/saved-creators/**`, `/api/creator/brands/search` | — | — |
| **campaign** (orchestrator) | `campaign`, `campaign_branch`, `campaign_deliverable`, `counter_offer`, `review`, `cancellation`, `profile_warning`, `dispute`, `dispute_evidence`, **`proof_review`**; replica: `escrow_state` per campaign | `/api/brand/campaigns` and `/{id}` plus `send`, `counter-offer/**`, `review`, `.../proof/{sid}/review`, `.../proof/reviews`; `/api/creator/campaigns` and `/{id}`, `accept`, `reject`, `counter-offer`; future cancel, dispute and removal endpoints | Timer A (`CampaignResponseExpirationJob`), Timer B side, Timer C (`EscrowReleaseDeadlineJob` becomes campaign-side) | EEC-54 disputes, EEC-55 cancel, EEC-57 removal, EEC-73 counter-offer deadline, EEC-96 review eligibility, EEC-51 ROI (composition) |
| **proof** | `proof_submission`, `proof_link`, `proof_file`; S3 storage | `/api/creator/campaigns/{id}/proof/**` (draft, submit, view), `/api/brand/campaigns/{id}/proof` (GET), `/api/admin/campaigns/{id}/proof`, `/api/proof-files/**` | — | — |
| **payment** | `escrow_payment`, `payment_transaction`, `escrow_release_operation`, `payout_manual_resolution`, own `idempotency_key` | `/api/brand/campaigns/{id}/payment`, `/api/*/campaigns/{id}/escrow`, `/api/public/payments/**` (provider callback/return), `/api/admin/payouts/**`, future payment monitoring | `PaymentDeadlineExpirationJob` (asks campaign), `PaymentReconciliationJob`, `EscrowPayoutJob` | EEC-53 track payments, EEC-58 monitor payments, EEC-100 Whish replacement; refund side of EEC-54/55/57 |
| **offer** | `offer`, `offer_branch`, `offer_claim`, `redemption`, `scan_failure`; replicas: `campaign_status`, `branch_ref` | `/api/brand/campaigns/{id}/offer`, `/api/public/offers/**`, `/api/public/claims/**`, `/api/brand/redemptions/**` (scan) | — | EEC-42 claim + QR, EEC-49 scan, EEC-50 track redemption, EEC-70 offer ideas, part of EEC-51/52 |
| **notification** | `notification`, `notification_campaign` and `notification_escrow_held` (EEC-107), and mail sending later | `/api/notifications/**` | — | EEC-59 |
| **web** (not a domain service) | — | `/` and SPA routes (nginx `try_files`, replacing `SpaForwardingConfig`) | — | all frontend work |

Every service also gets its **own `audit_log`**, with the same append-only triggers as `V1__foundation.sql`, and its own
`outbox` and `inbox` (processed-message) tables.

**Why these lines and not others:**

- **Proof decisions live in campaign.** Every proof action is a campaign state transition taken under the campaign row lock.
  Review locks the campaign (`ProofReviewServiceImpl.java:69`), changes its status and round counters (`:104-111`), and
  authorizes or freezes escrow in the same transaction (`:116-119`).
  - So **campaign owns the decision** (`proof_review`), and **proof owns the evidence** (submissions, links, files, S3).
  - This keeps the review-to-release step local to one service, and the money path loses one distributed hop.
  - Proof is still a real service: it owns upload and storage, submission rules, and access to files.
- **Disputes and cancellation stay inside campaign.** Both are transitions of the campaign state machine. `dispute` and
  `cancellation` reference `campaign`, and their money effects are commands sent to payment. EEC-54 and EEC-55 are not built
  yet, so they are written in the campaign service directly, with no porting.
- **No admin service.** An admin service would own no data. Approving a creator changes `creator_profile.verification_status`.
  Approving a payout or reviewing its evidence changes `escrow_release_operation`. Suspending a user changes `app_user`.
  - An "admin service" would either share those tables, which breaks ownership, or be a pass-through proxy.
  - Admin endpoints therefore stay in the owning services. The Ingress and the shared security library enforce
    `ROLE_ADMIN_MFA`, the existing rule at `SecurityConfig.java:43`.
  - If the course explicitly wants an admin component, add a thin **admin BFF** that only aggregates (pending approvals,
    payment monitoring) and calls the owners. It costs 4-6 work-h, and it is optional.
- **Search follows the data.** Creator search moves into creator, because it reads `creator_profile` and `social_account`
  (`CreatorSearchRepository.java:91-101`). Brand search moves into brand.
  - The "saved" flag on creator results comes from brand, through a call that returns the brand's saved creator ids. At MVP
    scale, that list is small.
  - The `u.status = 'ACTIVE'` filter (`CreatorSearchRepository.java:33`) needs a `user_status` replica in creator, fed by
    identity's `UserStatusChanged` event.

### 1.2 Cross-service foreign keys that must be cut

The migrations define about 55 foreign-key edges. The ones that cross the proposed boundaries become plain id columns, with
integrity checked by the application:

- `creator_profile`, `brand`, `notification`, `profile_warning`, `cancellation`, `dispute`, `dispute_evidence`, `proof_review`
  and `payout_manual_resolution` → `app_user`
- `campaign` → `brand` and `creator_profile`; `campaign_branch` → `branch`
- `offer`, `escrow_payment`, `proof_submission`, `portfolio_feature`, `redemption` and `social_post_metric` → `campaign`
- `offer_branch`, `redemption` and `scan_failure` → `branch`; `redemption` → `brand` and `creator_profile`
- `saved_creator` → `creator_profile`
- `escrow_release_operation` → `proof_submission` and `proof_review`

Source: `grep -i 'references'` over `db/migration/V1-V13`.

Merged migrations are never edited (`Architecture.md:118`). The cut is done with new migrations, one Flyway history per
service.

### 1.3 Transactional couplings found, and how each is resolved

| Coupling today (evidence) | Resolution after the split |
|---|---|
| **Pay**: payment locks the campaign and checks `AWAITING_PAYMENT` and the payment window inside the idempotent payment transaction (`PaymentServiceImpl.java:200-245`). The callback re-locks the campaign and activates it (`:274-301`). Timer B expiry locks it too (`:362-377`) | Pay start: payment calls `campaign POST /internal/campaigns/{id}/payment-lease` synchronously. Campaign locks its row, checks status and window, and grants a lease that outlives the provider timeout. Timer B must not expire a campaign with a live lease. On a confirmed charge, payment writes `PaymentHeld` to its outbox, and campaign moves to `ACTIVE`. If the lease was lost anyway, campaign refuses and payment refunds (see risk R1) |
| **Proof review and release**: review locks the campaign, saves `proof_review`, then calls `authorizeApproved` or `freezeForRejection` in the same transaction (`ProofReviewServiceImpl.java:116-119`). Escrow release methods require that transaction (`EscrowReleaseServiceImpl.java:152`, `MANDATORY`) | Review moves into campaign (§1.1). In one local transaction, campaign locks, saves the review, transitions and writes an outbox command (`AuthorizeRelease` or `FreezeEscrow`) carrying `campaignId`, `submissionId`, `reviewId` and the campaign `stateVersion`. Payment applies it idempotently: the one-operation-per-escrow unique key already exists in V10 (`Architecture.md:203-208`). It refuses a command whose `stateVersion` is older than the last one applied |
| **Timer C**: one JPQL query joins `Campaign`, `EscrowPayment`, `EscrowReleaseOperation`, `ProofReview` and `ProofSubmission` (`CampaignRepository.java:58-76`) | Timer C runs in campaign over local data: `proof_review_deadline` and the round live on `campaign`, `proof_review` is local, and an `escrow_state` replica comes from payment events. It emits `AuthorizeRelease(source=TIMER_C)`. Payment's unique operation key is the persistence backstop, as it is today |
| **Payout confirmation**: it marks the operation `CONFIRMED`, the escrow `RELEASED` and the campaign `COMPLETED` in one transaction (`Architecture.md:1043-1044`) | Payment commits operation and escrow, then writes `PayoutConfirmed` to its outbox. Campaign consumes it and moves to `COMPLETED`, so the campaign status trails by seconds. The payout worker re-checks with campaign synchronously **just before dispatching** an external transfer, because a transfer cannot be rolled back (R2) |
| **Notifications** are written inside campaign and payment transactions (`PaymentServiceImpl.java:427`, `CampaignServiceImpl`, `CampaignResponseServiceImpl`) | Each writer emits a domain event through its outbox in the same transaction. The notification service consumes it and stores the notification. Delivery becomes at-least-once, and the inbox table removes duplicates |
| **Audit log** must join the caller's transaction (`AuditLoggerImpl.java:32`, `MANDATORY`; NF-7) | An `audit_log` per service with the V1 triggers, and the same `AuditLogger` in a shared library, keeps NF-7 atomic in every service. A `correlationId` (gateway request id, carried in event headers) ties one user action across several services' logs. A central audit view can be added later by consuming audit events |
| **Idempotency**: the action runs inside the idempotency transaction (`Architecture.md:361-372`; NF-6) | `IdempotencyService` stays per service, in the shared library. Payment keeps the Pay-button key. Event consumers dedupe through the `inbox` table (message id, primary key). Saga commands carry deterministic keys (`campaignId:transition:stateVersion`) |
| **Registration**: user and profile are created in one transaction (`BrandRegistrationServiceImpl` uses `AppUserRepository` + `BrandRepository`; the creator version is the same) | Brand or creator calls `identity POST /internal/users` first (status `PENDING_PROFILE`), then creates the profile locally and calls `activate`. If anything fails, it calls `delete-pending`, and a sweeper in identity removes stale pending users |
| **Campaign create and send** read users, creators, brands and branches, and check that the creator has a connected social account (`CampaignServiceImpl`, `CampaignResponseServiceImpl` use `AppUserRepository`, `CreatorProfileRepository`, `BrandRepository`, `BranchRepository`, `SocialAccountRepository`) | Synchronous validation calls to creator and brand when the command runs (fast and simple). Lists that only display names use small replicas fed by events, or a batch lookup by ids |
| **Brand view of a portfolio** reads campaigns, redemptions, reviews and social data together (`PortfolioViewServiceImpl` uses 6 repositories) | Creator keeps replicas (`campaign_summary`, `review_summary`, `redemption_count`) fed by `CampaignCompleted`, `ReviewSubmitted` and `RedemptionRegistered` events. "Verified" is computed locally, as it is today (`Architecture.md:485`) |
| **Social metric link invariant**: any writer of `social_post_metric.campaign_id` must take `SocialAccountRepository.lockById` (`Architecture.md:531-533`) | The only writer stays inside creator, so the invariant remains local. Campaign or proof asks creator to link a post through an internal API, and creator takes the lock |
| **Sessions**: Spring Session JDBC stores a Java-serialized `CurrentUser` (`Architecture.md:318-328`) | **JWT issued by identity**, sent in an HttpOnly, Secure, SameSite=Lax cookie. Access tokens live 5 minutes; refresh tokens are opaque, rotated and stored in identity. Every service validates the token against identity's JWKS with Spring Security resource-server support, so no Spring Cloud dependency is needed. Claims: `sub`, `role`, `mfa`. `ROLE_ADMIN_MFA` is granted only once the `mfa` claim is set. CSRF stays the double-submit cookie (`csrf.spa()`), checked by the shared library. Suspension and password reset revoke refresh tokens and publish `UserSessionsRevoked`; services keep a short deny-list keyed by user and issued-at time, so revocation takes effect immediately rather than after up to 5 minutes |

**Communication rules:**

- Synchronous REST is used only for queries and for a command that needs an immediate yes or no (the payment lease,
  validation, the pre-payout check).
- Every state change that another service must react to goes through the **transactional outbox**: an `outbox` row written in
  the same local transaction, a relay that publishes it, and an `inbox` table that removes duplicates.
- **Broker: RabbitMQ** (one StatefulSet or the operator). Kafka would be overkill here, and Postgres LISTEN/NOTIFY cannot cross
  separate databases.

### 1.4 Shared code

A `libs/platform` Maven module, which every service depends on:

- JWT resource-server configuration, and a `CurrentUser` built from token claims
- the `csrf.spa()` setup and the `ProblemDetail` error base
- `AuditLogger` plus the audit migration template
- `IdempotencyService`, the outbox writer and relay, the inbox, and the event envelope
- `Money` and the clock

Event contracts live in `libs/contracts`, as versioned JSON schemas or Java records.

Layout: `services/<name>/` with one Maven module and one Dockerfile per service, and `web/` (the current `frontend/` plus an nginx
Dockerfile). **The frontend calls the same URLs as today**, because the Ingress routes by path, so the frontend code does not
change.

## 2. Time estimate (parallel work streams)

### 2.1 Work packages

| Phase / package | Work-h | Parallel with | Notes |
|---|---|---|---|
| **P0 platform** (sequential, first): repo layout, `libs/platform`, `libs/contracts`, service template, compose (Postgres, RabbitMQ, nginx routes), CI matrix, k8s base, **saga and event contract document for the money paths** (project lead review) | 12-16 | 2 streams (library / infrastructure) | Everything depends on it; the saga document gates P2 |
| **P1a identity**: JWT issue, refresh, revoke; login, logout, reset, MFA, `/api/me`, seeder; port `SecurityIT`, `RoleGuardTest`, MFA and reset tests | 8-12 | — | Auth changes everywhere, so it merges first in P1 |
| **P1b brand** | 4-6 | identity | Uses a stub JWT until P1a merges |
| **P1c creator**: profile, approvals, portfolio, Instagram and refresh, search, storefront (port https://github.com/kaaek/Flavors/pull/48 if it is not merged yet) | 12-16 | identity | The largest leaf service |
| **P1d offer** | 5-8 | identity | Small today; EEC-42/49/50 add to it |
| **P1e notification** (new) | 4-6 | identity | EEC-59 then adds its features here |
| **P1f campaign-core** (what remains of the monolith): reorganize into `campaign/`, `proof/` and `payment/` packages with explicit module interfaces, no behaviour change; switch auth to JWT | 6-8 | identity | Teammates' campaign and payment stories start in these packages (§2.3) |
| **P2a split campaign / proof / payment** (moving code) | 20-28 | 3 streams | Mechanical once P1f has drawn the package lines |
| **P2b sagas and outbox wiring** for pay, approve to release, reject to freeze, Timer C to release, payout confirmed to complete, and the refund command contract for EEC-54/55/57 | 14-20 | after P2a starts | One person designs, then one per side implements |
| **P2c race and contract tests**: Timer B vs late payment, Timer C vs rejection, approval vs cancel, duplicated or out-of-order events, payout dispatch re-check | 10-14 | P2b | These replace guarantees the row lock used to give |
| **P3a data ownership**: schema per service (`ALTER TABLE ... SET SCHEMA`, no data copy), drop cross-service foreign keys (§1.2), per-service roles and grants, rehearsal on a staging copy | 8-12 | P3b | |
| **P3b replicas and events** replacing the temporary cross-reads, then revoking those grants | 10-14 | P3a | This is what usually slips |
| **K8s**: manifests for 9 workloads + Postgres + RabbitMQ + Ingress + secrets, CI deploys, staging then production cutover (overlaps with EEC-99) | 8-12 | from P1 on | Plus 2-4 human hours to create the cluster |
| **E2E suite on compose and K8s**: register, approve, send and accept, pay, submit proof, approve, simulated release, offer claim and scan | 8-12 | P2c | |
| Docs (`Architecture.md` rewrite, runbooks) | 3-5 | any | |
| **Base total** | **about 130-190** | | |
| Review, fix and CI overhead (PR rounds, flaky Testcontainers ITs, the pipeline) | +20-35% | | **About 150-250 work-h in total** |

The size baseline is today's code: 312 main files (about 15.2k LOC) and 116 test files. The ported tests pin current behaviour,
and the new saga tests (P2c) cover what the row lock guaranteed.

### 2.2 Critical path and wall clock

```
P0 (6-8h) → P1a identity (4-6h) → [P1b-f in parallel, 10-14h] → merge window, monolith gone (2-4h)
          → P2a+P2b (14-20h) → P2c + E2E (8-12h) → K8s staging → prod cutover (4-6h)
          → P3a+P3b (12-20h, can overlap teammates' work) → stabilize
Critical path ≈ 65-90 wall-clock hours of work, 4-6 parallel streams at peak.
```

**Must be sequential:** P0, then identity's JWT merge, then the campaign-core package reorganization (P1f), then the payment
and proof split (P2a), then the sagas (P2b), then the race tests (P2c), then the production cutover. Data-ownership
enforcement (P3) can only follow the replicas that replace each cross-read.

**Can run in parallel:** the 5 leaf services (P1b-P1e plus creator), the K8s manifests, the E2E suite, the docs, and the 3-way
code move in P2a.

**Human time not included in the figures:** project lead review of about 12-16 PRs, the saga document review, cluster
creation, secrets, and the production go/no-go. Allow 6-10 project lead hours across the week.

**Schedule from Saturday 2026-11-28 14:00 UTC (Beirut = UTC+2):**

| When | Milestone |
|---|---|
| Sat evening | Decisions (open questions); P0 starts; https://github.com/kaaek/Flavors/pull/48 merged; freeze announced |
| Sun Nov 29 | P0 done; identity merged; leaf services and campaign-core package reorganization in parallel |
| **Mon Nov 30, morning** | **P1 merged: the monolith is gone, and 6 deployables run on compose and staging. The freeze lifts (§2.3)** |
| Mon-Tue | P2 split and sagas, race tests; K8s staging |
| Wed Dec 2 | Production cutover on K8s; P3 under way; teammates' stories landing |
| Thu Dec 3, until 20:00 UTC | Buffer. P3 strict ownership probably not finished (spills 1-3 days) |

### 2.3 Freeze, merge order and the teammates' stories

**What is in flight right now:**

- Only https://github.com/kaaek/Flavors/pull/48 (EEC-48 storefront: 16 files, in code review, checks green, blocked on a
  review).
- The other Sprint 3 stories are To Do: EEC-42, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 66, 70, 73, 96 and 100.
- `git branch -r` shows no other unmerged branch with recent work.

**Freeze rule:**

- From the P0 start until P1 merges (**about 36-48 h, until about Mon Nov 30 morning**), no backend PRs merge to `develop`,
  except the EEC-95 ones.
- Frontend work is not frozen, because the URLs do not change. Neither are tests, designs, or a story's API contract
  written as a document.

**After P1 merges, where each story is built:**

| Story | Build in | Earliest start |
|---|---|---|
| EEC-42, 49, 50, 70 (offers, QR, redemption) | offer service | When P1d merges (about Sun night) |
| EEC-56 suspend | identity | When P1a merges (about Sun midday) |
| EEC-59 notifications | notification service (it consumes events; ask the split owner to emit the events EEC-59 needs) | When P1e merges |
| EEC-66 creator results, EEC-48 follow-ups | creator | When P1c merges |
| EEC-53, 58, 100 (payments) | `payment/` package of campaign-core, then the payment service after P2 | Mon morning |
| EEC-54, 55, 57, 73, 96 (campaign rules, cancel, dispute, removal) | `campaign/` package, then the campaign service after P2; refunds through the refund command contract from P0 | Mon morning |
| EEC-51, 52 (analytics) | composition in campaign and offer (read-only internal APIs) | After P2 (Tue) |

**Rules for the teammates:**

- A story in a package of campaign-core touches only its own package and the published module interface. P2a then moves
  their code as a rename-only change, and the split owner ports it.
- A change to a contract (an event or an internal API) goes through `libs/contracts` with project lead review.

**How to port anything that was started on the monolith anyway:** rebase it onto the matching service.
Packages and classes keep their names inside the service, so it is mostly a path move plus constructor fixes. Budget 1-3
work-h per story.

**Cutover:**

- The Ingress route table is the switch. Each P1 PR deletes the moved code from the monolith and adds its routes in the same PR.
- Rolling back a service before P3 means reverting that PR, because the shared database still holds every table.
- Production goes to K8s only after the whole of P2 passes E2E on K8s staging. Railway production stays live until then.

## 3. Minimal-risk phasing (strangler order; `main` and `develop` stay deployable)

1. **P0, additive only.** Libraries, templates, compose, CI and K8s base. The monolith still deploys unchanged.
2. **Identity first.** The monolith accepts JWT (it adds the platform library), and login moves to identity.
   - Rollback: switch the `/api/public/auth/**` and `/api/me` routes back to the monolith.
   - Users are logged out once, when Spring Session is replaced.
3. **Leaf services one by one**, in this order: brand, creator, offer, notification. These have the fewest money couplings.
   During P1 they may read declared tables owned by other services, read-only, through grants on the shared Postgres cluster.
4. **Campaign-core packages** (P1f). There is no behaviour change, and the existing ITs (escrow release, freezing, Timer C,
   idempotency) must all stay green.
5. **Money split** (P2). Do it only after the saga document is approved and the race tests exist. Payment is split first,
   while proof decisions are already local to campaign; proof evidence storage follows.
6. **Data ownership** (P3). Move each table into its owner's schema, drop the cross-service foreign keys, replace each
   temporary cross-read with an API call or a replica, then revoke the grant. One service at a time.

**Cut line if time runs short:**

- (a) Stop after P2 and leave the declared temporary cross-reads in place.
- (b) Deploy proof inside campaign for now. This saves about 8-10 wall-clock hours and touches no money path.
- (c) Run production on Railway as a single image of all services for one more week, while K8s runs staging.

## 4. Kubernetes deployment shape

```
Ingress (ingress-nginx + cert-manager TLS; regex path rules from §1.1; X-Forwarded-* kept, since services use
          server.forward-headers-strategy: framework)
 ├─ web            Deployment ×2   nginx serving the Vite build (SPA fallback)
 ├─ identity       Deployment ×2   JWKS at /.well-known/jwks.json (ClusterIP-internal)
 ├─ creator        Deployment ×2   SocialRefreshJob guarded by the existing pg advisory lock
 ├─ brand          Deployment ×2
 ├─ campaign       Deployment ×2   Timer A/B/C jobs: add a pg advisory lock per job (pattern from SocialRefreshJob)
 ├─ proof          Deployment ×2   S3 credentials only here
 ├─ payment        Deployment ×1   in Sprint 3 (payout and reconciliation workers already use leases; 1 replica limits risk)
 ├─ offer          Deployment ×2
 └─ notification   Deployment ×1
Postgres: one CloudNativePG cluster, or a managed Postgres; one database (or schema) + one role per service
RabbitMQ: one StatefulSet (or the RabbitMQ cluster operator), with a quorum queue per consumer
Secrets: per service (DB role; WHISH_* and payout settings only for payment; FLAVORS_ADMIN_MFA_ENCRYPTION_KEY only for identity;
         Instagram settings and FLAVORS_TOKEN_ENCRYPTION_KEY only for creator; S3 only for proof); ConfigMaps for crons and zones
Probes: /actuator/health/liveness and /readiness (enable health groups; today only /actuator/health is exposed, Architecture.md:100)
Namespaces: flavors-staging, flavors-prod. CI: build 9 images → GHCR → kustomize overlays; staging on push to develop, production
            after the existing GitHub `production` environment approval (mirror deploy-production.yml)
```

**Railway does not run Kubernetes.** Railway admin access helps only with the interim (Railway Postgres, or the existing
single-image fallback). The cluster itself needs a provider. See open question 1.

## 5. Biggest risks to money flows

| # | Risk | Why it is new | Mitigation |
|---|---|---|---|
| R1 | **Charge accepted after the payment window closed** (Timer B expires while the provider callback is in flight) | Today, both paths lock the campaign row (`PaymentServiceImpl.java:274-301` vs `:362-377`). Across services they race. A refund is not a safe fallback: Whish refund, transfer and status-query capabilities are **unconfirmed** (`Architecture.md:979`) | A payment lease granted by campaign before the charge starts. Timer B skips campaigns with a live lease. The lease must outlive the provider timeout. Race test in P2c |
| R2 | **Payout sent after a cancel, dispute or rejection** (release authorized, then the campaign is frozen before the worker dispatches) | Today, preparing a payout re-checks eligibility under campaign and operation locks (`Architecture.md:1035-1036`). In the split, campaign state lives elsewhere | The worker calls campaign synchronously just before dispatch ("is the release for stateVersion v still valid?"). Freeze, cancel and dispute bump `stateVersion`, and payment refuses older commands. External calls stay outside transactions, as they are today (`Architecture.md:977-978`) |
| R3 | **Lost or duplicated events** causing a stuck escrow or a double release or refund | Synchronous commits become asynchronous | Outbox in the same transaction, inbox dedupe, deterministic command keys, the existing immutable payout operation key (`Architecture.md:1037`), and a reconciliation job that compares campaign and escrow states nightly |
| R4 | **Out-of-order events** (`FreezeEscrow` arriving before `AuthorizeRelease`) | — | Per-campaign ordering (RabbitMQ routing key or consistent-hash exchange), plus `stateVersion` checks in payment |
| R5 | **Refund and dispute split built against moving contracts** (EEC-54, 55, 57 are developed during the split) | Their money effects cross the new boundary | Publish the refund and split command contract in P0. The project lead's EEC-54/55 owners build against it |
| R6 | **Cutover with live escrow state** (`HELD` escrow, `UNKNOWN` payout operations holding a lease) | The schema move and foreign-key drops run under the workers | Pause the payout, reconciliation and Timer jobs (cron `-` already disables them, `Architecture.md:991`, `:1032`), drain, migrate, resume. Check the production row counts first. EEC-98 says production payments stay `disabled` until the merchant account is ready, so production may hold no real money yet. Verify this |
| R7 | **Audit trail split across services** (NF-7 evidence for a release now spans campaign and payment) | One user action now produces several audit rows in several databases | A `correlationId` in every audit row and event header; an admin audit view later |

## 6. Recommendation

Go with the 8-service target and phases P0-P2 plus K8s **this sprint**, starting today.

- Make the freeze explicit to the team now. Merge https://github.com/kaaek/Flavors/pull/48 first.
- Treat P3 (strict data ownership) as the stretch goal, likely finishing Dec 4-6.
- **Gate P2** (the money split) on an approved saga document and green race tests (P2c).
- If P2c is not green by **Tue Dec 1 evening**, ship campaign and payment as one service for the sprint demo, with payment as a
  separate module, and split it the following week. Do not ship an untested money saga to save the date.

## 7. Open questions (project lead or team)

1. **Which Kubernetes cluster?** Options: a managed cluster (GKE Autopilot, AKS with student credit, DOKS), or k3s on one VM.
   For staging only, kind or minikube is enough for a demo. Railway cannot host it. Should production run on K8s by Dec 3, or
   only staging?
2. **Approve "no admin service"?** The alternative is the optional aggregating admin BFF (4-6 work-h).
3. **Approve proof decisions (`proof_review`) living in campaign, with proof owning only evidence?** The alternative is a
   fully separate proof decision, which adds a distributed step to the review-to-release money path.
4. **Will the team accept the backend freeze** (about Sat evening to Mon Nov 30 morning) and the rule "build in the target
   service or package"?
5. **Auth change:** JWT with 5-minute tokens and immediate revocation through events, instead of server-side sessions. Is it
   acceptable that everyone is logged out once at the cutover?
6. **Production data:** does production hold any real escrow or payout rows (R6)? Can production take a short maintenance
   window for the schema move?
7. **Course requirement:** does the course grade database-per-instance, or is schema-per-service with per-service roles in one
   Postgres cluster enough? It changes P3 by about 6-10 work-h.

## Method

- Mapped every controller's routes and injected services (`controller/*.java`). Mapped every service implementation's
  injected repositories and services. Extracted the foreign-key graph from `V1-V13` (`create table` and `references`). Listed
  the scheduled jobs (`grep @Scheduled`). Collected the frontend API paths (`apiFetch` calls under `frontend/src`).
- Read `Architecture.md` §5-§8, §13 and §20 (sessions, audit, idempotency, social lock invariant, escrow execution model).
  Read the key methods in `PaymentServiceImpl`, `ProofReviewServiceImpl` and `EscrowReleaseServiceImpl`.
- Jira (read-only): Sprint 3 story list and states (from the first pass), EEC-98 (production payments disabled).
  `gh-axi pr view 48`: open, 3 checks passed, blocked on review.
- Estimates are judgment: scaled from code size, test count and coupling, and assuming parallel developers with Testcontainers CI.
  They are not measured throughput.
