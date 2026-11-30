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
| Payment service (cutover wiring, the service on Postgres and RabbitMQ) | `cd libs && ./mvnw install -DskipTests && cd ../services/payment && ./mvnw verify` | Docker (Postgres and RabbitMQ) |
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
| T11 after authorization, cancel, dispute or removal gives 409 and no command | yes | **partial**: the decisions that exist (approve, reject, corrections) are refused after authorization, also while the transfer is in flight. **Cancel (EEC-55) passes**: refused with 409 and no command or event after an approval or Timer C authorization, for the brand and for the creator, after completion, and while the payout transfer is in flight (the transfer is recorded and the campaign completes). **Dispute (EEC-54) passes**: after an authorization neither a rejection nor a cancel opens a dispute (409, no dispute row, no command, no event, no version bump). Removal (EEC-57, pull request 60, now on develop): its `removable` switch answers false for `DISPUTED`, and payment refuses a removal refund while the escrow is reserved for a dispute (`ESCROW_RESERVED_FOR_DISPUTE`, `race/DisputeSettlementIT`); rows T23 and T24 below were not re-run against it in the cutover change | P2b `ReleaseSagaIT`, `EscrowFreezingIT`; P2c `race/PayoutDispatchRecheckIT`; EEC-55 `CancellationRaceIT`, `PayoutDispatchRecheckIT`; EEC-54 `race/DisputeSettlementIT` |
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
| T25 cancel before work, full refund | no | **pass** (EEC-55 and EEC-57, pull request 60): campaign side as before (`CANCELLED`, `FULL_REFUND`, warning to the canceller only, `RefundEscrow(CANCELLED_BEFORE_WORK)` with the whole escrow and the new version, `money_outcome = REFUNDED` when `payment.escrow-refunded` arrives), and **payment's own handler executes it**: the test drains the bus into `EscrowRefundServiceImpl` (escrow `REFUNDED`, one `REFUND` transaction, one `payment.escrow-refunded` with the reason, a replay of the command changes nothing). The same for `NO_PROOF_BY_DEADLINE`, and for `REMOVED_BY_ADMIN` (`AdminRemovalRefundSagaIT`). On a real broker, with payment as its own process, for all three reasons and an unknown one (rejected, escrow stays `HELD`): `services/payment` `PaymentCutoverRabbitIT` | EEC-55 `CampaignCancellationServiceIT` (`assertRefundAndReplay`); EEC-57 `payment/service/impl/AdminRemovalRefundSagaIT`, `EscrowRefundServiceImplTest`; cutover `PaymentCutoverRabbitIT` |
| T26 `money_outcome` set after a refund or split | no | **partial**: `RELEASED`, and `REFUNDED` after a cancellation (EEC-55, once, replay-safe, a wrong amount or an uncancelled campaign is parked). `REFUNDED` after an admin removal is EEC-57's. After a dispute (EEC-54) `money_outcome` is `SPLIT` (1 to 99%), `RELEASED` (100%) or `REFUNDED` (0%), set once when payment reports the settlement | P2b `CampaignEventHandlersIT`; EEC-55 `CampaignCancellationServiceIT`; EEC-54 `race/DisputeSettlementIT` |
| T27 nightly cross-check of campaign and escrow | no | **not built** (no job, no admin alert) | none |
| T28 broker down, outbox drains in order | no | **pass** | P2b `libs/platform` `MessagingIT`; P2c `MoneyFlowRabbitIT` (an approval while the broker is paused), stack case R4 |

Result: T1 to T22 hold wherever the code they test exists. Disputes and settlement (EEC-54) are built, so T10, T14, T18, T19,
T20 and T21 pass in full and T11 passes for cancel and dispute. What is left among the release blockers: the refund-operation clause of T1, T4, T6 and T8, which waits for refunds of charges
that never entered escrow (`NOT_HELD_RETURN`; the cancellation and removal refunds are built and pass, T25).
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

**Not proven end to end.** (1) *The refund of a dispute through a real provider*: only the demo provider can return money (design
Q2, Whish is collection-only), so the test of a provider that cannot refund proves the refund stays outstanding and the dispute
unsettled, not a real refund. (2) *Removal during a dispute*, the campaign half (T23, T24, above). The two items this section used to
list as open are closed by the payment cutover: payment's refund handler (pull request 60) is on develop and the cancellation
tests drain the bus into it (the `PaymentRefundStandIn` test stand-in no longer exists), and the commands now run across
processes (`PaymentCutoverRabbitIT`, `race_contract_e2e.py`, below).

Contracts are frozen in `libs/platform/src/test/resources/contracts` (one JSON sample per record). When a contract changes
on purpose (the rule is: add fields only; a breaking change gets a new `.v2` type), the sample changes in the same commit and
the reviewer sees it. `ContractCatalog` finds contracts by scanning, so a new record without a sample fails the build.

## On the compose stack

```sh
WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \
  docker compose -f deploy/compose/docker-compose.yml --profile payment up -d --build
python deploy/compose/e2e/race_contract_e2e.py --gateway http://localhost:8088 \
  --campaign-url http://backend:8080 --payment-url http://payment:8080 --proof-url http://proof:8080
python deploy/compose/e2e/money_flow_e2e.py --gateway http://localhost:8088
```

Since the payment cutover `payment` is part of the default stack (`--profile payment` is still accepted), the gateway routes the
public payment URLs to it, and `backend` runs with `FLAVORS_PAYMENT_EXECUTION_ENABLED=false`. The URLs are parameters: pass
`--payment-url ''` for a stack where the monolith owns payment (the rollback, or a stack from before the cutover; X1 is then
skipped), or point them at the deployments of another environment (`--exec-service` names a container in the same network from
which the internal calls are made). The script reads the contract field lists from the frozen samples, so the in-process and the
stack runs check the same contract.

**Result on this branch (2026-11-30, payment owning every money action, demo gateway and simulated payouts):**
`race_contract_e2e.py`: C1, C2, X1, R1, R2, R3, R4 and D1 all **PASS**. X1 is new: the monolith answers 404 on the payment routes,
and `rabbitmqctl list_queues name consumers` shows exactly one consumer on `payment.commands` and on `payment.events-in`. R1 (eight
concurrent callbacks hold once), R2 (Timer B in the monolith closes the attempt through a command that payment executes, and the
late payment is recorded, not held), R3 (the whole outbox replayed after a full saga changes nothing, no dead letters) and R4
(the broker paused while the brand approves; the approval completes afterwards) all cross the two processes. `money_flow_e2e.py`:
both flows **PASS** (pay, hold, proof, approve, release authorized by payment's consumer, payout confirmed by payment's job,
campaign `COMPLETED`; and pay, proof, reject, escrow `FROZEN` by payment's consumer). During the run the monolith's log has no line
from a payment executor and payment's has the hold, the payout and the late-payment refusal; the dead-letter queues stayed empty. (The images of this run were packaged from jars built on the host with the Dockerfiles' own
Maven commands, because Maven inside `docker build` downloaded at about 10 kB/s on the machine that made the run; the Dockerfiles are
unchanged.)

Two things the run found, both in the scripts and not in the code: `money_flow_e2e.py` still asserted the campaign stays
`PROOF_SUBMITTED` after a rejection (the behaviour before EEC-54; a rejection now opens the dispute and the campaign is `DISPUTED`),
so its assertion was updated to the dispute (campaign `DISPUTED`, one `OPEN` dispute of origin `REJECTION`, the escrow `FROZEN`,
no release operation), and `race_contract_e2e.py` C2 now compares the gateway with payment's own address (both are the payment
service, the monolith serves no escrow read). Nothing in a Java test was loosened.

**What still cannot run across processes, and why.** Holding a row lock or freezing a clock (everything in `LockChoreography`, the
skewed-clock Timer B and Timer C runs), making campaign unreachable for a single call, making the payout provider die after
accepting a transfer (`PayoutDispatchRecheckIT`, `CutoverHazardsIT`) and two payment owners with their own in-memory demo checkouts
and payout ledger stay in-process: they need the single JVM that runs campaign and payment together, which the monolith's suite still
does with the payment switch on. The cross-process counterpart that does not need the monolith is `services/payment`
`PaymentCutoverRabbitIT` (payment as its own process on Postgres and RabbitMQ with campaign played over the contracts).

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

Done by the payment cutover change (the payment service owns payment; see [the runbook](EEC-95-payment-cutover-runbook.md)):

- [x] **Set the same `WHISH_MODE` and `FLAVORS_PAYOUT_MODE` on both deployments.** Compose reads one shell variable for both;
  Kubernetes reads them from the shared ConfigMap (`FLAVORS_APP_BASE_URL` is set the same on both Deployments). Documented in
  the runbook and in docs/Microservices-Payment.md.
- [x] **Enable the payment queue consumers and the payout, refund and reconciliation jobs in one rollout with the route change,
  and stop them in the monolith in the same step.** One switch, `FLAVORS_PAYMENT_EXECUTION_ENABLED`: the service has it on, the
  monolith in the stacks off, and the gateway, the Ingress and the compose file change in the same commit. The monolith
  registers none of the money beans with it off (`race/PaymentCutoverBackendIT`); the service registers all of them and every
  command has exactly one executor (`PaymentCutoverWiringIT`, which took over `ContractWiringIT`'s check); the broker shows one
  consumer per payment queue (`PaymentCutoverRabbitIT`, `race_contract_e2e.py` case X1). The queues are single-active-consumer
  by design; no test runs two payment command consumers at once and none may be added.
- [x] **Run `race_contract_e2e.py` and the P2b end-to-end script against the stack with the consumers moved.** Result below.
- [x] **Payment executes cancellation refunds.** Checked against the code on develop, not against this page's old text: the
  refund handler of the removal story (EEC-57, pull request 60) accepts `CANCELLED_BEFORE_WORK`, `NO_PROOF_BY_DEADLINE` and
  `REMOVED_BY_ADMIN` (`EscrowRefundServiceImpl.REFUND_REASONS`) and rejects every other reason with
  `command-rejected(UNSUPPORTED_REFUND_REASON)`. The cancellation tests drain the bus into it (`CampaignCancellationServiceIT`),
  and `PaymentCutoverRabbitIT` does it across the broker for all three reasons. `support/PaymentRefundStandIn` no longer exists.
- [x] **Payment executes dispute settlements** (EEC-54). `SettleDispute` is consumed by the service, the payout half runs in its
  payout job and the refund half in `EscrowRefundJob`, which moved with it and runs in one place only
  (`PaymentCutoverRabbitIT.aFreezeAndAZeroPercentSettlementAreExecutedAndTheRefundJobReturnsTheMoney`).

To do at every rollout (an operator step, with the exact SQL in the runbook; the boxes are for the rollout record, not for this change):

- [ ] **Drain open demo checkouts first.** A checkout paid at the old process but never confirmed there is lost to the new one (it
  stays `PENDING` until Timer B fails it).
- [ ] **Drain payouts.** No `escrow_release_operation` that is not `CONFIRMED`, and no live lease, before the payout job moves.
  If the simulated ledger is lost mid-payout the operation needs a person (the admin evidence endpoint); this is the in-memory
  simulator's limit, not a real provider's (which is queried by operation key).
- [ ] **Drain refunds and dispute settlements.** No `escrow_refund_operation` that is not `CONFIRMED` and no
  `escrow_dispute_settlement` with `settled_at IS NULL` before the jobs move.

Still open (not part of the cutover):

- [ ] **The local notification write** (`PaymentServiceImpl.notify`) is a table write in payment's transaction, in the shared
  database. It is exactly-once today. It must move to a `payment.escrow-held` consumer in the notification service when the
  databases are split (P3); the test `theHoldNotificationIsWrittenOnceWhateverRepairsAndRedeliveriesFollow` is the one to keep.
- [ ] **Campaign's `PaymentFacade` read** works because campaign and payment share a database. It is replaced by a call to
  payment's escrow API in P3; `campaignsReadOfTheEscrow...` becomes the contract test of that call.
- [ ] **Behaviour that does not exist yet**: everything marked "not built" above, plus the pre-dispatch "alert after 10
  tries" and the per-job advisory lock for Timers B and C. The cancellation and removal refunds still run inside the command
  handler (they are not `escrow_refund_operation` rows yet).
