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

**Placeholder.** Campaign still uses a placeholder image: its Deployment is annotated `flavors.io/placeholder: "true"`,
uses the image tag `placeholder-not-built` and has `replicas: 0`, so the base applies cleanly, and its Service points at
the monolith (`selector: app.kubernetes.io/name: backend`), so every route keeps working. **Strangler cutover for one
service:** build its image, set its Deployment's `replicas: 1`, and change its Service selector from `backend` to the
service name. Notification (EEC-103) runs with one replica on the shared `monolith-db` and only consumes events; its
Service still points at the monolith until EEC-59 adds the read endpoints. Payment is real since the EEC-95
payment cutover (see [the runbook](../../docs/EEC-95-payment-cutover-runbook.md) for the order of a live cutover).
`web` and `backend` need images too (step 3) but are real today.

## Start Minikube (about 12 GB RAM; the host has 32 GB)

Run everything from the repository root. The Docker runtime is required for `minikube docker-env`.

```bash
minikube start -p flavors --driver=docker --container-runtime=docker --cpus=4 --memory=12288 --disk-size=30g
minikube -p flavors addons enable ingress
```

## Build the images into Minikube's Docker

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
kubectl -n flavors get pods -w                    # databases and rabbitmq first, then backend and web
```

Without a cluster you can still render and lint it: `kubectl kustomize deploy/k8s/minikube` (CI also runs `kubeconform`).

## Reach the app

```bash
echo "$(minikube -p flavors ip) flavors.local" | sudo tee -a /etc/hosts
open http://flavors.local/                        # SPA via the Ingress; /api/** routes per the table
```

Fallbacks if the Ingress is not reachable (for example Docker Desktop on macOS, where you also need `minikube tunnel`):

```bash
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
