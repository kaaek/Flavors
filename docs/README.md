# Flavors

Flavors connects F&B brands (restaurants, cafés) with verified food creators.
It covers each campaign from the escrow payment to the QR-code redemption in
the restaurant, so brands see their real ROI.

EECE 430 course project, Fall 2026–27. Three two-week sprints:

| Sprint | Dates | Goal |
|---|---|---|
| 1 (v0) | 22 Oct – 5 Nov | Foundation: accounts, verified portfolios, creator search |
| 2 (v1) | 5 – 19 Nov | Booking to payout: campaign, escrow, delivery proof, release |
| 3 (v2) | 19 Nov – 3 Dec | Redeem offers, track ROI |

## Tech stack

| Layer | Choice |
|---|---|
| Backend | Java 25, Spring Boot 4, Maven |
| Database | PostgreSQL 17, schema managed by Flyway |
| Frontend | React + TypeScript + Vite |
| Deployment | Eight Spring Boot services, a React web image, RabbitMQ and PostgreSQL behind an Nginx gateway; Docker Compose and Kubernetes (Minikube overlay), see [Architecture.md](Architecture.md) |
| CI/CD | GitHub Actions |

## Prerequisites

- **JDK 25** (e.g. Eclipse Temurin 25). Check: `java -version`
- **Node.js 22 LTS** and npm. Check: `node -v`
- **Docker** with Docker Compose, for the local database and the Testcontainers tests. Check: `docker compose version`
- **Git**
- **VS Code** is recommended. When you open the repo it suggests the extensions listed in `.vscode/extensions.json`; accept them.

## Repository layout

Paths are relative to the repository root. Entries marked *(planned)* arrive with EEC-27 (project foundation).

```
services/     Eight Spring Boot services (identity, creator, brand, campaign, proof, payment, offer, notification) and a template
libs/         Shared contracts and platform libraries
deploy/       Gateway, web image, Docker Compose and Kubernetes (Minikube) configuration
e2e/          End-to-end journey runner
frontend/     React + TypeScript single-page app (Vite)
docs/         This README and Architecture.md (design: schema, security, audit log, CI/CD)
design/       Brand identity: logo, tokens, components, illustrations, style guide (open the .html files in a browser)
.github/      Pull request template; CI/CD workflows (ci.yml, deploy-production.yml)
Dockerfile    Builds the campaign service image (the other services have their own Dockerfile under services/)
docker-compose.yml  Local Postgres for development
railway.json  Legacy Railway settings for the campaign image (automatic staging deployment is paused)
```

See [Architecture.md](Architecture.md) for how the system is built and why. The backend's `campaign`, `proof` and
`payment` packages and the interfaces between them are in [package-boundaries.md](package-boundaries.md): read it before
adding a payment or campaign feature. The approved EEC-95 designs are the [money-flow design](EEC-95-money-flow-design.md) (states, sagas, events, tests; [which test proves which, and the cutover checklist](EEC-95-race-tests.md)) and the [migration plan](EEC-95-migration-plan.md) (service map, phases, freeze rule, Kubernetes shape).

## Styling pages (brand identity, EEC-86)

The brand lives in `design/`. Open `design/styleguide.html`, `design/components.html` (every component, with its markup)
and `design/screens.html` (sample role screens) in a browser. Rules when you build a page:

- Use the `fl-` classes from `design/components.html` (`fl-btn fl-btn--primary`, `fl-field`, `fl-chip`, `fl-card`, ...).
  Copy the markup pattern from the sheet.
- No hard-coded colors, fonts or spacing. If you need a value, use a `--color-*`, `--space-*` or `--font-*` token.
  Never use `--palette-*` in components.
- Plain elements already look right (`index.css` styles bare `<input>`, `<label>`, `<table>`, headings). A bare `<button>`
  is the **primary** action (paprika); use `fl-btn--outline` or `fl-btn--secondary` for the others.
- Status chips carry a symbol so meaning never depends on color alone. Use the existing tone for each state.
- Playful art (stickers, spot illustrations) only in empty states, success and the 404 page. Never on payment, escrow,
  dispute or error screens.
- Marcellus (display) is for headings and big numbers only; Lato does everything else.

**Adding a page (EEC-86):** logged-in pages render inside the role's top bar (`layout/AppShell.tsx`), so a page returns a `<div>`,
not its own `<main>` or nav. Add its `<Route>` inside the role's area in `App.tsx`, and its link to `layout/navItems.ts` (the only
list of top bar links; `linkAudit.test.tsx` fails if a link leads nowhere). Start the page with the header pattern
(`<header className="fl-pagehead">`), arrange content with the helpers in `layout/layout.css` (`fl-stack`, `fl-row`, `fl-stats`,
`fl-kv`), draw icons with `<Icon name="..."/>`, and never add a page background of your own: the cream pattern is set once for the
whole app.

**Changing the design:** edit the sources in `design/` (`tokens/build-tokens.py`, `components.css`), then run
`design/sync-to-frontend.sh` and commit both. The script copies them into `frontend/src/styles/` and `frontend/public/`
because the Docker build only sees `frontend/`. Never edit the copies by hand. Illustrations regenerate with
`python3 design/illustrations/build-illustrations.py`.

## Running locally

Start the database, then the backend, then the frontend (three terminals, from the repository root):

```bash
docker compose up -d db                                   # Postgres on localhost:5432
cd services/campaign && SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run     # API on http://localhost:8080
cd frontend && npm install && npm run dev                 # app on http://localhost:5173
```

To create the admin account on startup, also set `FLAVORS_SEED_ADMIN_ENABLED=true`, `FLAVORS_ADMIN_EMAIL` and
`FLAVORS_ADMIN_PASSWORD` for the backend.

Password-reset email defaults to SMTP for local development (an SMTP catcher at port 1025 or configured
`MAIL_*` variables). Railway Hobby staging uses Resend over HTTPS: set `FLAVORS_MAIL_PROVIDER=resend`,
`RESEND_API_KEY`, `FLAVORS_MAIL_FROM` (verified sender) and `FLAVORS_APP_BASE_URL` (HTTPS staging URL).
The public password-reset response remains generic to avoid revealing whether an email is registered.

To try the production image: `docker build -t flavors .`, then run it with the `PG*` variables pointing at a database.

### Frontend

```bash
cd frontend
npm install          # first time only
npm run dev          # http://localhost:5173, proxies /api to the backend on :8080
npm test             # Vitest
npm run lint         # oxlint
npm run format:check # Prettier (npm run format fixes)
npm run build        # type-check + production build into frontend/dist
```

### Backend tests

```bash
cd services/campaign      # from the repository root
./mvnw verify    # unit tests + integration tests (*IT) against a throwaway Postgres
```

The tests start Postgres in Docker through Testcontainers, so Docker must be running and
your user must be able to use it. On Linux: `sudo usermod -aG docker $USER`, then log out
and back in. The first run downloads the `postgres:17-alpine` image.

### Run the backend without a local database

`services/campaign/src/test/java/com/flavors/TestFlavorsApplication.java` starts the app against a
Testcontainers Postgres. Run its `main` from VS Code, or use `./mvnw spring-boot:test-run`.

### Offer claim keys (EEC-42)

The diner claim flow runs through the Compose gateway and the offer service, which needs two different keys:
`FLAVORS_CLAIM_ENCRYPTION_KEY` (encrypts the phone number) and `FLAVORS_CLAIM_LOOKUP_KEY` (keys the phone lookup
hash). Each is 32 random bytes in Base64; generate one with `openssl rand -base64 32`.

Compose and the Kubernetes base (`flavors-secrets`: `offer-claim-encryption-key`, `offer-claim-lookup-key`) ship
throwaway values, so claiming works locally out of the box. Every real environment sets its own and keeps them
stable: changing them makes earlier claims unreadable and unmatchable. Without the keys, new claims return 503
while the other offer routes stay available. No new database migration is needed.

### Upgrade the full Compose stack to campaign (EEC-112)

This upgrade assumes [standalone payment is already in use](EEC-95-payment-cutover-runbook.md). Keep the same
Compose project name and configuration so `monolith-db` keeps its `<project>_monolith-db` volume. `campaign-db`
is reserved for the database split. Take a backup and schedule a maintenance window for the route change. If proof
screenshots are stored in a container's local `/tmp/proof-files`, back them up before recreating `proof`.

1. From the old checkout, stop the old `backend` service so the two workloads never run their consumers and jobs
   together. Set `project` to the existing stack's project name (`flavors` by default).

   ```bash
   project=flavors
   docker compose -p "$project" -f deploy/compose/docker-compose.yml stop backend
   ```

2. Switch to the EEC-112 release and bring up the stack under the same project name. Recreate the gateway so nginx
   loads the new routing. Verify `/actuator/health` through the gateway and check that the existing data and Flyway
   history are present in `monolith-db`.

   ```bash
   docker compose -p "$project" -f deploy/compose/docker-compose.yml up -d --build --wait
   docker compose -p "$project" -f deploy/compose/docker-compose.yml up -d --no-deps --force-recreate gateway
   docker compose -p "$project" -f deploy/compose/docker-compose.yml exec -T monolith-db \
     psql -U monolith -d monolith -c 'SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;'
   ```

3. Find the stopped container with both the project and service labels. Replace `BACKEND_CONTAINER_ID` with the
   ID of the old `backend` container. Keep `monolith-db` and its named volume. Avoid `down --volumes` and orphan
   pruning during the cutover, since other containers may share the project name.

   ```bash
   docker ps -a --filter "label=com.docker.compose.project=$project" --filter "label=com.docker.compose.service=backend"
   docker rm BACKEND_CONTAINER_ID
   ```

For Kubernetes, see [upgrading an existing deployment](../deploy/k8s/README.md#upgrade-an-existing-deployment-eec-112).
Run the [end-to-end suite](../e2e/README.md) on a disposable stack with demo payments and simulated payouts.

The EEC-112 Compose upgrade test kept the same Postgres container and volume, the existing test record, and all 22
Flyway entries after retiring `backend`. The renamed stack passed all 24 end-to-end checks, including both payment
flows and all eight race and contract cases.

## Branch conventions

```
main ◄── release/sprint-N ◄── develop ◄── EEC-NN-short-name
```

| Branch | Purpose | Created from | Merged into | Deploys to |
|---|---|---|---|---|
| `main` | What runs in production | (initial commit) | | **Production**, after a reviewer approves the deployment |
| `release/sprint-N` | The sprint's release candidate, frozen at sprint end | `develop` | `main` via PR | |
| `develop` | Integration branch; all finished work lands here | `main` | `release/sprint-N` via PR | Automatic Railway staging deployment is intentionally paused pending the final microservices deployment strategy. |
| `EEC-NN-short-name` | One feature/story | `develop` | `develop` via PR | |

Rules:

- **Name feature branches after the Jira issue:** `EEC-NN-short-name`, lowercase words joined by hyphens.
  Example: `EEC-27-foundation`. Jira links the branch to the issue automatically.
- **Never push directly to `main` or `develop`.** Every change goes through a pull request
  that needs **1 approval** and **passing CI**.
- **PR titles:** `EEC-NN: short summary`, e.g. `EEC-27: Project foundation`.
- **Commit messages:** start with the key, e.g. `EEC-27: Add audit log triggers`. Keep commits small,
  with one logical step each, so reviewers can read them one at a time.
- **Keep your branch current:** before opening a PR, merge (or rebase onto) the latest `develop`.
- **Sprint end:** create `release/sprint-N` from `develop`, open a PR `release/sprint-N` → `main`,
  and merge it after the demo check. Fixes found on the release branch go back into `develop` too.

Typical flow:

```bash
git switch develop && git pull
git switch -c EEC-31-creator-registration
# ...work, commit...
git push -u origin EEC-31-creator-registration
# open a PR into develop on GitHub
```

## Contributing

The pull-request process (reviewers, template, checks) is in [CONTRIBUTING.md](../CONTRIBUTING.md). Read [Architecture.md](Architecture.md) first: it settles the schema, security and conventions. This
section covers what you need day to day on top of it.

### Database changes

- The whole MVP schema already exists (V1–V5). Find your tables in
  [Architecture.md §4.4](Architecture.md#44-which-story-uses-which-table) and check the comments in the
  migration files: they say which rules the database enforces and which ones your code must enforce.
- **Never edit a migration that is merged.** Add a new file `V<n>__<what>.sql`.
- **Claim your version number in the team chat before you create the file.** Two branches that both add V6
  make Flyway refuse to start for whoever merges second. If someone merged your number first, rename yours
  to the next free one before merging.
- Follow the conventions in [Architecture.md §4.1](Architecture.md#41-conventions) (cents as `bigint`,
  `timestamptz`, `varchar` + `CHECK` for statuses, indexed foreign keys, no `ON DELETE CASCADE`).

### Adding a feature (layers)

The code is organised by layer, with the same package names everywhere (see
[Architecture.md §3.1](Architecture.md#31-package-layout-n-layered)). For a story that adds, say, campaigns:

| Layer | You add | Example to copy |
|---|---|---|
| `entity/` | `Campaign`, matching the table in the migration | `AppUser` |
| `enums/` | `CampaignStatus` | `UserStatus` |
| `repository/` | `CampaignRepository extends JpaRepository<Campaign, Long>` | `AppUserRepository` |
| `service/` + `service/impl/` | `CampaignService` interface and `CampaignServiceImpl` (`@Service`, `@Transactional`) | `AuditLogger` / `AuditLoggerImpl` |
| `dto/` | request and response records | `MeResponse` |
| `mapper/` | `CampaignMapper` (`@Component`) | `MeMapper` |
| `controller/` | `CampaignController` under `/api/brand/...` etc., calling the service and returning DTOs | `MeController` |
| `exception/` | domain exceptions the service throws | `IdempotencyConflictException` |

Controllers return DTOs, never entities. Tests go in the matching test package.

### JPA entities

- Write entities only for the tables your story uses, in `com.flavors.entity` (enums in `com.flavors.enums`).
  [`AppUser`](../services/campaign/src/main/java/com/flavors/entity/AppUser.java) is the example to copy.
- Hibernate checks every entity against the schema at startup (`ddl-auto: validate`), and every integration
  test starts the app. **One entity that doesn't match its table breaks every test**, so run
  `./mvnw verify` before pushing.
- Type mapping: `timestamptz` → `Instant`, `date` → `LocalDate`, `*_cents` → `long`, status columns →
  an enum with `@Enumerated(EnumType.STRING)`, `jsonb` → `@JdbcTypeCode(SqlTypes.JSON)`.

### Endpoints and security

- Put each endpoint under the area of the role that may call it: `/api/creator/`, `/api/brand/`,
  `/api/admin/`, or `/api/public/` for diner pages. `SecurityConfig` then returns 401/403 for you; don't add
  role checks by hand.
- Get the logged-in user with `@AuthenticationPrincipal CurrentUser user` (`user.getId()`, `user.getRole()`).
- The role check doesn't know who owns what. "This campaign belongs to the current brand" (NF-1) is checked
  in your service, using `user.getId()`.
- Errors go back as JSON `ProblemDetail` (see [Architecture.md §5](Architecture.md#5-security--built)).
- Frontend: every POST/PUT/PATCH/DELETE must send the value of the `XSRF-TOKEN` cookie in the
  `X-XSRF-TOKEN` header, or it gets a 403. The API client in step 9 will do this for you.

### Tests

- **Controller tests** (`*Test`, fast, no database): `@WebMvcTest(YourController.class)` +
  `@Import(SecurityConfig.class)` (plus any mapper the controller uses: `@WebMvcTest` only loads the web layer), logging in with
  `.with(user(new CurrentUser(id, email, Role.BRAND, "x", true)))`. See
  [`MeControllerTest`](../services/identity/src/test/java/com/flavors/controller/MeControllerTest.java).
- **POST/PUT/DELETE in tests** need the CSRF cookie and header, as in
  [`RoleGuardTest`](../services/campaign/src/test/java/com/flavors/config/RoleGuardTest.java)
  (`.cookie(new Cookie("XSRF-TOKEN", t)).header("X-XSRF-TOKEN", t)`). Spring's `csrf().asHeader()` helper
  does **not** work with this setup.
- **Database tests** (`*IT`): `@SpringBootTest` + `@Import(TestcontainersConfiguration.class)`. All tests share
  one database and nothing is rolled back, so give each test its own data (e.g. random emails) and never rely
  on a table being empty. See the tests in `services/campaign/src/test/java/com/flavors/db/`.

### Open decisions

- **SPIKE-1** (which social platform) and **SPIKE-2** (which payment provider) are still open. The `platform`
  and `provider` columns accept any text until then; don't hard-code one value.

## Deployment setup (one-time, by the repository admin)

The workflows in `.github/workflows/` deploy to Railway, but they need the following to exist first.
Nothing here is in git because it is account configuration and secrets.

**Railway** (https://railway.com)

1. Create a project `flavors` with two environments, `staging` and `production`.
2. In each environment add a **PostgreSQL** service, a private Railway **Bucket** named `proof-files`, and an **app** service. Create the bucket in the same region as the app. The app service builds from this
   GitHub repository using `railway.json` (Dockerfile build, health check `/actuator/health`). Name it `app`, or set
   the GitHub variable `RAILWAY_SERVICE` to its name.
3. On each app service set the variables below. Reference the database service's variables rather than copying
   values, so they follow the database:

   | Variable | Value |
   |---|---|
   | `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD` | `${{Postgres.PGHOST}}` etc. (Railway reference variables) |
   | `FLAVORS_PROOF_STORAGE_TYPE` | `s3` |
   | `FLAVORS_PROOF_STORAGE_BUCKET` | `${{proof-files.BUCKET}}` |
   | `FLAVORS_PROOF_STORAGE_ENDPOINT` | `${{proof-files.ENDPOINT}}` |
   | `FLAVORS_PROOF_STORAGE_REGION` | `${{proof-files.REGION}}` |
   | `FLAVORS_PROOF_STORAGE_ACCESS_KEY` | `${{proof-files.ACCESS_KEY_ID}}` |
   | `FLAVORS_PROOF_STORAGE_SECRET_KEY` | `${{proof-files.SECRET_ACCESS_KEY}}` |
   | `FLAVORS_SEED_ADMIN_ENABLED` | `true` (can be switched off after the first start) |
   | `FLAVORS_ADMIN_EMAIL`, `FLAVORS_ADMIN_PASSWORD` | the first admin's login; use a strong password |
   | `FLAVORS_APP_BASE_URL` | the public app URL used in password-reset links |

   > **EEC-95 P2a:** delivery-proof endpoints and the `FLAVORS_PROOF_STORAGE_*` variables above now belong to the proof
   > service (`services/proof`, image `flavors-proof`), not to this app: the monolith has no proof upload any more, and
   > needs `FLAVORS_PROOF_URL` and `FLAVORS_INTERNAL_KEY` to read proof. A single-service Railway deployment of the
   > monolith therefore no longer serves proof (the same applies to the brand and identity services); see
   > `docs/Microservices-Proof.md`.
   | `FLAVORS_MAIL_PROVIDER` | `resend` for Railway Hobby staging; defaults to `smtp` for local development |
   | `RESEND_API_KEY` | Resend API credential; secret, staging only |
   | `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD` | SMTP settings for local development (not used with Resend) |
   | `FLAVORS_MAIL_FROM` | the From address for password-reset email |
   | `SPRING_PROFILES_ACTIVE` | `prod` on the production environment: it loads `application-prod.yml`, which switches the Swagger docs off. Leave it unset (or `staging`) on staging, where the docs stay on |

4. Generate a public domain for each app service (Settings, Networking).
5. In each environment create a **project token** (Project settings, Tokens).

**GitHub** (repository Settings)

| Where | Name | Value |
|---|---|---|
| Secrets | `RAILWAY_TOKEN_STAGING` | the staging project token |
| Secrets | `RAILWAY_TOKEN_PRODUCTION` | the production project token |
| Variables | `STAGING_URL` | e.g. `https://flavors-staging.up.railway.app` (no trailing slash) |
| Variables | `PRODUCTION_URL` | the production domain |
| Variables | `RAILWAY_SERVICE` | only if the app service is not named `app` |
| Environments | `production` | add **Required reviewers**, so a production deploy waits for approval |

After CI has run once, add its checks (`backend`, `frontend`, `docker`) as **required status checks** in the branch
protection rules of `main` and `develop`.

## Environment variables

Nothing secret is committed. Locally, the `dev` profile has defaults that match `docker-compose.yml`.
On Railway, the variables are set per environment (staging, production).

| Variable | Used for | Example / default |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | Which config profile to load: `dev`, `staging` or `prod` | `dev` |
| `PORT` | HTTP port the app listens on (Railway sets it) | `8080` |
| `PGHOST` | Postgres host | `localhost` |
| `PGPORT` | Postgres port | `5432` |
| `PGDATABASE` | Database name | `flavors` |
| `PGUSER` | Database user | `flavors` |
| `PGPASSWORD` | Database password | (local default from `docker-compose.yml`) |
| `FLAVORS_SEED_ADMIN_ENABLED` | Create the admin account on startup if it doesn't exist | `false` |
| `FLAVORS_ADMIN_EMAIL` | Email of the seeded admin (required when seeding is enabled) | `admin@flavors.local` |
| `FLAVORS_ADMIN_PASSWORD` | Password of the seeded admin (required when seeding is enabled) | (never commit) |
| `FLAVORS_APP_BASE_URL` | Public base URL used in password-reset links (HTTPS staging frontend URL when using Resend) | `http://localhost:5173` |
| `FLAVORS_MAIL_PROVIDER` | Mail transport: `smtp` locally or `resend` over HTTPS | `smtp` |
| `RESEND_API_KEY` | Resend HTTPS API credential (never commit) | (empty) |
| `MAIL_HOST` | SMTP host | `localhost` |
| `MAIL_PORT` | SMTP port | `1025` |
| `MAIL_USERNAME` | SMTP username, when authentication is enabled | (empty) |
| `MAIL_PASSWORD` | SMTP password, when authentication is enabled | (never commit) |
| `MAIL_AUTH` | Enable SMTP authentication | `false` |
| `MAIL_STARTTLS` | Enable SMTP STARTTLS | `false` |
| `FLAVORS_MAIL_FROM` | From address for password-reset email | `no-reply@flavors.local` |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD`, `RABBITMQ_VHOST` (or `SPRING_RABBITMQ_*`) | The message broker. **Required since EEC-95 P2b** for payments, proof submission and payouts to complete: campaign, proof and payment exchange commands and events through it (Architecture.md §22). Locally `docker compose up -d rabbitmq` (root `docker-compose.yml`, `flavors` / `flavors-dev-pw`, management UI on 15672) | `localhost`, `5672`; the `dev` profile uses `flavors` / `flavors-dev-pw` |
| `FLAVORS_PROOF_SUBMIT_WAIT` | How long the creator's "send proof" request waits for campaign's answer before it returns the state as it is (proof service) | `PT3S` |
| `FLAVORS_PROOF_STORAGE_TYPE` | Delivery-proof screenshot storage adapter (read by the **proof service**, `services/proof`, since EEC-95 P2a) | `filesystem` in dev/tests; `s3` elsewhere |
| `FLAVORS_PROOF_STORAGE_PATH` | Local proof screenshot directory; used only by the `filesystem` adapter | `./data/proof-files` |
| `FLAVORS_PROOF_STORAGE_BUCKET` | Railway Bucket's globally unique S3 name (`BUCKET`, not `RAILWAY_BUCKET_NAME`) | (required for `s3`) |
| `FLAVORS_PROOF_STORAGE_ENDPOINT` | Railway Bucket's base S3 endpoint | (required for `s3`) |
| `FLAVORS_PROOF_STORAGE_REGION` | Railway Bucket's S3 region | (required for `s3`) |
| `FLAVORS_PROOF_STORAGE_ACCESS_KEY` | Railway Bucket access-key id | (required for `s3`; never commit) |
| `FLAVORS_PROOF_STORAGE_SECRET_KEY` | Railway Bucket secret access key | (required for `s3`; never commit) |

The `PG*` names match what Railway's Postgres service exposes, so staging and production need no renaming.

### Delivery-proof screenshot storage (EEC-46)

Development and tests write private screenshots under `FLAVORS_PROOF_STORAGE_PATH`. Staging and production use one
private Railway Bucket instance per environment. In Railway, create the bucket first and then add the six app-service
variables above as **reference variables** using Railway's autocomplete; do not copy credential values into Git.

The browser never receives a bucket credential or object key. It uploads through the backend, and authorized users read
screenshots through `/api/proof-files/{fileId}`. The backend checks the campaign owner and submission state before proxying
the private object. No bucket CORS rule or public access is needed.

### Delivery-proof review (EEC-47)

Brands can record a review, request up to two correction rounds, and read the decision history and agreed delivery terms.
Creator and admin history is read-only. Both campaign pages show the decisions; brands decide on theirs. This adds no
environment variables. See
[Architecture section 19](Architecture.md#19-campaign-delivery-review-uc-f61-eec-47---built-payment-follow-ups-deferred) for the API and limits.

EEC-45 Step 3 authorizes release atomically with approval and can recover older approved reviews missing an operation.
Approval leaves escrow `HELD`; Step 5 freezes escrow atomically with rejection. Step 6 can confirm simulated
payouts; real payouts and dispute creation remain pending. A recorded approval/rejection reports its
`requiredFollowUp`; it does not mean money has moved or a dispute exists. Step 4 schedules Timer C authorization,
but payout execution remains deferred until the payment integration is present.

### Connecting Instagram (EEC-33, EEC-88)

Creators connect their Instagram professional account through **Unified Login** (Meta no longer offers the older
"Instagram Login" to new apps). All five variables are optional: without them the app starts normally, and
*Connect Instagram* answers "not available yet" (HTTP 503).

| Variable | Used for | Example / default |
|---|---|---|
| `FLAVORS_INSTAGRAM_CLIENT_ID` | The **Meta app id** (App settings → Basic) | (none) |
| `FLAVORS_INSTAGRAM_CLIENT_SECRET` | The **Meta app secret**, same page | (never commit) |
| `FLAVORS_INSTAGRAM_CONFIG_ID` | The configuration made in the Meta app (below) | (none) |
| `FLAVORS_INSTAGRAM_REDIRECT_URI` | Where Meta sends the browser back. Must be registered exactly in the Meta app | `https://<app domain>/api/creator/social/instagram/callback` (local: `http://localhost:5173/api/creator/social/instagram/callback`) |
| `FLAVORS_TOKEN_ENCRYPTION_KEY` | Encrypts the access tokens stored in `social_account`. 32 random bytes in Base64: `openssl rand -base64 32`. Use a different key per environment, and don't change it afterwards (stored tokens could no longer be read, and creators would have to reconnect) | (never commit) |

**Setting up the Meta app (once)**

1. developers.facebook.com → create an app → use case **Manage messaging & content on Instagram** → *API setup with Unified login*.
2. Create a **configuration**: login variation *General*, access token *System-user token*, expiration **Never**, business asset
   *Instagram account*, permissions **`instagram_basic`** and **`instagram_manage_insights`** only. Its id is `FLAVORS_INSTAGRAM_CONFIG_ID`.
   (A token that expires would make every creator reconnect: the app does not renew it.)
3. Register the redirect URL of every environment (localhost, staging, production) in the same page.
4. In the app's *Roles*, add the Instagram accounts that will connect as **Instagram testers** and accept the invite in Instagram.
   While the app is in Development mode only people with a role on it can connect.
5. The Instagram account must be a professional (Creator or Business) account that belongs to a **business portfolio**: at login
   the creator picks the portfolio and the account to share. No Facebook Page is needed.

How it runs: *Connect* sends the browser to Facebook's login dialog with the configuration id. Meta redirects back with a one-time
code, the server trades it for a system-user token (kept encrypted) and reads the shared account from
`/me/assigned_instagram_accounts`. The token belongs to the creator's business portfolio and stops working only if she removes
the app or moves the account; then the next daily pull shows "Needs reconnection".

### Daily social refresh (EEC-37)

Every connected account is pulled once a day by the **creator service** (the monolith no longer has this job). A failed
pull keeps the last figures and shows "Needs reconnection". The job does nothing where the Instagram settings or
`FLAVORS_TOKEN_ENCRYPTION_KEY` are missing, so a half-configured environment never flags anyone.

| Variable | Used for | Default |
|---|---|---|
| `FLAVORS_SOCIAL_REFRESH_CRON` | When the job runs (Spring cron: seconds first) | `0 0 3 * * *` (03:00) |
| `FLAVORS_SOCIAL_REFRESH_ZONE` | Time zone of the cron | `Asia/Beirut` |
| `FLAVORS_SOCIAL_REFRESH_ENABLED` | `true` turns the job on (creator only). Off when unset | `false` |

**Cutover runbook:** set `FLAVORS_SOCIAL_REFRESH_ENABLED=true` on `creator` in the same release that ships the
creator extraction (see [services/creator/README.md](../services/creator/README.md)). Until then no refresh runs
anywhere, so tokens expire and metrics go stale silently.

To try it locally, set the cron to every minute: `FLAVORS_SOCIAL_REFRESH_CRON="0 * * * * *"`.

## Whish Money payments (EEC-44)

Run the standalone [payment service](Microservices-Payment.md) for checkout and execution. The Compose and
Minikube stacks route payment URLs to it. Campaign owns its read APIs and the shared Flyway migrations.
Railway environments serving payment need a standalone payment deployment and routing for these URLs.
See the [payment deployment runbook](EEC-95-payment-cutover-runbook.md).

Brands pay for accepted campaigns through Whish Money (collect only; the money is held as a Flavors ledger state, see
[Architecture.md §17](Architecture.md#17-pay-and-hold-the-campaign-payment-uc-f71--built)). Set provider options in
the payment service's environment. Collection defaults to disabled. Compose defaults to the mock provider for development.

| Variable | Used for | Default |
|---|---|---|
| `WHISH_MODE` | `mock` or `demo` for development, `sandbox` or `live` for Whish, or `disabled` | `disabled` in the service, `mock` in Compose |
| `WHISH_BASE_URL` | Whish API base, e.g. the sandbox `https://lb.sandbox.whish.money/itel-service/api` | (none, required for `sandbox`/`live`) |
| `WHISH_CHANNEL` | Merchant channel, sent as the `channel` header | (none) |
| `WHISH_SECRET` | Merchant secret, sent as the `secret` header. Never log or commit it | (none) |
| `WHISH_WEBSITE_URL` | Merchant website, sent as the `websiteurl` header | (none) |
| `FLAVORS_APP_BASE_URL` | Public app address for checkout and return. Whish requires a public HTTPS callback address | `http://localhost:8088` in the service |

The paths of the Whish API (`/payment/whish` to create a payment, `/payment/collect/status` to check it) are set in the
`flavors.whish.create-path` and `flavors.whish.status-path` properties.

**What the merchant account must provide before `sandbox` or `live`:**

1. Whish merchant credentials (channel, secret, website URL) for the sandbox and for production.
2. The official Whish API specification. Everything the adapter knows comes from unofficial notes: the paths, the headers,
   the callback format, the limits (reported as 1 to 5,000 USD) and whether USD cards and wallets are both enabled.
3. The public HTTPS domains that Whish whitelists for the callback and redirect URLs (the deployed backend, e.g. Railway).
4. Separate confirmation of creator payout/transfer, refund, and status-query capabilities. The current collection
   adapter implements none of these; do not infer them from a Whish account or collection credentials.


### EEC-90 — Password-reset email via HTTPS on Railway Hobby (staging)

Railway Hobby restricts outbound SMTP. To send real password-reset messages from staging, Flavors supports
Resend's HTTPS `POST /emails` API behind the existing `PasswordResetMailSender` interface. The one-hour
reset-token lifetime, after-commit event listener, and privacy-preserving generic response are unchanged.

1. Ask the team owner to create a Resend account, verify a sending domain/subdomain and configure its DNS records.
2. Create a sending-enabled API key in Resend; do not commit, screenshot, or share it.
3. With the owner's approval, add these variables to **Railway staging app only**:
   `FLAVORS_MAIL_PROVIDER=resend`, `RESEND_API_KEY=<secret>`,
   `FLAVORS_MAIL_FROM=Flavors <reset@verified-domain.example>` and
   `FLAVORS_APP_BASE_URL=https://<exact-staging-frontend-host>`.
4. While automatic Railway staging deployment is paused, wait for a coordinated staging deployment
   before running this check. Keep production settings unchanged. Test with an account you control
   and confirm the link works once, expires, and leads back to staging. Check the Resend
   delivery dashboard and the application's sanitized mail error logs if a message does not arrive.

The application fails startup if Resend is selected without an API key, with a malformed or local
sender address (including display-name format), or without an HTTPS app base URL.
Sender-domain ownership and verification are enforced by Resend, NOT validated locally at startup. `MAIL_*` SMTP variables are ignored in Resend mode. An accepted
Resend API response is not proof of inbox delivery. API tests mock HTTP and send no real email.

### Password-reset delivery diagnostics and security

- The generic response is intentional, even when a message cannot be sent; it prevents exposing whether an address exists.
- After the reset token transaction commits, delivery is queued on a bounded worker pool. HTTP requests never wait for Resend, and queue overload is logged as an error.
- Failed Resend responses are logged at **ERROR** with the provider HTTP status and internal user ID only. Exception bodies, credentials, email addresses, tokens, and reset URLs must not be logged.
- Monitor delivery failures and queue saturation in staging, and verify delivery with a real test inbox before closing EEC-90.
- Disable **click tracking and link tracking** on the Resend sending domain: reset URLs contain security-sensitive tokens in the query string. Avoid exposing these URLs to analytics.
- Protect `/api/public/auth/password-reset/request` with rate limiting (by IP and account plus a global quota) before broad rollout; the pre-existing endpoint does not yet enforce this.

### Creator payouts and escrow release (EEC-45: simulation built, real payouts blocked)

As of 17 November 2026, Flavors' Whish virtual account application is pending approval. Whish remains the intended
provider, but creator transfers, payout APIs, refunds, status queries, automated settlement, and the two-business-day
payout target have not been confirmed. A virtual account approval will not by itself establish those capabilities.

The contract is [EEC-45-release-payout-design.md](EEC-45-release-payout-design.md), summarized in
[Architecture section 20](Architecture.md#20-escrow-release-and-creator-payout-uc-f72-eec-45--simulation-built-real-payouts-blocked).
Approval/Timer C authorize a durable payout operation; escrow becomes `RELEASED` only after creator payment is
confirmed. Step 5 rejection freezes funds and retains the existing rejection review for EEC-54 in Sprint 3.
No dispute-opening service or handoff table belongs to this Sprint 2 branch. Step 2 adds V10 payout
persistence and tests; Step 3 adds atomic approval authorization and explicit legacy-approval recovery.
Step 4 adds automatic Timer C authorization in batches of at most 100, with one transaction per campaign.
It runs every minute in `Asia/Beirut`; configure `flavors.escrow.release-deadline-cron` and
`flavors.escrow.release-deadline-zone` (cron `-` disables it). Escrow stays `HELD` after authorization.
Step 5 adds rejection freezing to the same review transaction, with idempotent retries and audit.
Step 6 adds simulated payout execution/reconciliation; dispute creation and actual production payouts remain pending.

Payouts are separate from Whish collection: `FLAVORS_PAYOUT_MODE` defaults to `disabled`. To simulate,
set it to `simulated` with an active `dev` or `test` profile. Production (`prod`/`production`) refuses
simulation, including mixed profiles; no real payout adapter or credentials are configured. Simulation
never sends money to real creators. FR-F7.12 and its two-business-day SLA remain pending external confirmation.
The payout job handles at most 100 operations per minute; configure `flavors.payout.processing-cron`
and `flavors.payout.processing-zone` (cron `-` disables it). Unknown outcomes reconcile before retry.
If the simulator loses its in-memory ledger, unknown operations remain held for inspection rather than
being paid again. Step 7 adds payout displays; notifications remain deferred.

The existing brand/creator escrow GET responses now include stored fee/net, payout progress and timestamps,
authorization source, simulation labelling and availability. Both campaign pages show these details without
claiming receipt before confirmation. Frozen/released/refunded records stay visible, and frozen payments
explain the Sprint 3 EEC-54 dispute boundary. Visible unfinished payments refresh every 30 seconds and on
focus; campaign navigation isolates state and ignores late responses. No manual release endpoint is added.

Actual production payouts remain disabled until the account and required capabilities are confirmed and a real
integration is implemented. Existing `WHISH_MODE` controls collection only. No manual payout API is implemented.
