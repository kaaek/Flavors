# Kubernetes (Minikube) for the microservice stack

EEC-95, Phase 0 groundwork. `base/` holds the manifests, `minikube/` is the overlay for a local cluster. Nothing here
changes how the monolith is built or deployed today (Railway); this is the target platform.

## What is in the base

| Piece | Manifests |
|---|---|
| Namespace `flavors`, shared `ConfigMap`, `Secret` template (fake values only) | `namespace.yaml`, `configmap.yaml`, `secret.yaml` |
| 8 services (identity, creator, brand, campaign, proof, payment, offer, notification): Deployment + Service + its own Postgres StatefulSet, each | `<service>.yaml` |
| The monolith `backend` (default upstream) with its own Postgres, and `web` (the SPA behind nginx) | `backend.yaml`, `web.yaml` |
| RabbitMQ StatefulSet (management UI on 15672) | `rabbitmq.yaml` |
| Ingress with the path table of plan section 1.1 (same as `deploy/gateway/nginx.conf`) | `ingress.yaml` |

Every Java workload has startup, liveness (`/actuator/health/liveness`) and readiness (`/actuator/health/readiness`) probes.

**What runs today.** `backend`, `web`, `identity`, `brand`, `creator`, `proof`, `payment`, `offer` and `notification`
have images and one replica each. Their Services select their own pods, except notification's (see below). In Phase 1
every service uses the monolith's database (`monolith-db`), whose Flyway owns the schema; the other Postgres StatefulSets
are reserved for the later data split and nothing connects to them yet.

**Placeholder.** Campaign still uses a placeholder image: its Deployment is annotated `flavors.io/placeholder: "true"`,
uses the image tag `placeholder-not-built` and has `replicas: 0`, so the base applies cleanly, and its Service points at
the monolith (`selector: app.kubernetes.io/name: backend`), so every route keeps working. **Strangler cutover for one
service:** build its image, set its Deployment's `replicas: 1`, and change its Service selector from `backend` to the
service name. Notification (EEC-103) runs with one replica on the shared `monolith-db` and only consumes events; its
Service still points at the monolith until EEC-59 adds the read endpoints. Payment is real since the EEC-95
payment cutover (see [the runbook](../../docs/EEC-95-payment-cutover-runbook.md) for the order of a live cutover).
`web` and `backend` need images too (step 3) but are real today.

## What the Minikube overlay changes

`minikube/kustomization.yaml` (each patch has a comment saying why):

- Image tags `:dev` (the tags built below) and `imagePullPolicy: IfNotPresent`: the images exist only inside Minikube.
- Memory sized for a 10 GB Minikube (per pod, request / limit): `backend` and `payment` 384Mi / 896Mi; `identity`, `brand`,
  `creator`, `proof`, `offer`, `notification` 256Mi / 640Mi; `monolith-db` 192Mi / 768Mi; the 8 unused Postgres 64Mi /
  256Mi; `rabbitmq` 192Mi / 512Mi; `web` 32Mi / 128Mi. For the 19 pods, requests add up to about 3.2 GiB (Kubernetes
  places pods by their requests) and limits to about 8.9 GiB (a limit is only a ceiling for one pod).
- The JVMs run with `-XX:MaxRAMPercentage=55 -XX:+UseSerialGC -XX:TieredStopAtLevel=1` (less memory, faster start on few
  CPUs). Probes get a 5 s timeout and startup gets 10 minutes, so a busy JVM is not restarted for nothing.
- Start order, like compose's `depends_on`: `backend` waits for its database; the 7 services (`identity`, `brand`,
  `creator`, `proof`, `offer`, `payment` and `notification`) wait until `backend` is ready (it creates the shared tables).
  While they wait, `kubectl get pods` shows `Init:0/1`. That is normal.
- `WHISH_MODE=demo` and `FLAVORS_PAYOUT_MODE=simulated` in the shared ConfigMap: the demo payment gateway and simulated
  payouts. `backend` and `payment` read the same ConfigMap, so they always match.
- A local admin account, like compose: `admin@flavors.local`, password `FAKE-admin-password-change-me` (from the Secret).
  Log in, then enroll an authenticator app.
- No host rule on the Ingress: it answers for any host name (`flavors.local`, the Minikube IP, or a port-forward).

## Run it in a GitHub Codespace (4-core, 16 GB)

> **Checked on a real cluster** in a 4-core codespace: all 19 pods were ready and the end-to-end suite (`e2e/`) passed.
> Fix this section when something differs.

The codespace has 4 CPUs and 16 GB. Minikube gets all 4 CPUs and 10 GB; the rest stays for the codespace itself, VS Code
and the image builds. Run everything from the repository root (`/workspaces/<repository>`). Run either this cluster or the
compose stack, not both at the same time: there is not enough memory for both.

**1. Install kubectl and Minikube.** Skip a line if `kubectl version --client` or `minikube version` already works.

```bash
curl -LO "https://dl.k8s.io/release/$(curl -L -s https://dl.k8s.io/release/stable.txt)/bin/linux/amd64/kubectl"
sudo install -o root -g root -m 0755 kubectl /usr/local/bin/kubectl && rm kubectl
curl -LO https://storage.googleapis.com/minikube/releases/latest/minikube-linux-amd64
sudo install minikube-linux-amd64 /usr/local/bin/minikube && rm minikube-linux-amd64
kubectl version --client && minikube version && docker info --format '{{.ServerVersion}}'
```

**2. Start Minikube and the Ingress controller.**

```bash
minikube start -p flavors --driver=docker --container-runtime=docker --cpus=4 --memory=10240
minikube -p flavors addons enable ingress
kubectl -n ingress-nginx wait --for=condition=ready pod -l app.kubernetes.io/component=controller --timeout=300s
```

`minikube start -p flavors` also makes `flavors` the current kubectl context.

**3. Build the images inside Minikube's Docker, one at a time.** Each build runs Maven (or npm) inside Docker and downloads
its dependencies, so on 4 cores expect about 5 to 10 minutes per Java image and close to an hour the first time. Do not run
the builds in parallel: they would fight for the 4 CPUs and the 10 GB. The `eval` line only affects this terminal.

```bash
eval "$(minikube -p flavors docker-env)"
docker build -t flavors/backend:dev .
docker build -f deploy/web/Dockerfile -t flavors/web:dev .
docker build -f services/identity/Dockerfile -t flavors-identity:dev .
docker build -f services/brand/Dockerfile -t flavors-brand:dev .
docker build -f services/creator/Dockerfile -t flavors/creator:dev .
docker build -f services/proof/Dockerfile -t flavors-proof:dev .
docker build -f services/offer/Dockerfile -t flavors/offer:dev .
docker build -f services/payment/Dockerfile -t flavors/payment:dev .
docker build -f services/notification/Dockerfile -t flavors/notification:dev .
docker pull postgres:17-alpine && docker pull rabbitmq:4-management-alpine   # the two images used as they are
docker images | grep flavors      # 9 images, all tagged dev
df -h                             # if a disk is nearly full: docker builder prune -f (keeps the images)
```

**4. Apply the overlay and wait.** The databases and RabbitMQ start first, then `backend`, then the services. The first
start takes about 5 to 10 minutes on 4 CPUs.

```bash
kubectl apply -k deploy/k8s/minikube
kubectl -n flavors get pods -w    # Ctrl+C when all 19 pods are Running and READY 1/1
kubectl -n flavors wait --for=condition=available deployment --all --timeout=900s
```

**5. Reach the app.** In a codespace the browser cannot use `/etc/hosts`, so forward the Ingress controller to a local
port. Open a **second terminal** and leave this running:

```bash
kubectl -n ingress-nginx port-forward svc/ingress-nginx-controller 8088:80
```

Then, in the first terminal: `curl -s localhost:8088/healthz` (answers `ok`) and `curl -s localhost:8088/actuator/health`
(answers `{"status":"UP"}`). To open the app in your browser, open the **Ports** tab in VS Code, find port **8088** (add it
if it is not listed) and click the globe icon.

> **Keep every forwarded port Private.** In the **Ports** tab, the Visibility of port 8088 (and of any other port the
> codespace forwards, such as RabbitMQ's 5672 or 15672) must stay **Private**, the default: only you, signed in to
> GitHub, can open it. Never choose "Make Public" or "Public". This cluster seeds an admin account with a known demo
> password (`admin@flavors.local` / `FAKE-admin-password-change-me`) and runs demo payments, so a public link would let
> anyone log in as the admin.

The demo payment page sends the browser back to `FLAVORS_APP_BASE_URL`, which is `http://flavors.local` in the base. To
pay in the browser through the codespace, point it at the forwarded address (this restarts `backend` and `payment`):

```bash
kubectl -n flavors set env deployment/backend deployment/payment \
  FLAVORS_APP_BASE_URL="https://${CODESPACE_NAME}-8088.${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN}"
```

**6. Run the end-to-end suite** (first terminal, while the port-forward runs). See [e2e/README.md](../../e2e/README.md).

```bash
python3 e2e/run.py --base-url http://localhost:8088 --target k8s
```

The suite (`e2e/`) comes with PR #75 (branch `EEC-105-e2e-suite`). Until that PR is merged, `e2e/run.py` does not exist on
`develop`; run the suite from that branch in a separate folder instead:

```bash
git fetch origin
git worktree add --detach /tmp/e2e-run origin/EEC-105-e2e-suite
python3 /tmp/e2e-run/e2e/run.py --base-url http://localhost:8088 --target k8s
git worktree remove --force /tmp/e2e-run     # when you are done
```

**7. Look at a failing pod.**

```bash
kubectl -n flavors get pods
kubectl -n flavors describe pod <pod-name>            # Events at the bottom: image, memory, probe problems
kubectl -n flavors logs deployment/identity --tail=200
kubectl -n flavors logs <pod-name> --previous         # the run before the last restart
kubectl -n flavors logs <pod-name> -c wait-for-schema # a pod that stays in Init:0/1 (backend uses wait-for-database)
```

After a code change, rebuild only that image and restart its Deployment (the tag stays `dev`, so Kubernetes does not
notice a new image by itself):

```bash
eval "$(minikube -p flavors docker-env)"
docker build -f services/brand/Dockerfile -t flavors-brand:dev .
kubectl -n flavors rollout restart deployment/brand
```

**8. Stop or delete, to save your free hours.** The codespace is billed while it runs, whether the cluster runs or not. A
4-core codespace uses 4 core-hours per hour (the free plan includes 120 core-hours a month: about 30 hours of this machine).

```bash
minikube -p flavors stop     # stops the cluster; keeps images and data. Later: minikube -p flavors start
minikube -p flavors delete   # deletes the cluster with its images and data (frees disk)
```

Then stop the codespace: in VS Code, the Codespaces menu (bottom left) and "Stop Current Codespace", or
`gh codespace stop` from your own computer. A stopped codespace keeps its files.

### Troubleshooting

| What you see | Meaning and fix |
|---|---|
| `ImagePullBackOff` or `ErrImagePull` on a `flavors` image | The image was not built inside Minikube's Docker, or its name or tag differs. In the terminal that builds, run `eval "$(minikube -p flavors docker-env)"`, check `docker images \| grep flavors` against step 3, build it, then `kubectl -n flavors delete pod <pod-name>`. The overlay sets `imagePullPolicy: IfNotPresent`, so Kubernetes never pulls these images from the internet. |
| `CrashLoopBackOff` | The app starts and dies. Read why with `kubectl -n flavors logs <pod-name> --previous`. If `describe` shows `OOMKilled`, raise that pod's memory limit in the overlay. |
| `Pending` | Not enough memory or CPU for the pod's request: `kubectl -n flavors describe pod <pod-name>` says `Insufficient memory`. Check with `minikube -p flavors ssh -- free -m`. First free the 8 Postgres that nothing uses yet: `kubectl -n flavors scale statefulset identity-db creator-db brand-db campaign-db proof-db payment-db offer-db notification-db --replicas=0`. Keep `monolith-db`, `rabbitmq`, `backend`, `web` and the 7 services: the app needs all of them. (`campaign` is a placeholder and runs no pod already.) |
| `Init:0/1` for more than 10 minutes | The service waits for `backend`. Look at `kubectl -n flavors logs deployment/backend`. |
| `kubectl apply` fails with `failed calling webhook "validate.nginx.ingress.kubernetes.io"` | The Ingress controller was not ready yet. Run the `wait` line of step 2, then apply again. |
| `503` through the port-forward | The route's Service has no ready pod yet (`kubectl -n flavors get pods`). |
| The port-forward stops (`lost connection to pod`) | Run it again. |
| A build fails with `no space left on device` | `docker builder prune -f` (with the `eval` line) and `docker system df`. |
| `toomanyrequests: You have reached your pull rate limit` | Docker Hub limits anonymous pulls, and codespaces share addresses. Run `docker login` (a free Docker Hub account) in the terminal with the `eval` line, then repeat the build or the two `docker pull` lines of step 3. |

## Start Minikube on your own machine (about 10 GB RAM)

Run everything from the repository root. The Docker runtime is required for `minikube docker-env`.

```bash
minikube start -p flavors --driver=docker --container-runtime=docker --cpus=4 --memory=10240 --disk-size=30g
minikube -p flavors addons enable ingress
kubectl -n ingress-nginx wait --for=condition=ready pod -l app.kubernetes.io/component=controller --timeout=300s
```

## Build the images into Minikube's Docker

Same lines as step 3 above:

```bash
eval "$(minikube -p flavors docker-env)"          # this shell's `docker` now talks to Minikube
docker build -t flavors/backend:dev .             # the monolith (root Dockerfile)
docker build -f deploy/web/Dockerfile -t flavors/web:dev .
docker build -f services/identity/Dockerfile -t flavors-identity:dev .   # identity (build from the repo root: it needs libs/)
docker build -f services/brand/Dockerfile -t flavors-brand:dev .         # the brand service (same)
docker build -f services/proof/Dockerfile -t flavors-proof:dev .         # the proof service (same)
docker build -f services/creator/Dockerfile -t flavors/creator:dev .     # the creator service (same)
docker build -f services/offer/Dockerfile -t flavors/offer:dev .
docker build -f services/payment/Dockerfile -t flavors/payment:dev .   # payment: executes every money action (the build copies backend/src/main/java, so build from the repo root)
docker build -f services/notification/Dockerfile -t flavors/notification:dev .
# other services, once they exist (Phase 1):  docker build -f services/<name>/Dockerfile -t flavors/<name>:dev .
```

## Apply the overlay

```bash
kubectl config use-context flavors
kubectl apply -k deploy/k8s/minikube
kubectl -n flavors get pods -w                    # databases and rabbitmq first, then backend, then the services
```

Without a cluster you can still render and lint it: `kubectl kustomize deploy/k8s/minikube` (CI also runs `kubeconform`).

## Reach the app

```bash
echo "$(minikube -p flavors ip) flavors.local" | sudo tee -a /etc/hosts
open http://flavors.local/                        # SPA via the Ingress; /api/** routes per the table
```

The Ingress has no host rule, so `http://$(minikube -p flavors ip)/` works too. Fallbacks if the Ingress is not reachable
(for example Docker Desktop on macOS, where you also need `minikube tunnel`):

```bash
kubectl -n ingress-nginx port-forward svc/ingress-nginx-controller 8088:80   # the whole app on http://localhost:8088
kubectl -n flavors port-forward svc/web 8080:8080          # SPA only
kubectl -n flavors port-forward svc/backend 8081:8080      # monolith API
kubectl -n flavors port-forward svc/rabbitmq 15672:15672   # RabbitMQ UI (flavors / see secret.yaml)
```

## Configuration and secrets

`base/secret.yaml` contains `FAKE-...-change-me` values so the manifests apply. Replace the Secret for anything that is not
a throwaway laptop cluster, keeping the key names (`<service>-db-password`, `rabbitmq-*`, `jwt-signing-key`).

Creator uses `monolith-db` and the existing shared credentials. For Instagram,
provide an optional `flavors-creator-config` ConfigMap with
`FLAVORS_INSTAGRAM_CLIENT_ID`, `FLAVORS_INSTAGRAM_CONFIG_ID`, and
`FLAVORS_INSTAGRAM_REDIRECT_URI`. Put the existing secrets in
`flavors-creator-instagram`, under keys `client-secret` and `token-encryption-key`.

For the EEC-57 rollout, let backend apply V17 before starting the new offer image. Cut over campaign writers together
with the migration so an old backend cannot change eligibility after the one-time projection seed. Backend and offer
use the same RabbitMQ vhost and `flavors.platform.messaging` topology settings. The backend declares `offer.events-in`
even while offer is offline, and offer readiness includes RabbitMQ. Monitor `offer.events-in` and `offer.events-in.dlq`
for delayed or failed projection updates.
Use namespace `flavors` for both resources. Creator runs as one replica with a
`Recreate` rollout because OAuth state lives in its servlet session. Restarting
the pod loses in-flight OAuth state. Creator refresh is disabled in Phase 4A.

## Clean up

```bash
kubectl delete -k deploy/k8s/minikube       # keeps the volumes' data only until the PVCs are deleted:
kubectl -n flavors delete pvc --all
minikube -p flavors delete
```
