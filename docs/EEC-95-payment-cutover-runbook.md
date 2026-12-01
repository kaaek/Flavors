# Payment deployment runbook (EEC-95 P2 and EEC-109)

Who does what after the cutover: **campaign decides, payment executes**. Payment runs everything that moves or records
money: Pay, the demo checkout, the provider callback and return, the payout review route, the escrow reads on the public
URLs, the payout, refund and reconciliation jobs, the two queue consumers (`payment.commands`, `payment.events-in`) and the
outbox relay for what it writes. Campaign keeps its decisions, Timers B and C, its commands and events, and its
read of the escrow (`PaymentFacade`, `PaymentMonitoring`). One process owns each of these at any time.

## Deployment ownership

`services/payment` is the sole owner of execution. The campaign artifact contains campaign decisions, shared-schema
migrations and read APIs, including creator payment tracking and admin monitoring. Deploy payment wherever those money
flows are required.

Campaign Flyway applies V22 before the EEC-110 payment version starts. V22 adds the payout authorization failure
counter (zero for existing operations) and its last-alert time. The campaign consistency check and Timer B and C
locks run in campaign.

`WHISH_MODE`, the Whish credentials and `FLAVORS_APP_BASE_URL` configure payment. Keep `FLAVORS_PAYOUT_MODE` consistent
on payment and campaign so the creator payment read API reports the configured payout capability. Compose reads the
same shell variable for both. Kubernetes reads it from the shared ConfigMap.

## 1. Drain (run on the monolith's database, the shared one until P3)

Nothing may be in flight when ownership changes. The first four queries must return **no rows** and the outbox count must be **zero**. If one does not, wait (they empty by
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

## 2. Roll out and verify

1. For a change of payment owner, pause the old executor's payout and reconciliation jobs using
   `FLAVORS_PAYOUT_PROCESSING_CRON=-` and `FLAVORS_PAYMENT_RECONCILIATION_CRON=-`, and run the drain checks.
   Stop the old executor and wait for zero consumers on both payment queues before starting the replacement.
2. Deploy campaign and verify Flyway finished before starting payment. On Compose, use
   `docker compose -f deploy/compose/docker-compose.yml up -d`. On Kubernetes, apply the environment overlay and
   wait for `kubectl -n flavors rollout status deploy/payment`. The gateway and the Ingress route payment URLs to
   the payment Service.
3. Verify one consumer on each of `payment.commands` and `payment.events-in` with
   `rabbitmqctl list_queues name consumers`. With the demo gateway, the callback
   `GET /api/public/payments/callback?externalId=demo:none` returns 200 through the gateway or Ingress and 404 on campaign.
4. Run the money-flow and race suites in [EEC-95-race-tests.md](EEC-95-race-tests.md).

Payment declares its queues at startup. Existing queues are durable across restarts. On an empty broker, start payment
before accepting campaign actions that publish commands. The broker drops commands for which no queue is bound.

Recover a failed rollout by redeploying a compatible standalone payment image with the same provider settings. The
in-memory demo checkout and simulated payout ledger belong to their originating process. Use the drain checks and
manual evidence route above when those simulated operations are outstanding.

## 3. What the repository checks for you

| Check | Where |
|---|---|
| The service registers every money route, job, handler, consumer and the relay; every command has exactly one executor; each message a consumer handles is bound; a queue gets only what its consumer handles | `services/payment` `PaymentCutoverWiringIT` |
| The campaign has no payment executor classes, has no payment queue or consumer, still has the relay and campaign's reads, and answers 404 on every payment route | `services/campaign` `race/PaymentCutoverBackendIT` |
| The service as a process on Postgres and RabbitMQ: payment executes `AuthorizeRelease`, `FreezeEscrow`, `SettleDispute` and a `RefundEscrow` of each of `CANCELLED_BEFORE_WORK`, `NO_PROOF_BY_DEADLINE`, `REMOVED_BY_ADMIN`; rejects an unknown reason; one consumer per queue; a replayed outbox changes nothing; no dead letters | `services/payment` `PaymentCutoverRabbitIT` |
| Both stacks' black-box run, including one consumer per payment queue and campaign's 404s | `deploy/compose/e2e/race_contract_e2e.py` (case X1) |

## EEC-108 refund deployment

Apply campaign Flyway V20 before starting the updated payment service. Drain the old owner's commands and refund job
before changing owners. V20 adds nullable correlation metadata to existing operations. Historical refunds remain in
the transaction ledger, and authorized dispute operations retain their original keys and status.

Confirm one active consumer on each payment queue. An unconfirmed demo operation can resume with the same simulated receipt.
A checkout paid before the demo process stopped still needs a provider answer if payment did not verify it in time.
Whish and other unsupported providers require operator review. Their operations stay authorized, so query 3 will
continue to list them. Keep them visible until authoritative provider evidence can be processed through a supported
refund workflow.

## EEC-107 hold notification deployment

Payment stops writing the "payment held" notifications; the notification service writes them from
`payment.escrow-held`, which now also routes to `notification.events-in`. The new notification service handles that
event and keeps its campaign copy (`notification_campaign`) current; an older one has no handler for it (it
dead-letters it) and acknowledges `campaign.status-changed` without updating the copy. So no older notification
instance may run once campaign has applied V21:

1. Stop the notification service and wait until `notification.events-in` has no consumer
   (`kubectl scale deployment/notification --replicas=0`, or `docker compose stop notification`;
   `rabbitmqctl list_queues name consumers`). Its events wait in the queue: notifications are late, not lost.
2. Deploy campaign first and verify that Flyway has successfully applied V21 before enabling any updated payment writer. An older payment may still hold escrows meanwhile: it writes their notifications itself, and the new consumer writes no more for a campaign that already has them.
3. Deploy the updated payment service, then start the new notification service and let notification.events-in drain.
4. Check that nothing sits in `notification.events-in.dlq`, and that every held escrow is notified:

```sql
SELECT e.id FROM escrow_payment e
WHERE e.held_at IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM notification_escrow_held h WHERE h.escrow_id = e.id)
  AND NOT EXISTS (SELECT 1 FROM notification n WHERE n.campaign_id = e.campaign_id AND n.type = 'ESCROW_HELD');
```

A fresh `docker compose up` needs none of this: there is no older instance, and notification starts after campaign.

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
