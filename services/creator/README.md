# Creator registration activation

Creator uses identity's existing internal, key-authenticated user API. It commits
the creator profile, initial social accounts, and registration audit before asking
identity to activate the account. Activation does not issue tokens. Identity
issues tokens during login and refresh, which require an active account.

As in the monolith and brand, creator retries activation once. If both attempts
fail and the account is already active, registration succeeds. Otherwise creator
commits deletion of the local profile and social accounts, asks identity to
delete the pending user on a best-effort basis, and returns the existing 503
when compensation completes.

The status read and compensation are separate from identity's activation
transaction. A timed-out activation can commit after the read, and compensation
can leave that active account without a profile. A process crash after the
profile commit can also leave a pending account with a profile. Identity's sweeper
can delete stale pending users without a profile. If a profile still references
the pending user, the foreign key prevents deletion and the sweeper logs the
case for human intervention.

## Temporary search and portfolio reads

These queries use the shared PostgreSQL database. Creator writes its own profile
and portfolio feature tables.

| Source tables | Calling service | Query implementation and purpose |
| --- | --- | --- |
| `app_user`, `saved_creator` | `CreatorSearchServiceImpl.search` | `CreatorSearchRepository.search` joins identity status to require active users and left-joins the requesting brand's saved records to set the saved flag. The same joins apply to pagination totals. |
| `app_user` | `CreatorSearchServiceImpl.facets` | `CreatorSearchRepository.facets` joins identity status to return ordered, distinct locations and categories of approved creators with active accounts. |
| `campaign` | `PortfolioServiceImpl.featureCampaign` | `PortfolioReadRepository.findCompletedCampaign` matches the campaign ID, owner, and completed status for feature eligibility and the response name. |
| `campaign` | `PortfolioServiceImpl.getMyPortfolio`, profile updates | `PortfolioReadRepository.completedCampaignsForCreator` selects the creator's completed campaigns in descending ID order. |
| `campaign` | `PortfolioViewServiceImpl` | `PortfolioReadRepository.completedCampaignsById` reads completed rows for the stored feature IDs in descending ID order, including the agreed price in cents. |
| `redemption` | `PortfolioViewServiceImpl` | `PortfolioReadRepository.totalsByCampaign` groups by the completed featured campaign IDs and returns redemption counts, pre-discount bill totals, and discount totals. |
| `review`, `campaign` | `PortfolioViewServiceImpl` | `PortfolioReadRepository.reviewsForCreator` joins reviews to the creator's campaigns and returns ratings, text, and timestamps newest first. Reviews of unfeatured campaigns still count. |

Portfolio ROI remains `100 × (revenue − cost) / cost`, rounded half up to
one decimal. Revenue is the sum of bills before discounts. Cost is the
agreed campaign price plus total discounts. A missing agreed price counts
as zero. An unverified result or nonpositive cost has null ROI.

## Storefront and offer-service integration (EEC-101 + EEC-102)

Creator owns the profile, approval/account checks, slug, and public storefront JSON.
Both storefront routes call EEC-102's approved `InternalOffersV1` API through
`StorefrontOfferClient`. Offer owns ACTIVE/expiry/redemption-cap eligibility,
restaurant names, and allowed locations. There are no longer direct
`offer`, `offer_branch`, `redemption`, `campaign` or `brand` reads for storefronts
from creator. Portfolio ROI still has separately documented redemption reads.

For EEC-57, offer consumes `campaign.status-changed` and updates its eligibility projection. Both storefront routes
pick up a removal on their next offer API read. Creator owns storefront composition and checks, and offer owns eligibility.

The temporary shared-DB `app_user` read via `IdentityRegistrationReadRepository.statusOf`
remains for account status. The internal request authenticates with
`X-Flavors-Internal-Key` from `FLAVORS_INTERNAL_KEY`; configure
`FLAVORS_OFFER_URL` (default inside Compose/Kubernetes: `http://offer:8080`).
If the offer service is unavailable, the storefront returns 503 rather than
silently hiding offers. A valid storefront with no live offers still returns 200
with an empty offers array. The public response schema is unchanged.

**Merge ordering:** Creator now requires the EEC-102 offer service to be running
before serving storefronts. This PR includes the identical `InternalOffersV1`
contract approved by Khalil so standalone CI can compile, but deployment/cutover
must be coordinated with EEC-102. Do not merge EEC-101 into an environment
that still routes creator to its service but lacks offer.

## Local deployment

The Compose gateway and Minikube Ingress route `GET /api/public/storefronts/{slug}`
and `GET /api/creator/storefront` to creator. For Compose, use the gateway at
`http://localhost:8088` (or the configured `GATEWAY_PORT`). Creator waits for
campaign readiness and uses the shared `monolith-db` with runtime Flyway disabled.
The creator service owns these API paths.

Compose passes through the Instagram variables below from the launching
environment. Minikube reads them from deployment-managed resources described
in [the Minikube README](../../deploy/k8s/README.md). Both local manifests keep
creator's refresh job off in Phase 4A.

## Instagram and social refresh cutover

- Configure creator with the existing `FLAVORS_INSTAGRAM_CLIENT_ID`,
  `FLAVORS_INSTAGRAM_CLIENT_SECRET`, `FLAVORS_INSTAGRAM_CONFIG_ID`, and
  `FLAVORS_INSTAGRAM_REDIRECT_URI`. The registered redirect URI still uses
  `/api/creator/social/instagram/callback` and must resolve through the gateway.
- Supply the same `FLAVORS_TOKEN_ENCRYPTION_KEY` used for the existing
  `social_account.access_token_enc` rows. The stored format remains AES-256-GCM
  with a 12-byte nonce followed by ciphertext and the 128-bit authentication tag.
- Route both connect and callback to the same servlet session. Use one creator
  replica on cutover, or provide shared session storage or session affinity before
  scaling. An in-flight OAuth flow whose state is still in the monolith's session
  must finish there or restart after cutover.
- **Cutover step (required):** creator's refresh job is off unless
  `FLAVORS_SOCIAL_REFRESH_ENABLED=true`, and it is off when the property is absent.
  The monolith no longer has the job, so set it to `true` on creator (k8s:
  `deploy/k8s/base/creator.yaml`, compose: `deploy/compose/docker-compose.yml`) in
  the same release that ships the creator extraction. Skipping this leaves zero
  schedulers: tokens expire and metrics go stale silently. Before enabling, verify
  that no older monolith build that still runs the job is deployed.
  Preserve any `FLAVORS_SOCIAL_REFRESH_CRON` and `FLAVORS_SOCIAL_REFRESH_ZONE`
  overrides. The defaults remain 03:00 daily in Asia/Beirut and the advisory lock
  key is shared with the monolith.
