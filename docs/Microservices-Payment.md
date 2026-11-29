# Payment service staging (EEC-104, EEC-95 Part 2)

`services/payment` is built from the service template. It can run alongside `backend` and serve the existing brand and
creator escrow GETs on a private service address. It uses the same response mapper, payout configuration, JWT role rules,
and ownership checks as the monolith. The ownership checks use campaign's existing internal context endpoint and continue
to hide drafts from creators. Campaign unavailability yields a retryable 503.

## Deployment during staging

| Component | Staged payment service | Live monolith |
|---|---|---|
| Escrow reads | Private service address for verification | Public brand and creator URLs |
| Pay, demo checkout, callbacks and returns | Compiled with the service | Public URLs and all provider execution |
| Payout review evidence, payout and reconciliation | Compiled with the service | Admin route and both scheduled jobs |
| Escrow commands and campaign activation events | Existing payment handlers compile with the service | Payment queue consumers and shared outbox relay |
| Dispute settlement (`SettleDispute`, EEC-54) and its refund job (`EscrowRefundJob`) | Compiled with the service, no beans | The consumer, the payout worker (for the creator's share) and the refund job |
| Campaign lifecycle and timers | Uses the published campaign REST contract | Campaign decisions, stage transitions, Timers A, B and C |

The Maven build takes the payment package and explicitly listed Java dependencies from `backend/src/main/java`. The
monolith remains the source of truth for the live controllers, providers and workers until their coordinated removal.
Both builds use identical domain code, with no second checked-in copy. The payment application imports only the
components needed for escrow reads. Money controllers, the scheduled workers and payment command consumers have no beans
in this application. The outbox relay is off in its runtime configuration. The existing event topology and versioned
records in `libs/contracts` are used as shipped by P2b.

The service validates the shared PostgreSQL schema. Its Flyway is off and migrations remain in `backend`. The integration
test applies the same migrations to a disposable database. Payment state and payout evidence storage retain their existing
schema and semantics. The current admin operation records evidence in the audit log. The refund of a dispute's remainder
(EEC-54, `escrow_refund_operation`, demo provider only) is the one refund this service's sources execute; the cancellation
and removal refunds belong to later stories, while late demo payments use the existing automatic return.

## Run the local preview

```sh
WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \
  docker compose -f deploy/compose/docker-compose.yml --profile payment up -d --build
docker compose -f deploy/compose/docker-compose.yml --profile payment ps payment
python deploy/compose/e2e/money_flow_e2e.py
```

The demo opens through `http://localhost:8088` and exercises the live backend path. The staged container's health checks
poll `/actuator/health/liveness` and `/actuator/health/readiness`. Its escrow endpoints can be called inside the Compose
network with a valid brand or creator token. No host port is published for the staged container.

In Minikube, build `flavors/payment:dev` from `services/payment/Dockerfile` at the repository root, apply
`deploy/k8s/minikube`, and scale the `payment` deployment to one replica for verification. The `payment-staging`
Service selects that deployment. The existing `payment` Service continues to select the backend for public Ingress routes.

## Coordinated cutover

After Khalil confirms readiness, coordinate the route change, removal of the corresponding backend implementations and
enabling the payment workers and queue consumers in one rollout. Check the P2b and P2c race and contract tests with the services
deployed separately ([EEC-95-race-tests.md](EEC-95-race-tests.md): what they prove, how to run the stack subset, and the cutover checklist). The new REST adapter already maps the existing payability, activation, release-authorization and
campaign context endpoints. The in-memory demo checkout and simulated payout providers must stay with their callers, so
drain open demo checkouts and handle existing payout leases before changing ownership. Keep campaign's read facade until
its replacement is agreed.
