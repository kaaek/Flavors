# EEC-95 P0: money-flow sagas and event contracts (approved design)

> **Status: APPROVED.** The section 6 decisions were settled as the recommended defaults, which are the ones this design uses.
> Reference for the payment service build (EEC-104). The wider plan is [EEC-95-migration-plan.md](EEC-95-migration-plan.md).

Scout report, 2026-11-28. Read-only: nothing in the project changed. Code references are to the worktree HEAD
`b4c171c` (develop after https://github.com/kaaek/Flavors/pull/48). Line numbers are for that commit.
Inputs: `report-full-migration.md` §1.3 and §5 (called "the plan" below), the monolith's code and migrations,
`docs/Architecture.md` §6, §7, §17, §19 and §20, and Jira EEC-45/53/54/55/57/58/73/96 (read-only).

## Bottom line

- **One rule makes the split safe: campaign decides, payment executes.** Every money intent (hold, release, freeze,
  refund, split) is decided under the **campaign row lock**, in the campaign service. Payment only executes commands, and it
  reports facts back. Payment never decides anything from campaign state. There are two narrow exceptions, both synchronous:
  activation when a charge is paid, and a pre-dispatch check before a payout.
- **Most of the monolith's lock guarantees stay local.** Proof review, Timer C and the coming cancel, dispute and removal
  rules all run inside campaign, so they still serialize on `campaign`'s row lock. Only five interactions cross the
  boundary on money paths: pay/activate, close payment window, release, freeze/refund/settle, and payout/refund confirmed.
- **Corrections to the plan** (details in §0):
  - **(a) The payment lease is not needed to keep today's behaviour.** A synchronous activation call keeps Timer B exactly
    as strict as it is today. The lease would change product behaviour (decision Q1).
  - **(b) The `escrow_state` replica is not needed for Timer C.**
  - **(c) The pre-dispatch check alone is a time-of-check/time-of-use race.** Release authorization must be made
    **irrevocable** in campaign.
  - **(d) The plan's example out-of-order pair (`FreezeEscrow` before `AuthorizeRelease`) cannot happen.** The real
    out-of-order pairs are freeze vs refund vs settle. Commands are therefore **level-triggered and versioned**.
  - **(e) No refund capability exists anywhere**, in code or at the provider. Refunds need a decision (Q2).
- **What the money paths need that does not exist yet:**
  - campaign columns `state_version`, `activated_charge_txn_id`, `release_*` and `current_submission_*`
  - in payment: `escrow_refund_operation`, a `DISPUTE_DECISION` release source, and a per-escrow `last_campaign_version`
  - `outbox` and `inbox` tables in every service
  - two RabbitMQ exchanges and one ordered command queue
- **Release blockers:** 22 of the 28 tests in §4 (T1-T22) must be green before P2 merges. They replace the row-lock guarantees.
- **5 decisions were needed (§6):** payment window grace, how refunds are executed, the money effect of admin removal,
  end states after a dispute or cancellation, and cancel/dispute after approval. Each has a recommended default, and the
  design below already uses those defaults.

## 0. What I verified, and corrections to the plan

| Plan claim | Verdict | Evidence |
|---|---|---|
| Pay locks the campaign and checks `AWAITING_PAYMENT` and the window (`PaymentServiceImpl.java:200-245`); the callback re-locks (`:274-301`); Timer B locks (`:362-377`) | **Correct** | `:200`, `:216`, `:274`, `:376` call `findByIdForUpdate` |
| R1: across services, a charge can be accepted after the window closes, **and this is new** | **Partly wrong.** The monolith already takes late money. The provider call runs *after* the lock is released (`:139`, comment `:120-122`). A `PAID` result applied after Timer B is recorded as `SUCCEEDED`, not held, with audit `PAYMENT_NOT_HELD`, and no refund is made (`:311-319`; `Architecture.md` §17 "Known gap"). What the lock really guarantees is that **exactly one of {hold + activate, expire} wins, decided at the moment it is applied**. A synchronous activation under campaign's lock keeps that guarantee exactly (S1). A lease would *extend* the window, which is a behaviour change (Q1) | `PaymentServiceImpl.java:297-320`, `:386-391` |
| "If the lease was lost anyway, campaign refuses and payment refunds" | **No refund path exists.** Whish is collection-only: no hold, refund or payout API (`WhishPaymentProvider.java:26`, `Architecture.md:979`). There is no refund code anywhere (`grep -ri refund` finds only enums, columns and comments) | Q2 |
| `EscrowReleaseServiceImpl.java:152`: release methods are `MANDATORY` | **Partly.** Only `freezeForRejection` is `MANDATORY` (`:152`). `authorizeApproved` is `REQUIRED` (`:74`), `authorizeOverdue` is `REQUIRES_NEW` (`:122`), and `recoverApprovedReviews` is `NOT_SUPPORTED` (`:213`) | file |
| Timer C query at `CampaignRepository.java:58-76` | It is at **`:61-79`**. It was already there at `2380223`: `git diff 2380223 b4c171c` on the file is empty | file |
| Timer C needs an `escrow_state` replica | **Not needed.** Campaign reaches `PROOF_SUBMITTED` only after `ACTIVE`, and `ACTIVE` only after an activation that checked the amount (S1). So "escrow HELD with the agreed amount" is implied. Payment's command consumer is the backstop: it retries until `HELD` (S3) | `CampaignRepository.java:61-79` |
| The plan lists only the Timer C query as a cross-domain join | **Incomplete.** Three more joins cross the campaign/payment line: `PaymentTransactionRepository.findReferencesToReconcile` (the sweep joins `Campaign`), `EscrowReleaseOperationRepository.findDuePayoutIds` (the payout worker joins `Campaign`), and `ProofReviewRepository.findApprovedReleaseCandidates` (recovery joins `Campaign` and `EscrowPayment`). The escrow read endpoints authorize through `campaigns` (`PaymentServiceImpl.java:405`, `:412`) | files |
| R2: the worker calls campaign just before dispatch | **Not enough on its own.** Campaign could freeze the campaign between that check and the transfer. Fix: once a release is authorized, campaign refuses every transition except `→ COMPLETED` (irrevocable). The check stays as defense in depth, and it fails closed | §2 S4 |
| Payout confirmation is atomic, ending with campaign `COMPLETED` (`Architecture.md:1043-1044`) | **Correct** | `EscrowPayoutServiceImpl.java:196-205` |
| (not in the plan) | **Latent bug to fix during the split.** `apply()` *discards* a provider `CONFIRMED` result when eligibility no longer holds (`EscrowPayoutServiceImpl.java:185`). The money left, but it is not recorded. Today nothing can make a campaign ineligible after authorization, so it cannot trigger. Sprint 3 cancel, dispute and removal would make it reachable. In the target design, payment records a confirmation whenever the lease and identity match (test T23) | file |
| R4: `FreezeEscrow` could arrive before `AuthorizeRelease` | **Cannot happen.** The two are mutually exclusive per campaign: freeze refuses when an operation exists (`EscrowReleaseServiceImpl.java:174-176`), and authorize refuses after any rejection (`:92-95`). The real pairs are Freeze, then Settle or Refund | §3.4 |
| `Architecture.md:1035`: "Preparation uses database idempotency" | **Inaccurate.** `prepare()` uses locks, a lease and the operation key. It never calls `IdempotencyService` | `EscrowPayoutServiceImpl.java:131-171` |
| `stateVersion` | **Does not exist.** There is no `@Version` and no version column on `Campaign`. It is a new column | `Campaign.java` |
| Cancellation, refund, dispute and removal "paths as they exist" | **None exist in code.** Only the tables exist: `cancellation` and `review` (V3), `dispute` and `dispute_evidence` (V5). They have no entity or service. `payout_manual_resolution` (V12) has **no writer**: `recordManualReviewEvidence` only audits (`EscrowPayoutServiceImpl.java:349-404`) | grep, migrations |

Method: I read `PaymentServiceImpl`, `ProofReviewServiceImpl`, `EscrowReleaseServiceImpl`,
`EscrowReleaseProcessingServiceImpl`, `EscrowPayoutServiceImpl`, the 5 timer and worker jobs, `Campaign`, `EscrowPayment`,
`EscrowReleaseOperation`, `PaymentTransaction`, `Money`, `IdempotencyServiceImpl`, `PaymentCallbackController`,
`AdminPayoutController`, the campaign, escrow, operation, transaction and review repositories, V3, V5 and V10-V12, and the
`Architecture.md` sections listed at the top. I grepped for `refund|cancel|dispute|REMOVED`, `@Transactional`, `ForUpdate`
and race tests (`CountDownLatch|concurren`). Jira: the bodies of EEC-53/54/55/57/58/73/96 (EEC-73 says only "Deferred").

## 1. State machines (exact names)

### 1.1 Campaign status: `CampaignStatus` (14 values, V3 CHECK)

`DRAFT, AWAITING_CREATOR_RESPONSE, COUNTERED, REJECTED, DECLINED, EXPIRED, AWAITING_PAYMENT, ACTIVE, PROOF_SUBMITTED,
CORRECTIONS_REQUESTED, DISPUTED, COMPLETED, CANCELLED, REMOVED`. **The target adds no new status.** Decision and
money-progress facts live in columns (below). That keeps the V3 CHECK and the frontend chips unchanged. Adding a status
would be a contract change (Q4).

**Today: what the code reaches**

| From | To | Trigger | Code |
|---|---|---|---|
| DRAFT | AWAITING_CREATOR_RESPONSE | brand sends | `Campaign.send` |
| AWAITING_CREATOR_RESPONSE | AWAITING_PAYMENT / REJECTED / COUNTERED | creator accepts / rejects / counters | `accept`, `reject`, `submitCounterOffer` |
| COUNTERED | AWAITING_PAYMENT / DECLINED | brand approves / declines | `approveCounterOffer`, `declineCounterOffer` |
| AWAITING_CREATOR_RESPONSE, COUNTERED | EXPIRED | Timer A (`responseDeadline`, 3 days from send) | `expireResponse` |
| AWAITING_PAYMENT | ACTIVE | charge `PAID` within the window | `activate` (`PaymentServiceImpl:301-304`) |
| AWAITING_PAYMENT | EXPIRED | Timer B (`paymentDeadline`, 3 days from acceptance) | `expirePayment` |
| ACTIVE, CORRECTIONS_REQUESTED | PROOF_SUBMITTED | final proof submitted; Timer C = submit + 5 days | `markProofSubmitted` (`DeliveryProofServiceImpl:123`) |
| PROOF_SUBMITTED | CORRECTIONS_REQUESTED | brand asks for corrections (at most 2) | `requestProofCorrections` |
| PROOF_SUBMITTED | PROOF_SUBMITTED (deadline cleared) | approve, reject, or Timer C authorizes | `recordProofReview` |
| PROOF_SUBMITTED | COMPLETED | simulated payout `CONFIRMED` | `completeAfterPayout` |
| — | DISPUTED, CANCELLED, REMOVED | **never reached** (no code) | — |

**Target: Sprint 3 included.** New campaign columns:

- `state_version bigint NOT NULL DEFAULT 0`: +1 on every status change and on every money-intent change.
- `activated_charge_txn_id bigint`
- `release_authorized_at timestamptz`, `release_source varchar(20)` (`APPROVAL|TIMER_C`), `release_review_id bigint`,
  `release_submission_id bigint`
- `current_submission_id bigint`, `current_submission_round smallint`
- `money_outcome varchar(20)` (`RELEASED|REFUNDED|SPLIT`, null until final)

`dispute` gets `settled_at`.

| From | To | Trigger (owner: campaign, under the row lock) | Money effect (§2) |
|---|---|---|---|
| DRAFT | AWAITING_CREATOR_RESPONSE | send | — |
| DRAFT, AWAITING_CREATOR_RESPONSE, COUNTERED | CANCELLED (`BEFORE_ACCEPTANCE`, `NO_CHARGE`) | brand cancels (FR-F9.1) | — |
| AWAITING_CREATOR_RESPONSE | AWAITING_PAYMENT / REJECTED / COUNTERED | creator answer | — |
| COUNTERED | AWAITING_PAYMENT / DECLINED | brand decides | — |
| AWAITING_CREATOR_RESPONSE, COUNTERED | EXPIRED | Timer A; for COUNTERED also the EEC-73 brand counter-offer deadline (new campaign column; campaign-local, no money) | — |
| AWAITING_PAYMENT | ACTIVE | **S1 activation** (synchronous call from payment) | escrow → HELD |
| AWAITING_PAYMENT | EXPIRED | Timer B | S1b `ClosePaymentWindow` |
| AWAITING_PAYMENT | CANCELLED (`BEFORE_WORK`, `NO_CHARGE`) | either side cancels | S1b `ClosePaymentWindow` |
| AWAITING_PAYMENT, ACTIVE, PROOF_SUBMITTED†, CORRECTIONS_REQUESTED | REMOVED | admin removes, with a reason (EEC-57) | S1b, or S7 `RefundEscrow(REMOVED_BY_ADMIN)` when an escrow is HELD |
| ACTIVE | CANCELLED (`BEFORE_WORK`, `FULL_REFUND`) + `profile_warning` to the canceller | either side, work not started | S6 `RefundEscrow(CANCELLED_BEFORE_WORK)` |
| ACTIVE (no proof by `last_posting_date`) | CANCELLED (`NO_PROOF_BY_DEADLINE`, `FULL_REFUND`) | brand cancels instead of its one extension | S6 `RefundEscrow(NO_PROOF_BY_DEADLINE)` |
| ACTIVE, PROOF_SUBMITTED†, CORRECTIONS_REQUESTED | DISPUTED (dispute `OPEN`, origin `CANCELLATION`) | either side cancels after work started (FR-F9.3) | S5 `FreezeEscrow(CANCELLATION)` |
| ACTIVE, CORRECTIONS_REQUESTED | PROOF_SUBMITTED | `proof.submission-submitted` accepted (S2) | — |
| PROOF_SUBMITTED† | CORRECTIONS_REQUESTED | brand, before Timer C, `correction_rounds_used < 2` | — |
| PROOF_SUBMITTED† | PROOF_SUBMITTED‡ | brand approves, or Timer C | S3 `AuthorizeRelease` |
| PROOF_SUBMITTED† | DISPUTED (dispute `OPEN`, origin `REJECTION`) | brand rejects with a reason | S5 `FreezeEscrow(REJECTION)` |
| PROOF_SUBMITTED‡ | COMPLETED | `payment.payout-confirmed(FULL_RELEASE)` | `money_outcome=RELEASED` |
| DISPUTED (OPEN) | DISPUTED (DECIDED) | admin decides the share, 0-100, final | S8 `SettleDispute` |
| DISPUTED (DECIDED) | COMPLETED (Q4) | `payment.dispute-settled` | `money_outcome=SPLIT`, `RELEASED` (100%) or `REFUNDED` (0%) |
| COMPLETED | REMOVED | admin; no money effect (Q3) | — |

- † means release not authorized (`release_authorized_at IS NULL`).
- ‡ means release authorized. **‡ is irrevocable.** From ‡, campaign refuses cancel, dispute, correction and removal (409).
  The only exit is `COMPLETED` (Q5).
- **Refused** (409): cancel or removal of a DISPUTED campaign while its settlement is running (dispute `DECIDED`,
  `settled_at IS NULL`); removal of DISPUTED `OPEN` (Q3); any action on REJECTED, DECLINED, EXPIRED, CANCELLED or REMOVED.
- **EEC-96 review eligibility** is campaign-local. It reads `status` plus `money_outcome` plus `dispute.status` and
  `settled_at`. The contract supplies: refunded (`money_outcome=REFUNDED`), dispute closed (`settled_at` set), and dispute
  open. The rule itself belongs to the EEC-96 owner.
- **"Work started"** (FR-F9.3) = the Beirut date is past `start_date` **or** `current_submission_id IS NOT NULL`. It is
  evaluated under the campaign lock. Only campaign-accepted final submissions count; drafts do not.

### 1.2 Escrow status: `EscrowStatus` (V5 CHECK; names unchanged, because FR-F23.1 and FR-F25.1 display them)

Values: `PENDING, HELD, FROZEN, RELEASED, REFUNDED`.

**Today:**

- `PENDING → HELD` (`EscrowPayment.hold`)
- `HELD → FROZEN` (`freeze`, on rejection)
- `HELD → RELEASED` (`release`, simulated payout confirmed)
- `REFUNDED` is never reached.
- A paid but not held charge leaves escrow `PENDING`, with a `CHARGE` row that is `SUCCEEDED`.

**Target (payment owns it; every change under the escrow row lock):**

| From | To | When |
|---|---|---|
| (none) | PENDING | first Pay click (`openAttempt`) |
| PENDING | HELD | S1 activation answered `ACTIVATED` for this charge |
| HELD | FROZEN | S5 `FreezeEscrow` |
| HELD | RELEASED | full-release payout `CONFIRMED` (S4) |
| HELD | REFUNDED | full refund `CONFIRMED` (S6, S7) |
| FROZEN | RELEASED | dispute share > 0: payout `CONFIRMED`, and the remainder refund `CONFIRMED` or zero (S8) |
| FROZEN | REFUNDED | dispute share = 0, or removal of a frozen escrow (Q3): refund `CONFIRMED` |
| PENDING | REFUNDED | every paid-but-not-held charge returned, and no charge held (S9) |

- Refund or payout **in progress** leaves escrow `HELD` or `FROZEN`. Progress shows in the operation rows, exactly as
  release works today (`Architecture.md` §20, "Authorization and provider acceptance leave escrow HELD").
- Final amounts satisfy `fee + creator_net + refunded = amount`. V5's `<=` CHECK holds. A new
  `EscrowPayment.settle(fee, net, refunded, now)` handles `FROZEN →`. `release()` stays HELD-only.

### 1.3 Release and refund operations

- **`PayoutStatus`** (V10 CHECK and trigger): `AUTHORIZED, UNKNOWN, SUBMITTED, FAILED, CONFIRMED`. The allowed transitions
  are exactly V10's trigger:
  - `AUTHORIZED→UNKNOWN`
  - `UNKNOWN→SUBMITTED|FAILED|CONFIRMED`
  - `SUBMITTED→UNKNOWN|FAILED|CONFIRMED`
  - `FAILED(retryable)→UNKNOWN`
  - `FAILED→CONFIRMED`
  - `CONFIRMED` is immutable. `needs_review_at` is a flag, not a status.

  These are unchanged in the target.
- **`ReleaseAuthorizationSource`**: today `APPROVAL, TIMER_C`. The target adds **`DISPUTE_DECISION`**. It needs a new
  payment migration:
  - add the CHECK value
  - add column `dispute_id bigint`
  - make `submission_id` nullable for `DISPUTE_DECISION`, because a dispute from a cancellation may have no proof
  - add the CHECK `(source='DISPUTE_DECISION') = (dispute_id IS NOT NULL)`
  - `original_amount_cents` becomes the **released share** S

  V10's `fee = round(original*15/100)` CHECK still holds, because the fee applies to the share only (FR-F8.5).
  One operation per escrow (`escrow_id UNIQUE`, key `escrow-release:{escrowId}`) stays. A full release and a dispute share
  are mutually exclusive.
- **New `escrow_refund_operation`** (payment). It has the same five statuses, the same lease, attempt, backoff and
  needs-review columns, and a guard trigger cloned from V10. Its columns:
  - `charge_transaction_id UNIQUE`: each refund returns one charge
  - `reason`, one of `CANCELLED_BEFORE_WORK, NO_PROOF_BY_DEADLINE, REMOVED_BY_ADMIN, DISPUTE_REMAINDER, NOT_HELD_RETURN`
  - `amount_cents`
  - `operation_key = 'escrow-refund:{chargeTransactionId}'`
  - `payment_transaction_id` (type `REFUND`)

  How it executes depends on Q2.
- **`PaymentTransactionStatus`** `PENDING, SUCCEEDED, FAILED` and **`PaymentTransactionType`** `CHARGE, RELEASE, REFUND`
  are unchanged. `payment_transaction` gets `activation_outcome varchar(20)` (`ACTIVATED|REFUSED`, null = not asked yet)
  and `activation_refused_reason`.

### 1.4 Proof review, dispute, cancellation (all owned by campaign)

- **`ProofReviewDecision`** `APPROVED, CORRECTIONS_REQUESTED, REJECTED`. One row per submission (V5 `UNIQUE`), immutable.
  Timer C writes **no** row (`EscrowReleaseServiceImpl.java:146-147`). The target is unchanged, and the row moves to
  campaign with `proof_review` (the plan, §1.1).
  `ProofReviewFollowUp` (`RELEASE_PAYMENT, FREEZE_PAYMENT_AND_OPEN_DISPUTE, RESUBMIT_PROOF`) is a response field only.
- **Dispute** (V5): `status` is `OPEN` or `DECIDED`. `origin` is `REJECTION` or `CANCELLATION`. `creator_share_percent` is
  0-100. A decision is final (FR-F8.6). The target adds `settled_at`. Evidence is allowed until `evidence_deadline`
  (open + 3 days). The admin SLA is 7 days. No timer acts automatically when either deadline passes.
- **Cancellation** (V3): `stage` is one of `BEFORE_ACCEPTANCE, BEFORE_WORK, WORK_STARTED, NO_PROOF_BY_DEADLINE`.
  `outcome` is one of `NO_CHARGE, FULL_REFUND, DISPUTE_OPENED`. One row per cancellation (FR-F9.5).

## 2. Sagas on money paths

Conventions for every saga:

- **Async** = an outbox row written in the same local transaction as the state change, published by the relay and
  deduplicated by the consumer's `inbox` (§3.3).
- **Sync** = internal REST with a 2 s connect and 3 s read timeout, no retry inside the call, idempotent on the server.
  The caller decides what to retry.
- **"Lock"** means `SELECT … FOR UPDATE` on the named row.
- Payment lock order: `escrow_payment` → `escrow_release_operation` / `escrow_refund_operation` → `payment_transaction`.
  It needs a new `EscrowPaymentRepository.findByCampaignIdForUpdate`.
- **Commands carry `campaignVersion`.** Payment applies a command only if `campaignVersion > escrow.last_campaign_version`,
  then sets `last_campaign_version`. A lower version is acked, audited as `PAYMENT_COMMAND_STALE` and dropped.
- **Every command states the full intended money outcome** (level-triggered). That is why dropping a stale one is safe.
- Audit rows are written in the same local transaction as the change (NF-7), and each carries `correlationId`.

### S1 Pay: start, provider answer, activation

**Trigger:**

- `POST /api/brand/campaigns/{id}/payment` with `Idempotency-Key`
- the provider callback `GET /api/public/payments/callback?externalId=`
- the payer's return `GET /api/public/payments/return?externalId=`
- the reconciliation sweep every 5 minutes

All four routes go to payment.

1. **Start (payment).** Sync `GET campaign /internal/campaigns/{id}/payability?brandId=` returns `payable`, the agreed
   price, the deadline, brand and creator, and the version. Not payable answers 409, and another brand's campaign answers
   404. Then the existing idempotent transaction runs (scope `brand-payment:{brandId}`, fingerprint `campaign:{id}`). It
   **locks escrow** (or creates it as `PENDING` with `amount = agreedPriceCents`, `brand_id`, `creator_id` and
   `payment_deadline` copied), then reuses or opens one `PENDING` `CHARGE`, exactly as `openAttempt` does today (`:214-247`).
   The provider's `startHostedPayment` is called outside the transaction (unchanged). The `settleBeforeReopening` logic is
   unchanged, but local (`:173-195`).
   - **No lock is held across services.** The payability check can go stale. That is harmless, because activation is
     where the decision is made (T6).
2. **Provider answer (payment).** `reconcile(ref)`: `queryStatus` runs outside any transaction (unchanged). Then:
   - `PENDING`: nothing.
   - `FAILED`: a local transaction locks escrow, then the charge. `PENDING→FAILED`, audit `PAYMENT_FAILED`, async
     `payment.charge-failed`. Campaign stays `AWAITING_PAYMENT` (EX-F7.1.1).
   - `PAID` and the charge's `activation_outcome` is already set: nothing.
   - `PAID`, not asked yet: go to step 3.
3. **Activation (sync, campaign decides).** `POST campaign /internal/campaigns/{id}/activation` with
   `{chargeTransactionId, amountCents}`. Campaign locks its row and answers:
   - `ACTIVATED`: status `AWAITING_PAYMENT` and `paymentDeadline > now` (campaign's clock) and
     `amountCents == agreedPriceCents`. Campaign moves to `ACTIVE`, sets `activated_charge_txn_id`, bumps `state_version`,
     audits `CAMPAIGN_ACTIVATED`, and writes async `campaign.activated` and `campaign.status-changed`.
   - `ALREADY_ACTIVATED`: `activated_charge_txn_id == chargeTransactionId`. This is a retry.
   - `REFUSED` with reason `NOT_AWAITING_PAYMENT`, `WINDOW_CLOSED`, `OTHER_CHARGE_ACTIVATED` or `AMOUNT_MISMATCH`.
     A refusal is **permanent**: status only moves forward, and the deadline never moves.
4. **Apply (payment, local transaction).** Lock escrow, then the charge. `succeed()`, store `activation_outcome`, then:
   - `ACTIVATED` / `ALREADY_ACTIVATED`: escrow `PENDING→HELD`, audit `ESCROW_HELD`, async `payment.escrow-held`.
   - `REFUSED`: audit `PAYMENT_NOT_HELD`, async `payment.charge-received-not-held`, then S9.
5. **Notifications:** `ESCROW_HELD` to brand and creator, from `payment.escrow-held` (today `PaymentServiceImpl.java:309-310`).

**Compensation:**

- Campaign activated but payment crashed before step 4: the charge stays `PENDING` with `activation_outcome` null. The next
  callback, return or sweep re-asks, and gets `ALREADY_ACTIVATED`. In addition, payment's `campaign.activated` consumer
  re-runs steps 2-4 for that charge.
- Money that is not held is never kept silently. S9 returns it.

**Idempotency:**

| Step | Key |
|---|---|
| Pay click | `Idempotency-Key`; existing scope and fingerprint |
| Activation | `chargeTransactionId` (natural) |
| Charge | `provider_ref UNIQUE` (V5) |

**Ordering:** none across services. The campaign row lock serializes activation against Timer B, cancel and removal.

**Failure and timeout:**

- Provider error: 502 on start, nothing changes (unchanged).
- Campaign unreachable or timeout in step 3: payment does **not** mark the charge (it stays `PENDING`). The callback answers
  200. The return redirects `?payment=pending`. The sweep retries every 5 minutes.
- If campaign stays down past the deadline, Timer B, which also runs in campaign, expires the campaign first. The charge
  then ends `REFUSED` (not held). That is the same outcome as a late payment today.

**Sweep:** a payment-local query: `CHARGE` rows still `PENDING` or with `activation_outcome IS NULL`, `provider_ref` not
null, older than 2 minutes. It replaces the join at `PaymentTransactionRepository.findReferencesToReconcile`.

**S1b Close payment window (Timer B, cancel or removal before payment).**

- **Trigger:** campaign Timer B (cron as today, plus a per-job `pg_try_advisory_xact_lock`), cancel or removal from
  `AWAITING_PAYMENT`.
- **Campaign:** lock, recheck (`expirePayment` rules), `→ EXPIRED|CANCELLED|REMOVED`, bump the version, audit
  `PAYMENT_WINDOW_EXPIRED` or the cancel/removal audit, async `campaign.status-changed` and command
  **`ClosePaymentWindow`**.
- **Payment:** lock escrow if one exists, mark `PENDING` charges with `activation_outcome IS NULL` as `FAILED` (today
  `:386-391`), and set `last_campaign_version`.
  - A late `PAID` on one of these charges still runs S1 step 3, and gets `REFUSED`.
  - No escrow: ack, nothing to do.
- **Notification:** `CAMPAIGN_PAYMENT_EXPIRED` from `campaign.status-changed` (today `:397-398`).

### S2 Proof submitted (not money, but it gates Timer C and "work started")

- **Trigger:** the creator's final submit. It is routed to proof.
- **Proof:**
  1. Sync `GET campaign /internal/campaigns/{id}/proof-context?creatorId=` returns status, `currentProofRound`,
     `screenshotsRequired`, deliverables and dates. It refuses unless the status is `ACTIVE|CORRECTIONS_REQUESTED`.
  2. Local transaction: validate (the `DeliveryProofServiceImpl` rules), `DRAFT→SUBMITTED` with
     `round = currentProofRound`. V5's per-round and one-draft unique indexes replace the campaign lock for
     proof-internal races.
  3. Async `proof.submission-submitted`.
- **Campaign consumer:** lock. If status is `ACTIVE|CORRECTIONS_REQUESTED` and `round == correction_rounds_used+1`: set
  `current_submission_id` and `round`, `markProofSubmitted(now, now+5d)`, bump the version, then async
  `campaign.proof-submission-accepted` and `campaign.status-changed`. Otherwise async
  `campaign.proof-submission-refused{reason}`, and the creator is notified.
- **Idempotency:** `submissionId`.
- **Note:** Timer C counts from campaign's acceptance time, seconds after submit. That is slightly in the brand's favour.

### S3 Approve to release, and Timer C to release

- **Trigger A, approval:** `POST /api/brand/campaigns/{cid}/proof/{sid}/review` with `APPROVED`. It is routed to campaign.
  1. Campaign: lock (`findByIdAndBrandIdForUpdate`), then every check in `ProofReviewServiceImpl.review` `:69-112`.
     `latestSubmission` becomes `current_submission_id`. Save `proof_review`, audit `PROOF_APPROVED`, then
     `recordProofReview`.
  2. Then, in the **same transaction**: check that no `REJECTED` review exists (`EscrowReleaseServiceImpl:92-95`), set
     `release_authorized_at`, `release_source=APPROVAL`, `release_review_id` and `release_submission_id`, bump the version,
     audit `ESCROW_RELEASE_AUTHORIZATION_REQUESTED`, and write command **`AuthorizeRelease`**.
  3. An identical retry (same submission, decision and reason) returns the saved review and writes no new command. The
     outbox already holds it (today the retry re-calls `authorizeApproved`, `:85-89`).
- **Trigger B, Timer C:** `EscrowReleaseDeadlineJob` moves to campaign, with an advisory lock. The candidate query is
  campaign-local:

  ```sql
  status='PROOF_SUBMITTED' AND proof_review_deadline <= now AND release_authorized_at IS NULL
  AND current_submission_round = correction_rounds_used + 1
  AND NOT EXISTS (review for current_submission_id) AND NOT EXISTS (REJECTED review on any submission)
  ```

  Per candidate, a new transaction locks and rechecks (`authorizeOverdue` `:124-147` minus the escrow lines), then sets
  `release_source=TIMER_C` and `recordProofReview`, bumps the version and writes **`AuthorizeRelease(TIMER_C)`**.
- **Payment consumer (both triggers):** inbox, then lock escrow.
  - Version not newer: stale, ack.
  - Escrow `PENDING` (S1 step 4 lagging): **do not reject**. Send it to the retry queue (§3.4), and alert after the
    delivery limit.
  - Escrow `HELD` and `amount == amountCents` and no operation: create `EscrowReleaseOperation(escrowId, submissionId,
    reviewId, source, amount)`. This is V10's constructor with its 15% snapshot. Audit `ESCROW_RELEASE_AUTHORIZED`, then
    async `payment.release-authorized`.
  - An identical operation already exists: ack. A different one exists: `payment.command-rejected`, alert.
  - Escrow `FROZEN`, `RELEASED` or `REFUNDED`: `payment.command-rejected`, alert. This is a contract violation and cannot
    happen under ‡.
- **Compensation:** none. Authorization is irrevocable by design (Q5).
- **Idempotency:** command `messageId = UUIDv5("{campaignId}:AuthorizeRelease:{campaignVersion}")`, plus V10
  `escrow_id UNIQUE` and `operation_key`.
- **Recovery:** the one-time P2 migration replaces `recoverApprovedReviews`. Campaigns whose operation already exists get
  `release_*` set from it.

### S4 Payout dispatch to confirmed to complete

- **Trigger:** `EscrowPayoutJob`, in payment, 1 replica. The due query becomes payment-local: an operation due by
  status, lease and backoff, and escrow `HELD` (full release) or `FROZEN` (`DISPUTE_DECISION`). It no longer joins `Campaign`.
- **Prepare:** a local transaction locks escrow, then the operation. Eligibility:
  - an operation exists
  - escrow is `HELD`, or `FROZEN` for `DISPUTE_DECISION`
  - the amounts match the snapshot
  - no refund operation for the same charge, unless it is the `DISPUTE_REMAINDER` of the same `SettleDispute`

  The rest of `prepare()` is unchanged: lease, `UNKNOWN` before dispatch, a pinned `RELEASE` transaction.
- **Pre-dispatch check (sync, fail closed, dispatch only).** `GET campaign /internal/campaigns/{id}/release-authorization`.
  It must answer `authorized=true` with the same `source`, `submissionId`, `reviewId` or `disputeId`. If campaign
  disagrees, times out or is unreachable, **do not dispatch**: release the lease, retry next minute, and alert after 10
  tries. Queries (`UNKNOWN`/`SUBMITTED`) skip this check, because a query moves no money.
  EEC-110 records the failure streak on the payout operation under payment's existing locks. From the tenth failure the
  shared `StuckOperationAlert` (EEC-108) logs one ERROR line and an audit event, repeated at most once a day, and the
  admin payment-monitoring view flags the payout for manual review. A dispatch prepared with a valid check resets the
  streak. The implementation checks before acquiring a lease.
- **Own claim, then the provider call outside any transaction** (unchanged, `:115-125`).
- **Apply:** a local transaction locks escrow, then the operation. If the claim matches (lease token and identity),
  **always record the provider result**. Do not re-run eligibility (this fixes `:185`).
  - On `CONFIRMED` for `APPROVAL`/`TIMER_C`: operation `CONFIRMED`, `RELEASE` transaction `SUCCEEDED`, escrow `RELEASED`
    (snapshot fee and net), audit `PAYOUT_CONFIRMED` and `ESCROW_RELEASED`, async `payment.payout-confirmed` and
    `payment.escrow-released`.
- **Campaign consumer of `payment.payout-confirmed(FULL_RELEASE)`:** lock.
  - From ‡: `completeAfterPayout`, `money_outcome=RELEASED`, bump the version, audit `CAMPAIGN_COMPLETED`, async
    `campaign.status-changed`. That feeds the creator's `campaign_summary`, offer's `campaign_status` and notification.
  - Already `COMPLETED`: ack.
  - Anything else: park in the DLQ and alert. **Never undo money.**
- **Ordering:** the campaign status trails the escrow by seconds. The UI already polls every 30 s (§19 and §20).
- **Failure:** every provider outcome keeps today's handling (`:195-289`). This includes needs-review after 10 queries, and
  the admin evidence endpoint (now payment-local).

### S5 Reject to freeze, and cancel after work started to freeze (dispute opens)

- **Trigger A, reject:** the review endpoint with `REJECTED` and a reason. Campaign locks, runs the S3 checks, saves the
  review, audits `PROOF_REJECTED` and calls `recordProofReview`. Then it opens a `dispute` (`OPEN`, origin `REJECTION`,
  `evidence_deadline = now+3d`), moves to `DISPUTED`, bumps the version and writes **`FreezeEscrow(REJECTION)`** plus
  `campaign.dispute-opened` and `campaign.status-changed`.
- **Trigger B, cancel after work started:** `POST /api/{brand|creator}/campaigns/{id}/cancel` (EEC-55, new, with
  `Idempotency-Key`). Campaign locks and computes the stage = `WORK_STARTED`. It writes a `cancellation` row
  (`DISPUTE_OPENED`), a dispute (origin `CANCELLATION`), moves to `DISPUTED`, bumps the version and writes
  **`FreezeEscrow(CANCELLATION)`**.
- **Payment consumer:** inbox, version check, lock escrow.
  - `HELD`, and no release or refund operation: `→FROZEN`, audit `ESCROW_FROZEN`, async `payment.escrow-frozen`.
  - Already `FROZEN`: ack.
  - `PENDING`: retry.
  - A release operation exists: `payment.command-rejected` and alert. Campaign's ‡ guard makes this impossible.
- **Idempotency:** the review is unique per submission. The dispute is `campaign_id UNIQUE` (V5). Commands use UUIDv5.

### S6 Cancel before work, or no proof by the deadline: full refund

- **Trigger:** the cancel endpoint. Campaign locks and computes the stage:
  - `BEFORE_ACCEPTANCE`: `CANCELLED`/`NO_CHARGE`. No escrow exists, so there is no command, only `campaign.status-changed`.
  - `BEFORE_WORK` from `AWAITING_PAYMENT`: `CANCELLED`/`NO_CHARGE`, plus S1b `ClosePaymentWindow`.
  - `BEFORE_WORK` from `ACTIVE` (escrow HELD): `CANCELLED`/`FULL_REFUND`, a `profile_warning` to the canceller, and
    **`RefundEscrow(CANCELLED_BEFORE_WORK)`**.
  - `NO_PROOF_BY_DEADLINE` (brand only, `ACTIVE`, last posting date passed, no accepted submission):
    `CANCELLED`/`FULL_REFUND` and **`RefundEscrow(NO_PROOF_BY_DEADLINE)`**. The alternative is the one extension
    (`posting_extension_used`).
- **Payment consumer:** inbox, version check, lock escrow. `HELD` (or `FROZEN`, Q3), and no release operation: create
  `escrow_refund_operation(charge = activated charge, reason, amount = escrow.amount)`, then async
  `payment.refund-authorized`. The refund worker (same structure as S4; executor per Q2) confirms it. Escrow `→REFUNDED`,
  `refunded_cents = amount`, audit `ESCROW_REFUNDED`, async `payment.escrow-refunded`.
- **Campaign consumer of `payment.escrow-refunded`:** sets `money_outcome=REFUNDED`. The status is already `CANCELLED`
  (Q4). Notification goes to both sides.
- **Idempotency:** cancel uses the `Idempotency-Key` (scope `campaign-cancel:{userId}`, fingerprint `campaign:{id}`). The
  refund uses `charge_transaction_id UNIQUE` and `escrow-refund:{chargeTxnId}`.

### S7 Admin removal (EEC-57)

- **Trigger:** `POST /api/admin/campaigns/{id}/removal` with `{reason}`. It needs `ROLE_ADMIN_MFA` and goes to campaign.
- **Campaign:** lock.
  - Already `REMOVED`: 409, with no second action (EX-F22.1.1).
  - A blank reason: 400 (EX-F22.1.2; V3 CHECK `removed_reason`).
  - Then, by state (Q3 decides the disputed and ‡ rows):

  | State at removal | Result |
  |---|---|
  | no escrow / `AWAITING_PAYMENT` | `REMOVED` + `ClosePaymentWindow` |
  | `ACTIVE`, PROOF_SUBMITTED†, `CORRECTIONS_REQUESTED` | `REMOVED` + **`RefundEscrow(REMOVED_BY_ADMIN)`** |
  | ‡, or DISPUTED with settlement running | **409** |
  | DISPUTED `OPEN` | **409**: decide the dispute first (recommended Q3) |
  | `COMPLETED` | `REMOVED`, no money |

  Audit `CAMPAIGN_REMOVED` with the admin, reason and time (FR-F22.3). The same transaction enqueues
  `campaign.status-changed` with the previous status, `REMOVED`, and the new campaign version. Offer consumes it into
  `offer_campaign_status`, its versioned projection for storefront eligibility. Creator fetches live offers from offer
  on each storefront request, so the entry disappears once offer applies the event (FR-F22.2). The planned creator
  `campaign_summary` serves broader creator campaign and portfolio reads.

  The EEC-57 projection covers activation and exits from `ACTIVE` through proof submission, cancellation, dispute
  opening, or removal. V17 seeds it from the existing campaign rows at cutover. The inbox and projection share a
  transaction. The upsert only accepts a higher campaign version, so an older activation cannot restore a removed offer.
- **Payment:** as in S6.

### S8 Dispute decision with a split (EEC-54)

- **Trigger:** `POST /api/admin/disputes/{id}/decision` with `{creatorSharePercent}`. It needs `ROLE_ADMIN_MFA` and goes
  to campaign.
- **Campaign:** lock the campaign, then the dispute.
  - The dispute must be `OPEN`. An identical replay (same percent) returns the decision. A different percent answers 409
    (TC-F8.1.4).
  - Set `DECIDED` with share, admin and time, bump the version, audit `DISPUTE_DECIDED`, and write
    **`SettleDispute{percent}`** plus `campaign.dispute-decided`.
- **Payment consumer:** inbox, version check, lock escrow (`FROZEN`; `HELD` is accepted too, if the freeze command is
  still in flight).
  - **Amounts, computed by payment with `Money`:**
    - `S = amount.percent(p)` (HALF_UP)
    - `fee = S.percent(15)`, `net = S − fee`
    - `R = amount − S`
  - If `S > 0`: a release operation (`DISPUTE_DECISION`, `dispute_id`, `original_amount_cents = S`).
  - If `R > 0`: a refund operation (`DISPUTE_REMAINDER`, `R`).
  - If escrow is `HELD`, freeze it first in the same transaction.
  - Then async `payment.dispute-settlement-authorized`.
  - Each operation runs its own worker. The release runs S4 with escrow `FROZEN`. Its pre-dispatch check asks
    `/release-authorization` for `source=DISPUTE_DECISION`, `disputeId`.
  - **Finalization:** the transaction that confirms the last outstanding operation locks escrow, re-reads both
    operations, and when both are `CONFIRMED` (or absent) calls `settle(fee, net, R)`:
    - `S > 0`: escrow `RELEASED`
    - `S = 0`: escrow `REFUNDED`

    It then audits and writes async `payment.dispute-settled` plus `payment.escrow-released` or `payment.escrow-refunded`.
- **Campaign consumer of `payment.dispute-settled`:** `dispute.settled_at`, `money_outcome`, `→COMPLETED` (Q4), bump the
  version, `campaign.status-changed`.
- **Idempotency:** the dispute is unique per campaign and decided once. The operations are unique per escrow (release)
  and per charge (refund).

### S9 Charge received but not held: the money goes back

- **Trigger:** S1 step 4 `REFUSED`.
- **Payment:** in the same transaction, create `escrow_refund_operation(NOT_HELD_RETURN, charge, amount)`, then async
  `payment.charge-received-not-held`. That event drives the admin view (EEC-58) and the notification "received after the
  window; it will be returned". Execution follows Q2. When every not-held charge is returned and no charge is held, escrow
  goes `PENDING→REFUNDED`.
- **Two different attempts both paid** (EX-F7.1.3 with two references): the second gets `OTHER_CHARGE_ACTIVATED`, then S9.

### S10 Provider callback races (summary)

All four entry points (callback, return, sweep, start-settle) go through the same `reconcile(ref)`:

- the escrow row lock serializes applies for one campaign
- the charge row is re-read after the lock
- `activation_outcome` is written once
- activation is idempotent on `chargeTransactionId`

The callback always answers 200, so an unknown reference does not leak (unchanged). Provider errors on the return
redirect to `?payment=pending` (unchanged).

## 3. Event and internal-API catalogue (`libs/contracts`)

### 3.1 Envelope

```java
public record Envelope<T>(UUID messageId, String type, int schemaVersion, String producer, Instant occurredAt,
        UUID correlationId, UUID causationId, String aggregateType, long aggregateId, long aggregateVersion, T payload) {}
```

- AMQP properties: `message_id=messageId`, `type`, `content_type=application/json`, header `x-correlation-id`.
- `aggregateVersion` is `campaign.state_version` for campaign events. For payment events it is the escrow's own monotonic
  counter (`escrow_payment.version`, new).
- Commands use a deterministic `messageId = UUIDv5(NS_FLAVORS, "{campaignId}:{Type}:{campaignVersion}")`.
- Events use a random v4 `messageId`, generated once when the outbox row is written.
- Schema evolution: add fields only. A breaking change gets a new `type` suffix `.v2`.

### 3.2 Commands, campaign → payment (exchange `flavors.commands`, routing key `payment.cmd.<name>`)

```java
record ClosePaymentWindow(long campaignId, CloseReason reason, long campaignVersion) {}      // TIMER_B|CANCELLED|REMOVED
record AuthorizeRelease(long campaignId, Long submissionId, Long reviewId, ReleaseAuthorizationSource source,
        long amountCents, Instant authorizedAt, long campaignVersion) {}                    // source APPROVAL|TIMER_C
record FreezeEscrow(long campaignId, FreezeReason reason, long disputeId, Long reviewId, long campaignVersion) {} // REJECTION|CANCELLATION
record RefundEscrow(long campaignId, RefundReason reason, long amountCents, Long cancellationId, long campaignVersion) {}
        // CANCELLED_BEFORE_WORK|NO_PROOF_BY_DEADLINE|REMOVED_BY_ADMIN
record SettleDispute(long campaignId, long disputeId, int creatorSharePercent, long decidedBy, Instant decidedAt,
        long campaignVersion) {}
```

Routing keys: `payment.cmd.close-payment-window`, `payment.cmd.authorize-release`, `payment.cmd.freeze-escrow`,
`payment.cmd.refund-escrow`, `payment.cmd.settle-dispute`.

### 3.3 Events (exchange `flavors.events`, topic; routing key = `type`)

| Type (routing key) | Payload (record fields) | Producer | Consumers |
|---|---|---|---|
| `campaign.status-changed` | `campaignId, brandId, creatorId, name, fromStatus, toStatus, campaignVersion, changedAt` | campaign | offer (`campaign_status`), creator (`campaign_summary`), payment (`campaign_ref` for EEC-53/58 lists), notification |
| `campaign.activated` | `campaignId, chargeTransactionId, activatedAt, campaignVersion` | campaign | payment (hold repair, S1) |
| `campaign.proof-submission-accepted` | `campaignId, submissionId, round, reviewDeadline` | campaign | proof, notification |
| `campaign.proof-submission-refused` | `campaignId, submissionId, reason` | campaign | proof, notification |
| `campaign.proof-reviewed` | `campaignId, submissionId, reviewId, decision, reason, decidedAt` | campaign | proof (display), notification |
| `campaign.dispute-opened` / `campaign.dispute-decided` | `campaignId, disputeId, origin, evidenceDeadline` / `+ creatorSharePercent, decidedAt` | campaign | notification |
| `campaign.cancelled` | `campaignId, cancellationId, stage, outcome, cancelledBy` | campaign | notification |
| `proof.submission-submitted` | `campaignId, submissionId, round, creatorId, submittedAt` | proof | campaign |
| `payment.charge-failed` | `campaignId, transactionId, failedAt` | payment | notification (optional) |
| `payment.escrow-held` | `campaignId, escrowId, amountCents, chargeTransactionId, heldAt` | payment | notification, campaign (reconciliation only) |
| `payment.charge-received-not-held` | `campaignId, escrowId, transactionId, amountCents, refusalReason, receivedAt` | payment | notification |
| `payment.release-authorized` | `campaignId, escrowId, operationId, source, amountCents, feeCents, creatorNetCents` | payment | campaign (ack; reconciliation) |
| `payment.escrow-frozen` | `campaignId, escrowId, frozenAt, campaignVersion` | payment | campaign (ack) |
| `payment.refund-authorized` / `payment.dispute-settlement-authorized` | `campaignId, escrowId, operationIds, amounts…` | payment | campaign (ack) |
| `payment.payout-status-changed` / `payment.refund-status-changed` | `campaignId, operationId, status, needsReview` | payment | notification (admin), EEC-58 |
| `payment.payout-confirmed` | `campaignId, escrowId, operationId, kind (FULL_RELEASE\|DISPUTE_SHARE), feeCents, creatorNetCents, confirmedAt` | payment | campaign (S4) |
| `payment.escrow-released` | `campaignId, escrowId, feeCents, creatorNetCents, refundedCents, releasedAt` | payment | creator, notification |
| `payment.escrow-refunded` | `campaignId, escrowId, refundedCents, reason, refundedAt` | payment | campaign, notification |
| `payment.dispute-settled` | `campaignId, disputeId, creatorSharePercent, creatorShareCents, feeCents, creatorNetCents, refundedCents, settledAt` | payment | campaign (S8) |
| `payment.command-rejected` | `campaignId, commandMessageId, commandType, reason` | payment | campaign (alert, audit), ops |

### 3.4 Queue design (RabbitMQ; every queue is quorum, durable)

| Queue | Bindings | Settings |
|---|---|---|
| `payment.commands` | `flavors.commands` `payment.cmd.*` | `x-single-active-consumer=true` (FIFO), `x-delivery-limit=10`, DLX `flavors.dlx` → `payment.commands.dlq` |
| `payment.events-in` | `campaign.activated`, `campaign.status-changed` | single active consumer, delivery limit 10, DLQ |
| `campaign.events-in` | `proof.submission-submitted`, `payment.#` | single active consumer (money facts in order), delivery limit 10, DLQ |
| `proof.events-in` | `campaign.proof-*` | DLQ |
| `offer.events-in` | `campaign.status-changed` | Durable quorum queue, single active consumer, standard retry and DLQ |
| `creator.events-in` (planned for campaign summaries) | `campaign.status-changed`, `payment.escrow-released`, review events | DLQ |
| `notification.events-in` | the notification-relevant types above | DLQ |

- **"Not yet applicable" retry** (for example `AuthorizeRelease` on a `PENDING` escrow): publish a copy to
  `flavors.retry` → `payment.commands.retry-30s` (TTL 30 s, DLX back to `flavors.commands`). Ack the original in the same
  consumer transaction (an outbox-style local row).
- **A retry breaks FIFO for that message only.** That is safe, because commands are level-triggered and version-gated (§2
  conventions).
- **Partitioning:** at this volume, a single active consumer per queue is enough. A consistent-hash exchange by
  `campaignId` is the later scale path, and the contracts do not change.
- **Outbox (each service, in `libs/platform`):**

  ```
  outbox(id bigint identity PK, message_id uuid UNIQUE, exchange, routing_key, type, aggregate_type, aggregate_id,
         aggregate_version, payload jsonb, headers jsonb, created_at, published_at NULL, attempts int)
  ```

  One relay per service holds a `pg_try_advisory_lock`. It polls every 500 ms:
  `WHERE published_at IS NULL ORDER BY id LIMIT 100`, publishes with publisher confirms, then sets `published_at`. Order of
  publication = commit order of `id`, per service.
- **Inbox:** `inbox(consumer varchar, message_id uuid, received_at, PRIMARY KEY (consumer, message_id))`. A consumer
  transaction does: `INSERT … ON CONFLICT DO NOTHING` (0 rows means a duplicate: ack and return), then the business
  change, the audit row and any outbox rows; commit; then ack.

### 3.5 Internal REST (not routed by the Ingress; `/internal/**` blocked at the Ingress; service JWT with a `svc` claim from identity's client-credentials grant; NetworkPolicy limits callers)

| Endpoint (owner) | Caller | Request → response | Semantics |
|---|---|---|---|
| `GET /internal/campaigns/{id}/payability?brandId=` (campaign) | payment | → `{payable, status, agreedPriceCents, paymentDeadline, brandId, creatorId, name, campaignVersion}`; 404 if not this brand's | read, no lock |
| `POST /internal/campaigns/{id}/activation` (campaign) | payment | `{chargeTransactionId, amountCents}` → `{outcome: ACTIVATED\|ALREADY_ACTIVATED\|REFUSED, reason, status, campaignVersion}` | lock; idempotent per `chargeTransactionId` |
| `GET /internal/campaigns/{id}/release-authorization` (campaign) | payment | → `{authorized, source, submissionId, reviewId, disputeId, creatorSharePercent, campaignVersion}` | read; payment fails closed |
| `GET /internal/campaigns/{id}/proof-context?creatorId=` (campaign) | proof | → `{status, currentProofRound, screenshotsRequired, deliverables, startDate, lastPostingDate}` | read |
| `GET /internal/escrows?campaignIds=` and `/internal/escrows/{campaignId}` (payment) | campaign (dispute screens, EEC-51), bff | → `EscrowResponse` (today's DTO) | read |

### 3.6 Public payment views

`GET /api/{brand,creator}/campaigns/{id}/escrow` returns an ownership-checked payment snapshot. EEC-53 adds
`GET /api/creator/payments` and `GET /api/creator/payments/{campaignId}`. The authenticated `CREATOR` role and
`escrow_payment.creator_id` authorize access to creator escrow money data.

During EEC-104 staging, the public API runs in the backend payment package. The list uses `page` (zero based),
`size` (default 20, range 1–100), descending campaign ID and total elements/pages. `CreatorPaymentCampaigns` is
the in-process campaign read boundary for the creator's received campaigns and supplies the title, brand name,
agreed price, status, refund request and dispute decision. Payment joins its own operation tables for the page in
one bounded query. A non-draft campaign with no escrow is still visible to its creator. Only `AWAITING_PAYMENT`
with no escrow displays **Awaiting payment**. The standalone payment deployment needs a bounded campaign metadata
contract or the planned `campaign_ref` replica before it can serve the list.

Original escrow, creator gross allocation, fee, net and refund are reported in USD cents from the database.
The payout status indicates whether its allocation is authorized, in flight, failed or confirmed. A confirmed
refund or payout can appear while the other leg of a split is pending. `moneyOutcome` describes the final result
only, and a finalized split satisfies `original = refund + net + fee`. A `FULL_REFUND` cancellation or removal
with held escrow displays a pending refund while its command is outstanding. The EEC-57 handler records the
confirmed refund transaction and escrow outcome for demo payments, including the two cancellation reasons.

EEC-58 exposes `GET /api/admin/payments` and `GET /api/admin/payments/{campaignId}` to `ROLE_ADMIN_MFA`.
The list supports status filters and exact totals, includes awaiting-payment campaigns without escrow, and
uses bounded campaign and payment reads through `PaymentMonitoring`. The detail independently paginates
transaction history. The planned `campaign_ref` replica must include campaign status and confirmed outcome
for these cross-domain filters after extraction. See [package boundaries](package-boundaries.md#paymentapipaymentmonitoring-eec-58).

## 4. Race conditions, guards and tests

✅ marks a release blocker: it must be green before P2 merges. The tests run against the services on Testcontainers
(Postgres and RabbitMQ), with fault injection by stopping containers or pausing consumers.

| # | Race | Exact guard |
|---|---|---|
| R1 | `PAID` vs Timer B | Both decided under the campaign row lock (activation, Timer B). The deadline is read only from campaign's clock |
| R2 | Concurrent callback, return and sweep for one charge | Payment escrow row lock + charge re-read + `activation_outcome` written once + activation idempotent per charge |
| R3 | Two attempts both `PAID` | `activated_charge_txn_id` on campaign → `OTHER_CHARGE_ACTIVATED` → S9 |
| R4 | Activation committed, payment crashes before hold | Charge stays unmarked; re-ask gives `ALREADY_ACTIVATED`; `campaign.activated` consumer repairs |
| R5 | Late `PAID` after cancel or removal before payment | Activation refuses on status (row lock) |
| R6 | Approve vs Timer C | Campaign-local lock; Timer C rechecks after the lock |
| R7 | Reject vs Timer C | Same |
| R8 | Approve/Timer C vs cancel, dispute or removal | Same lock + ‡ irrevocable |
| R9 | `AuthorizeRelease`/`FreezeEscrow` before escrow is `HELD` | Retry queue, never rejected |
| R10 | Duplicate delivery or relay re-publish | `inbox (consumer, message_id)` PK; deterministic command ids |
| R11 | Commands out of order (Settle before Freeze; Refund after Freeze) | `campaignVersion > last_campaign_version`; level-triggered commands; settle and refund accept `HELD` |
| R12 | Payout dispatch vs a later freeze | ‡ makes it impossible; pre-dispatch check fails closed |
| R13 | Payout confirmed event duplicated, or arriving after `status-changed` | Campaign consumer idempotent on ‡ → `COMPLETED` |
| R14 | Confirmed money vs an unexpected campaign state | Payment records confirmation whenever the lease and identity match; campaign parks the event and alerts; money is never undone |
| R15 | Proof submission vs cancel ("work started") | Campaign lock in the S2 consumer and in cancel; the loser is refused or decided by stage |
| R16 | Two admins decide one dispute | Campaign + dispute row lock; `OPEN` required; same percent → replay, different → 409 |
| R17 | Split: payout and refund confirm concurrently | Escrow row lock in finalization; re-read both operations; `settle` once (state check) |
| R18 | Not-held refund vs the same charge later held | Refusal is permanent (status monotone, deadline fixed); `activation_outcome` never re-asked |
| R19 | Timer jobs on 2 campaign replicas | `pg_try_advisory_xact_lock` per job (pattern from `SocialRefreshJob`), plus the row-lock recheck |
| R20 | Pay start after a stale payability answer | Harmless; activation decides |
| R21 | Removal or cancel during settlement | Campaign refuses while dispute is `DECIDED` and `settled_at IS NULL`, or under ‡ |
| R22 | Clock skew between services | Only campaign evaluates campaign deadlines; payment evaluates only its own leases and backoff |

**Tests** (✅ = release blocker):

| Test | Given / when / then | Guards |
|---|---|---|
| T1 ✅ | Given `AWAITING_PAYMENT` with the deadline passed and Timer B committed, when activation is called for a paid charge, then `REFUSED(NOT_AWAITING_PAYMENT)`, the charge is `SUCCEEDED` but not held, escrow is `PENDING`, `PAYMENT_NOT_HELD` is audited, a `NOT_HELD_RETURN` refund operation exists, and campaign is `EXPIRED` | R1 |
| T2 ✅ | Given activation commits first, when Timer B runs at the deadline, then campaign is `ACTIVE`, Timer B does nothing, and escrow is `HELD` | R1 |
| T3 ✅ | Given 8 concurrent `reconcile(ref)` calls on one `PAID` charge, then exactly one hold, one `ESCROW_HELD` audit, one `payment.escrow-held` and 2 notifications | R2 (port `PaymentServiceImplIT` concurrency) |
| T4 ✅ | Given two attempts for one campaign both report `PAID`, then the first is held and the second gets `REFUSED(OTHER_CHARGE_ACTIVATED)` and a refund operation | R3 |
| T5 ✅ | Given activation returns `ACTIVATED` and payment is killed before commit, when payment restarts and the sweep or `campaign.activated` consumer runs, then escrow is `HELD` once, with no second activation | R4 |
| T6 ✅ | Given payability returned `payable`, then Timer B expires the campaign, then the charge is `PAID`, then not held (refund operation) | R20 |
| T7 ✅ | Given campaign service is down during the `PAID` callback, then the charge stays `PENDING`, the callback answers 200, and once campaign is up again the sweep activates it (before the deadline) or refuses it (after) | S1 failure handling |
| T8 ✅ | Given `AWAITING_PAYMENT` cancelled, when a late `PAID` arrives, then refused and a refund operation exists | R5 |
| T9 ✅ | Given approve and Timer C at the same instant at the deadline boundary, then exactly one `AuthorizeRelease` with source `APPROVAL` or `TIMER_C`, never both; one release operation | R6 (port `EscrowReleaseTimerCIT`) |
| T10 ✅ | Given reject then Timer C, then no `AuthorizeRelease`, campaign is `DISPUTED`, escrow ends `FROZEN` | R7 (port `EscrowFreezingIT`) |
| T11 ✅ | Given ‡, when cancel, dispute or removal is attempted, then 409 and no command | R8 |
| T12 ✅ | Given `AuthorizeRelease` delivered while escrow is `PENDING` (hold delayed), then it is retried and the operation is created after the hold; not rejected and not lost | R9 |
| T13 ✅ | Given each command delivered twice, and each event re-published twice, then state, audit and outbox effects happen once | R10 |
| T14 ✅ | Given `SettleDispute(v3)` delivered before `FreezeEscrow(v2)`, then settle applies from `HELD`, freeze is dropped as stale, and the final escrow is correct | R11 |
| T15 ✅ | Given campaign `/release-authorization` answers false or times out, then no provider `submit` call, the lease is released, and dispatch is retried later | R12 |
| T16 ✅ | Given `payment.payout-confirmed` delivered twice and after `status-changed`, then campaign is `COMPLETED` once with one audit | R13 |
| T17 ✅ | Given the provider returns `CONFIRMED` for a claim, then the confirmation is recorded even if a (simulated) campaign disagreement happened after dispatch; a `command-rejected`/DLQ alert is raised; nothing is lost | R14 (fixes `EscrowPayoutServiceImpl.java:185`) |
| T18 ✅ | Given `proof.submission-submitted` and a cancel processed in either order, then submission accepted followed by cancel gives `DISPUTED`/`DISPUTE_OPENED`; cancel followed by submission gives `CANCELLED` + `FULL_REFUND` and a submission refused | R15 |
| T19 ✅ | Given two admins decide 60% and 40% concurrently, then one `DECIDED`, the other 409; a replay of the winner returns 200 | R16, TC-F8.1.4 |
| T20 ✅ | Given a 60% split of 10,000 cents: S=6,000, fee=900, net=5,100, R=4,000. When the payout and refund confirm concurrently, then escrow is `RELEASED` with fee 900, net 5,100, refunded 4,000, settled once; campaign `COMPLETED` | R17, TC-F8.1.1 |
| T21 ✅ | Given 0%, then the refund of the full amount gives escrow `REFUNDED` (TC-F8.1.3); given 100%, then release S=amount with no refund | S8 |
| T22 ✅ | Given 2 campaign replicas, when Timer B and Timer C fire, then one runner per tick and one effect per campaign | R19 |
| T23 | Given removal during settlement, then 409 | R21 |
| T24 | Given an active campaign removed, then `REMOVED`, a refund operation, offer not live, storefront entry gone, audit with the admin and reason (TC-F22.1.1); a second removal gives 409 (TC-F22.1.3) | S7 |
| T25 | Given cancel `BEFORE_WORK` from `ACTIVE`, then `CANCELLED`, `FULL_REFUND`, a warning to the canceller, escrow `REFUNDED` after confirmation (TC-F9.1.2) | S6 |
| T26 | Given dispute settled or refunded, then campaign `money_outcome` is set, so EEC-96 can evaluate TC-F1.4.4-6 | S6, S8 |
| T27 ✅ | Nightly cross-check: given injected divergence (escrow `HELD`, campaign `EXPIRED`), then it is reported (audit + admin alert) and never auto-fixed | R3 safety net |
| T28 | Given the RabbitMQ broker is down for 5 minutes, then the outbox backlog drains in order after recovery, with no loss | relay |

## 5. Which monolith lock behaviour each guard replaces

| Monolith lock (today) | What it guaranteed | Replaced by |
|---|---|---|
| `openAttempt` → `findByIdForUpdate` (`PaymentServiceImpl.java:216`) | No attempt opens on an unpayable campaign; one open attempt | Payability check (accepted time-of-check/time-of-use race) + payment escrow row lock (one open attempt) + activation as the decision point |
| `assertStillPayable` (`:200`) | A replayed key is refused after expiry | Same payability check before `startHostedPayment` |
| `applyStatus` (`:274`) | Hold+activate vs expire: one winner; repeats change nothing | Sync activation under campaign lock (R1) + payment escrow lock + `activation_outcome` (R2) |
| `expireOnePayment` (`:376`) | Timer B vs payment: one winner; open attempts closed | Campaign-local Timer B under the row lock + `ClosePaymentWindow` |
| Review `findByIdAndBrandIdForUpdate` (`ProofReviewServiceImpl.java:69`) | Decision rules, rounds, deadline | **Unchanged**: local in campaign |
| `authorizeApproved` re-lock (`EscrowReleaseServiceImpl.java:76`) + `escrow_id UNIQUE` | One authorization, matching the review and the amount | Campaign ‡ columns under the same lock + payment escrow lock + V10 unique key |
| `authorizeOverdue` (`:124`) | Timer C vs review | **Local** in campaign |
| `freezeForRejection` (`:154`, `MANDATORY`) | Review + freeze atomic | Review + dispute + `FreezeEscrow` outbox atomic in campaign; freeze applied later (R9 retry). Nothing can release meanwhile, because only campaign can authorize |
| Payout `prepare`/`ownsClaim`/`apply` campaign + operation locks (`EscrowPayoutServiceImpl.java:132-134`, `:174-176`, `:182-184`) | Eligibility rechecked at prepare, claim and apply | Payment escrow → operation locks; eligibility = the operation exists (created only by an irrevocable campaign command) + escrow state; pre-dispatch check; apply records results unconditionally on a lease match |
| `completeAfterPayout` in the payout transaction (`:201`) | Escrow `RELEASED` and campaign `COMPLETED` atomic | `payment.payout-confirmed` → campaign consumer (trails by seconds) |
| `recordManualReviewEvidence` campaign lock (`:379`) | Evidence only on a held, unconfirmed payout | Payment-local escrow + operation lock |
| Proof submit/draft campaign lock (`DeliveryProofServiceImpl.java:172`) | Submission only in `ACTIVE`/`CORRECTIONS_REQUESTED`; Timer C start | Proof unique indexes (V5) + campaign lock in the S2 consumer |
| `IdempotencyService` inside the payment transaction (NF-6) | A Pay retry changes nothing | Unchanged inside payment; `inbox` for consumers; UUIDv5 command ids |
| `AuditLogger` `MANDATORY` (NF-7) | Audit atomic with the change | Unchanged per service; `correlationId` links rows across services |

## 6. Decisions (the design above uses the recommended default)

1. **Q1. Payment window at the edge.**
   - **(a) Recommended:** keep today's strict rule. A charge applied after `payment_deadline` is not held and is returned
     (S1, S9). No lease.
   - (b) The plan's payment lease: Timer B waits while a checkout is open (for example 30 minutes). Fewer refunds, but the
     deadline is no longer exact, and it adds a lease lifecycle.
2. **Q2. How refunds execute.** Today no refund capability exists: Whish is collection-only (`Architecture.md:979`), and
   EEC-100 is To Do.
   - **(a) Recommended:**
     - a `RefundProvider` port with `disabled` (production default), `simulated` (dev and staging) and `manual` modes
     - `manual` means an admin records evidence that the transfer was made outside Flavors, then confirms
     - the V12 `payout_manual_resolution` pattern is reused for refunds
   - (b) Refunds stay `AUTHORIZED` until EEC-100 delivers a provider.

   Either way, `NOT_HELD_RETURN` refund operations are created automatically (recommended), so money taken after the
   window is never kept silently.
3. **Q3. The money effect of admin removal (EEC-57).** FR-F22.2 says "escrow held is refunded."
   - **Recommended:** refuse removal after release authorization (‡) and while a dispute is `OPEN` or settling. The admin
     decides the dispute first, and 0% is a full refund. Allow `COMPLETED → REMOVED` with no money effect.
   - Alternative: the literal reading. Refund on removal even from `FROZEN`, closing the dispute as superseded. This needs
     an extra dispute state and a refund from `FROZEN`.
4. **Q4. End states.**
   - **(a) Recommended:**
     - A decided and settled dispute goes to `COMPLETED` for any share, with `money_outcome` `SPLIT`, `RELEASED` or `REFUNDED`.
     - A cancellation with refund goes to `CANCELLED` at decision time, and the escrow shows refund progress.
     - No new campaign status.
   - (b) New statuses, for example `RESOLVED` or `REFUND_PENDING`. That needs a V3-CHECK migration, frontend chips, and a
     changed `campaign.status-changed` contract.

   This decides what EEC-96 reads.
5. **Q5. Cancel or dispute after approval or Timer C.**
   - **Recommended:** refuse (‡ is irrevocable). Approval means the work is accepted, and the payout may already be in
     flight. FR-F9.3 routes post-work cancels to a dispute, but only before release is authorized.
   - The alternative allows a "void" of an authorized but undispatched release. That needs a new `PayoutStatus`
     (`VOIDED`), a V10 trigger change, and a synchronous void handshake with the payout lease.

Not decisions (left to the story owners within this contract): EEC-55's exact "start date has passed" date rule,
EEC-54's evidence-window enforcement, EEC-73's counter-offer deadline length, and EEC-96's eligibility rule.

## 7. What should ship, and the next steps

- **Publish §3 as `libs/contracts`** (Java records + the envelope) in P0, so the EEC-54/55/57 work builds against it (R5).
- **P1f (campaign-core packages) should already add the campaign columns in §1.1**, plus `state_version`, the ‡ guard and
  the outbox, while still in one database. That makes P2 a transport change, and it lets the race tests (§4) run before
  the split.
- **The latent `apply()` result drop** (`EscrowPayoutServiceImpl.java:185`) is worth fixing before Sprint 3 cancel, dispute
  and removal land, even in the monolith.
- **The admin evidence endpoint and the V12 table are disconnected.** Wire `payout_manual_resolution` when Q2(a) is chosen.

## 8. Implementation notes: EEC-54 (disputes and settlement), where the code is more specific than this design

- **Refund.** `escrow_refund_operation` uses `AUTHORIZED` and `CONFIRMED`. The demo provider computes a local receipt for
  the authorized amount. Other providers leave the operation `AUTHORIZED` and the dispute unsettled (Q2(b)).
  EEC-108 applies the same worker to all refund reasons, as described in section 9.
- **Settlement row.** `escrow_dispute_settlement` (unique per escrow and per dispute) keeps the cents payment computed once, so
  finalization and every replay use the same numbers, and a different second `SettleDispute` is rejected
  (`DIFFERENT_SETTLEMENT_EXISTS`).
- **The release authorization of a decision** is read from the dispute row (decided, share above 0), not from the campaign's
  irrevocable `release_*` columns: a dispute's campaign never has `release_authorized_at` set, so `campaign.cancel`, review and
  Timer C keep refusing a `DISPUTED` campaign by status.
- **Events not published**: `campaign.dispute-opened`, `campaign.dispute-decided` and `payment.dispute-settlement-authorized` have
  no consumer, so nothing publishes them (the two sides are notified directly). `payment.escrow-refunded` is not published for
  a dispute's refund, because campaign parks a refund reason it has no handler for; `payment.dispute-settled` carries the cents.
- **Evidence** is allowed until `evidence_deadline`; **the admin's seven days** are shown (`overdue`), not enforced. Q: should a
  missed deadline do something (refund, escalate)? The design says no timer acts, and so does the code.

## 9. Implementation notes for EEC-108

- S6 and S7 authorize a full refund against the activated charge and audit `ESCROW_REFUND_AUTHORIZED`. The payment
  projections read the pending operation directly. `EscrowRefundJob` records the refund and publishes the existing
  `payment.escrow-refunded` event only upon confirmation. Campaign applies that event to record its final outcome.
- S9 authorizes a `NOT_HELD_RETURN` for each refused paid charge in the same transaction as its refusal audit and
  `payment.charge-received-not-held`. The charge ID is unique across refund operations. A refused-charge confirmation
  writes a refund transaction and `PAYMENT_REFUNDED` audit record. It leaves the accepted escrow and campaign outcome
  alone. An escrow with no accepted charge can close after a terminal refusal and all recorded returns have confirmed.
- Q2(b) applies to collection-only providers. Demo receipts are deterministic and can be reproduced after a database
  rollback or a restart. The refund worker holds the escrow and operation locks while producing the local receipt and
  committing the confirmation. A future external refund provider needs its own idempotent dispatch or reconciliation
  before it can enter this workflow. V20 adds nullable correlation metadata and leaves historical refunds in the ledger.
