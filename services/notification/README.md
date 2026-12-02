# Notification service

Campaign applies Flyway migrations for the shared database. For EEC-59, apply V23 unchanged, followed by V23.1, before starting the new dispatcher. Stop any old email workers before the upgrade. Keep EEC-70's provisional V24 and EEC-73's provisional V25 after V23.1. Check the target's Flyway history before rollout. If a higher migration is already applied while V23 or V23.1 is missing, pause rollout and coordinate a forward migration with the owners. V23.1 preserves in-app history and read state and quarantines old pending rows that already had a send attempt.

## Configuration

| Setting | Local default | Deployed configuration |
| --- | --- | --- |
| `FLAVORS_APP_BASE_URL` | `http://localhost:8088` | Set to the public HTTPS URL of that environment so notification links point to the SPA. |
| `FLAVORS_MAIL_PROVIDER` | `log` | Use `resend` only on the configured mail environment. Local logging records delivery metadata. |
| `FLAVORS_MAIL_FROM` | `no-reply@flavors.local` | Use a sender on a domain verified in Resend. |
| `RESEND_API_KEY` | Unset | Inject from secret storage. Kubernetes reads `flavors-secrets/resend-api-key`. |
| `FLAVORS_NOTIFICATION_EMAIL_NAMESPACE` | `local` | Set a stable, unique value per database/environment sharing a Resend account. All replicas must use the same value. |
| `FLAVORS_NOTIFICATION_EMAIL_SCHEDULING` | `true` | Set to `false` to pause email workers. |
| `FLAVORS_NOTIFICATION_REMINDERS_SCHEDULING` | `true` | Set to `false` to pause proof-review reminders. |

Use the environment's Kubernetes ConfigMap or workload configuration for non-secret settings. Dispatcher defaults are a 5-second poll interval, eight attempts and a 60-second initial retry delay. Retries double up to one hour. The proof-reminder poll interval defaults to five minutes. Keep the provider mode and account stable across pending attempts.

## Delivery recovery

The dispatcher commits a 60-second claim before sending. It saves the sender, recipient, subject, body and idempotency key for retries, and clears the payload when the row reaches a terminal status. The provider connection and read timeouts are 5 and 15 seconds. Resend retains keys for 24 hours, so automatic attempts stop 23 hours from the first claim. A provider success records `SENT`, which means the provider accepted the message. Exhausted definitive failures become `FAILED`. When earlier acceptance remains possible, the worker records `UNRESOLVED`. The in-app notice and its read state are independent of delivery.

Review unresolved rows using the notification ID, stored delivery key and attempt timestamps. Reconcile using authorized provider records. Preserve `UNRESOLVED` if the provider outcome cannot be established. Any replacement send requires explicit operational confirmation that the earlier request was not accepted. Rows attempted by the original V23 worker have no stored provider key.

## Disposable gateway acceptance test

Run from the repository root with Docker and Python. Use a fresh local test project and keep ports 8088 and 18089 free. The overlay pins the fake credentials and provider endpoint and disables payout. It uses synthetic accounts and a Compose database scoped to the test project.

```powershell
$env:COMPOSE_DISABLE_ENV_FILE = '1'
docker compose -p eec59-notification -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.notification-e2e.yml config --quiet
docker compose -p eec59-notification -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.notification-e2e.yml up -d --build --wait
python -B deploy/compose/e2e/notification_e2e.py
docker compose -p eec59-notification -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.notification-e2e.yml down
```

The fake provider accepts the first request, returns a temporary error and deduplicates the retry by key. On a disposable Minikube installation, render with `kubectl kustomize deploy/k8s/minikube`. After applying the existing local overlay, check `kubectl --context minikube -n flavors get endpointslices -l kubernetes.io/service-name=notification` and exercise `GET /api/notifications` and mark-read through the Ingress with a synthetic account. Use the logging provider for this check.
