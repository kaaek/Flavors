# End-to-end suite (EEC-105)

One command checks the whole platform from the outside, through the gateway (compose) or the Ingress (Minikube). It runs
unchanged against both: only the few SQL shortcuts reach the database differently (`docker compose exec` or
`kubectl exec`). Python 3 standard library only, nothing to install.

## Only on a throwaway stack

Run it only against a development stack you can throw away: your own compose stack or your own Minikube. Never against
Railway, production or a stack other people use. The suite:

- creates accounts, campaigns, payments and redemptions, and never deletes them;
- changes rows directly with SQL: it adds an admin account, moves payment deadlines into the past, and marks the whole
  outbox as unpublished so every event is sent again (race script, R3);
- stops RabbitMQ for a while (`rabbitmqctl stop_app`, then `start_app`; race script, R4).

`run.py` enforces this before step 1. It refuses to run when the `--base-url` host is not this machine (`localhost`,
`127.0.0.1`, `::1`), and with `--target k8s` when kubectl's current context is not a local cluster (`flavors`, `minikube`,
`docker-desktop`, `rancher-desktop`, `orbstack`, `kind-*`, `k3d-*`). `--allow-non-local` turns the check off, for a
throwaway stack on another machine only.

## Run it against the compose stack

From the repository root. The money steps need the demo payment gateway and simulated payouts, so start the stack with
these variables (the same line as in `deploy/compose/docker-compose.yml`):

```bash
WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \
  docker compose -f deploy/compose/docker-compose.yml up -d --build
python3 e2e/run.py
```

The defaults are `--base-url http://localhost:8088 --target compose`.

If this terminal ran `eval "$(minikube -p flavors docker-env)"` before, `docker` talks to Minikube, not to your own
Docker. Run `eval "$(minikube -p flavors docker-env --unset)"` first, or use a new terminal.

## Run it against Minikube

Follow [deploy/k8s/README.md](../deploy/k8s/README.md) ("Run it in a GitHub Codespace"). The Minikube overlay already
sets the demo gateway and simulated payouts. Forward the Ingress controller in a second terminal, then run the suite:

```bash
kubectl -n ingress-nginx port-forward svc/ingress-nginx-controller 8088:80   # second terminal, keep it running
python3 e2e/run.py --base-url http://localhost:8088 --target k8s
```

On Linux you can also skip the port-forward and use the Minikube IP: `--base-url http://$(minikube -p flavors ip)`.

## What it checks

Each step prints `PASS`, `FAIL` or `SKIP` with a one-line reason. A step that needs something an earlier step failed to
make is skipped and says so. The run ends with a summary and one result:

| Result | Exit code | Meaning |
|---|---|---|
| `PASS` | 0 | Every step passed. |
| `FAIL` | 1 | At least one step failed. |
| `INCOMPLETE` | 2 | Nothing failed, but at least one step was skipped, so part of the platform was not checked. Never reported as `PASS`. |

| # | Step | Calls (service: controller) |
|---|---|---|
| 1 | health: the gateway and every service answer (waits up to `--wait` seconds) | `/healthz`, `/actuator/health` (campaign), `/.well-known/jwks.json` (identity: JwksController), one route per service |
| 2 | no token -> 401, on every service | identity, brand, creator, campaign, proof, payment, offer, admin routes |
| 3 | register a brand | brand: BrandRegistrationController |
| 4 | register a creator (`PENDING_APPROVAL`) | creator: CreatorRegistrationController |
| 5, 6 | brand and creator log in; `/api/me` shows the role | identity: AuthController, MeController; creator: CreatorStatusController |
| 7 | an admin logs in with a password and an authenticator code | identity: AuthController, AdminMfaController (enroll/start, enroll/confirm) |
| 8 | the admin approves the creator; the creator sees `APPROVED` | creator: AdminCreatorReviewController, CreatorStatusController |
| 9 | creator calls brand endpoints -> 403 | campaign: BrandCampaignController; brand: BrandProfileController |
| 10 | brand calls admin endpoints -> 403 | creator: AdminCreatorReviewController; identity: AdminUserController |
| 11 | brand saves a draft campaign, then sends it | brand: BrandBranchController; campaign: BrandCampaignController |
| 12 | brand sets up the follower offer | offer: BrandOfferController |
| 13 | creator sees the request and accepts | campaign: CreatorCampaignController, CampaignResponseController |
| 14 | brand pays with the demo gateway; escrow `HELD`, campaign `ACTIVE` | payment: BrandPaymentController, DemoCheckoutController, PaymentCallbackController, BrandEscrowController |
| 15 | a diner claims the offer and gets a QR code; the QR page shows `UNUSED` | offer: OfferClaimController |
| 16 | the brand scans the QR code (EEC-49, PR #76): `POST /api/brand/redemptions/scan/check` answers 204; `POST /api/brand/redemptions/scan` with a 10000-cent bill answers 201 with 1500 off (15%) and 8500 to pay; the QR page shows `REDEEMED`; the same code again answers 409 `ALREADY_USED` | brand: BrandBranchController; offer: BrandRedemptionController (`/scan/check`, `/scan`), OfferClaimController |
| 17 | a second brand scans the first brand's code: 400 `INVALID_TOKEN`, the same answer as for an unknown code | brand: BrandRegistrationController; identity: AuthController; offer: BrandRedemptionController |
| 18 | the brand's campaign results show the redemption (EEC-51): 1 redemption, the bill, the discount, 1 QR code issued | campaign: BrandCampaignAnalyticsController |
| 19 | creator submits proof; campaign `PROOF_SUBMITTED` | proof: DeliveryProofController |
| 20 | the brand gets exactly one `PROOF_SUBMITTED` notification (EEC-103; waits up to 20 s, the event goes through RabbitMQ) | notification service, read with SQL (see below) |
| 21 | brand approves the proof | campaign: ProofReviewController |
| 22 | release and payout: escrow `RELEASED`, payout `CONFIRMED`, amount 20000 cents = creator net 17000 + platform fee 3000 (15%), campaign `COMPLETED`, the creator's payment page shows it | payment: BrandEscrowController; campaign: CreatorPaymentController |
| 23 | `deploy/compose/e2e/money_flow_e2e.py` | pay, proof, approve, release; pay, proof, reject, freeze |
| 24 | `deploy/compose/e2e/race_contract_e2e.py` | the EEC-95 contract and race checks (C1, C2, X1, R1 to R4, D1) |

On a stack built from the current `develop` every step passes: `24 PASS, 0 FAIL, 0 SKIP`, result `PASS`
(`22 PASS` with `--no-money-scripts`). EEC-49 (PR #76) is on `develop`, so the scan steps 16 to 18 always run: an answer
such as 401 or 404 is a `FAIL`, never a `SKIP`.

Steps 23 and 24 are the two EEC-95 money scripts, run as they are with the same base URL and `--target`. They print their
own output. A step passes only when its script exits with 0 and skipped none of its cases: the race script marks a case
it could not run `[SKIPPED]` (C2 and X1 without a payment service, R2 with `--skip-timer-b`) and still exits with 0, so
the suite turns that into `SKIP` for step 24 and the result `INCOMPLETE`. Together they take about 3 to 10 minutes
(`--no-money-scripts` leaves them out, and the result is then `PASS` for the 22 steps that ran).

Not checked yet: the "payment held" notification that the brand and the creator each get after step 14. It comes with
EEC-107, which is not merged yet; add it as a step next to step 20 when it is.

### SQL shortcuts (said in the step's own text)

- **Admin account (step 7).** Nobody can register as an admin, and the seeded admin's authenticator is unknown. The suite
  inserts a fresh `ADMIN` row with the brand's password hash. Everything after that is the real HTTP flow: password, then
  enrollment of an authenticator, with the 6-digit codes computed by the suite (RFC 6238, `flavors_e2e/totp.py`).
- **Creator approval fallback (step 8).** Only if the admin could not log in: the creator is approved with SQL (as the
  money scripts do, plus the storefront address a real approval sets) so the rest of the journey can run. The step then
  shows `SKIP` and the admin step shows the `FAIL`.
- **Notification check (step 20).** The notification service has no HTTP read yet (EEC-59 adds it), so the step counts
  the rows in the shared `notification` table. It shows `SKIP` only if `docker` or `kubectl` is not installed; any SQL
  error is a `FAIL`.
- The two money scripts use SQL for their own set-up, as before.

## Options

| Option | Default | Meaning |
|---|---|---|
| `--base-url` | `http://localhost:8088` | The gateway (compose) or the Ingress (Minikube). |
| `--target` | `compose` | `compose` or `k8s`: how the SQL reaches the database. |
| `--wait` | `180` | Seconds to wait for the stack to answer before step 1 fails. |
| `--payout-wait` | `180` | Seconds to wait for the payout job (it runs every minute). |
| `--no-money-scripts` | off | Run only steps 1 to 22. |
| `--skip-timer-b` | off | Passed to `race_contract_e2e.py`: skips R2. The result is then `INCOMPLETE`. |
| `--allow-non-local` | off | Turns off the local-stack check (see "Only on a throwaway stack"). Never for production. |

## When a step fails

| Message | Likely cause |
|---|---|
| `-> 0: no answer from ...` | Nothing listens on the base URL: the stack is down, or the port-forward is not running. |
| `-> 502`, `503` or `504` | The gateway or Ingress is up, but the service behind that route is not (yet). |
| `the checkout is not the demo gateway` | The stack runs without `WHISH_MODE=demo`. |
| `payouts are switched off` | The stack runs without `FLAVORS_PAYOUT_MODE=simulated`. |
| `refusing to run: ...` | The base URL or kubectl's context is not a local stack. Point them at your own stack (for Minikube: `kubectl config use-context flavors`). |
| step 16: `POST /api/brand/redemptions/scan/check -> 401` or `404` | The offer image was built before EEC-49. Rebuild it from the current `develop`. |
| `R3 replaying the whole outbox changed state` with only the `inbox` and `notification` counts higher | The stack has events from before a consumer was added (for example notification, EEC-103): the replay delivers them to it for the first time. Run the suite again, or start from an empty stack. |
| `no PROOF_SUBMITTED notification` | The notification service is not running, or not connected to RabbitMQ. Look at its logs. |
| `psql through kubectl failed` | `kubectl` has no access to namespace `flavors`, or `monolith-db-0` is not running. |
| `psql through docker failed` | Run from a shell whose `docker` talks to your own Docker (see above). |

Files: `run.py` (the command), `flavors_e2e/journey.py` (steps 1 to 22), `flavors_e2e/existing.py` (steps 23 and 24),
`flavors_e2e/session.py` (cookies, CSRF header, token refresh), `flavors_e2e/stack.py` (compose or k8s), `flavors_e2e/totp.py`.
