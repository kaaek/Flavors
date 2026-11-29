# EEC-95 P2c: race and contract tests (Gate P2)

> The design's tests T1 to T28 ([EEC-95-money-flow-design.md](EEC-95-money-flow-design.md) section 4) replace what the
> monolith's campaign row lock used to guarantee. P2b already wrote most of them next to the sagas. P2c adds the races it
> had not covered, the contract tests, a run on a real broker, the cutover hazards, and a black-box run on the compose
> stack. This page maps every design test to the test that proves it, says which cannot be written yet and why, and ends
> with the cutover checklist.

## How to run

| What | Command (from the repository root) | Needs |
|---|---|---|
| Contract tests (`libs/platform`) | `cd libs && ./mvnw -pl platform -am test -Dtest=ContractCompatibilityTest` | nothing |
| In-process race, contract and cutover tests | `cd libs && ./mvnw install -DskipTests && cd ../backend && ./mvnw verify` | Docker (Testcontainers: Postgres, and RabbitMQ for `MoneyFlowRabbitIT`) |
| Proof-side replay | `cd services/proof && ./mvnw verify` | Docker |
| Black-box run on the compose stack | see "On the compose stack" below | the stack up, Docker |

The tests wait for conditions and never for time. Races are made deterministic with `LockChoreography`
(`backend/src/test/java/com/flavors/support`): the test holds the row lock the production code serializes on, starts the
competitors one at a time and waits until the database shows each one blocked, then lets go, so "A before B" and "B before A"
are both reproduced exactly. Where the boundary is a deadline, the competitor that must see it passed runs with a clock a
few days ahead (the same classes, their package-private clock constructor).

## Design tests T1 to T28

Legend: **P2b** = already covered by a P2b test, **P2c** = covered or extended by a test added here, **not built** = the
behaviour the test needs does not exist in the code yet (no code is invented for a test), with the story that builds it.
Test classes are in `backend/src/test/java/com/flavors/` unless a module is named.

| Test | Release blocker | Status | Where |
|---|---|---|---|
| T1 late charge after Timer B: refused, not held, audited | yes | **pass** (P2b, P2c). The `NOT_HELD_RETURN` refund operation is **not built** (no refund capability, decision Q2) | P2b `payment/service/impl/PaymentSagaIT`; P2c `campaign/service/impl/PaymentWindowRaceIT` (Timer B first in the lock queue; payer pays after payment already closed the attempt); `race/MoneyFlowReplayIT` (late charge, then replay) |
| T2 activation first, Timer B leaves the campaign alone | yes | **pass** | P2b `PaymentSagaIT`; P2c `PaymentWindowRaceIT` (activation first in the lock queue) |
| T3 eight concurrent `reconcile` calls hold once | yes | **pass** | P2b `PaymentSagaIT`; P2c `payment/service/impl/CutoverHazardsIT` (eight calls split across two payment owners); stack case R1 |
| T4 two paid charges: second refused `OTHER_CHARGE_ACTIVATED` | yes | **pass**; the refund operation is **not built** (Q2) | P2b `PaymentSagaIT`; P2c `race/InternalApiContractIT` (the same refusal over the internal API) |
| T5 activation committed, payment crashed before the hold | yes | **pass** | P2b `PaymentSagaIT` |
| T6 stale payability, Timer B, then payment | yes | **pass**; refund operation **not built** | P2b `PaymentSagaIT`; stack case R2 |
| T7 campaign down during the paid callback | yes | **pass** | P2b `PaymentSagaIT` (before and after the deadline) |
| T8 late `PAID` after cancel or expiry | yes | **pass** for expiry (Timer B) and for a real cancellation (EEC-55): cancel and activation in both lock orders (cancel first: refused, not held, `PAYMENT_NOT_HELD`; activation first: held, and the cancel is a full-refund `RefundEscrow`), and a charge paid after payment closed the attempt. The `NOT_HELD_RETURN` refund operation is **not built** (no refund capability, decision Q2) | P2b `PaymentSagaIT`; P2c `PaymentWindowRaceIT`; EEC-55 `campaign/service/impl/CancellationRaceIT` |
| T9 approve vs Timer C at the boundary: one `AuthorizeRelease` | yes | **pass** | P2b `ReleaseSagaIT`, `EscrowReleaseTimerCIT`; P2c `campaign/service/impl/ReviewDecisionRaceIT` (all six orders of approve, reject and Timer C) |
| T10 reject, then Timer C: no `AuthorizeRelease`, campaign `DISPUTED`, escrow `FROZEN` | yes | **pass**, in full (EEC-54): the rejection opens the dispute (`DISPUTED`, an open `REJECTION` dispute, `FreezeEscrow` with its id), and Timer C and an approval that queue behind it change nothing. **Cancel half passes**: cancel against approval and against Timer C in both lock orders. The release first gives exactly one `AuthorizeRelease`, no refund, freeze or close command, no dispute, and the cancel refused. The cancel first (work started with the proof) opens the dispute: no `AuthorizeRelease`, one `FreezeEscrow`, the escrow `FROZEN`, and the release that queued behind it refused (approval) or doing nothing (Timer C) | P2b `EscrowFreezingIT`; P2c `ReviewDecisionRaceIT`, `race/MoneyFlowReplayIT`, stack flow 2; EEC-55 `CancellationRaceIT` (updated by EEC-54) |
| T11 after authorization, cancel, dispute or removal gives 409 and no command | yes | **partial**: the decisions that exist (approve, reject, corrections) are refused after authorization, also while the transfer is in flight. **Cancel (EEC-55) passes**: refused with 409 and no command or event after an approval or Timer C authorization, for the brand and for the creator, after completion, and while the payout transfer is in flight (the transfer is recorded and the campaign completes). **Dispute (EEC-54) passes**: after an authorization neither a rejection nor a cancel opens a dispute (409, no dispute row, no command, no event, no version bump). Removal is **not built** (EEC-57; pull request 60's `removable` switch already answers false for `DISPUTED`) | P2b `ReleaseSagaIT`, `EscrowFreezingIT`; P2c `race/PayoutDispatchRecheckIT`; EEC-55 `CancellationRaceIT`, `PayoutDispatchRecheckIT`; EEC-54 `race/DisputeSettlementIT` |
| T12 `AuthorizeRelease` before the hold is retried, not lost | yes | **pass** | P2b `ReleaseSagaIT`, `EscrowFreezingIT` |
| T13 duplicates and replays have no second effect | yes | **pass**, now for every message of three whole sagas, in order and newest first, on the in-process bus and on a real broker | P2b `ReleaseSagaIT`, `EscrowFreezingIT`, `EscrowCommandServiceImplTest`, `libs/platform` `MessagingIT`; P2c `race/MoneyFlowReplayIT`, `race/MoneyFlowRabbitIT`, `services/proof` `ProofSubmissionReplayIT`; stack case R3 |
| T14 out-of-order commands (`SettleDispute` before `FreezeEscrow`) | yes | **pass** (EEC-54): a `SettleDispute` that overtakes its `FreezeEscrow` applies from `HELD` (it freezes the escrow itself, in the same transaction), and the late freeze, which is not newer, is dropped and audited; the final escrow is `FROZEN` with the settlement authorized once. A command that is not newer than the escrow's last version is dropped and audited (unit), and replays newest first are harmless | P2b `EscrowCommandServiceImplTest`; P2c `MoneyFlowReplayIT`; EEC-54 `race/DisputeSettlementIT` |
| T15 pre-dispatch check false or unreachable: no `submit`, retried later | yes | **pass**. The "alert after 10 tries" is **not built** (a warning is logged each time) | P2b `payment/service/impl/EscrowPayoutIT`; P2c `race/PayoutDispatchRecheckIT` (campaign unreachable 12 times, then back) |
| T16 `payout-confirmed` twice and after `status-changed`: `COMPLETED` once | yes | **pass** | P2b `campaign/messaging/CampaignEventHandlersIT`; P2c `MoneyFlowReplayIT`, `MoneyFlowRabbitIT` |
| T17 provider `CONFIRMED` is recorded even if campaign disagrees later | yes | **pass** | P2b `EscrowPayoutIT`; P2c `PayoutDispatchRecheckIT` (rejection and freeze during the transfer) |
| T18 proof submit and cancel in either order | yes | **pass**: the proof half (replay, refusal and compensation) passes. Cancel (EEC-55): *cancel, then submission* passes (the submission is refused, the campaign stays `CANCELLED`). *Submission, then cancel* gives `DISPUTED` with the cancellation recorded `WORK_STARTED` / `DISPUTE_OPENED` (EEC-54) | P2b `services/proof` `ProofSubmissionSagaIT`; P2c `ProofSubmissionReplayIT`; EEC-55 `CampaignCancellationServiceIT` (updated by EEC-54) |
| T19 two admins decide a dispute | yes | **pass** (EEC-54): both queue on the campaign lock; the first decides, the second sees it and gets a 409; one `SettleDispute`; the same percent again is a retried call and returns the decision. A forged second command for another percent is rejected by payment (`DIFFERENT_SETTLEMENT_EXISTS`) | `race/DisputeSettlementIT` |
| T20 60% split settles once | yes | **pass** (EEC-54): 20,000 cents at 60% is share 12,000, fee 1,800, net 10,200, refund 8,000. The payout and the refund confirm at the same moment from two threads and the escrow settles once: one `DISPUTE_SETTLED` audit row, one `payment.dispute-settled`, escrow `RELEASED` with the cents adding up, campaign `COMPLETED` / `SPLIT`. Running both again changes nothing | `race/DisputeSettlementIT`; `payment/entity/EscrowDisputeSettlementTest` (the arithmetic, including HALF_UP on odd cents) |
| T21 0% and 100% splits | yes | **pass** (EEC-54): 0% creates no release operation, refunds the whole escrow, escrow `REFUNDED`, `money_outcome = REFUNDED`; 100% creates no refund, releases the whole escrow less the 15% fee, `RELEASED` | `race/DisputeSettlementIT` |
| T22 two campaign replicas, Timer B and Timer C | yes | **pass** for "one effect per campaign" (the row lock rechecks). The per-job advisory lock that keeps a second runner from even starting is **not built** (efficiency only; the design's "one runner per tick") | P2b `EscrowReleaseTimerCIT`; P2c `PaymentWindowRaceIT` (two Timer B runners) |
| T23 removal during settlement | no | **not built** (EEC-57) | none |
| T24 removal of an active campaign | no | **not built** (EEC-57) | none |
| T25 cancel before work, full refund | no | **partial** (EEC-55): campaign side passes for either side: `CANCELLED`, `FULL_REFUND`, warning to the canceller only, `RefundEscrow(CANCELLED_BEFORE_WORK)` with the whole escrow and the new version, and `money_outcome = REFUNDED` when `payment.escrow-refunded` arrives. **Payment's execution of the refund and the escrow turning `REFUNDED` are not tested**: payment's refund handler is not on develop (EEC-57, pull request 60), so a test stand-in plays payment from the contract | EEC-55 `CampaignCancellationServiceIT` with `support/PaymentRefundStandIn` |
| T26 `money_outcome` set after a refund or split | no | **partial**: `RELEASED`, and `REFUNDED` after a cancellation (EEC-55, once, replay-safe, a wrong amount or an uncancelled campaign is parked). `REFUNDED` after an admin removal is EEC-57's. After a dispute (EEC-54) `money_outcome` is `SPLIT` (1 to 99%), `RELEASED` (100%) or `REFUNDED` (0%), set once when payment reports the settlement | P2b `CampaignEventHandlersIT`; EEC-55 `CampaignCancellationServiceIT`; EEC-54 `race/DisputeSettlementIT` |
| T27 nightly cross-check of campaign and escrow | no | **not built** (no job, no admin alert) | none |
| T28 broker down, outbox drains in order | no | **pass** | P2b `libs/platform` `MessagingIT`; P2c `MoneyFlowRabbitIT` (an approval while the broker is paused), stack case R4 |

Result: T1 to T22 hold wherever the code they test exists. Disputes and settlement (EEC-54) are built, so T10, T14, T18, T19,
T20 and T21 pass in full and T11 passes for cancel and dispute. What is left among the release blockers: T11's removal half
(EEC-57, not on develop), and the refund-operation clause of T1, T4, T6 and T8, which waits for refunds of charges that never
entered escrow and of cancellations (EEC-55's money half and EEC-57 need payment's refund handler, pull request 60).
**The stories that are left must add their tests when they build the behaviour; Gate P2 cannot cover money paths that do not exist.**

## What P2c added

| Test | Proves |
|---|---|
| `campaign/service/impl/PaymentWindowRaceIT` | R1, R19, R20: activation and Timer B queued on the campaign lock in both orders (the first wins, the other sees its state, every effect follows the winner); two Timer B runners; a late charge behind Timer B; money that arrives after payment closed the attempt is still recorded |
| `campaign/service/impl/ReviewDecisionRaceIT` | R6, R7, R8: approve, reject and Timer C in all six lock orders: one decision, one command, payment executes exactly it, one version bump |
| `race/MoneyFlowReplayIT` | R10, R11, R13: pay, submit, approve, pay out; pay, submit, reject, Timer C; expire and pay late; then every message again in order and newest first: no change in any state, version, audit row, notification, outbox or inbox row, nothing dead-lettered. Removing the inbox makes it fail (the test has teeth) |
| `race/MoneyFlowRabbitIT` | the same on Postgres and RabbitMQ with the real relay and consumers: the whole outbox republished, and an approval made while the broker is paused |
| `race/PayoutDispatchRecheckIT` | R2, R12, R14: campaign unreachable at the check, 12 times; a rejection and a forged freeze command while the transfer is in flight |
| `race/ContractWiringIT` | every message a consumer handles is bound to its queue on the exchange it is published to, a queue gets only what its consumer handles, every command has exactly one executor |
| `race/InternalApiContractIT` | campaign's internal REST answers have exactly the contract's fields, read strictly into the records, with the saga's semantics (a refusal is an outcome, not an error; 404 for another brand; idempotent activation; the key is required) |
| `libs/platform` `ContractCompatibilityTest` | every event, command and internal DTO of `libs/contracts` against a frozen sample: what is written is exactly the sample (an added, removed, renamed or retyped field fails), the sample is readable strictly, a consumer built earlier ignores a later field, a consumer reads a message that predates an optional field, the envelope wire format is frozen, type and version rules |
| `services/proof` `ProofSubmissionReplayIT` | two simultaneous submits send once; replays after acceptance and after compensation; a refusal replayed after a new acceptance does not revert it |
| `payment/service/impl/CutoverHazardsIT` | see the checklist |
| `deploy/compose/e2e/race_contract_e2e.py` | the black-box subset on the compose stack |

## What EEC-55 (cancel a campaign) added

| Test | Proves |
|---|---|
| `campaign/service/impl/CancellationRulesTest` | the stage rules as a table (FR-F9.1 to F9.4): who may cancel in which status, "work started" (the Beirut date after the start date, or an accepted proof), "no proof by the last posting date", the release-authorized refusal |
| `campaign/service/impl/CampaignCancellationServiceIT` | TC-F9.1.1 to TC-F9.1.4 against a real database: no charge before acceptance; either side before work with the refund command, the warning to the canceller only, the cancellation row and audit (FR-F9.5); work started refused with a 409 and recorded for EEC-54; no proof by the deadline: full refund or one extension; idempotent retries; the refund confirmation applied once; T18 cancel half |
| `campaign/service/impl/CancellationRaceIT` | T8, T10 and T11 cancel halves, with `LockChoreography` (see the table above) |
| `campaign/service/impl/CancellationDisputeHookIT` | the hook EEC-54 fills: a gateway that opens the dispute makes the cancellation `WORK_STARTED` / `DISPUTE_OPENED` and sends no refund |
| `race/PayoutDispatchRecheckIT` (one test added) | a cancel from either side while the payout transfer is in flight is refused and the transfer completes |
| `campaign/controller/CampaignCancellationControllerTest` | routes per role, the idempotency header, the 404 and 409 answers |

## What EEC-54 (resolve a dispute) added

| Test | Proves |
|---|---|
| `race/DisputeSettlementIT` | The whole saga against a real database with the in-process bus, the demo payment provider and the simulated payout provider. **TC-F8.1.1** (reject, both sides add evidence, the admin sees it, picks 60%: 10,200 to the creator after the 1,800 fee, 8,000 refunded, decision recorded in the audit log and the campaign `COMPLETED`/`SPLIT`); **TC-F8.1.2** (cancel after work started opens the same dispute and the same freeze, no refund command); **TC-F8.1.3** (0%: full refund, escrow `REFUNDED`); **TC-F8.1.4** (a decided dispute cannot be changed by anyone; the same decision again changes nothing, one command); 100%; the fee rounded half up on the share only; EX-F8.1.2 (an admin decides with what exists); the evidence window (refused after three days and after the decision); the admin's seven days are a target, not a timer (an overdue dispute stays open, can be decided, and the payment stays frozen); who may add or read evidence; **T11** dispute half; **T14**; **T19**; **T20**; **R9** (a settle before the hold is retried, not rejected); a second different command for an escrow that has one is rejected by payment; a provider that cannot refund leaves the refund visibly `AUTHORIZED` and the dispute unsettled |
| `payment/entity/EscrowDisputeSettlementTest` | The arithmetic for any escrow and percent: the parts add up, the fee is on the share, HALF_UP; the escrow settles only from `FROZEN`, exactly once |
| `campaign/entity/DisputeTest` | The dispute's own rules: three days, seven days as a target, a decision is final, 0 to 100, settle once; the campaign's transitions (`openDispute`, `decideDispute`, `completeAfterDispute`), refused after a release authorization |
| `campaign/controller/DisputeControllerTest` | Routes per role, an admin without the second factor refused (403), the percent range (400), 404 for another party's dispute, 409 for a closed evidence window and a second decision |
| `EscrowFreezingIT`, `ReviewDecisionRaceIT`, `MoneyFlowReplayIT`, `ProofReviewServiceImplIT`, `ProofReviewServiceImplTest`, `CancellationRaceIT`, `CampaignCancellationServiceIT`, `CancellationDisputeHookIT` (changed) | They used to assert that a rejection leaves the campaign `PROOF_SUBMITTED` with no dispute and that a cancel after work started is a 409. They now assert the dispute: `DISPUTED`, one open dispute, the freeze names it, the cancel is `DISPUTE_OPENED`. Nothing was weakened or disabled: the assertions about the money, the locks, the replays and the 409s that remain (a cancel after an authorization, a cancel of a disputed campaign) are unchanged. `CancellationDisputeHookIT` keeps the 409 for a gateway that cannot take the request |
| `libs/platform` `ContractCompatibilityTest` | The frozen sample of `InternalCampaignsV1.ReleaseAuthorization` gained `disputeId` and `creatorSharePercent` (fields added only) |

**Not proven end to end.** (1) *Cancellation and removal refunds*: payment's handler for `RefundEscrowV1` is still pull request 60's
and is not on develop, so EEC-55's refund half still runs against `support/PaymentRefundStandIn`. EEC-54 does **not** use or
duplicate that handler: the dispute's refund is its own operation (`escrow_refund_operation`, `DISPUTE_REMAINDER`) executed by
`EscrowSettlementService`, wired only to `SettleDispute`. (2) *The refund of a dispute through a real provider*: only the demo
provider can return money (design Q2, Whish is collection-only); the test of a provider that cannot refund proves the refund
stays outstanding and the dispute unsettled, not a real refund. (3) *Across processes and on a real broker*: `DisputeSettlementIT`
uses the in-process bus; `race_contract_e2e.py` and `MoneyFlowRabbitIT` were not extended, and the staged `services/payment` still
has no consumers, so payment executing `SettleDispute` from its own process is not run. (4) *Removal during a dispute*: nothing to
test until EEC-57 lands.

The refund half uses `support/PaymentRefundStandIn`, which plays payment from the P2b contract (`RefundEscrowV1` in, `PaymentEscrowRefundedV1` out) because payment's refund handler is not on develop. When it is, a test can drain the bus instead.

Contracts are frozen in `libs/platform/src/test/resources/contracts` (one JSON sample per record). When a contract changes
on purpose (the rule is: add fields only; a breaking change gets a new `.v2` type), the sample changes in the same commit and
the reviewer sees it. `ContractCatalog` finds contracts by scanning, so a new record without a sample fails the build.

## On the compose stack

```sh
WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \
  docker compose -f deploy/compose/docker-compose.yml --profile payment up -d --build
python deploy/compose/e2e/race_contract_e2e.py --gateway http://localhost:8088 \
  --campaign-url http://backend:8080 --payment-url http://payment:8080 --proof-url http://proof:8080
```

The URLs are parameters: pass `--payment-url ''` for a stack without the payment container (the monolith then owns payment),
or point them at the deployments of another environment (`--exec-service` names a container in the same network from which
the internal calls are made). The script reads the contract field lists from the frozen samples, so the in-process and the
stack runs check the same contract.

Result on this branch (2026-11-29, `--profile payment`, demo gateway and simulated payouts): C1, C2, R1, R2, R3, R4 and D1
all PASS, with C2 reading the escrow from the staged `payment` container and the gateway and comparing the two answers (none,
`HELD`, `FROZEN`). Against the same stack with `--payment-url ''` and `--skip-timer-b`: C1, R1, R3, R4, D1 PASS; C2 and R2
SKIPPED by choice. R2 also showed the demo gateway returning a late payment by itself (escrow `REFUNDED`); the case accepts
`PENDING` or `REFUNDED`, never `HELD`.

**What cannot run across processes, and why.** The staged `services/payment` has no money routes, no queue consumers, no
workers and no relay (docs/Microservices-Payment.md): until the coordinated cutover every payment *action* is executed by
`backend`, whichever container the escrow *reads* come from. So with `--profile payment` the stack proves the reads and the
saga end to end, not payment executing commands from its own process. Also not possible from outside: holding a row lock or
freezing a clock (everything in `LockChoreography`, the skewed-clock Timer B and Timer C runs), making campaign
unreachable for a single call, making the payout provider die after accepting a transfer (`PayoutDispatchRecheckIT`,
`CutoverHazardsIT`) and two payment owners with their own in-memory demo checkouts and payout ledger. Those stay in-process.
When payment executes commands in its own service, `ContractWiringIT`'s "every command has exactly one executor" moves to
`services/payment` and `MoneyFlowRabbitIT` is the template for a run of the two services against one broker.

## Cutover checklist (payment changes owner)

What the tests prove (`CutoverHazardsIT`, `MoneyFlowRabbitIT`, `MoneyFlowReplayIT`):

- [x] **No double charge, no double hold.** Whichever owner confirms a charge, or both at once, the escrow is held once: one
  charge, one `ESCROW_HELD` audit row, one `payment.escrow-held`, two notifications.
- [x] **Open demo checkouts do not vanish and do not double.** A checkout only the old process knows stays `PENDING` for the
  new owner (not failed, not held). The payer's next Pay click re-registers the same reference with the new owner: same
  charge, no second one.
- [x] **Both owners must run the same provider.** An owner with another provider refuses to continue a demo attempt (409) and
  changes nothing.
- [x] **No double payout.** The new owner does nothing while the old owner's lease is live; afterwards it asks the provider
  and never sends again. A provider that remembers the key confirms it once (payout, escrow, campaign completion, one event).
- [x] **A forgetful provider never causes a second transfer.** An in-memory simulated ledger that did not travel leaves the
  operation `UNKNOWN`, flagged for review after ten questions, escrow still `HELD`.
- [x] **Campaign's escrow read through `PaymentFacade` equals payment's own read** in every state (none, `PENDING`, `HELD`,
  `FROZEN`, `RELEASED`, and the payout status).
- [x] **The hold notification is written once** however often the events repeat and however many owners reconcile.
- [x] **Messages survive a relay crash and a broker outage** and replay without effect (real broker).
- [x] **The internal REST contract and the queue wiring** campaign and payment depend on are frozen and checked.

What remains, and must be done in the rollout:

- [ ] **Drain open demo checkouts first.** A checkout paid at the old process but never confirmed there is lost to the new
  one (it stays `PENDING` until Timer B fails it). Run `SELECT provider_ref FROM payment_transaction WHERE type = 'CHARGE'
  AND status = 'PENDING' AND provider_ref LIKE 'demo:%'` until it is empty (the demo checkout lives minutes).
- [ ] **Drain payouts.** `SELECT id FROM escrow_release_operation WHERE status <> 'CONFIRMED'` must be empty, with no live
  lease, before the payout job moves. If the simulated ledger is lost mid-payout the operation needs a person (the admin
  evidence endpoint); this is the in-memory simulator's limit, not a real provider's (which is queried by operation key).
- [ ] **Set the same `WHISH_MODE` and `FLAVORS_PAYOUT_MODE` on both deployments** before traffic moves.
- [ ] **Enable the payment queue consumers and the payout and reconciliation jobs in one rollout** with the route change, and
  stop them in the monolith in the same step. Two owners are safe for charges, holds and payout dispatch (tested), but there is
  no test that runs two payment *command consumers* at once; the single-active-consumer queue makes it one by design.
- [ ] **Run `race_contract_e2e.py` and the P2b end-to-end script against the staged stack with the consumers moved**, which
  this branch cannot do (the staged service has no consumers).
- [ ] **The local notification write** (`PaymentServiceImpl.notify`) is a table write in payment's transaction, in the shared
  database. It is exactly-once today. It must move to a `payment.escrow-held` consumer in the notification service when the
  databases are split (P3); the test `theHoldNotificationIsWrittenOnceWhateverRepairsAndRedeliveriesFollow` is the one to keep.
- [ ] **Campaign's `PaymentFacade` read** works because campaign and payment share a database. It is replaced by a call to
  payment's escrow API in P3; `campaignsReadOfTheEscrow...` becomes the contract test of that call.
- [ ] **Payment executes cancellation refunds.** Campaign sends `RefundEscrow` with the reasons `CANCELLED_BEFORE_WORK` and `NO_PROOF_BY_DEADLINE` (EEC-55). The refund handler of the removal story (EEC-57) must accept these reasons too, not only `REMOVED_BY_ADMIN`, or payment answers them with `command-rejected`; until then a cancelled campaign's escrow stays `HELD` and `money_outcome` stays empty.
- [ ] **Payment executes dispute settlements** (EEC-54). The release half uses the payout worker that moves with the payout job;
  the refund half is `EscrowRefundJob`, a new job that must move with it (and not run in two places: it is idempotent per charge,
  but the demo provider's refund reference is derived from the charge, so run it once). Drain `SELECT id FROM
  escrow_refund_operation WHERE status <> 'CONFIRMED'` and `SELECT id FROM escrow_dispute_settlement WHERE settled_at IS NULL`
  before the jobs move.
- [ ] **Behaviour that does not exist yet**: everything marked "not built" above, plus the pre-dispatch "alert after 10
  tries" and the per-job advisory lock for Timers B and C.
