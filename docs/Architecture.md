# Flavors architecture

End-of-Sprint-3 implementation at `develop` revision [`50acfb4`](https://github.com/kaaek/Flavors/tree/50acfb4851fe048ec0737a584e7b884e46a8537f). This describes the code and checked-in deployment topology. External deployment status is outside this snapshot.

## Contents

- [System overview](#system-overview)
- [Stack and repository](#stack-and-repository)
- [Service catalog](#service-catalog)
- [Gateway and service calls](#gateway-and-service-calls)
- [Security and privacy](#security-and-privacy)
- [Data ownership](#data-ownership)
- [Messaging](#messaging)
- [Campaign lifecycle](#campaign-lifecycle)
- [Offers and redemption](#offers-and-redemption)
- [Money flow](#money-flow)
- [Proof, reviews and results](#proof-reviews-and-results)
- [Notifications](#notifications)
- [Migrations and rollout](#migrations-and-rollout)
- [Local development and deployment](#local-development-and-deployment)
- [Testing and CI](#testing-and-ci)
- [Decisions and limitations](#decisions-and-limitations)

## System overview

Flavors connects restaurants with creators for sponsored campaigns and follower offers. Brands find creators, negotiate terms, fund campaigns, review evidence, and redeem offers. Creators manage profiles, negotiate campaigns, submit proof and track results and payments. MFA-authenticated admins handle user moderation, creator approvals, disputes and payout review through the responsible domains. Public diners browse storefronts, claim offers and present personal QR codes to restaurant staff.

EEC-95 extracted the original Spring Boot application into eight domain services. Campaign was the last extraction. HTTP keeps existing browser paths stable and provides immediate answers where the caller needs authoritative context. RabbitMQ lets services coordinate committed actions and react to facts independently of the other service's availability. The split establishes service ownership and separate executables while a single PostgreSQL database still couples their schemas.

```mermaid
flowchart LR
    Browser["Browser · brands, creators, admins, diners"] --> Gateway["Compose Nginx gateway or Kubernetes Nginx Ingress"]
    Gateway --> Web["React SPA · web workload"]
    Gateway --> Identity
    Gateway --> Creator
    Gateway --> Brand
    Gateway --> Campaign
    Gateway --> Proof
    Gateway --> Payment
    Gateway --> Offer
    Gateway --> Notification
    subgraph Services["Eight Spring Boot domain services"]
        Identity
        Creator
        Brand
        Campaign
        Proof
        Payment
        Offer
        Notification
    end
    Services --- DB[("PostgreSQL · monolith")]
    Services --- MQ["RabbitMQ · commands and events"]
    Creator --> Social["Instagram / Meta"]
    Proof --> Storage["Private evidence storage"]
    Payment --> Provider["Configured payment provider"]
    Identity --> Mail["Mail adapters"]
    Notification --> Mail
```

The gateway and web workload are deployment components. Admin functions live in domain services. See the [Compose stack](../deploy/compose/docker-compose.yml), [Kubernetes base](../deploy/k8s/base) and [EEC-95](https://michouli.atlassian.net/browse/EEC-95).

<a name="31-package-layout-n-layered"></a>

## Stack and repository

| Layer | Version or implementation |
| --- | --- |
| JVM | Java 25, Spring Boot 4.1.2, Maven 3.10.0 and Maven Wrapper 3.3.4 |
| Browser | Node 22 in CI and images, React 19.3, React Router 7, TypeScript 7.0, Vite 8.3 |
| Persistence | PostgreSQL 17, Spring Data JPA and JDBC, Flyway managed by Campaign |
| Delivery | RabbitMQ 4, Nginx 1.27 in Compose, Docker and Compose, Kubernetes with a Minikube overlay, GitHub Actions |
| Shared code | `libs/contracts` contains versioned wire DTOs and envelope definitions. `libs/platform` supplies resource-server security, audit, HTTP idempotency, messaging and testing infrastructure. |

`services/` contains eight independently built apps and the `_template` scaffold. `frontend/` is the React application. `deploy/` contains the gateway, web image, Compose and Kubernetes configuration. `docs/` contains design decisions and operational references. `e2e/` contains the gateway journey runner. Build and dependency manifests are the version authority. [Campaign POM](../services/campaign/pom.xml) · [Maven wrapper](../libs/.mvn/wrapper/maven-wrapper.properties) · [Frontend lockfile](../frontend/package-lock.json) · [Service conventions](../services/README.md) · [Package boundaries](package-boundaries.md)

## Service catalog

Use the same local startup command for every service through Compose. Campaign builds with the root Dockerfile. The other seven use `docker build -f services/<service>/Dockerfile -t <tag> .` from the repository root so shared libraries are in the build context. Use `./mvnw -B verify` in the relevant service directory after installing the shared libraries. The [local development section](#local-development-and-deployment) gives the startup sequence. Table ownership and cross-service access are expanded under [data ownership](#data-ownership).

### Identity

- **Owns** credentials, account status, authentication cookies and sessions, refresh and reset tokens, MFA and admin user moderation.
- **HTTP** Login, password reset, MFA, `/api/me`, logout and refresh, admin users, and public JWKS. The internal user API creates, activates and removes pending registrations for Brand and Creator.
- **Dependencies and jobs** Brand and Creator call Identity during registration. Identity sends reset mail via the configured adapter. A scheduled sweeper removes abandoned pending profiles. Login eligibility and token issuance use Identity's user state.
- **Messaging and verification** Publishes `identity.user-status-changed` and `identity.user-sessions-revoked`. Resource servers consume enabled revocation invalidations. See [Identity source and tests](../services/identity) and [security and privacy](#security-and-privacy).

<a name="creator-service-eec-101"></a>

### Creator

- **Owns** creator profiles, social connections and metrics, portfolio features and the creator status view. Creator approval and rejection are administered here.
- **HTTP** Public creator registration and storefront profile, authenticated creator status, portfolio, social and storefront settings, brand creator search and portfolio detail, and admin creator review endpoints. Internal analytics endpoints return aggregate engagement and metric freshness to Campaign.
- **Dependencies and jobs** Calls Identity to register and activate accounts, calls Offer for live storefront data, and uses Meta OAuth and metrics adapters. Refreshes social metrics on a schedule. Reads account status and campaign, review and redemption facts on the shared database for discovery and portfolios.
- **Messaging and verification** Publishes `creator.profile-reviewed` from the review transaction. Platform revocation support applies to authenticated access. See [Creator runbook](../services/creator/README.md) and [tests](../services/creator/src/test).

### Brand

- **Owns** brand profiles, restaurant branches and saved creators.
- **HTTP** Public brand registration, brand-owned profile, branch and saved-creator operations, and creator-facing brand search. Identity owns the credentials created through its internal API.
- **Dependencies and jobs** Calls Identity for registration. Reads account status for registration and search and creator verification for saved-creator eligibility. Brand business operations are request-driven.
- **Messaging and verification** Uses platform authentication and revocation support. See [Brand guide](Microservices-Brand.md) and [tests](../services/brand/src/test).

### Campaign

- **Owns** campaign terms and lifecycle, counter-offers, cancellations, disputes, proof-review decisions, participant reviews, analytics, and shared-schema migrations. Creator payment tracking and admin payment monitoring live here.
- **HTTP** Brand and creator campaign routes, proof-review decisions, disputes, reviews, analytics, creator payment tracking and admin monitoring/removal. Internal `/internal/campaigns` supplies proof context, payment eligibility, activation and release-authorization checks.
- **Dependencies and jobs** Calls Proof for evidence metadata, Creator for engagement and freshness, and Offer for redemption figures through configured service clients. Shared-schema reads supply relevant participant and escrow facts. Timers A, B and C and escrow consistency checks belong here.
- **Messaging and verification** Emits lifecycle and proof decisions and instructs Payment. Consumes submitted proof and payment outcomes. Some existing notifications are written in the same transaction as Campaign decisions. See [Campaign source](../services/campaign), [migration tests](../services/campaign/src/test/java/com/flavors/db) and [race tests](EEC-95-race-tests.md).

### Proof

- **Owns** evidence submissions, links, screenshot metadata and private file access. Campaign owns the decision and financial consequence of review.
- **HTTP** Creator evidence editing and submission, participant and admin evidence reads, protected proof-file download and internal submission metadata for Campaign. Campaign supplies authoritative proof context over internal HTTP.
- **Dependencies and jobs** Stores file bytes using filesystem storage for local development or configured S3-compatible storage. The unaccepted-submission auditor checks proof submissions against Campaign data in the shared database.
- **Messaging and verification** Emits `proof.submission-submitted` and consumes `campaign.proof-submission-refused` to reconcile evidence state. See [Proof guide](Microservices-Proof.md) and [tests](../services/proof/src/test).

### Payment

- **Owns** charges, escrow, payout and refund execution, provider reconciliation, manual payout resolution and settlement operations.
- **HTTP** Brand payment initiation, authorized escrow views, provider callback and return endpoints, configured demo checkout, and admin payout operations.
- **Dependencies and jobs** Calls Campaign's internal payability, activation and release-authorization endpoints. Talks to configured checkout and payout adapters. Scheduled reconciliation and payout/refund processing handle durable operations and retries.
- **Messaging and verification** Executes Campaign commands and consumes campaign activation. Publishes payment outcomes and rejected commands. See [Payment guide](Microservices-Payment.md), [cutover runbook](EEC-95-payment-cutover-runbook.md) and [tests](../services/payment/src/test).

### Offer

- **Owns** follower offer rules, eligible branches, advisory suggestions, claims, redemption and scan failures. Maintains a campaign-status projection for live offer decisions.
- **HTTP** Brand campaign offer and suggestion reads, creator suggestion reads and writes, public storefront offer discovery and claims, authenticated brand redemption, and internal metrics for Campaign.
- **Dependencies and jobs** Locks authoritative Campaign rows for authoring and reads Brand and Creator eligibility data on the shared schema. Live offer checks use versioned Campaign events. Offer and claim expiration are evaluated by eligibility rules on the request path.
- **Messaging and verification** Consumes `campaign.status-changed` in `offer.events-in`. See [Offer source and tests](../services/offer) and [offer behavior](#offers-and-redemption).

### Notification

- **Owns** user-scoped in-app notification reads, read markers, email delivery state, proof-review reminders and local campaign/escrow event copies.
- **HTTP** Authenticated `/api/notifications` list, unread count, mark-one and mark-all reads. Access is scoped to the authenticated recipient.
- **Dependencies and jobs** Reads recipient email and role from Identity data and checks proof-review deadlines against Campaign data. Email and reminder schedulers run separately. Supports Resend and a local logging adapter.
- **Messaging and verification** Consumes Campaign status changes, escrow held, and Creator profile decisions. Campaign also retains transactional notification producers. See [Notification runbook](../services/notification/README.md) and [tests](../services/notification/src/test).

## Gateway and service calls

The browser uses one origin and stable paths. Compose uses the Nginx gateway. Kubernetes uses Nginx Ingress with regex path rules. In Compose, narrower regular expressions precede campaign and API catch-alls. Ingress specificity keeps domain routes ahead of the broad API path. Routing does not replace authorization.

| Path family | Owner in Compose and Kubernetes |
| --- | --- |
| `/api/me`, `/api/auth/**`, public authentication, `/api/admin/users/**`, JWKS | Identity, with explicit Brand and Creator registration routes |
| `/api/public/auth/register/brand`, `/api/brand/{profile,branches,saved-creators}/**`, `/api/creator/brands/search` | Brand |
| Creator registration, `/api/creator/{status,portfolio,social}/**`, creator storefront settings, `/api/brand/creators/**`, `/api/admin/creators/**`, bare public storefront profile | Creator |
| Brand, creator and admin campaign proof `/reviews` and `/{submissionId}/review` | Campaign, with precedence over the evidence route |
| Other brand, creator and admin campaign proof paths, `/api/proof-files/**` | Proof |
| Brand campaign payment, campaign escrow views, `/api/public/payments/**`, `/api/admin/payouts/**` | Payment |
| `/api/creator/payments/**` | Campaign read side |
| Brand campaign `/offer/**`, exact creator `/offer/suggestion`, public offers/claims, brand redemptions | Offer |
| `/api/notifications/**` | Notification |
| Remaining campaign calls, unmatched API, Actuator and API documentation | Campaign |
| Browser paths outside the API surface | Web SPA |

Compose's generic public-auth regex explicitly excludes registration. Ingress uses a broad public-auth rule with more specific registration rules. Compose provides its own `/healthz`, while Ingress exposes Campaign health via the Actuator path. Compose explicitly returns 404 for `/internal/`. The Ingress manifest has no internal API rule, so the web catch-all may handle an unmatched path. Internal endpoints are called directly on service addresses and must pass the service's key check. [Nginx configuration](../deploy/gateway/nginx.conf) · [Ingress rules](../deploy/k8s/base/ingress.yaml)

Synchronous calls carry the context needed before an operation can answer. Registration reserves a pending Identity user, writes the domain profile, then activates the account. Campaign and Proof exchange evidence and lifecycle context. Payment asks Campaign whether a charge or release is authorized and requests activation after verifying the charge. Campaign fetches Offer redemption metrics, and Creator fetches live offers for storefronts. Creator returns an availability error if it cannot read the Offer service, so an outage is distinguishable from an empty offer list. Asynchronous messages carry durable cross-domain decisions and outcomes, including those that may arrive after a client has disconnected. [Internal Offer API](../libs/contracts/src/main/java/com/flavors/contracts/internal/v1/InternalOffersV1.java) · [Storefront client](../services/creator/src/main/java/com/flavors/client/StorefrontOfferClient.java)

<a name="5-security--built"></a>

## Security and privacy

Identity signs RSA JWTs and exposes its public keys at `/.well-known/jwks.json`. Other services validate token signature, time claims and configured issuer using the platform resource server. The default access and refresh lifetimes are five minutes and seven days. The browser receives HttpOnly `flavors_access` and `flavors_refresh` cookies. Refresh tokens rotate, and their server-side records support revocation. Secure cookies are the Identity default. Local HTTP uses development settings. Admin seeding is opt-in and uses injected credentials. [Admin seeder](../services/identity/src/main/java/com/flavors/config/AdminSeeder.java)

Spring Security SPA CSRF issues `XSRF-TOKEN`. The frontend reads it and sends `X-XSRF-TOKEN` on unsafe requests. Server authorization applies role rules and ownership checks independently of menu visibility. Admin-only operations also require a token with the MFA claim. Admin TOTP enrollment and recovery codes are handled in Identity. Internal endpoints check `X-Flavors-Internal-Key` on the private network. Identity, Campaign and Proof use filters. Offer and Creator enforce the key in their internal read controllers. An unset internal key disables access. [Creator analytics controller](../services/creator/src/main/java/com/flavors/controller/InternalCreatorAnalyticsController.java) · [Offer internal controller](../services/offer/src/main/java/com/flavors/controller/InternalOfferController.java)

Account status and revoked-session events invalidate cached or still-valid access credentials on enabled consumers. Treat event delivery as asynchronous, and keep short token lifetimes and refresh revocation in place. State-changing business actions are audited in `audit_log`. Financial paths also use request or operation idempotency and database locking. Never include tokens, encryption keys, payment credentials or private URLs in logs or repository settings. Inject deployment secrets through the environment or secret store. Proof downloads are authorized by the service. Offer redemption presents only privacy-limited diner data, and creator analytics exposes aggregate offer results without brand financial details or diner records. [Identity properties](../services/identity/src/main/java/com/flavors/identity/IdentityProperties.java) · [Platform security](../libs/platform/src/main/java/com/flavors/platform/security) · [Revocation support](../libs/platform/src/main/java/com/flavors/platform/revocation)

<a name="41-conventions"></a>
<a name="44-which-story-uses-which-table"></a>

## Data ownership

All eight deployed domains connect to one PostgreSQL database named `monolith` in the local stack. Campaign owns the migration history for the shared schema. The ownership below describes responsibility for writes and domain decisions. EEC-106 deferred physical database separation. Per-service database workloads in Compose and Kubernetes are unused template resources. [EEC-106](https://michouli.atlassian.net/browse/EEC-106) · [Compose configuration](../deploy/compose/docker-compose.yml) · [Kubernetes configuration](../deploy/k8s/base)

| Owner | Primary tables and durable data |
| --- | --- |
| Identity | `app_user`, `refresh_token`, `password_reset_token`, `admin_mfa`, `admin_mfa_recovery_code`, `admin_mfa_attempt` |
| Creator | `creator_profile`, `social_account`, `social_post_metric`, `portfolio_feature` |
| Brand | `brand`, `branch`, `saved_creator` |
| Campaign | `campaign`, `campaign_branch`, `campaign_deliverable`, `counter_offer`, `cancellation`, `review`, `proof_review`, `profile_warning`, `dispute`, `dispute_evidence` |
| Proof | `proof_submission`, `proof_link`, `proof_file` and private storage objects |
| Payment | `escrow_payment`, `payment_transaction`, `escrow_release_operation`, `escrow_refund_operation`, `escrow_dispute_settlement`, `payout_manual_resolution` |
| Offer | `offer`, `offer_branch`, `offer_claim`, `redemption`, `scan_failure`, `offer_campaign_status`, `offer_suggestion` |
| Notification | `notification`, `notification_campaign`, `notification_escrow_held` |
| Shared infrastructure | `audit_log`, `idempotency_key`, `outbox`, `inbox`, Flyway history. The early migrations also contain legacy Spring Session tables. |

Currency amounts use integer cents across persisted data and APIs. Financial calculations use explicit rounding and derive one leg of a split as the remainder so the legs sum to the original amount. Persist instants in UTC and distinguish them from campaign calendar dates and Beirut-local business rules. [Money primitives](../libs/platform/src/main/java/com/flavors/platform/money/Money.java) · [Campaign configuration](../services/campaign/src/main/resources/application.yml)

### Shared database access that remains

| Reader or writer | Repository or operation | Cross-domain dependency |
| --- | --- | --- |
| Campaign | Campaign mapping, ownership validation and participant context | Reads Brand profiles and branches, Creator profiles and connected social accounts, and relevant Identity state. These mappings remain local to the shared schema. |
| Campaign | Payment facade, creator payment tracker, consistency job and admin monitoring | Reads Payment's authoritative escrow and transaction data. Monitoring joins release, refund and dispute-settlement operations. This query boundary remains in Campaign even after execution moved to Payment. |
| Campaign | Proof reviews and review eligibility | Uses internal Proof reads for submission metadata and retains a `proof_submission` join when querying review decisions by campaign. |
| Campaign | Notification write port | Inserts notification rows for campaign decisions, including some admin alerts selected by account role/status. Notification owns delivery and read markers. |
| Creator | `IdentityRegistrationReadRepository`, `IdentityReviewReadRepository`, `CreatorSearchRepository`, `PortfolioReadRepository` | Reads Identity status and email where needed, Brand saved-creator records and completed-campaign results (Campaign, dispute and Offer redemptions) for discovery, and Campaign and dispute context, reviews and Offer redemptions for portfolios. |
| Brand | `RegistrationActivation`, `BrandSearchRepository`, `JdbcCreatorDirectory` | Reads Identity state and Creator verification. Registration also uses Identity's internal API for credential creation and activation. |
| Offer | `OfferCampaignRepository`, `OfferCampaignStatusRepository`, `OfferBrandReader` | Reads and locks the Campaign row when authoring offers or suggestions. Reads Brand/branch and Identity/Creator eligibility data. Offer writes its own tables and status projection. |
| Proof | `UnacceptedSubmissionAuditor` | Reads Campaign state to identify submissions awaiting acceptance. Campaign context and evidence metadata also cross the HTTP boundary. |
| Notification | `NotificationEmailDispatcher`, `ProofReviewReminder` | Reads Identity email and role and checks authoritative Campaign status/deadlines for reminders. The reminder transaction can lock the relevant campaign row before writing its notice. |

Foreign keys still cross logical domains. For example campaign participants reference Brand and Creator, proof and escrow reference Campaign, proof reviews reference evidence, and notifications reference users and optionally campaigns. The common schema enabled an incremental extraction while preserving existing constraints and transaction semantics. It also couples rollout order, query performance, privileges and failures. Future separation requires replacing cross-reads with APIs or projections, removing cross-domain foreign keys and writes, and introducing scoped credentials and service-owned migrations. That work is deferred. [Campaign migration directory](../services/campaign/src/main/resources/db/migration) · [Payment monitoring source](../services/campaign/src/main/java/com/flavors/payment/service/impl/PaymentMonitoringImpl.java) · [Migration plan, historical context](EEC-95-migration-plan.md)

## Messaging

A **command** asks one owner to execute an operation. An **event** describes a fact another domain may use. Domain changes and their outbox rows commit together. The relay sends a persistent envelope, waits for publisher confirmation and marks the row published. A crash before that last write can resend it. Consumers record the envelope ID in the inbox in the same transaction as the local effect. A rollback releases both, so redelivery can retry. Consumers also check business state and versions to handle logically stale or duplicated work. The shared outbox uses an advisory lock for relay work.

Envelopes carry a message ID, type, schema version, correlation ID, aggregate information, occurrence time and payload. Class names such as `CampaignStatusChangedV1` name Java types. The actual routing key for that envelope is `campaign.status-changed`. The version is carried separately. Additive compatibility and frozen payloads are checked by contract tests.

| Exchange | Wire behavior |
| --- | --- |
| `flavors.events` | Topic exchange for facts. Routing key equals the envelope type. |
| `flavors.commands` | Topic exchange for commands. Types contain `.cmd.`, for example `payment.cmd.authorize-release`. |
| `flavors.retry` | Direct exchange for `<queue>.retry.<delay>` TTL queues, which return work to the original queue. Defaults include 5 s, 30 s and 2 min. |
| `flavors.dlx` | Direct exchange routes exhausted work to durable `<queue>.dlq`. Inspect and reconcile before replay. |

The durable domain queues are quorum queues. Campaign and Offer use single-active-consumer bindings for their ordered subscriptions. Retries, duplicates and independent queues still require idempotency and version checks. Broker declarations exist on the relevant producers so an offline subscriber's durable queue can retain messages.

| Producer | Type or command | Active consumer or effect |
| --- | --- | --- |
| Campaign | `campaign.status-changed` | Offer `offer.events-in` updates the live eligibility projection. Notification `notification.events-in` updates its campaign copy and creates proof-submitted notices. |
| Campaign | `campaign.activated` | Payment `payment.events-in` reconciles the activation handshake. |
| Proof | `proof.submission-submitted` | Campaign `campaign.events-in` checks submission eligibility and version under lock. |
| Campaign | `campaign.proof-submission-accepted`, `campaign.proof-submission-refused` | Acceptance is a published fact. `proof.events-in` consumes refusals to recover Proof state. |
| Campaign | `payment.cmd.authorize-release`, `payment.cmd.freeze-escrow`, `payment.cmd.close-payment-window`, `payment.cmd.refund-escrow`, `payment.cmd.settle-dispute` | Payment `payment.commands` executes or rejects the requested action. |
| Payment | `payment.escrow-held` | Notification `notification.events-in`. Payment calls Campaign's internal activation API as part of the hold flow. |
| Payment | `payment.payout-confirmed`, `payment.escrow-refunded`, `payment.dispute-settled`, `payment.command-rejected` | Campaign `campaign.events-in` projects confirmed outcomes or handles rejection. |
| Payment | `payment.charge-failed`, `payment.charge-received-not-held`, `payment.release-authorized`, `payment.escrow-released`, `payment.escrow-frozen` | Published money-flow facts. They are outside the current Campaign queue binding. |
| Creator | `creator.profile-reviewed` | Notification `notification.events-in` writes an approval or rejection notice for that creator. |
| Identity | `identity.user-status-changed`, `identity.user-sessions-revoked` | Enabled resource servers consume invalidations through per-replica anonymous queues and maintain in-memory deny lists. |

[Contracts](../libs/contracts/src/main/java/com/flavors/contracts) · [Broker topology](../libs/platform/src/main/java/com/flavors/platform/messaging/MessagingTopology.java) · [Outbox](../libs/platform/src/main/java/com/flavors/platform/outbox) · [Consumer and retries](../libs/platform/src/main/java/com/flavors/platform/messaging/EventConsumer.java)

## Campaign lifecycle

A brand saves a draft and sends it to an eligible creator. Sending starts the initial three-day response window. A direct accept preserves the historical flow and starts the three-day payment window immediately. A direct rejection produces `REJECTED`. One counter-offer can change price, deliverables or both. Submission starts a fresh three-day brand window. Approval applies the proposed terms and begins a fresh three-day creator re-confirmation window. Only successful creator confirmation opens payment and starts Timer B. Brand decline or creator refusal produces `DECLINED`. No negotiation action creates escrow.

```mermaid
stateDiagram-v2
    [*] --> DRAFT
    DRAFT --> AWAITING_CREATOR_RESPONSE: send
    AWAITING_CREATOR_RESPONSE --> REJECTED: reject
    AWAITING_CREATOR_RESPONSE --> AWAITING_PAYMENT: direct accept
    AWAITING_CREATOR_RESPONSE --> COUNTERED: submit counter-offer
    COUNTERED --> AWAITING_CREATOR_RECONFIRMATION: brand approves
    COUNTERED --> DECLINED: brand declines
    AWAITING_CREATOR_RECONFIRMATION --> DECLINED: creator refuses
    AWAITING_CREATOR_RECONFIRMATION --> AWAITING_PAYMENT: creator confirms
    AWAITING_CREATOR_RESPONSE --> EXPIRED: Timer A
    COUNTERED --> EXPIRED: Timer A
    AWAITING_CREATOR_RECONFIRMATION --> EXPIRED: Timer A
    AWAITING_PAYMENT --> EXPIRED: Timer B
    AWAITING_PAYMENT --> ACTIVE: Campaign accepts verified charge
    ACTIVE --> PROOF_SUBMITTED: accept evidence
    PROOF_SUBMITTED --> CORRECTIONS_REQUESTED: request corrections
    CORRECTIONS_REQUESTED --> PROOF_SUBMITTED: accept corrected evidence
    PROOF_SUBMITTED --> COMPLETED: payout confirmed
    PROOF_SUBMITTED --> DISPUTED: proof rejected
    ACTIVE --> CANCELLED: eligible cancellation
    PROOF_SUBMITTED --> DISPUTED: cancellation after work
    DISPUTED --> COMPLETED: confirmed settlement
    ACTIVE --> REMOVED: eligible admin removal
```

The diagram shows common paths. Cancellation and removal also have phase- and actor-specific rules, including pre-payment cancellation and money-state rechecks after funding. Review approval and Timer C authorize release while Campaign waits for payment confirmation. The campaign row lock serializes final decisions, expiry and cancellation. At the deadline instant the action fails. Timer A handles the three negotiation phases and Timer B only payable campaigns. Existing `COUNTERED` records retain their original cutoff under V25. [Campaign entity](../services/campaign/src/main/java/com/flavors/campaign/entity/Campaign.java) · [Negotiation service](../services/campaign/src/main/java/com/flavors/campaign/service/impl/CampaignResponseServiceImpl.java) · [Cancellation rules](../services/campaign/src/main/java/com/flavors/campaign/service/impl/CancellationRules.java)

## Offers and redemption

EEC-70 gives the assigned creator one current suggestion per campaign. The creator can submit it in `AWAITING_CREATOR_RESPONSE`, `COUNTERED` and `AWAITING_PAYMENT`. The owning brand can read it and independently set the actual offer. Suggestions can be read by authorized parties after the campaign leaves editable phases. The service trims and validates up to 1,000 characters, locks the campaign before writing, and upserts its own suggestion row. A suggestion cannot change an actual offer, agreed price, payment or escrow.

The brand may author an actual offer in eligible draft and pre-activation phases. During EEC-73 creator re-confirmation, existing suggestions are read-only and existing offers are noneditable and `NOT_LIVE_YET`. Neither claims nor redemption can proceed. Storefront offer visibility requires an eligible creator, an active campaign and an available offer whose dates and limits permit discovery. The status projection applies versioned Campaign events and guards against stale delivery.

The public claim requires phone consent and creates a personal QR token. Offer encrypts the phone and uses a separate keyed HMAC for lookup and per-phone limits. Repeated claims can reuse an unused token, and issuing a token does not reserve a redemption. The brand scans and confirms redemption through an authenticated endpoint. The service checks ownership, allowed branches, validity, amount and eligibility rules, expiry and usage caps. Row locks and uniqueness/idempotency protection prevent duplicate use and over-counting under contention. Campaign removal ends offer and claim eligibility. [Suggestion service](../services/offer/src/main/java/com/flavors/service/impl/OfferSuggestionService.java) · [Offer tests](../services/offer/src/test) · [Claim key setup](README.md#offer-claim-keys-eec-42)

## Money flow

**Campaign decides. Payment executes.** Campaign owns accepted terms, deadlines, activation, cancellation, dispute decisions and release authorization. Payment owns provider calls and the escrow ledger. Campaign's escrow facade and monitoring queries are read-side dependencies. They do not restore a second executor.

<a name="17-pay-and-hold-the-campaign-payment-uc-f71--built"></a>

### Charge and activation

Accepted terms and Timer B define payability. A brand-scoped payment request uses an idempotency key. Payment asks Campaign for authority before creating or resuming a hosted checkout. Provider callbacks are handled by Payment and checked against the provider and expected charge context. The browser return is navigation. A successful browser redirect cannot establish a hold. Where configured, reconciliation recovers missed callbacks. A late or inconsistent charge may require refund or reconciliation without activation.

```mermaid
sequenceDiagram
    participant B as Brand
    participant P as Payment
    participant C as Campaign
    participant X as Checkout provider
    participant Q as RabbitMQ
    participant N as Notification
    B->>P: Start payment with Idempotency-Key
    P->>C: Check payability and agreed amount
    P->>X: Create hosted checkout
    X-->>P: Callback or verified provider result
    P->>C: Activation handshake for confirmed charge
    C-->>Q: campaign.activated and campaign.status-changed
    Q-->>P: campaign.activated
    P-->>Q: payment.escrow-held when hold is committed
    Q-->>N: payment.escrow-held
```

Campaign rechecks the deadline and state under lock and commits activation before Payment commits the escrow hold in a separate transaction. The campaign can briefly be `ACTIVE` before the escrow is `HELD`. If Payment's hold does not commit, the committed `campaign.activated` event lets Payment reconcile it. The handshake is retryable. Payment correlates the charge and activation outcome so a replay or lost acknowledgment cannot create a second capture or revive an expired campaign. Hold notifications are deduplicated by escrow in Notification. [Payment executor](../services/payment/src/main/java/com/flavors/payment/service/impl/PaymentServiceImpl.java) · [Campaign facade](../services/campaign/src/main/java/com/flavors/campaign/service/impl/CampaignFacadeImpl.java)

| Escrow state | Meaning |
| --- | --- |
| `PENDING` | Payment has started or is being reconciled. |
| `HELD` | The charge is held. An authorized or submitted payout can still leave escrow held. |
| `FROZEN` | The funds are held for dispute resolution. |
| `RELEASED` | Release has a confirmed payout. |
| `REFUNDED` | Funds were returned. Dispute settlements also track payout and refund legs independently. |

`WHISH_MODE=demo` exercises hosted checkout and callback locally without an external transfer. `mock` is the simulated adapter and `disabled` disables checkout. The Whish collection adapter is selected for configured external modes such as `sandbox` or `live`. Payout execution has a separate `FLAVORS_PAYOUT_MODE`. Its implemented modes are `disabled` and `simulated`, so real payout execution remains deferred. [Payment configuration](../services/payment/src/main/resources/application.yml) · [Payout configuration](../services/payment/src/main/java/com/flavors/payment/config/PayoutConfig.java) · [Demo checkout](../services/payment/src/main/java/com/flavors/payment/controller/DemoCheckoutController.java)

<a name="20-escrow-release-and-creator-payout-uc-f72-eec-45--simulation-built-real-payouts-blocked"></a>

### Release, refund and settlement

Proof approval or Timer C records release authority in Campaign and publishes `payment.cmd.authorize-release`. Payment validates the operation and amount, persists its release record and runs its payout workers. The payout states `AUTHORIZED`, `UNKNOWN`, `SUBMITTED`, `FAILED` and `CONFIRMED` are distinct from escrow state. A payout can require manual review rather than an unsafe repeat. Only authoritative confirmation writes the durable outcome and allows Campaign to complete ordinary release.

Cancellation or removal can require a refund according to phase and money state. After work starts, cancellation can open a dispute. Campaign records the dispute and freeze or settlement decision. Payment executes the freeze and the payout/refund legs. Confirmed settlement completes the dispute and campaign for every approved share, including zero. The resulting Campaign money outcome is `RELEASED`, `REFUNDED` or `SPLIT` according to the share. Admin adjudication alone does not establish settlement.

Before acceptance, the brand can cancel without a charge. Before work starts an active campaign can be cancelled with a full refund. After work starts the ordinary path is a dispute, with a separate full-refund rule when the brand cancels after the posting deadline and proof never arrived. Release authorization blocks cancellation. An eligible admin removal records a reason, publishes the new lifecycle status and evaluates refund eligibility separately. [Cancellation rules](../services/campaign/src/main/java/com/flavors/campaign/service/impl/CancellationRules.java) · [Admin campaign actions](../services/campaign/src/main/java/com/flavors/campaign/service/AdminCampaignService.java)

```mermaid
sequenceDiagram
    participant C as Campaign
    participant Q as RabbitMQ
    participant P as Payment
    participant X as Provider or simulator
    C->>C: Lock campaign and record authority
    C-->>Q: Authorize release, refund, freeze or settle command
    Q-->>P: payment.commands
    P->>P: Persist or reuse correlated operation
    opt Provider work needed
        P->>X: Submit or reconcile operation
        X-->>P: Authoritative result
    end
    P-->>Q: Confirmed outcome or payment.command-rejected
    Q-->>C: campaign.events-in
    C->>C: Recheck state and project confirmed outcome
```

The refund record links an operation to its charge, reason and correlation data. It supports cancellation, removal, late or invalid charges, and dispute remainders. Durable keys, short locked updates and reconciliation distinguish an accepted provider operation from a local failure to record its result. Replays must keep the original operation identity. Monitoring exposes unresolved operations and authorization-check failures for manual investigation. Campaign and Payment suites cover the races between payment and expiry, cancellation and approval or Timer C, duplicate commands and events, and crash/restart recovery.

The original cutover kept a historical `FLAVORS_PAYMENT_EXECUTION_ENABLED` switch for an in-process executor. EEC-109 removed that executor and switch. The current repository has one Payment executor. Use the deployment ownership section of the runbook for the current model. [Money-flow design](EEC-95-money-flow-design.md) · [Payment cutover runbook](EEC-95-payment-cutover-runbook.md#deployment-ownership) · [Race tests](EEC-95-race-tests.md) · [EEC-109](https://michouli.atlassian.net/browse/EEC-109)

<a name="19-campaign-delivery-review-uc-f61-eec-47---built-payment-follow-ups-deferred"></a>

## Proof, reviews and results

A creator adds evidence to an eligible active or corrections-requested campaign. Proof writes the submission and publishes `proof.submission-submitted`. Campaign checks the version and phase under its lock, records the accepted submission and review deadline, or publishes a refusal. The refusal consumer reconciles Proof's state. This preserves the distinction between a stored evidence submission and a submission Campaign has accepted for review.

```mermaid
sequenceDiagram
    participant P as Proof
    participant Q as RabbitMQ
    participant C as Campaign
    P-->>Q: proof.submission-submitted
    Q-->>C: campaign.events-in
    alt Campaign accepts the submission
        C-->>Q: campaign.proof-submission-accepted and campaign.status-changed
    else Campaign refuses the submission
        C-->>Q: campaign.proof-submission-refused
        Q-->>P: proof.events-in
    end
```

Campaign owns proof decisions. The brand can approve, reject or request corrections within the five-day review window, with at most two correction rounds. Review, cancellation and Timer C recheck the same lifecycle state under lock. Rejection opens a dispute. Approval and Timer C authorize release. Admins with MFA can access the campaign evidence for authorized review and dispute work. Proof file keys remain private and the service authorizes downloads. [Proof guide](Microservices-Proof.md) · [Proof review implementation](../services/campaign/src/main/java/com/flavors/campaign/service/impl/ProofReviewServiceImpl.java)

Proof validates links and uploaded images. It checks declared type, file signatures and image integrity. A submission supports up to five screenshots, and the server limits an individual upload to 5 MB. Campaign terms can require screenshots. [Proof validation](../services/proof/src/main/java/com/flavors/proof/service/impl/DeliveryProofServiceImpl.java) · [Proof configuration](../services/proof/src/main/resources/application.yml)

### Campaign review eligibility

EEC-96 applies to the **brand's review of the creator**, separate from reviewing delivery proof. The owning brand may submit one review per campaign only when the authoritative Campaign status is `COMPLETED`. A completed dispute settlement can qualify regardless of its money split. A refund alone on a cancelled campaign does not qualify. Campaign checks ownership and status, and the database enforces uniqueness. [Review controller](../services/campaign/src/main/java/com/flavors/campaign/controller/CampaignReviewController.java) · [Campaign schema](../services/campaign/src/main/resources/db/migration/V3__campaigns.sql) · [EEC-96](https://michouli.atlassian.net/browse/EEC-96)

### Creator results and brand analytics

EEC-66 provides the creator's own historical campaign results and completion filtering. The frontend derives the Verified marker from the chosen campaign's actual detail response and requires completion with redemptions. A completed campaign with zero redemptions can be featured in a portfolio without becoming Verified. Brand analytics calculate cost from the agreed fee minus refunds plus total discounts, and compare cost with recorded pre-discount revenue. The creator sees engagement and eligible aggregate results, including revenue, ROI and a refund indicator. Brand cost components and diner records stay out of that response. [Creator analytics DTO](../services/campaign/src/main/java/com/flavors/campaign/dto/CreatorCampaignAnalyticsResponse.java) · [Brand analytics](../services/campaign/src/main/java/com/flavors/campaign/service/BrandCampaignAnalyticsService.java) · [Creator analytics tests](../services/campaign/src/test/java/com/flavors/campaign/controller/CreatorCampaignAnalyticsIT.java) · [Portfolio tests](../services/creator/src/test/java/com/flavors/service/impl/PortfolioServiceImplIT.java) · [Creator analytics frontend](../frontend/src/creator/CreatorAnalyticsPage.tsx)

## Notifications

The bell reads recent notifications and unread count and marks one or all as read. Each operation is scoped to the authenticated recipient. A notice for a campaign navigates to the matching role's campaign detail. Creator review notices navigate to creator status. Campaign decisions still write some notification rows transactionally. Event-driven notices use the consumer inbox with a transaction that includes their insert. Escrow held also has its own logical deduplication record.

| Event | Recipients |
| --- | --- |
| Campaign request | Assigned creator |
| Direct creator acceptance/rejection or counter-offer submission | Brand |
| Brand approves or declines a counter-offer | Creator |
| Creator re-confirms or refuses | Brand |
| Initial creator response expires | Brand |
| Brand decision or creator re-confirmation expires | Brand and creator |
| Payment window expires or escrow held | Brand and creator |
| Proof submitted or proof-review reminder | Brand |
| Proof approved, rejected or corrections requested | Creator |
| Dispute opened, decided or settled | Brand and creator |
| Dispute evidence added | Other participant |
| Automatic release initiated, payout confirmed or escrow refunded | Brand and creator |
| Creator approval or rejection | Affected creator |

Operational notices may target active admins. A review reminder on day three uses Campaign's current review window, with one notice per round. Automatic release initiation and confirmed payout are distinct notifications. Counter-offer approval prompts re-confirmation, and the successful confirmation tells the brand that payment is available.

Email processing claims a due row with a short lease and stores its sender, recipient, subject, body and stable namespace-scoped provider key. The transaction commits before the provider call. Finalization checks the current lease token and expiry. Retrying reuses the same persisted request. Resend deduplicates within its finite window. The dispatcher uses a conservative 23-hour cutoff and bounded retries, with `UNRESOLVED` for uncertain outcomes that need reconciliation. Terminal rows clear the persisted request payload. Provider acceptance marks `SENT` and does not assert mailbox delivery. Logging mode records delivery metadata without addresses or message bodies. [Notification runbook](../services/notification/README.md) · [Recipient code](../services/notification/src/main/java/com/flavors/notification/NotificationMessaging.java) · [Dispatcher](../services/notification/src/main/java/com/flavors/notification/NotificationEmailDispatcher.java)

## Migrations and rollout

The active chain lives under [Campaign's Flyway migrations](../services/campaign/src/main/resources/db/migration). Campaign runs them at boot from `classpath:db/migration`. Services validate their mappings against the shared schema and use the existing database at runtime. Numbering runs through V25, with V23.1 inserted between V23 and V24.

| Range | Schema changes |
| --- | --- |
| V1–V8 | Foundation, accounts, campaigns, offers, money, proof, disputes, notifications, portfolios, saved creators and search |
| V9–V14 | Screenshot requirement, release-operation tracking, manual payout resolution, MFA, JWT refresh storage and shared messaging infrastructure |
| V15–V19 | Money-flow safety fields, dispute settlement/refund operations, Offer status projection, escrow creator ownership and scan failure data |
| V20 | Refund operation correlation and stuck-operation markers |
| V21 | Notification campaign and escrow held copies |
| V22 | Release authorization-check failures and alert markers |
| V23 | Email delivery tracking. Historical notices are `SKIPPED`, and future notices default to `PENDING`. |
| V23.1 | Stable request data, leases and `UNRESOLVED`. Already-attempted legacy pending mail is quarantined. |
| V24 | Offer suggestion storage |
| V25 | Brand response and creator re-confirmation deadlines. Widens the Campaign and Offer status columns, adds the new Campaign status and copies the existing cutoff for historical `COUNTERED` rows. Other phases and payment timestamps remain intact. |

Never edit an applied migration. Check the target history before rollout and use a new version for subsequent changes. Confirm **V22 → V23 → V23.1 → V24 → V25**. For a rollout crossing V23.1, also stop old email workers before updating their dispatcher. If an environment lacks an earlier version while a higher version is already applied, coordinate a forward migration with the owners.

Deploy compatible Offer, Proof, Payment and web builds before Campaign starts emitting the new status. Drain Campaign requests and stop all old Campaign processes and Timer A jobs before V25. Start the new Campaign build after migration, verify readiness and the re-confirmation flow, then restore traffic. An old Campaign process could otherwise use the wrong deadline or open payment at brand approval. These are rollout requirements for the shared schema. The source revision alone cannot establish a particular environment's migration history.

## Local development and deployment

Local development uses Docker and Docker Compose for the full stack, Java 25 and the Maven wrappers for service work, Node 22 and npm for the SPA, and Python 3 for the gateway acceptance runner. Kubernetes development adds `kubectl`, Minikube, a Docker driver, and the Nginx Ingress add-on. The root `docker-compose.yml` is the database-only development helper. The full stack uses the file below.

### Disposable Compose stack

From the repository root on a local Docker daemon, choose a fresh project name and ensure port 8088 is free. Run startup, checks, E2E and teardown in the same shell:

```bash
export COMPOSE_PROJECT_NAME="flavors-local-$(date +%Y%m%d%H%M%S)-$$"
export GATEWAY_PORT=8088
export WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088
docker compose -f deploy/compose/docker-compose.yml up -d --build --wait
docker compose -f deploy/compose/docker-compose.yml ps
curl -fsS http://localhost:8088/healthz
python3 e2e/run.py
docker compose -f deploy/compose/docker-compose.yml down
```

Open `http://localhost:8088` while the stack is up. PostgreSQL and RabbitMQ provide infrastructure. Campaign runs migrations before schema-dependent services start. Identity serves JWKS and authentication for the other domains. The Python runner and its money-flow and race child scripts inherit `COMPOSE_PROJECT_NAME`, so their internal Compose commands use the same project instead of the file's default `flavors`. The notification acceptance test has a separate fake-provider overlay. [Runner Compose adapter](../e2e/flavors_e2e/stack.py) · [Child script launcher](../e2e/flavors_e2e/existing.py)

Ordinary `docker compose down` retains named volumes. For each fresh disposable run, choose a previously unused project name as shown above. Compose creates new project-scoped volumes without deleting retained data. If reclaiming space, use `down --volumes` only after verifying that the selected project and its volumes are disposable. An upgrade of a retained stack instead uses its existing project and volumes and follows the schema rollout above. [Compose stack](../deploy/compose/docker-compose.yml) · [Compose cutover](README.md#upgrade-the-full-compose-stack-to-campaign-eec-112) · [Notification test](../services/notification/README.md)

### Minikube

The base declares the workloads, internal Services, PostgreSQL/RabbitMQ and Ingress. The Minikube overlay changes image tags, resources and local configuration. Build into the Minikube Docker daemon as below, or load the matching tags with the tools for your local driver. Run the commands against the local `flavors` context.

```bash
minikube start -p flavors --driver=docker --container-runtime=docker --cpus=4 --memory=10240 --disk-size=30g
minikube -p flavors addons enable ingress
kubectl --context flavors -n ingress-nginx wait --for=condition=ready pod \
  -l app.kubernetes.io/component=controller --timeout=300s
eval "$(minikube -p flavors docker-env)"
docker build -t flavors/campaign:dev .
docker build -f deploy/web/Dockerfile -t flavors/web:dev .
docker build -f services/identity/Dockerfile -t flavors-identity:dev .
docker build -f services/creator/Dockerfile -t flavors/creator:dev .
docker build -f services/brand/Dockerfile -t flavors-brand:dev .
docker build -f services/proof/Dockerfile -t flavors-proof:dev .
docker build -f services/payment/Dockerfile -t flavors/payment:dev .
docker build -f services/offer/Dockerfile -t flavors/offer:dev .
docker build -f services/notification/Dockerfile -t flavors/notification:dev .
kubectl kustomize deploy/k8s/minikube
kubectl --context flavors apply -k deploy/k8s/minikube
kubectl --context flavors -n flavors get pods,svc
kubectl --context flavors -n flavors rollout status deployment/campaign --timeout=10m
kubectl --context flavors -n ingress-nginx port-forward svc/ingress-nginx-controller 8088:80
```

Keep the port-forward running in its own terminal during tests. Inspect readiness, init-container logs and application logs before running a journey. Stop with `minikube -p flavors stop` to retain data. The [Minikube runbook](../deploy/k8s/README.md) covers local setup, a retained-data upgrade and troubleshooting.

## Testing and CI

Run the JVM tests with Java 25 and Docker available. Install the shared snapshots first. Payment's integration suite consumes Campaign test fixtures and builds selected Campaign sources in its test harness.

```bash
(cd libs && ./mvnw -B install)
(cd services/campaign && ./mvnw -B verify)
(cd services/campaign && ./mvnw -B -DskipTests install)
(cd services/payment && ./mvnw -B verify)
(cd frontend && npm ci && npm run lint && npm run format:check && npm test && npm run build)
```

Use the same Maven `verify` goal in the remaining service directories. Windows developers can use `mvnw.cmd` from each directory. JVM suites include unit tests and disposable PostgreSQL and RabbitMQ Testcontainers where required. CI builds the fixtures separately and runs verification afterwards.

| Suite | What it verifies |
| --- | --- |
| [Contract compatibility](../libs/platform/src/test/java/com/flavors/platform/contracts/ContractCompatibilityTest.java) | Frozen envelopes and payloads, including version compatibility |
| [Counter-offer migration](../services/campaign/src/test/java/com/flavors/db/CounterOfferResponseWindowsMigrationIT.java), [email migration](../services/campaign/src/test/java/com/flavors/db/NotificationEmailMigrationIT.java) | Upgrade behavior, historical deadline preservation and email delivery defaults |
| [Campaign response tests](../services/campaign/src/test/java/com/flavors/campaign/service/impl/CampaignResponseServiceImplIT.java) and [Offer lifecycle tests](../services/offer/src/test/java/com/flavors/service/impl/OfferServiceImplIT.java) | Deadline decisions, competing writes, participant boundaries, advisory suggestions and re-confirmation gating |
| [Payment race suite](EEC-95-race-tests.md) and [MoneyFlowRabbitIT](../services/payment/src/test/java/com/flavors/race/MoneyFlowRabbitIT.java) | Cutover, replay, broker behavior, competing money actions, saga recovery and authoritative outcomes |
| [Frontend creator campaign tests](../frontend/src/creator/CreatorCampaignDetailPage.test.tsx) and [brand campaign tests](../frontend/src/brand/CampaignDetailPage.test.tsx) | Negotiation controls, polling, stale responses, advisory suggestions and payment visibility |
| [Notification acceptance instructions](../services/notification/README.md) | Real gateway, synthetic users, acceptance notice, mark-read ownership and a fake email provider that deduplicates its retry |

The gateway suite covers registration, MFA, approval, campaign setup, demo payment, claims/redemption, proof, notification and payout. It can invoke the money-flow and race scripts. It reports incomplete journeys separately. Run it only against a fresh disposable Compose or Minikube installation, since it creates fixtures and some steps use direct SQL. [E2E runbook](../e2e/README.md) · [Runner](../e2e/run.py)

For Compose, use the complete [startup, E2E and teardown sequence](#disposable-compose-stack) above. For Minikube, keep the Ingress port-forward running and use `python3 e2e/run.py --base-url http://localhost:8088 --target k8s`.

GitHub Actions verifies Campaign, frontend lint/format/tests/build and the root Docker image through [CI](../.github/workflows/ci.yml). [Library and service CI](../.github/workflows/libs.yml) verifies the shared modules, service matrix, template and service images. [Deployment configuration CI](../.github/workflows/deploy-config.yml) validates Compose, Nginx and rendered Kubernetes configuration. These checks remain enabled while `deploy-staging` has `if: ${{ false }}`. The Railway configuration retains the root Dockerfile and health check for the Campaign/SPA image. External deployment strategy is deferred for coordination. The [production workflow](../.github/workflows/deploy-production.yml) remains repository configuration and gives no evidence of a deployed environment. [Railway manifest](../railway.json)

## Decisions and limitations

| Status | Decision | Consequence |
| --- | --- | --- |
| Implemented | Eight domain services and no separate Admin service | Admin actions are authorized by the service responsible for the data. |
| Implemented | Path-based gateway | Existing browser URLs remain stable across extractions. |
| Implemented | Campaign decides, Payment executes | Durable commands and authoritative outcomes decouple review, cancellation and settlement from provider availability. |
| Implemented | Proof evidence and review decisions have different owners | Proof manages private evidence. Campaign owns lifecycle, review and release decisions. |
| Implemented | Transactional outbox and inbox | Retries and replay are expected. Consumers guard their transactions and domain effects. |
| Implemented | Completed-campaign-only review eligibility | Campaign status determines eligibility after release, refund or dispute. |
| Implemented | Advisory creator suggestions | Brand retains control of the actual follower offer. |
| Known limitation | Shared PostgreSQL and cross-service dependencies | Schema ownership, deployment timing and some access paths remain coupled. |
| Required operational practice | Coordinated schema and worker rollout | Compatible readers precede V25 and old Campaign writers and timers are drained. |
| Deferred | Per-service databases and external deployment strategy | The local Compose and Minikube topology documents the supported development and verification approach. |
| Historical | In-process executor and payment cutover flag | EEC-109 removed both. The cutover runbook retains the earlier context. |

For the earlier story-by-story API notes and data sketches, see the [pre-rewrite architecture at the source revision](https://github.com/kaaek/Flavors/blob/50acfb4851fe048ec0737a584e7b884e46a8537f/docs/Architecture.md). Keep operational procedures in the service and deployment runbooks. [EEC-113](https://michouli.atlassian.net/browse/EEC-113) · [EEC-105](https://michouli.atlassian.net/browse/EEC-105) · [EEC-112](https://michouli.atlassian.net/browse/EEC-112)
