# EEC-49 QR redemption

The cashier opens **Scan QR** at `/brand/redemptions/scan`. The device remembers its branch per signed-in brand and checks the saved selection against `GET /api/brand/branches` when the page opens. After the diner pays and receives the discount, the cashier confirms both and submits the bill total before discount. Use the camera on HTTPS or localhost, or paste the existing raw claim token.

## API

`POST /api/brand/redemptions/scan` uses the existing BRAND authentication and browser CSRF rules. The signed-in principal supplies the brand ID. The bill is a positive JSON integer in USD cents within PostgreSQL's signed 64-bit range.

```json
{"qrToken":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","branchId":12,"billCents":10000}
```

A successful response is **201 Created**. The example uses a 25% discount.

```json
{"redemptionId":58,"billCents":10000,"discountPercent":25,"discountCents":2500,"finalCents":7500,"redeemedAt":"2030-01-07T10:00:00Z"}
```

The discount rounds once to the nearest cent, with exact half cents rounded up. The existing public `GET /api/public/claims` reads the token from `X-Claim-Token` and returns `REDEEMED` after the scan commits. The open claim page refreshes its status every five seconds until redeemed.

`POST /api/brand/redemptions/scan/check` accepts `branchId` and `qrToken` and checks a decoded code before a bill is available. It returns `204` for an existing token belonging to the signed-in brand and records one failure for a rejected code. The client sends `qrToken: null` for decoded or explicitly submitted malformed input, so unrelated QR contents stay on the device. Blank manual input and camera permission failures produce local feedback. The check performs no eligibility reservation, and the registration endpoint still validates the full redemption.

Authenticated scan rejections return Problem Detail with a cashier-facing `detail` and stable `reason`. For example, a repeated scan returns HTTP 409 with `"reason": "ALREADY_USED"` and `"detail": "This QR code has already been redeemed."`

| HTTP status | Reason |
| --- | --- |
| 400 | `INVALID_BILL`, `INVALID_TOKEN` |
| 409 | `WRONG_BRANCH`, `ALREADY_USED`, `OFFER_NOT_LIVE`, `OFFER_EXPIRED`, `OUTSIDE_VALID_TIME`, `BELOW_MINIMUM`, `OFFER_FULL`, `PERSON_LIMIT_REACHED` |
| 401 or 403 | Standard authentication or authorization error |

Scans lock the campaign status row before reloading the claim or checking limits. Claim issuance and campaign projection updates use that same row. The successful transaction inserts one immutable redemption and updates the claim. The existing unique claim constraint provides an additional database guarantee. Schedule starts are inclusive and ends are exclusive in the configured campaign zone, which defaults to Asia/Beirut.

Offer eligibility reads the local campaign projection. A scan can still succeed after the campaign service commits a removal or cancellation and before the corresponding RabbitMQ event is applied by the offer service. That window depends on outbox and broker delivery and consumer processing. Once the projection update holds the row lock, a waiting scan observes the new status after the update commits.

Business rejections occur before any redemption writes and commit their `scan_failure` row before returning the error. V19 allows a null branch when ownership cannot be verified and a null bill for invalid or missing amounts. New rows associate the authenticated brand and record a SHA-256 fingerprint for token-shaped inputs. Malformed token fields produce an empty fingerprint.

## Local Docker walkthrough

1. Start the existing full development stack from the repository root. Use a disposable local Compose database.

   ```sh
   docker compose -f deploy/compose/docker-compose.yml up -d --build
   ```

2. Visit `http://localhost:8088`. Use an existing demo brand and creator, or register both through the local UI. Add a second branch through the brand account page if testing branch exclusions. If the demo storefront already has a live offer, continue to step 4.
3. To set up a local-only fixture for those accounts, open PostgreSQL using the command below. Set `brand_id` and `creator_id` to the two local demo account IDs from `app_user`. The fixture makes a public storefront and an active 25% offer, with a $30 minimum, one use per diner, and a two-redemption limit.

   ```sh
   docker compose -f deploy/compose/docker-compose.yml exec monolith-db psql -U monolith -d monolith
   ```

   ```sql
   \set brand_id 123
   \set creator_id 456
   UPDATE creator_profile
   SET verification_status = 'APPROVED', storefront_slug = 'eec49-demo'
   WHERE user_id = :creator_id;

   INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, start_date, last_posting_date)
   VALUES (:brand_id, :creator_id, 'EEC-49 demo', 'ACTIVE', 25000, current_date, current_date + 7)
   RETURNING id AS campaign_id \gset

   INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
   VALUES (:campaign_id, :brand_id, :creator_id, 'ACTIVE', 1, now());

   INSERT INTO offer (campaign_id, discount_percent, expires_at, min_purchase_cents, max_redemptions)
   VALUES (:campaign_id, 25, now() + interval '7 days', 3000, 2)
   RETURNING id AS offer_id \gset
   ```

4. In a separate browser session, open `http://localhost:8088/s/eec49-demo` or the existing demo storefront. Claim the offer with a test phone, such as `+12025550123`. Keep the claim page open. For manual entry, copy the part of the claim URL after `#`.
5. In the signed-in brand session, open **Scan QR** and choose the branch. Scan the diner screen, or paste the raw token. Try a $20 confirmed bill and check for the minimum rejection. Then enter $100, confirm payment and discount, and submit. Expect $100.00 before discount, $25.00 at 25%, and $75.00 final. The diner page should show **Redeemed** within about five seconds.
6. Try that token again with a different bill to confirm the already-redeemed result. Reload the cashier page to check that the branch selection persists. Review successful redemptions and failures from the same local PostgreSQL console.

   ```sql
   SELECT claim_id, branch_id, bill_cents, discount_cents, redeemed_at
   FROM redemption WHERE offer_id = :offer_id;
   SELECT branch_id, bill_cents, reason, created_at
   FROM scan_failure WHERE brand_id = :brand_id ORDER BY id DESC;
   ```

To exercise the last-slot and duplicate-scan races automatically, run `./mvnw -Dit.test=RedemptionIT verify` from `services/offer` with Docker running, Java 25, and the shared Flavors Maven libraries installed.
