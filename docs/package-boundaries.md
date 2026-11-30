# Package boundaries: campaign, proof and payment (EEC-95 P1f, updated for P2a and P2b)

> **Payment cutover (EEC-95 P2):** [services/payment](Microservices-Payment.md) now executes every money action (routes, jobs,
> command handlers, queue consumers, its outbox relay); the monolith in the compose and Kubernetes stacks runs with
> `flavors.payment.execution.enabled=false` and registers none of them. The payment sources are still this one tree (compiled
> into both artifacts, the monolith's saga suite runs campaign and payment in one JVM through it); `com.flavors.payment.api`
> and its two read implementations (`PaymentFacadeImpl`, `PaymentMonitoringImpl`) are what campaign keeps. Campaign's
> `PaymentFacade` escrow and payout reads still use the shared tables, and payment's direct notification writes participate
> in its local payment transaction: both belong to P3 (per-service databases).

> **Update, P2b: the money flow between campaign, proof and payment is now commands and events, not facade calls in one
> transaction** ([EEC-95-money-flow-design.md](EEC-95-money-flow-design.md), sagas S1 to S5). *Campaign decides, payment
> executes*: campaign takes its decision under its own row lock and writes a command (or an event) to the transactional
> outbox in the same transaction; RabbitMQ carries it; payment (still in this module, but reached only through the broker)
> executes it under its own escrow lock and answers with events; campaign applies the outcome idempotently. What this changed:
> `PaymentFacade` has no commands any more (two reads are left), `CampaignFacade` has no lock methods (reads, plus the
> activation decision), `EscrowReleaseService` and its recovery job are gone, and **the allow-list of §3 shrank to one entry**
> (it only ever shrinks). §2 and §3 below describe the state after P2b; the P2a note that follows is kept for history.

> **Update, P2a: `proof` is now its own service** (`services/proof`, see `docs/Microservices-Proof.md`). In the monolith
> the `proof` package keeps only `api` (`ProofFacade`, `SubmissionRef`, `ProofUnavailableException`), `client`
> (`RestProofFacade`, the HTTP client of the proof service's internal API) and read-only copies of `ProofSubmission`,
> `ProofSubmissionStatus` and `ProofSubmissionRepository` that payment and two campaign queries still use (§3). The
> controllers, services, storage adapters, mappers, DTOs and `ProofLink`/`ProofFile` are gone from `backend/`. The
> allow-list below did not grow: two entries only changed from "same module" to "reads a table the proof service owns".
> **Interim partial saga:** the one write that used to share campaign's transaction, the creator's final submit
> (`markProofSubmitted`), is now a proof-then-campaign HTTP call with a retry rule and a compensation; it is to be
> replaced by the outbox event flow (saga S2) in P2b. §2 and `docs/Microservices-Proof.md` give the details.

The part of the backend that stays in the monolith (`backend/`, package `com.flavors`) is split into three packages
inside the same Maven module and the same Spring Boot application. Nothing changed for users: same endpoints, same
database, same behaviour. The point is the next phase (P2): each package can then become its own service by a rename,
because the lines between them are already drawn and tested.

Design behind the lines: [EEC-95-migration-plan.md](EEC-95-migration-plan.md) §1 and [EEC-95-money-flow-design.md](EEC-95-money-flow-design.md). The rule that decides every line is **campaign decides, payment executes**.

## 1. Package map

```
com.flavors
├── campaign/   owns campaigns, counter-offers, reviews, proof review decisions, Timers A, B and C
│   ├── api/          CampaignFacade, CampaignStatus, PayableCampaign, CampaignPaymentState, ProofCampaign
│   ├── controller/   brand and creator campaign endpoints, counter-offer, review, proof review
│   ├── dto/ entity/ enums/ mapper/ repository/
│   ├── messaging/    (P2b) CampaignOutbox (writes the commands and events), CampaignEventHandlers and CampaignMessaging
│   │                 (the consumer of the queue `campaign.events-in`: proof submitted, payout confirmed, command rejected,
│   │                 refunded); (EEC-54) DisputeEventHandlers (`payment.dispute-settled`)
│   └── service/      CampaignService, CampaignResponseService, CampaignReviewService, ProofReviewService,
│                     PaymentWindowService (Timer B), EscrowReleaseProcessingService (Timer C);
│                     (EEC-54) DisputeService (evidence, the admin's list and decision) and DisputeOpener (opens a dispute
│                     for a rejection and, as the CancellationDisputeGateway, for a cancellation after work started)
│       └── impl/     the implementations, CampaignFacadeImpl, and the three Timer jobs
├── proof/      (P2a) the service `services/proof` owns proof submission and evidence storage; here only its client
│   ├── api/          ProofFacade, SubmissionRef, ProofUnavailableException
│   ├── client/       RestProofFacade: calls the proof service's internal API (InternalProofV1)
│   └── entity/ enums/ repository/   read-only copies of ProofSubmission (+ status, repository) for payment and campaign queries
├── payment/    owns escrow, the payment-provider port and adapters, payout and release execution, reconciliation
│   ├── api/          PaymentFacade, EscrowStatus, PayoutStatus
│   ├── config/       PaymentConfig, PayoutConfig, WhishProperties
│   ├── provider/     THE PORTS AND ADAPTERS: PaymentProvider, PayoutProvider, their request/result types,
│   │                 SimulatedPaymentProvider, WhishPaymentProvider, UnavailablePaymentProvider, the payout adapters
│   ├── controller/ dto/ entity/ enums/ mapper/ repository/
│   ├── messaging/    (P2b) PaymentMessaging: the consumers of `payment.commands` and `payment.events-in`
│   └── service/      PaymentService, EscrowCommandService (P2b, executes campaign's commands), EscrowPayoutService,
│                     EscrowSettlementService (EEC-54: executes `SettleDispute` and the refund of a dispute's remainder);
│                     impl/ has PaymentFacadeImpl, the payout and reconciliation jobs
└── (everything else stays where it was: see "Outside the three packages")
```

**The payment-provider port is `com.flavors.payment.provider.PaymentProvider`** (collection side) and
`com.flavors.payment.provider.PayoutProvider` (payout side). A new gateway is one more class in `payment/provider/` implementing `PaymentProvider`, selected in
`payment/config/PaymentConfig` or by its own `flavors.whish.mode` condition. The demo gateway (EEC-95 part 1) is
`DemoPaymentProvider` in `payment/provider/` with its browser checkout `DemoCheckoutController` in `payment/controller/`. It needs nothing from campaign or proof.

### Where the jobs went

| Job | Package | Why |
|---|---|---|
| Timer A, `CampaignResponseExpirationJob` | campaign | a campaign state change |
| Timer B, `PaymentDeadlineExpirationJob` → `PaymentWindowService` | campaign | campaign decides the window is over, under its own row lock, and writes the `ClosePaymentWindow` command; payment closes its open attempts when it arrives. A charge paid after that is refused at activation |
| Timer C, `EscrowReleaseDeadlineJob` → `EscrowReleaseProcessingService` | campaign | campaign decides the review time ran out (its own columns only: `current_submission_id`, the deadline, the reviews), authorizes the release irrevocably and writes the `AuthorizeRelease(TIMER_C)` command |
| `EscrowPayoutJob`, `PaymentReconciliationJob` | payment | execution and reconciliation; both are payment-local queries since P2b (no join to `campaign`) |

Two things moved between classes to make this line, with no change in behaviour: the Timer B code that lived inside
`PaymentServiceImpl` is now `campaign.service.impl.PaymentWindowServiceImpl` (the campaign half) plus, since P2b, the
`ClosePaymentWindow` command that `EscrowCommandService` executes (the payment half); and the creator's escrow
endpoint (`GET /api/creator/campaigns/{id}/escrow`) moved from `CreatorCampaignController` to
`payment.controller.CreatorEscrowController`. The URL is the same.

**EEC-53 creator payment tracking.** `payment.controller.CreatorPaymentController` owns
`GET /api/creator/payments` and `GET /api/creator/payments/{campaignId}`. `CreatorPaymentReadService` scopes
escrow and operation snapshots to `escrow_payment.creator_id` from the authenticated principal. The campaign-owned
`campaign.api.CreatorPaymentCampaigns` supplies bounded, creator-scoped campaign metadata, including non-draft
campaigns that have yet to create escrow. Page membership is ordered by descending campaign ID. Payment reads
operations for the page in one query against payment entities. The campaign boundary supplies refund requests and
dispute decisions as campaign facts, and reads the brand display name from the shared `brand` table. The admin and
creator campaign queries share the same joins for disputes and the latest cancellation. Payment supplies operation
status, authorized and confirmed cents, and the final money outcome. The monolith wraps the reads in a repeatable-read
snapshot. The payment service
serves private escrow detail reads. Public list cutover needs an equivalent campaign metadata boundary
or populated `campaign_ref`.

## 2. The published interfaces

Other packages use only the `api` sub-package of a package: the facade interface, plus the plain records and enums it
speaks in. No entity, repository or service crosses a line. **Since P2b no facade call shares a transaction with its
caller and none takes a lock for it**: a facade method is a plain read or, in one case, a decision campaign takes in its own
transaction. Everything that changes money travels as a message (§2.4).

### 2.1 `payment.api.PaymentFacade` (used by campaign)

| Method | Used by |
|---|---|
| `escrowStatus(campaignId)` | campaign responses (the escrow chip) |
| `payoutStatus(campaignId)` | single-campaign payout lookup, while EEC-58 uses the batched `PaymentMonitoring` interface |

The commands it used to carry (`closePaymentWindow`, `authorizeApprovedRelease`, `authorizeOverdueRelease`,
`freezeEscrowForRejection`, `recoverApprovedReleases`) are gone: they are `ClosePaymentWindow`, `AuthorizeRelease` and
`FreezeEscrow` in `libs/contracts` (§2.4). The one-time recovery of legacy approvals became SQL in migration V15 and the replay
of an approval (see `ProofReviewServiceImpl`).

#### `payment.api.PaymentMonitoring` (EEC-58)

The admin controller and list composition live in `campaign` and require `ROLE_ADMIN_MFA`. Campaign owns the campaign
status, agreed price, confirmed money outcome, and the cancellation and dispute decisions. Payment owns escrow, charge
attempts, payout and refund operations, dispute settlement execution, and transaction history. Campaign reads these
through `PaymentMonitoring`. Its implementation queries payment tables only. Campaign may use the existing
`BrandRepository` and the read-only `CreatorProfileRepository` to resolve the displayed names by user ID in two batched
`findAllById` calls.

For list and detail, a campaign qualifies when it has an escrow record or is in `AWAITING_PAYMENT`. The list takes the
union of the two ID sources in descending order, merging keyset windows of up to 100 IDs and removing overlaps.
Unfiltered totals use the payment escrow count plus awaiting-payment campaigns that have no escrow. Only the selected
unfiltered page is hydrated with payment and campaign facts. Filtered requests compare the relevant facts in bounded
windows across the candidate set before applying the page offset. Filters such as `HELD` and `PAYOUT_PENDING` match
their own lifecycle fields, so one row can match both. Exact totals for these filters require scanning the candidate
projections, while results and memory stay bounded. Names are loaded only for the returned rows. Transaction
history is queried only for a selected escrow, with independent pagination ordered by transaction ID descending.

The backend route uses a single read-only, repeatable-read transaction for the campaign and payment reads
in the backend. It takes no write locks. Payment reads use scalar projections and aggregate refund operations in the
database to retain multiple refunds for one escrow. The route sends no commands and executes no payments. Once the
payment data is served exclusively by the extracted payment service, the money-flow design calls for a payment-owned
campaign replica to make cross-domain filters local to that read model.

### 2.2 `campaign.api.CampaignFacade` (used by payment and proof)

| Method | For | Saga design |
|---|---|---|
| `payability(brandId, campaignId, now)` | payment: start a payment | S1 step 1, `GET /internal/campaigns/{id}/payability`. A plain read, no lock: the answer may be stale, which is harmless |
| `paymentState(campaignId)` | payment: notifications and results | a plain read |
| `activate(campaignId, chargeTransactionId, amountCents)` | payment: a charge was paid | S1 step 3, `POST /internal/campaigns/{id}/activation`. Campaign locks its row, in its **own** transaction, and answers `ACTIVATED`, `ALREADY_ACTIVATED` (idempotent per charge) or `REFUSED` (`NOT_AWAITING_PAYMENT`, `WINDOW_CLOSED`, `OTHER_CHARGE_ACTIVATED`, `AMOUNT_MISMATCH`). Exactly one of {activation, Timer B} wins, decided at the moment it is applied |
| `releaseAuthorization(campaignId)` | payment: the check before a payout is dispatched | S4, `GET /internal/campaigns/{id}/release-authorization`. Payment fails closed |
| `requireOwnedByBrand`, `requireReceivedByCreator` | payment: who may read an escrow | ownership check |
| `proofCampaign(campaignId)` | proof: read the campaign | S2, `GET /internal/campaigns/{id}/proof-context` |

The proof service's old write call (`acceptProofSubmission`, `POST .../proof-submitted`) is gone: the final submit is the
`proof.submission-submitted` event, consumed by `CampaignEventHandlers` (saga S2, `docs/Microservices-Proof.md`). In the
monolith these methods are implemented in-process; payment moving to its own service replaces them with an HTTP client that
implements the same interface (as the proof service did with `RestCampaignFacade`), over the contract `InternalCampaignsV1`.

### 2.3 `proof.api.ProofFacade` (used by campaign)

`findSubmitted(campaignId, submissionId)` and `latestSubmitted(campaignId)`, returning a `SubmissionRef(id, campaignId,
round)`. Proof review needs nothing more. Since P2a these are **reads over HTTP**: `RestProofFacade` calls the proof
service's internal API (`GET /internal/proof/campaigns/{c}/submissions/{s}` and `.../latest`, contract `InternalProofV1`),
so campaign's code did not change. A transport failure is `ProofUnavailableException` (HTTP 503); nothing is half done,
because a review only reads here.

### 2.4 Commands and events between the packages (P2b)

All in `libs/contracts` (`commands.v1`, `events.v1`), as versioned records; routing keys are the types. The broker, the
outbox, the inbox and the retry and dead-letter topology are `libs/platform` (`messaging`, `outbox`, `inbox`).

| Message | From → to | Written when | Executed by |
|---|---|---|---|
| `proof.submission-submitted` | proof → campaign | the creator's final submit commits (S2) | `CampaignEventHandlers.onProofSubmitted` |
| `campaign.proof-submission-accepted` / `-refused` | campaign → proof | campaign decided under its lock (S2) | refusal: `DeliveryProofService.compensateRefusedSubmission` |
| `payment.cmd.authorize-release` | campaign → payment | approval, or Timer C (S3); the release becomes irrevocable on the campaign row | `EscrowCommandService.authorizeRelease` (creates the release operation) |
| `payment.cmd.freeze-escrow` | campaign → payment | rejection or cancellation opens a dispute (S5) | `EscrowCommandService.freezeEscrow` |
| `payment.cmd.close-payment-window` | campaign → payment | Timer B (S1b) | `EscrowCommandService.closePaymentWindow` |
| `payment.cmd.refund-escrow` | campaign → payment | a cancellation or removal orders a full refund (S6/S7) | `EscrowRefundService.refundEscrow` |
| `payment.cmd.settle-dispute` | campaign → payment | admin decides the creator's allocation (S8) | `EscrowSettlementService.settleDispute` |
| `campaign.activated` | campaign → payment | activation committed (S1) | `PaymentService.repairActivatedCharge` (repairs a hold that did not commit) |
| `payment.escrow-held`, `payment.charge-failed`, `payment.charge-received-not-held`, `payment.release-authorized`, `payment.escrow-frozen`, `payment.escrow-released` | payment → everyone | the matching change commits | notification, EEC-53/58 views (none consumes them yet) |
| `payment.payout-confirmed` | payment → campaign | the provider confirmed the payout (S4) | `CampaignEventHandlers.onPayoutConfirmed` (PROOF_SUBMITTED to COMPLETED, once) |
| `payment.command-rejected` | payment → campaign | a command can never be applied | `CampaignEventHandlers.onCommandRejected` (audit, alert) |

Every command carries the campaign's `state_version` (V15) and a deterministic message id; payment applies one only if its
version is newer than the last applied (`escrow_payment.last_campaign_version`), so a stale or repeated command is
acknowledged and dropped. A command that cannot be applied *yet* (the escrow is still `PENDING` because the hold lags) is
retried through a TTL queue with growing delays and never rejected; after ten deliveries it lands in `<queue>.dlq`, which
operations alert on.

## 3. Known couplings (the allow-list)

`backend/src/test/java/com/flavors/architecture/PackageBoundariesTest.java` fails the build when a class in `campaign`,
`proof` or `payment` uses a non-`api` class of another one, when code outside the three does the same, or when an `api`
package depends on its own package's internals. It also fails when a listed coupling disappears, so the lists below can
only shrink. To remove a line, fix the code and delete the entry.

### 3.1 Between the three packages

**None.** P2b removed the last two entries. `EscrowReleaseServiceImpl` is deleted: the checks it made from the campaign row,
the submissions and the review rows now happen in campaign (`ProofReviewServiceImpl`: the approval, the rejection and Timer C
decide and write the command), and the escrow half is `EscrowCommandServiceImpl`, which reads payment's own tables only.
`EscrowPayoutServiceImpl` no longer reads campaign or proof: it asks `CampaignFacade.releaseAuthorization` before a dispatch
and tells campaign the payout is confirmed with an event, instead of completing the campaign in its transaction.

### 3.2 Repository queries that join another package's tables

These are JPQL joins, not Java dependencies, so only the test's query scan sees them. Each becomes a package-local query
when the data is split.

| Query | Joins | Status |
|---|---|---|
| `ProofReviewRepository.findByCampaignId` | `ProofSubmission` (a review belongs to a submission) | **kept**: resolved by P3 (data ownership) |
| ~~`CampaignRepository.findOverdueProofCampaignIds`~~ (Timer C candidates) | was `EscrowPayment`, `EscrowReleaseOperation`, `ProofSubmission` | **removed in P2b**: it reads `campaign.current_submission_id`, the deadline and the reviews only |
| ~~`ProofReviewRepository.findApprovedReleaseCandidates`~~ (release recovery) | was `EscrowPayment`, `EscrowReleaseOperation`, `ProofSubmission` | **removed in P2b** (the recovery is SQL in V15 plus the replay of an approval) |
| ~~`PaymentTransactionRepository.findReferencesToReconcile`~~ (reconciliation sweep) | was `Campaign` | **removed in P2b**: payment-local, bounded to charges younger than ten days (abandoned ones are failed by `ClosePaymentWindow`) |
| ~~`EscrowReleaseOperationRepository.findDuePayoutIds`~~ (payout worker) | was `Campaign` | **removed in P2b**: payment-local |

### 3.3 From the rest of the monolith into campaign internals (frozen)

Nothing outside the three packages reads campaign internals any more: offer (EEC-102) and the creator search,
portfolios and storefronts (EEC-101) run in their own services. See the temporary database reads in
[Architecture.md](Architecture.md#creator-service-eec-101). The list is frozen: no new class may join it.

For EEC-57 storefronts, campaign publishes the versioned `CampaignStatusChangedV1` contract through the outbox.
Offer owns the projection written by its inbox consumer and supplies eligibility through `InternalOffersV1`.
Creator consumes that API on each storefront request. Offer's legacy brand-side campaign lock and creator's portfolio
queries still belong to the later physical database split.

Campaign retains read-only `CreatorProfile` and `SocialAccount` mappings in the backend. It reads profiles by
user ID for display and approval checks, and checks whether a creator has a connected social account before
accepting a campaign.

### 3.4 Not couplings: the shared kernel

These stay outside the three packages and every package may use them: `util` (`Money`), `dto.CurrentUser`,
`enums.Role`, `exception` (all domain exceptions, so the global handler stays in one place), `service.AuditLogger`,
`service.IdempotencyService`, `entity.Notification` with its repository, and the configuration in `config` (security,
OpenAPI, SPA forwarding, scheduling). In P2 each service gets its own copy from `libs/platform`.

### 3.5 The proof package after P2a

The `proof` package of the monolith is no longer a package that holds behaviour. The three read-only copies are the
reason it is still listed in `DOMAINS` of `PackageBoundariesTest`; since P2b only `ProofReviewRepository.findByCampaignId`
still uses them (payment's release code read them before the commands carried the facts; it no longer does). They leave in
P3. `RestProofFacade` is the only class that talks to the proof service.

## 4. Where the teammates' stories land

| Story | Package | Notes |
|---|---|---|
| EEC-53 track payments | `payment` | creator payment controller and participant escrow projection with campaign context from `CreatorPaymentCampaigns` |
| EEC-58 monitor payments | `campaign` + `payment.api.PaymentMonitoring` | campaign composes the admin view from batched domain reads, and payment serves payment facts and history |
| EEC-100 Whish replacement (the demo gateway is already in `payment/provider`) | `payment/provider` | implement `PaymentProvider`; select it in `payment/config/PaymentConfig` or by a `flavors.whish.mode` condition |
| EEC-54 disputes | `campaign` + `payment` | campaign owns the dispute and decision. Payment handles `FreezeEscrow` and `SettleDispute` |
| EEC-108 refunds | `payment` | Campaign authorizes held refunds by command. Reconciliation authorizes refused-charge returns. Both use payment-owned operations and the same refund job. |
| EEC-55 cancellation | `campaign` | the cancel decision in campaign, under its lock, then the `RefundEscrow` command (contract record exists, design S6); campaign must also refuse the transition from an authorized release (`Campaign.isReleaseAuthorized`) |
| EEC-57 removal | `campaign` | same: decision in campaign, the `RefundEscrow` command |
| EEC-96 review eligibility | `campaign` | `CampaignReviewService`; reads campaign status and, when needed, `PaymentFacade.escrowStatus` |
| EEC-73 counter-offer deadline | `campaign` | campaign-local (new campaign column and Timer A) |

A story in one package touches only that package and the other packages' `api`. If it needs something the facade does
not offer, add a method to the facade (with a test) in the same pull request, and say so in the description: that method
is a future network call. **A change of money is never a facade call: it is a command from campaign or an event from
payment** (§2.4), written to the outbox in the deciding service's own transaction.

## 5. Authentication

Checked on this branch: the monolith validates JWTs issued by the identity service through `libs/platform`
(`config/SecurityConfig` builds the decoder with `PlatformJwt.decoder` and the filter chain with
`PlatformSecurityConfiguration`, including the revocation deny-list), and `CurrentUser` is built from the token claims.
No session-based or other old authentication path remains in `campaign`, `proof` or `payment`. The only
`SecurityContextHolder` use there is `EscrowPayoutServiceImpl.recordManualReviewEvidence`, which reads the JWT-backed
`CurrentUser` and requires the admin MFA role.

Creator's `SocialAccountController` uses an `HttpSession` for Instagram OAuth state. The merged
`V1__foundation.sql` migration still creates the unused `SPRING_SESSION*` tables.

## 6. Running and extending the check

```
./mvnw -f libs/pom.xml install           # once, the shared libraries
./mvnw test -Dtest=PackageBoundariesTest  # from backend/
```

A failure prints the offending class and the class it reached into. Fix it by using the facade; do not add to the
allow-list without a reason that also goes in this page.

## 7. Follow-ups (out of scope here)

- P2: split `EscrowReleaseServiceImpl` and `EscrowPayoutServiceImpl` as described in §3.1; replace the §3.2 joins.
- `docs/Architecture.md` still names classes by their old paths (`service/impl/PaymentServiceImpl`, `entity/Campaign`,
  and so on). A sweep to the new packages was left out on purpose.
- `PaymentFacade.recoverApprovedReleases` has no caller (it had none before either); decide in P2 whether it stays.
- Proof review (`campaign`) and the review-to-release step still share one transaction across the `PaymentFacade` call.
  That is deliberate until the outbox exists (P2b).
- **Interim partial saga (P2a):** the proof service's final submit commits `SUBMITTED` and then calls campaign
  (`acceptProofSubmission`); a failed call is replayed by the creator's resubmit, a refusal puts the submission back to a
  draft, and a `SUBMITTED` proof the campaign has not accepted is logged by `UnacceptedSubmissionAuditor`. Replace it
  with the `proof.submission-submitted` outbox event and campaign consumer (saga S2) in P2b.
