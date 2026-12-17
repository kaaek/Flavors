<p align="center">
  <img src="design/logo/flavors-logo.svg" alt="Flavors" width="320">
</p>

<p align="center"><strong>Escrow-backed creator campaigns for restaurants, with QR redemption and real ROI.</strong></p>

![Flavors landing page](docs/screenshots/01-landing.png)

## What Flavors does

Restaurants pay food creators to post about them, and they rarely know what they got back. Flavors fixes this in three steps.

- **Verified creators.** An admin approves every creator. Brands search by food, city, followers, engagement, price and past ROI.
- **Escrow.** The brand pays up front, and Flavors holds the money. The creator is paid only after the brand approves the proof of delivery.
- **QR-proven ROI.** Each campaign comes with a follower offer. Diners claim a personal QR code, the cashier scans it, and the brand sees revenue, cost and ROI.

## How it works

### Brand

1. **Find a creator.** Search verified creators and compare their numbers.

   ![Find creators](docs/screenshots/02-creator-search.png)

2. **Check the portfolio.** Each creator shows social performance and featured campaigns with verified results.

   ![Creator portfolio](docs/screenshots/03-creator-portfolio.png)

3. **Book and pay.** The creator accepts the request, and the brand pays. The money stays in escrow until delivery.

   ![Campaign with escrow held](docs/screenshots/04-campaign-escrow.png)

### Creator

4. **Deliver and send proof.** The creator posts, then sends the post link and screenshots from the campaign page.

   ![Creator proof submission](docs/screenshots/05-creator-proof.png)

### Brand again

5. **Review the proof.** The brand approves, asks for corrections, or rejects. Approval releases the payment to the creator.

   ![Proof review](docs/screenshots/06-proof-review.png)

### Diner

6. **Claim the offer.** A diner opens the offer on a phone, gets a personal QR code, and shows it at the till.

   <img src="docs/screenshots/07-offer-qr-mobile.png" alt="Diner QR code on a phone" width="260">

### Results

7. **See the ROI.** The brand sees redemptions, revenue, discounts, cost and ROI, per campaign and per branch.

   ![Campaign performance](docs/screenshots/08-brand-roi.png)

> The screenshots come from the eight services run directly on a development machine, not from Minikube. The data is demo data with invented names. Follower and engagement numbers are seeded, because the Instagram connection needs Meta app keys. Payments use the demo gateway, so no real money moves.

## Architecture

Flavors is eight Spring Boot services behind an Nginx gateway. Services call each other over HTTP when they need an answer now. They use RabbitMQ events for everything else. The React app is served by its own web workload.

| Service | Owns |
|---|---|
| identity | Accounts, login, tokens, admin second factor |
| creator | Profiles, portfolios, social accounts, search, approvals |
| brand | Brand profiles and branches |
| campaign | Campaign lifecycle, reviews, results, shared migrations |
| proof | Delivery proof and evidence files |
| payment | Escrow, release, refunds, payouts |
| offer | Follower offers, QR claims, redemptions |
| notification | In-app and email notifications |

The full design is in [docs/Architecture.md](docs/Architecture.md).

## Tech stack

| Layer | Choice |
|---|---|
| Backend | Java 25, Spring Boot 4, Maven |
| Database | PostgreSQL 17, Flyway migrations |
| Messaging | RabbitMQ 4 |
| Frontend | React, TypeScript, Vite |
| Delivery | Docker, Docker Compose, Kubernetes (Minikube), Nginx, GitHub Actions |

## Run it locally

You need Docker with Compose. The first build takes a while.

```bash
export WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088
docker compose -f deploy/compose/docker-compose.yml up -d --build --wait
curl -fsS http://localhost:8088/healthz
# open http://localhost:8088
docker compose -f deploy/compose/docker-compose.yml down
```

To run on Minikube, follow [deploy/k8s/README.md](deploy/k8s/README.md). It starts a cluster, builds the images, and applies the overlay.

Both setups seed one demo admin account. Its login is in the deploy files and is for local use only. Brands and creators register in the app, and an admin approves the creators.

## Testing

The [end-to-end suite](e2e/README.md) runs the whole journey through the gateway, from registration to payout and redemption. Each service also has its own unit and integration tests. GitHub Actions runs them on every pull request, see [.github/workflows](.github/workflows).

## For contributors

Setup, conventions and the branching model are in [docs/README.md](docs/README.md) and [CONTRIBUTING.md](CONTRIBUTING.md).
