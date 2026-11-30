# Payment service (EEC-104 staging, EEC-95 P2 cutover)

`services/payment` is the owner of everything that moves or records money. Since the cutover it executes, from its own
process, what the monolith (`backend`) used to execute: the Pay, demo checkout, provider callback and return routes, the
payout review route, the escrow reads on the public URLs, the payout job, the reconciliation job and the refund job
(`EscrowRefundJob`), the payment queue consumers (`payment.commands`: `AuthorizeRelease`, `FreezeEscrow`,
`ClosePaymentWindow`, `RefundEscrow`, `SettleDispute`; `payment.events-in`: `campaign.activated`) and the outbox relay for
what payment writes. **Campaign decides, payment executes**: campaign keeps its lifecycle, Timers B and C, its commands and
events, and its read of the escrow.

[The cutover runbook](EEC-95-payment-cutover-runbook.md) has the drain queries (with the exact SQL), the order of the steps,
the checks and the rollback. [The race tests page](EEC-95-race-tests.md) says which test proves which race and has the
cutover checklist and the result of the stack run.

## Who runs what

| Component | `payment` service | `backend` (monolith) in the compose and Kubernetes stacks |
|---|---|---|
| Public URLs: pay (`/api/brand/campaigns/{id}/payment`), escrow reads (`/api/{brand,creator,admin}/campaigns/{id}/escrow`), provider callback, return and demo checkout (`/api/public/payments/**`), payout review (`/api/admin/payouts/**`) | serves them (the gateway and the Ingress route here) | none: 404 |
| Provider adapters (Whish, demo, mock, disabled) and the payout provider | yes | none (only the `PayoutProvider` object that the read side asks whether payouts are available, see the creator payment tracking below) |
| Jobs: payout, refund, reconciliation | yes | none |
| Queue consumers `payment.commands`, `payment.events-in` | yes (one consumer per queue) | none |
| Outbox relay | yes, for what payment writes | yes, for campaign's own commands and events (the table is shared until P3; one Postgres advisory lock lets one relay publish at a time, oldest row first) |
| Campaign lifecycle, Timer B (`PaymentDeadlineExpirationJob`), Timer C, its commands and the consumers of payment's events | no | yes |
| `PaymentFacade` and `PaymentMonitoring` (campaign's reads of the escrow, shared tables) | not used | yes, as before |
| Creator payment tracking (EEC-53, `/api/creator/payments`, `CreatorPaymentController` and `CreatorPaymentReadService`) | **no**: it reads campaign data in-process (`CreatorPaymentCampaigns`), which the service cannot do yet | yes, whatever the switch says; the gateway and the Ingress route it to campaign. It needs `EscrowMapper` and the `PayoutProvider` of `PayoutConfig`, which therefore stay in the monolith (they execute nothing) |

The switch is `FLAVORS_PAYMENT_EXECUTION_ENABLED` (`flavors.payment.execution.enabled`). The service has it `true`, the
monolith in the stacks `false`. Unset it is `true`, so a single-process monolith (Railway, `./mvnw spring-boot:run`, the
saga tests) still executes payment itself. The payment sources are still one tree, `backend/src/main/java/com/flavors/payment`,
compiled into both artifacts (`services/payment/pom.xml` copies them, so there is no second checked-in copy); the monolith's
beans are switched off with `@ConditionalOnPaymentExecution`, and the service lists the beans it runs in
`PaymentApplication`. Both builds use the same domain code, the same response mapper, payout configuration, JWT role
rules and exception answers, and the same provider settings (below).

## Configuration

The service validates the shared PostgreSQL schema (Flyway is off, migrations stay in `backend`; the integration tests apply
them to a disposable database). It talks to campaign through campaign's published internal REST contract
(`RestCampaignFacade`: payability, activation, release authorization, proof context) with `FLAVORS_CAMPAIGN_URL` and
`FLAVORS_INTERNAL_KEY`; campaign unavailability yields a retryable 503 and payment writes nothing.

| Variable | Meaning | Must be equal on `backend` and `payment` |
|---|---|---|
| `WHISH_MODE` | `mock`, `demo`, `sandbox`, `live` or `disabled`. The service's default is `disabled` (fail closed), the monolith's `mock`: always set it | **yes** |
| `FLAVORS_PAYOUT_MODE` | `disabled` (default) or `simulated` (needs the `dev`, `test` or `staging` profile) | **yes** |
| `FLAVORS_APP_BASE_URL` | where the payer is sent back; the demo checkout builds its URL from it | **yes** |
| `WHISH_BASE_URL`, `WHISH_CHANNEL`, `WHISH_SECRET`, `WHISH_WEBSITE_URL` | Whish credentials, `sandbox` or `live` only | payment only (the monolith does not execute) |
| `FLAVORS_PAYMENT_EXECUTION_ENABLED` | the switch above | `true` on payment, `false` on the monolith |
| `FLAVORS_OUTBOX_RELAY_ENABLED` | payment's outbox relay (default `true`) | n/a |
| `FLAVORS_PAYOUT_PROCESSING_CRON`, `FLAVORS_PAYMENT_RECONCILIATION_CRON` | the job schedules; `-` pauses them (used while draining) | n/a |

**Why equal.** An owner with another provider refuses to continue a payment the other one started (409, nothing changes:
`CutoverHazardsIT`), and the in-memory demo checkout and the simulated payout ledger live in one process. In compose both
services read the same shell variables; in Kubernetes `WHISH_MODE` and `FLAVORS_PAYOUT_MODE` come from the shared ConfigMap
`flavors-config`. After the cutover the monolith ignores them (it executes nothing); they stay equal so that a rollback is
one switch.

## Run the stack locally

```sh
WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \
  docker compose -f deploy/compose/docker-compose.yml up -d --build      # payment is part of the default stack
python deploy/compose/e2e/money_flow_e2e.py
python deploy/compose/e2e/race_contract_e2e.py
```

The gateway (`deploy/gateway/nginx.conf`, `set $up_payment "payment:8080";`) sends the public payment URLs to the service;
the frontend's URLs did not change. `--profile payment` is still accepted. No host port is published for the service; its
health checks poll `/actuator/health/liveness` and `/actuator/health/readiness`.

In Minikube, build `flavors/payment:dev` from `services/payment/Dockerfile` at the repository root and apply
`deploy/k8s/minikube`: the `payment` Deployment runs one replica (the queues are single-active-consumer and the jobs hold
leases, so a second replica adds nothing) and the `payment` Service, which the Ingress names, selects it. Follow the
runbook's order when you cut a live cluster over.

## Where the tests are

* `services/payment`: `PaymentStagingIT` (escrow reads and ownership; the money routes behind the monolith's role rules),
  `PaymentDemoIT` (demo checkout), `PaymentCutoverWiringIT` (everything is registered; every command has exactly one
  executor), `PaymentCutoverRabbitIT` (the service on Postgres and RabbitMQ: commands in, events out, replays),
  `RestCampaignFacadeTest`.
* `backend`: the whole saga and race suite (T1 to T22) runs campaign and payment in one JVM with the switch unset;
  `PaymentCutoverBackendIT` runs the monolith as it is deployed in the stacks (switch off).
* `deploy/compose/e2e`: both processes on one broker (`race_contract_e2e.py`, `money_flow_e2e.py`).

EEC-108 uses `escrow_refund_operation` for cancellation, missed proof deadlines, admin removal, dispute remainders
and returns of paid charges that campaign refused. Payment writes one authorization per charge and `EscrowRefundJob`
executes it. Confirmed held refunds update the ledger and publish the existing confirmation for campaign. A refused
charge uses its own transaction and preserves the accepted escrow allocation and campaign money outcome.

Only demo can execute a refund. Its receipt is derived from `escrow-refund:<chargeTransactionId>` and can be recovered
after a restart from the persisted charge and operation. It simulates the outcome without transferring funds. Whish
is collection-only, so its operations stay `AUTHORIZED` with `REFUND_PROVIDER_UNSUPPORTED` for operational review.
That first failed attempt raises the stuck-refund alert; other refunds raise it after 10 failed attempts. See
the [drain runbook](EEC-95-payment-cutover-runbook.md) before stopping or moving the payment owner.

## Follow-ups (not in the cutover)

Per-service databases and a limited database role for payment, the replacement of campaign's `PaymentFacade` read by a call
to payment's API, and the hold notification moving to the notification service (all P3). Other follow-ups are the
"alert after 10 tries" of the pre-dispatch check, a per-job advisory lock for Timers B and C, and deleting the payment
executors' sources from `backend`.
