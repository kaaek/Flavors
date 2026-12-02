# Proof service (EEC-95, P2a; the final submit became an outbox saga in P2b)

`services/proof` is the first split of the campaign core. It owns **proof submission and evidence storage only**:
drafts, final submissions, links, screenshots and their S3 (or file system) storage. The brand's review *decisions*
stay in campaign (`proof_review`, `ProofReviewService`), because every decision is a campaign state change taken under
the campaign row lock (plan §1.1). The code and tests were moved from `backend/`, with the changes listed below.

> **Update, P2b:** the interim `proof-submitted` HTTP call described below is gone. The creator's final submit is saga S2
> of the money-flow design: proof commits `SUBMITTED` together with a `proof.submission-submitted` outbox event, campaign
> consumes it under its own row lock and answers with `campaign.proof-submission-accepted` or `-refused`, and proof
> compensates a refusal by putting the submission back to `DRAFT`. The section "How campaign and proof call each other"
> keeps the row of the old call for history and says what replaced it; "The final submit is an interim partial saga" is
> replaced by "The final submit is saga S2".

## What the service owns

| | |
|---|---|
| Tables | `proof_submission`, `proof_link`, `proof_file` |
| Storage | the screenshots (S3 credentials, `FLAVORS_PROOF_STORAGE_*`); the monolith has none any more |
| Endpoints | `/api/creator/campaigns/{id}/proof` (GET), `.../proof/draft` (PUT), `.../proof/submit` (POST), `/api/brand/campaigns/{id}/proof` (GET), `/api/admin/campaigns/{id}/proof` (GET), `/api/proof-files/{id}` |
| Internal API | `GET /internal/proof/campaigns/{id}/submissions/{sid}` and `.../submissions/latest` (contract `InternalProofV1`) |
| Package names | unchanged (`com.flavors.proof.*`, `com.flavors.exception`) |
| Image | `flavors-proof` (`services/proof/Dockerfile`, built from the repository root) |

The review endpoints (`/api/brand/campaigns/{id}/proof/{sid}/review`, and `.../proof/reviews` for the brand, creator and admin roles) are **not** proof's: the gateway
routes them to campaign. The monolith no longer has a copy of the proof controllers, services, mappers, storage adapters,
image validation or their tests, so exactly one copy is live.

The same rules as the brand service apply to the database (same Postgres database as the monolith, Flyway off in the
service, schema changes as new versioned migrations in `services/campaign/src/main/resources/db/migration`), to authentication
(JWT resource server from `libs/platform`) and to the tests (they build the monolith's schema with its own migrations;
CI runs them whenever a migration changes). See `docs/Microservices-Brand.md`.

## How campaign and proof call each other

Both directions use an internal HTTP API that the gateway and Ingress never route, guarded by the shared
`X-Flavors-Internal-Key` (`FLAVORS_INTERNAL_KEY`), the mechanism identity's `/internal/users` already uses. Contracts
live in `libs/contracts` (`InternalProofV1`, `InternalCampaignsV1`). Every call is classified:

| Call | Direction | Kind | Over HTTP |
|---|---|---|---|
| `ProofFacade.findSubmitted(campaignId, submissionId)` | campaign to proof | read | `GET /internal/proof/campaigns/{c}/submissions/{s}`. Campaign's code is unchanged: `ProofFacade` is the same interface, now implemented by `RestProofFacade`. 404 is "none", anything else is 503 |
| `ProofFacade.latestSubmitted(campaignId)` | campaign to proof | read | `GET .../submissions/latest` |
| `CampaignFacade.proofCampaign*` (proof context: owner, status, open round) | proof to campaign | read | `GET /internal/campaigns/{id}/proof-context`. Ownership checks (creator, brand) happen in the proof service from the answer |
| ~~`CampaignFacade.acceptProofSubmission`~~ (P2a's `POST /internal/campaigns/{id}/proof-submitted`) | proof to campaign | **write that must commit with a proof change** | **P2b: the event `proof.submission-submitted`** (exchange `flavors.events`), see below. The endpoint and `InternalCampaignsV1.ProofSubmitted` are removed |

Not touched: payment code (`EscrowReleaseServiceImpl`, `EscrowPayoutServiceImpl`) and Timer C. Payment still reads the
`proof_submission` table through the monolith's read-only copy of `ProofSubmission` (a known coupling in
`docs/package-boundaries.md` §3.1, unchanged and not grown). Money paths are unchanged.

### The final submit is saga S2 (P2b)

In the monolith the creator's final submit was one transaction: it locked the campaign row, changed `proof_submission`
from `DRAFT` to `SUBMITTED`, and moved the campaign to `PROOF_SUBMITTED` with Timer C counting five days. Two services
cannot share that transaction, so it is the saga S2 of [EEC-95-money-flow-design.md](EEC-95-money-flow-design.md):

1. **Proof, one local transaction.** It reads the campaign's proof context (no lock), validates exactly as before, commits
   `DRAFT` to `SUBMITTED` with the `PROOF_SUBMITTED` audit row **and** writes the outbox event `proof.submission-submitted`
   `{campaignId, submissionId, round, creatorId, submittedAt}`. Nothing is lost if the broker or campaign is down: the row
   waits in the `outbox` table and the relay publishes it when the broker is back.
2. **Campaign, under its row lock** (`CampaignEventHandlers.onProofSubmitted`, queue `campaign.events-in`): if the campaign
   is `ACTIVE` or `CORRECTIONS_REQUESTED` at exactly that round it moves to `PROOF_SUBMITTED`, records the accepted
   submission (`current_submission_id`, `current_submission_round`, V15), starts Timer C (five days from *its* acceptance,
   a few seconds after the submit, slightly in the brand's favour as the design notes), bumps `state_version`, audits
   `PROOF_SUBMISSION_ACCEPTED` and writes `campaign.proof-submission-accepted`. Otherwise it writes
   `campaign.proof-submission-refused{reason}` and changes nothing. A redelivery (same message id) is dropped by the inbox;
   the same submission under another message id is recognised and changes nothing.
3. **Refusal compensates** (`ProofMessaging`, queue `proof.events-in`): the submission goes back to `DRAFT` (links and
   screenshots kept, `PROOF_SUBMISSION_REVERTED` audit row). Repeating the refusal is harmless.
4. **What the creator sees.** The request answers once the submission is stored and then waits up to
   `FLAVORS_PROOF_SUBMIT_WAIT` (default 3 s) for the accepted event, so the page normally shows `PROOF_SUBMITTED` right
   after the click. If campaign is slow or down, the response simply shows the state as it is (the proof `SUBMITTED`, the
   campaign still `ACTIVE`) and a refresh shows the result later. There is **no 503** and the creator does **not** have to
   send again: sending again while the answer is pending only waits. A draft edit is refused (409 "waiting for
   confirmation") in the meantime.
5. **Detection.** `UnacceptedSubmissionAuditor` stays as a backstop: it logs `PROOF_SUBMISSION_UNACCEPTED` for a
   `SUBMITTED` proof the campaign has not accepted for longer than the grace period (2 minutes), which now means campaign or
   the broker has been down that long. It does not repair; the event does.

The three "known gaps" of P2a are closed: a submission is never stuck waiting for the creator to send again (the event is
durable), a refusal is compensated by an event the broker keeps until proof handles it (a failed compensation is retried
with backoff and ends in `proof.events-in.dlq` with an alert), and the campaign's re-check under its lock is what keeps a
proof from being accepted after the campaign moved on. The campaign row lock is still not held while *editing*; that gap
stays (a draft saved for a campaign that just stopped accepting proof is never accepted).

## Temporary cross-reads (replace in the data-ownership phase)

| # | Reader | Reads | Why | Replaced by |
|---|---|---|---|---|
| 1 | proof service, `UnacceptedSubmissionAuditor` | `campaign.status`, `correction_rounds_used` | a backstop that logs a `SUBMITTED` proof the campaign has not accepted for over the grace period | the data-ownership phase (P3); the event flow (P2b) already repairs what it finds |
| 2 | proof service, audit | writes the monolith's `audit_log` | the platform `AuditLogger` writes `audit_log`; shared in Phase 1 | the service's own `audit_log` |
| 3 | monolith, campaign JPQL `ProofReviewRepository.findByCampaignId` | `proof_submission` through the read-only copies `ProofSubmission`, `ProofSubmissionStatus`, `ProofSubmissionRepository` that stay in `backend/` | a review belongs to a submission, and "any rejected review of this campaign" joins them | P3 (a campaign-side column or a copy). **P2b removed the other readers**: payment's release and payout code no longer read `proof_submission` (the `AuthorizeRelease` / `FreezeEscrow` commands carry the facts), and Timer C reads `campaign.current_submission_id` |

Nothing in the monolith writes `proof_submission`, `proof_link` or `proof_file`.

## Database credentials (Phase 1)

The proof service connects as the monolith's database owner (`PGUSER=monolith`), like identity and brand: the brief's
Phase 1 rule is one shared database. That is broader than it needs to be (it could read every table). A dedicated role
limited to `proof_submission`, `proof_link` and `proof_file` (plus the read of `campaign` for the auditor and the audit
insert) is part of P3a, per-service roles and grants, together with the schema split.

## Configuration

| Variable | Used by | Meaning |
|---|---|---|
| `FLAVORS_INTERNAL_KEY` | proof, campaign | shared key of the internal APIs; empty means they answer 503, never open |
| `FLAVORS_PROOF_SUBMIT_WAIT` | proof | how long the creator's "send proof" request waits for campaign's answer (ISO-8601, default `PT3S`) |
| `RABBITMQ_*` / `SPRING_RABBITMQ_*` | proof, campaign | the broker (compose: `rabbitmq`); **required since P2b**: without it the submit is stored and its event waits in the outbox |
| `FLAVORS_CAMPAIGN_URL` | proof | campaign's base URL (default `http://campaign:8080`) |
| `FLAVORS_PROOF_URL` | monolith | proof's base URL (default `http://proof:8080`) |
| `FLAVORS_PROOF_STORAGE_TYPE`, `_PATH`, `_BUCKET`, `_ENDPOINT`, `_REGION`, `_ACCESS_KEY`, `_SECRET_KEY` | proof only | screenshot storage, moved here from the monolith |
| `FLAVORS_PROOF_RECONCILE_INTERVAL`, `_GRACE` | proof | the auditor's schedule (ISO-8601 durations) |

Railway (the single-service production deployment) must give the proof service the bucket variables and the two URLs; the
monolith alone no longer accepts uploads.

## Run it on docker compose

```bash
docker compose -f deploy/compose/docker-compose.yml up -d --build        # identity, brand and proof are in the default stack
```

Log in through identity and call `/api/creator/campaigns/{id}/proof/...` on the gateway (`http://localhost:8088`).

## Behaviour that could not be preserved

- **The campaign row lock** around draft saves and the final submit (see the known gaps above).
- **One transaction for the final submit.** The submit is eventually consistent: her proof is stored at once and campaign
  accepts it moments later (she normally sees the result in the same response). If the campaign moved on, a moment later
  her submission is a draft again and the page says so; she never gets a 503 for this.
- **A repeated send while the answer is pending ignores the request body** (the proof is already final).
- **Draft saves are refused** while a sent proof waits for campaign's confirmation (409).
- The campaign context is read over HTTP with a 3 s connect and 10 s read timeout; a campaign outage makes every proof
  endpoint answer 503 (they all need the campaign's owner and status), where the monolith had no such failure.
- Everything else (status codes, error bodies, validation messages, SQL, image checks, storage) is the monolith's code,
  moved unchanged.
