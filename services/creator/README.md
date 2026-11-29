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

## Temporary storefront reads

Both storefront routes use `StorefrontService` and the shared PostgreSQL database.
The creator profile and storefront slug are creator-owned.

| Source tables | Query implementation and purpose |
| --- | --- |
| `app_user` | `IdentityRegistrationReadRepository.statusOf` reads the account status by user ID. A storefront requires an active account and an approved, published profile. |
| `offer`, `campaign` | `StorefrontReadRepository.findPublicCandidates` joins by campaign ID and selects the creator's active campaigns with strictly unexpired offers, in descending offer ID order. The projection carries only the offer conditions and cap needed by the storefront. |
| `redemption` | `StorefrontReadRepository.countRedemptions` counts rows by offer ID for capped candidates. A candidate at or above its cap is hidden. |
| `campaign` | `StorefrontReadRepository.campaignBrandId` resolves the surviving offer's campaign to its restaurant. A missing campaign preserves the existing storefront 404. |
| `branch`, `offer_branch` | `StorefrontReadRepository.offerBranches` selects only the campaign brand's branches, in ascending branch ID order, with the existing all-branches or selected-branches rule. |
| `brand` | `StorefrontReadRepository.brandName` reads the business name, with the existing `Restaurant` fallback. |

Validity days and hours are returned as offer conditions. Expiry dates still use
`FLAVORS_CAMPAIGN_ZONE`, defaulting to `Asia/Beirut`, and represent the local date
before the stored expiry instant's local date.

## Local deployment

The Compose gateway and Minikube Ingress route `GET /api/public/storefronts/{slug}`
and `GET /api/creator/storefront` to creator. For Compose, use the gateway at
`http://localhost:8088` (or the configured `GATEWAY_PORT`). Creator waits for
backend readiness and uses the shared `monolith-db` with runtime Flyway disabled.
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
- Creator's refresh job defaults to disabled. Before setting
  `FLAVORS_SOCIAL_REFRESH_ENABLED=true`, verify that no deployed monolith
  still runs the job.
  Preserve any `FLAVORS_SOCIAL_REFRESH_CRON` and `FLAVORS_SOCIAL_REFRESH_ZONE`
  overrides. The defaults remain 03:00 daily in Asia/Beirut and the advisory lock
  key is shared with the monolith.
