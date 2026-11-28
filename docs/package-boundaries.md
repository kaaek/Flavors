# Package boundaries: campaign, proof and payment (EEC-95 P1f)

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
│   └── service/      CampaignService, CampaignResponseService, CampaignReviewService, ProofReviewService,
│                     PaymentWindowService (Timer B), EscrowReleaseProcessingService (Timer C)
│       └── impl/     the implementations, CampaignFacadeImpl, and the three Timer jobs
├── proof/      owns proof submission and evidence storage only (links, screenshots, S3 / file storage)
│   ├── api/          ProofFacade, SubmissionRef
│   ├── config/       ProofStorageConfig (chooses file system or S3)
│   ├── controller/ dto/ entity/ enums/ mapper/ repository/
│   └── service/      DeliveryProofService, ProofFileStorage; impl/ has the storage adapters and ProofFacadeImpl
├── payment/    owns escrow, the payment-provider port and adapters, payout and release execution, reconciliation
│   ├── api/          PaymentFacade, EscrowStatus, PayoutStatus
│   ├── config/       PaymentConfig, PayoutConfig, WhishProperties
│   ├── provider/     THE PORTS AND ADAPTERS: PaymentProvider, PayoutProvider, their request/result types,
│   │                 SimulatedPaymentProvider, WhishPaymentProvider, UnavailablePaymentProvider, the payout adapters
│   ├── controller/ dto/ entity/ enums/ mapper/ repository/
│   └── service/      PaymentService, EscrowReleaseService, EscrowPayoutService; impl/ has PaymentFacadeImpl,
│                     the payout and reconciliation jobs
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
| Timer B, `PaymentDeadlineExpirationJob` → `PaymentWindowService` | campaign | campaign decides the window is over; payment only closes its open attempts (`PaymentFacade.closePaymentWindow`) |
| Timer C, `EscrowReleaseDeadlineJob` → `EscrowReleaseProcessingService` | campaign | campaign decides the review time ran out; it asks payment to authorize (`PaymentFacade.authorizeOverdueRelease`) |
| `EscrowPayoutJob`, `PaymentReconciliationJob` | payment | execution and reconciliation |

Two things moved between classes to make this line, with no change in behaviour: the Timer B code that lived inside
`PaymentServiceImpl` is now `campaign.service.impl.PaymentWindowServiceImpl` (the campaign half) plus
`PaymentFacade.closePaymentWindow` (the payment half, same transaction, same order of steps); and the creator's escrow
endpoint (`GET /api/creator/campaigns/{id}/escrow`) moved from `CreatorCampaignController` to
`payment.controller.CreatorEscrowController`. The URL is the same.

## 2. The published interfaces

Other packages use only the `api` sub-package of a package: the facade interface, plus the plain records and enums it
speaks in. No entity, repository or service crosses a line. Until P2, a facade call runs in the caller's transaction, so
a campaign change and its escrow change still commit or roll back together, exactly as before.

### `payment.api.PaymentFacade` (used by campaign)

Shaped around the commands of the saga design: campaign sends commands, payment executes and reports.

| Method | Saga design | Used by |
|---|---|---|
| `escrowStatus(campaignId)` | escrow status read | campaign responses (the escrow chip) |
| `payoutStatus(campaignId)` | payout status read | not used yet; reserved for EEC-53 / EEC-58 |
| `closePaymentWindow(campaignId)` | S1b `ClosePaymentWindow` | Timer B |
| `authorizeApprovedRelease(campaignId, submissionId, reviewId)` | S3 `AuthorizeRelease(APPROVAL)` | proof review, in the review transaction |
| `authorizeOverdueRelease(campaignId)` | S3 `AuthorizeRelease(TIMER_C)` | Timer C |
| `freezeEscrowForRejection(campaignId, submissionId, reviewId)` | S5 `FreezeEscrow(REJECTION)` | proof review, in the review transaction |
| `recoverApprovedReleases()` | P2 one-time recovery | nothing calls it today |

Not there yet, on purpose: refund, split and dispute-settlement commands (S6 to S8). EEC-54, 55 and 57 add them here,
as methods next to `freezeEscrowForRejection`, with the argument shapes of `RefundEscrow` and `SettleDispute` in the
saga design. Charging (start a payment, reconcile) is called only by payment's own controllers and jobs, so it is not
on the facade.

### `campaign.api.CampaignFacade` (used by payment and proof)

| Method | For | Saga design |
|---|---|---|
| `lockPayableCampaign(brandId, campaignId, now)` | payment: start a payment | `payability` check |
| `assertPayableNow(campaignId, now)` | payment: before the checkout opens | `payability` check |
| `lockForPaymentUpdate(campaignId)`, `isPaymentWindowOpen(...)`, `activate(...)` | payment: apply the provider's answer | S1 step 3, activation |
| `requireOwnedByBrand`, `requireReceivedByCreator` | payment: who may read an escrow | ownership check |
| `proofCampaignForCreator(creatorId, campaignId, lock)`, `proofCampaignForBrand`, `proofCampaign` | proof: read the campaign | `proof-context` |
| `markProofSubmitted(campaignId, submittedAt, reviewDeadline)` | proof: final submit | S2 `proof.submission-submitted` |

Every "lock" method takes the campaign row lock and holds it to the end of the caller's transaction. That is what keeps
a late payment and Timer B taking turns, as the row lock always did. After the split they become the synchronous calls
and events of the saga design.

### `proof.api.ProofFacade` (used by campaign)

`findSubmitted(campaignId, submissionId)` and `latestSubmitted(campaignId)`, returning a `SubmissionRef(id, campaignId,
round)`. Proof review needs nothing more.

## 3. Known couplings (the allow-list)

`backend/src/test/java/com/flavors/architecture/PackageBoundariesTest.java` fails the build when a class in `campaign`,
`proof` or `payment` uses a non-`api` class of another one, when code outside the three does the same, or when an `api`
package depends on its own package's internals. It also fails when a listed coupling disappears, so the lists below can
only shrink. To remove a line, fix the code and delete the entry.

### 3.1 Between the three packages

| Class | Reaches into | Why it is kept, and the P2 plan |
|---|---|---|
| `payment.service.impl.EscrowReleaseServiceImpl` | `campaign`: `Campaign`, `CampaignRepository`, `ProofReview`, `ProofReviewRepository`, `ProofReviewDecision`; `proof`: `ProofSubmission`, `ProofSubmissionRepository`, `ProofSubmissionStatus` | It decides release and freeze from the campaign row (under the campaign lock), the latest submission and the review rows, and writes the escrow rows in the same transaction. Splitting it is not mechanical: the checks belong to campaign and the escrow part to payment, and the existing unit tests pin the order of the checks. P2: move the checks into campaign and carry the facts in the `AuthorizeRelease` / `FreezeEscrow` command (design S3, S5). Its callers already go through `PaymentFacade`. |
| `payment.service.impl.EscrowPayoutServiceImpl` | the same set | It re-checks the same facts before each payout step and completes the campaign (`completeAfterPayout`) in the payout transaction. P2: replace the in-transaction completion with the `payment.payout-confirmed` event and the pre-dispatch check with the synchronous `release-authorization` call (design S4). |

### 3.2 Repository queries that join another package's tables

These are JPQL joins, not Java dependencies, so only the test's query scan sees them. Each becomes a package-local query
when the data is split (design §0, "three more joins").

| Query | Joins |
|---|---|
| `CampaignRepository.findOverdueProofCampaignIds` (Timer C candidates) | `EscrowPayment`, `EscrowReleaseOperation`, `ProofSubmission` |
| `ProofReviewRepository.findApprovedReleaseCandidates` (release recovery) | `EscrowPayment`, `EscrowReleaseOperation`, `ProofSubmission` |
| `ProofReviewRepository.findByCampaignId` | `ProofSubmission` (a review belongs to a submission) |
| `PaymentTransactionRepository.findReferencesToReconcile` (reconciliation sweep) | `Campaign` |
| `EscrowReleaseOperationRepository.findDuePayoutIds` (payout worker) | `Campaign` |

### 3.3 From the rest of the monolith into campaign internals (frozen)

`OfferServiceImpl`, `PortfolioServiceImpl`, `PortfolioViewServiceImpl`, `StorefrontService`, `OfferMapper`,
`PortfolioMapper` and `CreatorPortfolioMapper` read `Campaign`, `Review` or their repositories directly. They are
offer and creator code and stay put (they are extracted by their own phases, where the read becomes an event replica
or an API call). The list is frozen: no new class may join it.

### 3.4 Not couplings: the shared kernel

These stay outside the three packages and every package may use them: `util` (`Money`, `Roi`), `dto.CurrentUser`,
`enums.Role`, `exception` (all domain exceptions, so the global handler stays in one place), `service.AuditLogger`,
`service.IdempotencyService`, `entity.Notification` with its repository, and the configuration in `config` (security,
OpenAPI, SPA forwarding, scheduling). In P2 each service gets its own copy from `libs/platform`.

## 4. Where the teammates' stories land

| Story | Package | Notes |
|---|---|---|
| EEC-53 track payments | `payment` | read side on `PaymentService` / a new controller; `PaymentFacade.payoutStatus` is there for the campaign side |
| EEC-58 monitor payments | `payment` | admin views over `payment` tables; keep reads inside the package |
| EEC-100 Whish replacement (the demo gateway is already in `payment/provider`) | `payment/provider` | implement `PaymentProvider`; select it in `payment/config/PaymentConfig` or by a `flavors.whish.mode` condition |
| EEC-54 disputes | `campaign` | the dispute and its decision live in campaign; the money effect is a new `PaymentFacade` command (settle), and `EscrowReleaseServiceImpl` grows a dispute-decision source |
| EEC-55 cancellation | `campaign` | the cancel decision in campaign; the refund is a new `PaymentFacade` command (refund) |
| EEC-57 removal | `campaign` | same: decision in campaign, refund through `PaymentFacade` |
| EEC-96 review eligibility | `campaign` | `CampaignReviewService`; reads campaign status and, when needed, `PaymentFacade.escrowStatus` |
| EEC-73 counter-offer deadline | `campaign` | campaign-local (new campaign column and Timer A) |

A story in one package touches only that package and the other packages' `api`. If it needs something the facade does
not offer, add a method to the facade (with a test) in the same pull request, and say so in the description: that method
is a future network call.

## 5. Authentication

Checked on this branch: the monolith validates JWTs issued by the identity service through `libs/platform`
(`config/SecurityConfig` builds the decoder with `PlatformJwt.decoder` and the filter chain with
`PlatformSecurityConfiguration`, including the revocation deny-list), and `CurrentUser` is built from the token claims.
No session-based or other old authentication path remains in `campaign`, `proof` or `payment`. The only
`SecurityContextHolder` use there is `EscrowPayoutServiceImpl.recordManualReviewEvidence`, which reads the JWT-backed
`CurrentUser` and requires the admin MFA role.

Not in the money packages, noted for completeness, and left alone: `SocialAccountController` (Instagram connect, creator
side) still uses an `HttpSession` for the OAuth state, and `V1__foundation.sql` still creates the unused
`SPRING_SESSION*` tables.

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
- `PaymentFacade.payoutStatus` is unused until EEC-53 / EEC-58.
- Proof review (`campaign`) and the review-to-release step still share one transaction across the `PaymentFacade` call.
  That is deliberate until the outbox exists (P2b).
