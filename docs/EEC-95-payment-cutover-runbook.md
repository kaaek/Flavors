# Payment cutover runbook (EEC-95 P2): payment changes owner from the monolith to `services/payment`

Who does what after the cutover: **campaign decides, payment executes**. Payment runs everything that moves or records
money: Pay, the demo checkout, the provider callback and return, the payout review route, the escrow reads on the public
URLs, the payout, refund and reconciliation jobs, the two queue consumers (`payment.commands`, `payment.events-in`) and the
outbox relay for what it writes. The monolith keeps campaign: its decisions, Timers B and C, its commands and events, and its
read of the escrow (`PaymentFacade`, `PaymentMonitoring`). One process owns each of these at any time.

## The switch

`FLAVORS_PAYMENT_EXECUTION_ENABLED` (`flavors.payment.execution.enabled`) says whether a process executes money.

| Process | Value | Where it is set |
|---|---|---|
| `payment` service | `true` | `services/payment/application.yml`, the compose service, `deploy/k8s/base/payment.yaml` |
| `backend` in the compose and Kubernetes stacks | **`false`** | `deploy/compose/docker-compose.yml`, `deploy/k8s/base/backend.yaml` |
| `backend` anywhere else (Railway, `./mvnw spring-boot:run`, every backend test but one) | unset = `true` | the single-process monolith, which is also the rollback |

With it `false` the monolith registers none of the beans that execute money (routes, command handlers, provider adapters,
payout/refund/reconciliation jobs, queue listeners; the annotation is `@ConditionalOnPaymentExecution`). What stays is what campaign reads: `PaymentFacade`, `PaymentMonitoring` and the creator payment tracking of EEC-53
(`/api/creator/payments`, which reads campaign data in-process, so the gateway and the Ingress route it to campaign and
the payment service does not serve it), with the `EscrowMapper` and the `PayoutProvider` (`PayoutConfig`) it needs. The shared source
stays where it is (`backend/src/main/java/com/flavors/payment`, compiled into both artifacts as before): the monolith's saga
and race suite runs campaign and payment in one JVM through it. Deleting those sources from the monolith waits for the
split databases (P3).

Never run two processes with the switch `true` against one broker unless a rollback is in progress. The command queues are
single-active-consumer, so only one of them would consume; both would still run the jobs.

For EEC-110, apply the backend Flyway migration V22 before starting the updated payment service. It adds the payout
authorization failure counter (zero for existing operations) and its last-alert time.

## Same provider settings on both deployments

`WHISH_MODE` and `FLAVORS_PAYOUT_MODE` must be **identical** on `backend` and `payment`, and `FLAVORS_APP_BASE_URL` too. An
owner with another provider refuses to continue a payment the other one started (`CutoverHazardsIT`: 409, nothing changes),
and the in-memory demo checkout and simulated payout ledger do not travel between processes.

| Where | How they are kept equal |
|---|---|
| compose | both services read `${WHISH_MODE:-mock}`, `${FLAVORS_PAYOUT_MODE:-disabled}`, `${FLAVORS_APP_BASE_URL:-http://localhost:5173}` from the shell that runs `docker compose` |
| Kubernetes | `WHISH_MODE` and `FLAVORS_PAYOUT_MODE` come from the shared ConfigMap `flavors-config` (`deploy/k8s/base/configmap.yaml`); `FLAVORS_APP_BASE_URL` is set the same on both Deployments; the Whish credentials are optional Secret keys (`whish-base-url`, `whish-channel`, `whish-secret`, `whish-website-url`) read by `payment` |

The payment service's own default for `WHISH_MODE` is `disabled` (fail closed), the monolith's is `mock`. Always set it
explicitly. Production runs `disabled` until the merchant account is ready (EEC-98).

## 1. Drain (run on the monolith's database, the shared one until P3)

Nothing may be in flight when ownership changes. Each query must return **no rows**. If one does not, wait (they empty by
themselves while the old owner is still running) or resolve it as described.

```sql
-- 1. Open demo checkouts. The demo checkout lives in memory in the process that opened it and lives minutes.
--    A payer who paid at the old process but was never confirmed there is lost to the new owner (the charge stays PENDING
--    until Timer B fails it). Real Whish charges are not affected: the provider is asked by reference.
SELECT t.id, t.provider_ref, t.created_at
FROM payment_transaction t
WHERE t.type = 'CHARGE' AND t.status = 'PENDING' AND t.provider_ref LIKE 'demo:%';

-- 2. Release (payout) operations not confirmed yet, and any live payout lease (a transfer may be in flight).
SELECT id, escrow_id, status, lease_until, dispatch_attempts, query_attempts, needs_review_at
FROM escrow_release_operation
WHERE status <> 'CONFIRMED' OR lease_until > now();

-- 3. Refund operations of all reasons awaiting confirmation.
SELECT id, escrow_id, charge_transaction_id, reason, status, attempts, last_error_code, next_attempt_at
FROM escrow_refund_operation
WHERE status <> 'CONFIRMED';

-- 4. Dispute settlements that are not finished (the payout half and the refund half both confirmed).
SELECT id, escrow_id, dispute_id, creator_share_percent, decided_at
FROM escrow_dispute_settlement
WHERE settled_at IS NULL;

-- 5. Messages that are written but not on the broker yet (campaign's commands and payment's events).
SELECT count(*) AS unpublished FROM outbox WHERE published_at IS NULL;
```

Also check the broker: `payment.commands` and `payment.events-in` must have **0 ready and 0 unacked** messages and
nothing may sit in a `*.dlq` queue (`rabbitmqctl list_queues name messages_ready messages_unacknowledged`). A dead letter is
a command payment rejected or could not apply: read it before moving on.

Two cases need a person, both existing behaviour:

* An `UNKNOWN` release operation flagged `needs_review_at` (the in-memory simulator lost its ledger mid-payout): record
  the evidence with `POST /api/admin/payouts/{id}/review-evidence` (admin with the second factor). This is the simulator's
  limit, not a real provider's, which is queried by operation key.
* A `SUBMITTED` operation whose transfer the provider has not confirmed: leave it. The new owner asks the provider by key
  and never sends again.

## 2. Cut over (the order matters: never two payment consumers)

Compose (`deploy/compose`), the stack is already built from this branch:

1. Pause the monolith's money jobs so nothing starts while you drain:
   `FLAVORS_PAYOUT_PROCESSING_CRON=- FLAVORS_PAYMENT_RECONCILIATION_CRON=-` on `backend` (restart it).
   Timers B and C are campaign's and keep running.
2. Run the drain queries above until they are empty.
3. Restart `backend` with `FLAVORS_PAYMENT_EXECUTION_ENABLED=false` (and without the two crons above). It no longer consumes
   `payment.commands` or `payment.events-in`. **Check:** `docker compose exec rabbitmq rabbitmqctl list_queues name consumers`
   shows 0 consumers on both (the queues still exist, with their messages, if payment is not up yet).
4. Start `payment` (`docker compose up -d payment`), then point the gateway at it: `set $up_payment "payment:8080";` in
   `deploy/gateway/nginx.conf` and `docker compose exec gateway nginx -s reload`. (The checked-in file already says so.)
5. **Check:** exactly one consumer on each payment queue, and `payment` is the one:
   `rabbitmqctl list_queues name consumers` shows `payment.commands 1` and `payment.events-in 1`; `GET /api/public/payments/callback?externalId=demo:none`
   through the gateway answers 200 from `payment` (the access log line of the gateway names `payment:8080`); the same GET sent
   straight to `backend:8080` answers 404.
6. Run `deploy/compose/e2e/race_contract_e2e.py` and `deploy/compose/e2e/money_flow_e2e.py` (see
   [EEC-95-race-tests.md](EEC-95-race-tests.md), "On the compose stack").

Kubernetes (`deploy/k8s`): the manifests describe the **end state**, so apply them in two steps instead of one
`kubectl apply -k`, or the old and the new owner overlap for a while:

1. `kubectl -n flavors scale deploy/payment --replicas=0` if it is running, then
   `kubectl -n flavors set env deploy/backend FLAVORS_PAYOUT_PROCESSING_CRON=- FLAVORS_PAYMENT_RECONCILIATION_CRON=-`
   and wait for the rollout. Run the drain queries.
2. `kubectl -n flavors set env deploy/backend FLAVORS_PAYMENT_EXECUTION_ENABLED=false FLAVORS_PAYOUT_PROCESSING_CRON- FLAVORS_PAYMENT_RECONCILIATION_CRON-`
   and wait: `kubectl -n flavors rollout status deploy/backend`. The old pod is gone when it returns. Check 0 consumers
   as above.
3. `kubectl apply -k deploy/k8s/minikube` (or your overlay): `payment` goes to one replica, the `payment` Service now selects
   `payment` (it selected `backend` while staged; the `payment-staging` Service is gone), and the Ingress, which already
   named the `payment` Service, reaches it. `kubectl -n flavors rollout status deploy/payment`, then the same checks.

**Queues.** `payment.commands`, `payment.events-in` and their retry and dead-letter queues are declared by whoever consumes
them, which is now the payment service, at its startup. In an existing environment they are durable and already there (the
monolith declared them before), so campaign's commands wait in them across the switch. In an environment where payment has
never run, start `payment` before campaign sends anything: a command published to an exchange with no queue bound is dropped
by the broker (and nothing exists to send before the first payment).

Between steps 3 and 4 (compose) or 2 and 3 (Kubernetes) payers get an error from the payment routes for a few seconds and
campaign's commands wait, durable, in `payment.commands`. Nothing is lost: the queue is quorum, single-active-consumer, and
every command is applied once (inbox) and in order (campaign version).

## 3. Rollback

Before retiring this procedure (EEC-109), verify the standalone payment rollout on Minikube using the route and queue
checks in section 2. Check whether any deployment still needs monolith payment execution or this rollback procedure.
The checked-in Railway workflow deploys a single app, so verify that deployment separately.

Same drain and the same order, the other way: pause the jobs on `payment` (set the two crons to `-`) and drain; stop
`payment` (`scale --replicas=0` / `docker compose stop payment`); on `backend` set `FLAVORS_PAYMENT_EXECUTION_ENABLED=true`
(or unset it); point `up_payment` / the `payment` Service selector back at `backend`; verify one consumer on each queue and
that `payment` is not it. The open demo checkouts of the new owner are lost the same way as in section 1.

## 4. What the repository checks for you

| Check | Where |
|---|---|
| The service registers every money route, job, handler, consumer and the relay; every command has exactly one executor; each message a consumer handles is bound; a queue gets only what its consumer handles | `services/payment` `PaymentCutoverWiringIT` |
| The monolith configured as in the stacks registers none of them, has no payment queue or consumer, still has the relay and campaign's reads, and answers 404 on every payment route | `backend` `race/PaymentCutoverBackendIT` |
| The service as a process on Postgres and RabbitMQ: payment executes `AuthorizeRelease`, `FreezeEscrow`, `SettleDispute` and a `RefundEscrow` of each of `CANCELLED_BEFORE_WORK`, `NO_PROOF_BY_DEADLINE`, `REMOVED_BY_ADMIN`; rejects an unknown reason; one consumer per queue; a replayed outbox changes nothing; no dead letters | `services/payment` `PaymentCutoverRabbitIT` |
| Both stacks' black-box run, including one consumer per payment queue and the monolith's 404s | `deploy/compose/e2e/race_contract_e2e.py` (case X1) |
| Both deployments read the same provider settings | this page, section "Same provider settings" |

## EEC-108 refund deployment

Apply backend Flyway V20 before starting the updated payment service. Drain the old owner's commands and refund job
before changing owners. V20 adds nullable correlation metadata to existing operations. Historical refunds remain in
the transaction ledger, and authorized dispute operations retain their original keys and status.

Keep one payment owner with `FLAVORS_PAYMENT_EXECUTION_ENABLED=false` on deployed backend instances. Confirm
one active consumer on each payment queue. An unconfirmed demo operation can resume with the same simulated receipt.
A checkout paid before the demo process stopped still needs a provider answer if payment did not verify it in time.
Whish and other unsupported providers require operator review. Their operations stay authorized, so query 3 will
continue to list them. Keep them visible until authoritative provider evidence can be processed through a supported
refund workflow.

## EEC-107 hold notification deployment

Payment stops writing the "payment held" notifications; the notification service writes them from
`payment.escrow-held`, which now also routes to `notification.events-in`. The new notification service handles that
event and keeps its campaign copy (`notification_campaign`) current; an older one has no handler for it (it
dead-letters it) and acknowledges `campaign.status-changed` without updating the copy. So no older notification
instance may run once backend has applied V21:

1. Stop the notification service and wait until `notification.events-in` has no consumer
   (`kubectl scale deployment/notification --replicas=0`, or `docker compose stop notification`;
   `rabbitmqctl list_queues name consumers`). Its events wait in the queue: notifications are late, not lost.
2. Deploy backend first and verify that Flyway has successfully applied V21 before enabling any updated payment writer. An older payment may still hold escrows meanwhile: it writes their notifications itself, and the new consumer writes no more for a campaign that already has them.
3. Deploy the updated payment service, then start the new notification service and let notification.events-in drain.
4. Check that nothing sits in `notification.events-in.dlq`, and that every held escrow is notified:

```sql
SELECT e.id FROM escrow_payment e
WHERE e.held_at IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM notification_escrow_held h WHERE h.escrow_id = e.id)
  AND NOT EXISTS (SELECT 1 FROM notification n WHERE n.campaign_id = e.campaign_id AND n.type = 'ESCROW_HELD');
```

A fresh `docker compose up` needs none of this: there is no older instance, and notification starts after backend.

If an older notification instance did run after V21, first bring the copy up to date (the V21 bootstrap again; it never
overwrites a newer row):

```sql
INSERT INTO notification_campaign (campaign_id, brand_id, creator_id, name, campaign_version)
SELECT id, brand_id, creator_id, name, state_version FROM campaign
ON CONFLICT (campaign_id) DO UPDATE SET brand_id = EXCLUDED.brand_id, creator_id = EXCLUDED.creator_id,
    name = EXCLUDED.name, campaign_version = EXCLUDED.campaign_version
WHERE notification_campaign.campaign_version < EXCLUDED.campaign_version;
```

then republish the holds it dead-lettered from the outbox (`UPDATE outbox SET published_at = NULL WHERE type =
'payment.escrow-held' AND created_at >= <V21's installed_on>`): every consumer ignores a hold it has already handled, so
the replay only writes the missing notifications. Inspect `notification.events-in.dlq` and verify that the replay successfully recovered the affected hold events. Remove only confirmed recovered messages using a controlled recovery procedure. Preserve unrelated or unresolved dead-lettered events for investigation; never purge the entire queue unconditionally.

## Not done here (follow-ups)

* Campaign's `PaymentFacade` escrow read and `PaymentMonitoring` still read payment's tables (shared database). They become
  calls to payment's API in P3 (`campaignsReadOfTheEscrow...` is the test to turn into the contract test).
* Per-service databases and a limited database role for payment (P3). Until then the payment service connects to the
  monolith's database as the monolith's user.
* Deleting the payment executors' sources from `backend` (they are gated off, not deleted; the in-process saga suite needs them).
