# End-to-end suite (EEC-105)

One command checks the whole platform from the outside, through the gateway (compose) or the Ingress (Minikube). It runs
unchanged against both: only the few SQL shortcuts reach the database differently (`docker compose exec` or
`kubectl exec`). Python 3 standard library only, nothing to install.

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
make is skipped and says so. The run ends with a summary and exits with 1 if any step failed.

| # | Step | Calls (service: controller) |
|---|---|---|
| 1 | health: the gateway and every service answer (waits up to `--wait` seconds) | `/healthz`, `/actuator/health` (backend), `/.well-known/jwks.json` (identity: JwksController), one route per service |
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
| 16 | the brand scans the QR code | EEC-49, not on develop yet: **SKIP** while `/api/brand/redemptions` does not exist |
| 17 | creator submits proof; campaign `PROOF_SUBMITTED` | proof: DeliveryProofController |
| 18 | brand approves the proof | campaign: ProofReviewController |
| 19 | release and payout: escrow `RELEASED`, campaign `COMPLETED`, the creator's payment page shows it | payment: BrandEscrowController; campaign: CreatorPaymentController |
| 20 | `deploy/compose/e2e/money_flow_e2e.py` | pay, proof, approve, release; pay, proof, reject, freeze |
| 21 | `deploy/compose/e2e/race_contract_e2e.py` | the EEC-95 contract and race checks (C1, C2, X1, R1 to R4, D1) |

Steps 20 and 21 are the two EEC-95 money scripts, run as they are with the same base URL and `--target`. They print their
own output; the step passes when the script exits with 0. Together they take about 10 minutes (`--no-money-scripts`
leaves them out; `--skip-timer-b` skips their slowest case, R2).

### SQL shortcuts (said in the step's own text)

- **Admin account (step 7).** Nobody can register as an admin, and the seeded admin's authenticator is unknown. The suite
  inserts a fresh `ADMIN` row with the brand's password hash. Everything after that is the real HTTP flow: password, then
  enrollment of an authenticator, with the 6-digit codes computed by the suite (RFC 6238, `flavors_e2e/totp.py`).
- **Creator approval fallback (step 8).** Only if the admin could not log in: the creator is approved with SQL (as the
  money scripts do, plus the storefront address a real approval sets) so the rest of the journey can run. The step then
  shows `SKIP` and the admin step shows the `FAIL`.
- The two money scripts use SQL for their own set-up, as before.

## Options

| Option | Default | Meaning |
|---|---|---|
| `--base-url` | `http://localhost:8088` | The gateway (compose) or the Ingress (Minikube). |
| `--target` | `compose` | `compose` or `k8s`: how the SQL reaches the database. |
| `--wait` | `180` | Seconds to wait for the stack to answer before step 1 fails. |
| `--payout-wait` | `180` | Seconds to wait for the payout job (it runs every minute). |
| `--no-money-scripts` | off | Run only steps 1 to 19. |
| `--skip-timer-b` | off | Passed to `race_contract_e2e.py`. |

## When a step fails

| Message | Likely cause |
|---|---|
| `-> 0: no answer from ...` | Nothing listens on the base URL: the stack is down, or the port-forward is not running. |
| `-> 502`, `503` or `504` | The gateway or Ingress is up, but the service behind that route is not (yet). |
| `the checkout is not the demo gateway` | The stack runs without `WHISH_MODE=demo`. |
| `payouts are switched off` | The stack runs without `FLAVORS_PAYOUT_MODE=simulated`. |
| `psql through kubectl failed` | `kubectl` has no access to namespace `flavors`, or `monolith-db-0` is not running. |
| `psql through docker failed` | Run from a shell whose `docker` talks to your own Docker (see above). |

Files: `run.py` (the command), `flavors_e2e/journey.py` (steps 1 to 19), `flavors_e2e/existing.py` (steps 20 and 21),
`flavors_e2e/session.py` (cookies, CSRF header, token refresh), `flavors_e2e/stack.py` (compose or k8s), `flavors_e2e/totp.py`.
