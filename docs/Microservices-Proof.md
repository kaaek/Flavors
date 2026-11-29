# Proof service (EEC-95, P2a)

`services/proof` is the first split of the campaign core. It owns **proof submission and evidence storage only**:
drafts, final submissions, links, screenshots and their S3 (or file system) storage. The brand's review *decisions*
stay in campaign (`proof_review`, `ProofReviewService`), because every decision is a campaign state change taken under
the campaign row lock (plan §1.1). The code and tests were moved from `backend/`, with the changes listed below.

## What the service owns

| | |
|---|---|
| Tables | `proof_submission`, `proof_link`, `proof_file` |
| Storage | the screenshots (S3 credentials, `FLAVORS_PROOF_STORAGE_*`); the monolith has none any more |
| Endpoints | `/api/creator/campaigns/{id}/proof` (GET), `.../proof/draft` (PUT), `.../proof/submit` (POST), `/api/brand/campaigns/{id}/proof` (GET), `/api/admin/campaigns/{id}/proof` (GET), `/api/proof-files/{id}` |
| Internal API | `GET /internal/proof/campaigns/{id}/submissions/{sid}` and `.../submissions/latest` (contract `InternalProofV1`) |
| Package names | unchanged (`com.flavors.proof.*`, `com.flavors.exception`) |
| Image | `flavors-proof` (`services/proof/Dockerfile`, built from the repository root) |

The review endpoints (`/api/brand/campaigns/{id}/proof/{sid}/review`, `.../proof/reviews`) are **not** proof's: the gateway
routes them to campaign. The monolith no longer has a copy of the proof controllers, services, mappers, storage adapters,
image validation or their tests, so exactly one copy is live.

The same rules as the brand service apply to the database (same Postgres database as the monolith, Flyway off in the
service, schema changes as new versioned migrations in `backend/src/main/resources/db/migration`), to authentication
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
| `CampaignFacade.markProofSubmitted` | proof to campaign | **write that must commit with a proof change** | `POST /internal/campaigns/{id}/proof-submitted`, see below |

Not touched: payment code (`EscrowReleaseServiceImpl`, `EscrowPayoutServiceImpl`) and Timer C. Payment still reads the
`proof_submission` table through the monolith's read-only copy of `ProofSubmission` (a known coupling in
`docs/package-boundaries.md` §3.1, unchanged and not grown). Money paths are unchanged.

### The final submit is an interim partial saga

In the monolith the creator's final submit was one transaction: it locked the campaign row, changed
`proof_submission` from `DRAFT` to `SUBMITTED`, and moved the campaign to `PROOF_SUBMITTED` with Timer C counting five days.
Two services cannot share that transaction, and the real answer (the `proof.submission-submitted` outbox event and a
campaign consumer, saga design S2) is P2b. Until then, with the captain's decision, the submit works like this:

1. **Proof, local transaction.** It reads the campaign's proof context (no lock), validates exactly as before, and
   commits `DRAFT` to `SUBMITTED` (with the `PROOF_SUBMITTED` audit row).
2. **Campaign, one call.** After the commit, proof calls `POST /internal/campaigns/{id}/proof-submitted` with the round,
   the submission time and the Timer C deadline. Campaign takes its row lock, **re-checks** that it is `ACTIVE` or
   `CORRECTIONS_REQUESTED` at exactly that round, and only then calls `markProofSubmitted`. The call is idempotent: a
   campaign already `PROOF_SUBMITTED` at that round answers `200` and changes nothing (the key is campaign id and round,
   also sent as `Idempotency-Key: <campaignId>:<round>`).
3. **Campaign unreachable or timing out** (connection refused, timeout, 5xx): the creator gets **503** and the
   submission stays `SUBMITTED`. A resubmit finds it (a `SUBMITTED` row of the open round while the campaign is still
   accepting that round) and **replays the same call** instead of starting over. Her request body is ignored on a replay:
   the evidence is already final. Meanwhile a draft save for that round answers 409 ("waiting for confirmation").
4. **Campaign refuses** (`409`: cancelled, expired, disputed, another round, ...): proof **compensates** by putting the
   submission back to `DRAFT` (links and screenshots kept, `PROOF_SUBMISSION_REVERTED` audit row) and the creator gets a
   clear **409**, so no `SUBMITTED` proof exists for a campaign that never accepted it.
5. **Detection.** `UnacceptedSubmissionAuditor` runs every `FLAVORS_PROOF_RECONCILE_INTERVAL` (5 minutes) and logs
   `PROOF_SUBMISSION_UNACCEPTED` for each `SUBMITTED` proof, older than `FLAVORS_PROOF_RECONCILE_GRACE` (2 minutes), whose
   campaign is still `ACTIVE` or `CORRECTIONS_REQUESTED` at that round (a cross-read of `campaign`). It does not repair.

### Known gaps, to be closed by the outbox flow (P2b)

- **Stuck until the creator retries.** If the call fails and the creator never sends again, the proof stays `SUBMITTED`,
  the campaign stays `ACTIVE` and Timer C never starts. The auditor logs it; nothing repairs it automatically.
- **Failed compensation.** If campaign refused and putting the submission back to `DRAFT` also failed (proof's database
  down at that moment), the proof stays `SUBMITTED` against a campaign that moved on. Only the error log
  `PROOF_SUBMISSION_NOT_REVERTED` records it; the auditor cannot tell it from a legitimately accepted proof of a campaign
  that was cancelled afterwards.
- **No campaign row lock while editing.** Draft saves and the final submit used to hold the campaign lock, so a brand's
  cancel or a timer could not interleave with an edit. Now the status is *read*, not reserved. The campaign's re-check
  on `proof-submitted` is what keeps a proof from being accepted after the campaign moved on; an edit that races a state
  change may be stored as a draft for a campaign that just stopped accepting proof (it is never accepted). The
  validation that does not need the lock (status must allow editing, round, link and screenshot rules) is kept. The
  draft row is locked instead (`SELECT ... FOR UPDATE`), and the unique indexes of V5 stay: two concurrent final
  submits still produce exactly one version, the loser getting the same 409 as before.
- **Timer C starts at campaign's acceptance**, a moment after the commit in proof, and the deadline is computed from the
  submission time, as before.

## Temporary cross-reads (replace in the data-ownership phase)

| # | Reader | Reads | Why | Replaced by |
|---|---|---|---|---|
| 1 | proof service, `UnacceptedSubmissionAuditor` | `campaign.status`, `correction_rounds_used` | find a `SUBMITTED` proof the campaign has not accepted | the outbox event flow (P2b) makes the gap disappear |
| 2 | proof service, audit | writes the monolith's `audit_log` | the platform `AuditLogger` writes `audit_log`; shared in Phase 1 | the service's own `audit_log` |
| 3 | monolith, payment (`EscrowReleaseServiceImpl`, `EscrowPayoutServiceImpl`) and campaign JPQL (`findOverdueProofCampaignIds`, `findApprovedReleaseCandidates`, `ProofReviewRepository.findByCampaignId`) | `proof_submission` through the read-only copies `ProofSubmission`, `ProofSubmissionStatus`, `ProofSubmissionRepository` that stay in `backend/` | release and freeze decide from the latest submission and the review rows (design S3, S5) | the `AuthorizeRelease` / `FreezeEscrow` command carrying the facts (P2b); these entries of the allow-list shrink then |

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
| `FLAVORS_CAMPAIGN_URL` | proof | campaign's base URL (default `http://backend:8080`; campaign is still the monolith) |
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
- **One transaction for the final submit.** A creator can now see a 503 after her proof was stored, and a 409 after a
  campaign that moved on refused it; a resubmit completes the first, and the second leaves her a draft.
- **A replayed submit ignores the request body** (the proof is already final).
- **Draft saves are refused** while a sent proof waits for campaign's confirmation (409).
- The campaign context is read over HTTP with a 3 s connect and 10 s read timeout; a campaign outage makes every proof
  endpoint answer 503 (they all need the campaign's owner and status), where the monolith had no such failure.
- Everything else (status codes, error bodies, validation messages, SQL, image checks, storage) is the monolith's code,
  moved unchanged.
