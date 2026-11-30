"""The main journey (EEC-105), through the gateway (compose) or the Ingress (Minikube) only.

Every request path and body below comes from the controller and DTO named next to it. SQL is used for three things only,
each said in its step: creating the admin account (nobody can register as an admin), approving the creator if the admin
could not log in, and reading the brand's notifications (EEC-103 writes them, but there is no HTTP read until EEC-59).
Everything else is HTTP, like a browser.
"""
import datetime
import random
import time
import urllib.parse
import uuid

from .results import Fail, Skip
from .session import Session, multipart, poll
from .totp import totp

PASSWORD = "e2e-Passw0rd!"  # creators need 8 to 72 characters (CreatorRegistrationRequest)
DEMO_CHECKOUT_PATH = "/api/public/payments/demo"  # DemoPaymentProvider.CHECKOUT_PATH
APPROVED_CARD = "4242424242424242"  # DemoPaymentProvider.APPROVED_CARD
# EEC-49 (PR #76), the cashier scan: BrandRedemptionController (offer service). The gateway and the Ingress send
# /api/brand/redemptions/** to the offer service. /scan registers a redemption; /scan/check only checks a code.
# EEC-49 is on develop, so the scan steps always run: any unexpected answer (401, 404, ...) is a FAIL, never a SKIP.
SCAN_PATH = "/api/brand/redemptions/scan"
SCAN_CHECK_PATH = SCAN_PATH + "/check"
OFFER_PERCENT = 15  # the follower offer's discount (brand_sets_up_offer)
BILL_CENTS = 10000  # the diner's bill before the discount, in cents (USD 100.00)
CAMPAIGN_PRICE_CENTS = 20000  # the price the brand offers the creator (brand_sends_campaign)
PLATFORM_FEE_PERCENT = 15  # EscrowReleaseOperation: Money.percent(15), rounded half up


def _suffix(ctx):
    if not ctx.has("suffix"):
        ctx.set("suffix", uuid.uuid4().hex[:8])
    return ctx.get("suffix")


def _session(ctx, name):
    return Session(ctx.args.base_url, name)


def _day(days):
    # The campaign start date and the offer expiry must not be before "today" in Asia/Beirut (UTC+2 or +3). Tomorrow in UTC
    # is never before today in Beirut, so these dates pass at any hour.
    return (datetime.datetime.now(datetime.timezone.utc).date() + datetime.timedelta(days=days)).isoformat()


# One unauthenticated route per service, through the gateway: each must answer 401 itself (502/503/504 = not up).
ANONYMOUS_ROUTES = [
    ("identity", "/api/me"),                                  # MeController
    ("brand", "/api/brand/profile"),                          # BrandProfileController
    ("creator", "/api/creator/status"),                       # CreatorStatusController
    ("campaign (backend)", "/api/brand/campaigns"),           # BrandCampaignController
    ("proof", "/api/creator/campaigns/1/proof"),              # DeliveryProofController
    ("payment", "/api/brand/campaigns/1/escrow"),             # BrandEscrowController (payment service)
    ("offer", "/api/brand/campaigns/1/offer"),                # BrandOfferController
    ("creator admin", "/api/admin/creators/pending"),         # AdminCreatorReviewController
]


# ---- 1. health ----------------------------------------------------------------------------------------------------------

def health(ctx):
    """Waits (up to --wait seconds) until the entry point and every service answer."""
    anon = _session(ctx, "anonymous")
    started = time.time()

    def problems():
        found = []
        r = anon.request("GET", "/healthz")  # compose: the gateway's own answer; Minikube: web's /healthz via the Ingress
        if r.status != 200:
            found.append(f"/healthz -> {r.status}")
        r = anon.request("GET", "/actuator/health")  # the monolith, routed to backend by the gateway and the Ingress
        if r.status != 200 or '"UP"' not in r.text:
            found.append(f"/actuator/health -> {r.status} {r.short()[:80]}")
        r = anon.request("GET", "/.well-known/jwks.json")  # identity's JwksController
        if r.status != 200 or "keys" not in (r.json() or {}):
            found.append(f"/.well-known/jwks.json -> {r.status}")
        for service, path in ANONYMOUS_ROUTES:
            r = anon.request("GET", path)
            if r.status in (0, 502, 503, 504):
                found.append(f"{service} ({path}) -> {r.status}")
        return found

    last = problems()
    while last and time.time() - started < ctx.args.wait:
        time.sleep(5)
        last = problems()
    if last:
        raise Fail("still not up after " + str(ctx.args.wait) + " s: " + "; ".join(last))
    return f"gateway, backend, identity and {len(ANONYMOUS_ROUTES)} service routes answer"


def no_token_401(ctx):
    anon = _session(ctx, "anonymous")
    wrong = []
    for service, path in ANONYMOUS_ROUTES:
        r = anon.request("GET", path)
        if r.status != 401:
            wrong.append(f"{service} GET {path} -> {r.status}")
    if wrong:
        raise Fail("expected 401 without a token: " + "; ".join(wrong))
    return "every service answers 401 without a login: " + ", ".join(s for s, _ in ANONYMOUS_ROUTES)


# ---- 2. registration and login -------------------------------------------------------------------------------------------

def _new_brand(ctx, email, business_name):
    # BrandRegistrationController (brand service): POST /api/public/auth/register/brand, BrandRegistrationRequest -> 201
    s = _session(ctx, "brand registration")
    s.prime()
    body = s.call("POST", "/api/public/auth/register/brand", {
        "businessName": business_name, "contactPerson": "Karim E2E", "email": email, "phone": "+9611234567",
        "password": PASSWORD, "branches": [{"name": "Main branch", "location": "Hamra, Beirut"}],
        "cuisine": "Lebanese", "description": "Created by the end-to-end suite."}, expect=(201,))
    if body.get("role") != "BRAND":
        raise Fail(f"registered with role {body.get('role')}, expected BRAND")
    return body


def register_brand(ctx):
    sfx = _suffix(ctx)
    email = f"e2e-brand-{sfx}@example.com"
    body = _new_brand(ctx, email, f"E2E Kitchen {sfx}")
    ctx.set("brand_email", email)
    ctx.set("brand_id", int(body["id"]))
    return f"brand {body['id']} ({email})"


def register_creator(ctx):
    # CreatorRegistrationController (creator service): POST /api/public/auth/register/creator, CreatorRegistrationRequest
    sfx = _suffix(ctx)
    email = f"e2e-creator-{sfx}@example.com"
    s = _session(ctx, "creator registration")
    s.prime()
    body = s.call("POST", "/api/public/auth/register/creator", {
        "name": f"E2E Creator {sfx}", "email": email, "password": PASSWORD, "foodCategory": "Street food",
        "location": "Beirut", "priceMinCents": 10000, "priceMaxCents": 30000, "bio": "Created by the end-to-end suite.",
        "socialAccounts": [{"platform": "INSTAGRAM", "externalId": f"e2e_{sfx}"}]}, expect=(201,))
    if body.get("verificationStatus") != "PENDING_APPROVAL":
        raise Fail(f"a new creator must wait for approval, got {body.get('verificationStatus')}")
    ctx.set("creator_email", email)
    ctx.set("creator_id", int(body["id"]))
    return f"creator {body['id']} ({email}), PENDING_APPROVAL"


def _login(ctx, name, email, role):
    # AuthController (identity): POST /api/public/auth/login {email, password} -> MeResponse, cookies; MeController GET /api/me
    s = _session(ctx, name)
    s.prime()
    me = s.call("POST", "/api/public/auth/login", {"email": email, "password": PASSWORD})
    if me.get("role") != role:
        raise Fail(f"logged in with role {me.get('role')}, expected {role}")
    me = s.call("GET", "/api/me")
    if me.get("role") != role or me.get("email", "").lower() != email.lower():
        raise Fail(f"/api/me says {me}, expected {email} as {role}")
    return s


def login_brand(ctx):
    ctx.set("brand", _login(ctx, "brand", ctx.get("brand_email"), "BRAND"))
    return "logged in, /api/me says BRAND"


def login_creator(ctx):
    s = _login(ctx, "creator", ctx.get("creator_email"), "CREATOR")
    status = s.call("GET", "/api/creator/status")  # CreatorStatusController
    if status.get("verificationStatus") != "PENDING_APPROVAL":
        raise Fail(f"creator status {status}, expected PENDING_APPROVAL before the admin decides")
    ctx.set("creator", s)
    return "logged in, /api/me says CREATOR, status PENDING_APPROVAL"


# ---- 3. admin --------------------------------------------------------------------------------------------------------------

def admin_login(ctx):
    """An admin logs in with a password and a second factor (EEC-75), over HTTP.

    SQL shortcut: nobody can register as an admin, and the seeded admin's authenticator is unknown, so a fresh ADMIN row is
    inserted with the brand's password hash (same password). Login, enrollment and the codes are then the real HTTP flow:
    AuthController login -> AdminMfaController enroll/start (the key) -> enroll/confirm (a TOTP code computed here).
    """
    email = f"e2e-admin-{_suffix(ctx)}@example.com"
    out = ctx.stack.psql(f"INSERT INTO app_user (email, password_hash, role) SELECT '{email}', password_hash, 'ADMIN' "
                         f"FROM app_user WHERE id = {ctx.get('brand_id')} RETURNING id")
    admin_id = out.splitlines()[0] if out else "?"
    s = _session(ctx, "admin")
    s.prime()
    challenge = s.call("POST", "/api/public/auth/login", {"email": email, "password": PASSWORD})
    if challenge != {"mfaRequired": True, "enrolled": False}:
        raise Fail(f"an admin's password alone must ask for the second factor, got {challenge}")
    r = s.request("GET", "/api/me")
    if r.status != 401:
        raise Fail(f"a password-only admin must not be logged in yet: /api/me -> {r.status}")
    enrollment = s.call("POST", "/api/public/auth/mfa/enroll/start")
    if not enrollment.get("manualKey") or "otpauth://totp/" not in enrollment.get("otpauthUri", ""):
        raise Fail(f"enrollment did not return a key: {enrollment}")
    done = s.call("POST", "/api/public/auth/mfa/enroll/confirm", {"code": totp(enrollment["manualKey"])})
    if (done.get("user") or {}).get("role") != "ADMIN" or len(done.get("recoveryCodes") or []) != 10:
        raise Fail(f"enrollment did not log the admin in: {done}")
    me = s.call("GET", "/api/me")
    if me.get("role") != "ADMIN":
        raise Fail(f"/api/me says {me} after the second factor")
    ctx.set("admin", s)
    return f"admin {admin_id} created with SQL, then password + authenticator code over HTTP"


def admin_approves_creator(ctx):
    creator_id = ctx.get("creator_id")
    if ctx.has("admin"):
        # AdminCreatorReviewController (creator service): GET /api/admin/creators/pending, POST /api/admin/creators/{id}/approve
        admin = ctx.get("admin")
        pending = admin.call("GET", "/api/admin/creators/pending")
        if creator_id not in [row.get("id") for row in pending]:
            raise Fail(f"creator {creator_id} is not in the admin's pending list")
        review = admin.call("POST", f"/api/admin/creators/{creator_id}/approve")
        if review.get("verificationStatus") != "APPROVED":
            raise Fail(f"approve answered {review.get('verificationStatus')}")
        note = "approved over HTTP by the admin"
    else:
        # The shortcut the money-flow scripts use, plus the storefront slug that a real approval sets (the offer claim needs
        # it: OfferCampaignStatusRepository.isPublicCreator). Only so the rest of the journey can run; reported as SKIP.
        ctx.stack.psql(f"UPDATE creator_profile SET verification_status = 'APPROVED', reviewed_at = now(), "
                       f"storefront_slug = 'e2e-creator-{creator_id}', updated_at = now() WHERE user_id = {creator_id}")
        note = None
    if ctx.has("creator"):
        status = ctx.get("creator").call("GET", "/api/creator/status")
        if status.get("verificationStatus") != "APPROVED":
            raise Fail(f"the creator still sees {status}")
    ctx.set("approved", True)
    if note is None:
        raise Skip("no admin session (see the admin step): the creator was approved with SQL so the journey can go on")
    return note + "; the creator sees APPROVED"


# ---- 4. 403 checks ---------------------------------------------------------------------------------------------------------

def creator_calls_brand_403(ctx):
    creator = ctx.get("creator")
    wrong = []
    for service, path in (("campaign (backend)", "/api/brand/campaigns"), ("brand", "/api/brand/profile")):
        r = creator.request("GET", path)
        if r.status != 403:
            wrong.append(f"{service} GET {path} -> {r.status}")
    if wrong:
        raise Fail("a creator must get 403 on brand endpoints: " + "; ".join(wrong))
    return "GET /api/brand/campaigns and /api/brand/profile -> 403"


def brand_calls_admin_403(ctx):
    brand = ctx.get("brand")
    wrong = []
    for service, path in (("creator", "/api/admin/creators/pending"), ("identity", "/api/admin/users")):
        r = brand.request("GET", path)
        if r.status != 403:
            wrong.append(f"{service} GET {path} -> {r.status}")
    if wrong:
        raise Fail("a brand must get 403 on admin endpoints: " + "; ".join(wrong))
    return "GET /api/admin/creators/pending and /api/admin/users -> 403"


# ---- 5. campaign -----------------------------------------------------------------------------------------------------------

def campaign_status(ctx):
    # BrandCampaignController GET /api/brand/campaigns/{id} -> CampaignResponse
    r = ctx.get("brand").request("GET", f"/api/brand/campaigns/{ctx.get('campaign_id')}")
    return (r.json() or {}).get("status") if r.status == 200 else f"HTTP {r.status}"


def escrow_of(ctx):
    # BrandEscrowController (payment service) GET /api/brand/campaigns/{id}/escrow -> EscrowResponse
    r = ctx.get("brand").request("GET", f"/api/brand/campaigns/{ctx.get('campaign_id')}/escrow")
    return r.json() if r.status == 200 else {"status": f"HTTP {r.status}"}


def brand_sends_campaign(ctx):
    brand = ctx.get("brand")
    branches = brand.call("GET", "/api/brand/branches")  # BrandBranchController (brand service) -> [BranchResponse]
    if not branches:
        raise Fail("the brand has no branch, but registration created one")
    # BrandCampaignController: POST /api/brand/campaigns (save a draft, name only), then POST /api/brand/campaigns/{id}/send
    # with the whole CampaignRequest.
    name = f"E2E campaign {_suffix(ctx)}"
    draft = brand.call("POST", "/api/brand/campaigns", {"name": name}, expect=(201,))
    if draft.get("status") != "DRAFT":
        raise Fail(f"a saved draft has status {draft.get('status')}")
    sent = brand.call("POST", f"/api/brand/campaigns/{draft['id']}/send", {
        "name": name, "creatorId": ctx.get("creator_id"), "branchIds": [branches[0]["id"]],
        "priceOfferedCents": CAMPAIGN_PRICE_CENTS, "startDate": _day(1), "lastPostingDate": _day(8),
        "deliverables": [{"platform": "INSTAGRAM", "type": "POST", "count": 1}],
        "contentRequirements": "Show the dish and tag the restaurant.", "screenshotsRequired": False})
    if sent.get("status") != "AWAITING_CREATOR_RESPONSE":
        raise Fail(f"a sent campaign has status {sent.get('status')}")
    ctx.set("campaign_id", int(sent["id"]))
    return f"campaign {sent['id']} DRAFT -> AWAITING_CREATOR_RESPONSE"


def brand_sets_up_offer(ctx):
    # BrandOfferController (offer service): PUT /api/brand/campaigns/{id}/offer, OfferRequest -> OfferResponse.
    # Allowed until the campaign is ACTIVE (OfferServiceImpl.EDITABLE). Empty days and hours mean every day, all day.
    campaign_id = ctx.get("campaign_id")
    offer = ctx.get("brand").call("PUT", f"/api/brand/campaigns/{campaign_id}/offer", {
        "discountPercent": OFFER_PERCENT, "expiresOn": _day(14), "allBranches": True, "perPersonLimit": 1})
    if (offer.get("campaignId") != campaign_id or offer.get("discountPercent") != OFFER_PERCENT
            or not offer.get("editable")):
        raise Fail(f"unexpected offer: {offer}")
    again = ctx.get("brand").call("GET", f"/api/brand/campaigns/{campaign_id}/offer")
    if again.get("id") != offer["id"]:
        raise Fail(f"GET offer returned {again}")
    ctx.set("offer_id", int(offer["id"]))
    return f"offer {offer['id']}: {OFFER_PERCENT}% for followers, state {offer.get('state')}"


def creator_accepts(ctx):
    creator = ctx.get("creator")
    campaign_id = ctx.get("campaign_id")
    # CreatorCampaignController GET /api/creator/campaigns -> [CreatorCampaignSummaryResponse]
    mine = creator.call("GET", "/api/creator/campaigns")
    row = next((c for c in mine if c.get("id") == campaign_id), None)
    if not row or row.get("status") != "AWAITING_CREATOR_RESPONSE":
        raise Fail(f"the creator does not see campaign {campaign_id} waiting for her answer: {row}")
    # CampaignResponseController POST /api/creator/campaigns/{id}/accept -> 204
    creator.call("POST", f"/api/creator/campaigns/{campaign_id}/accept", expect=(204,))
    status = campaign_status(ctx)
    if status != "AWAITING_PAYMENT":
        raise Fail(f"after the creator accepts, the brand sees {status}, expected AWAITING_PAYMENT")
    ctx.set("accepted", True)
    return "creator saw the request and accepted; campaign AWAITING_PAYMENT"


# ---- 6. money ----------------------------------------------------------------------------------------------------------------

def brand_pays_demo(ctx):
    brand = ctx.get("brand")
    campaign_id = ctx.get("campaign_id")
    # BrandPaymentController (payment service): POST /api/brand/campaigns/{id}/payment, header Idempotency-Key
    start = brand.call("POST", f"/api/brand/campaigns/{campaign_id}/payment",
                       headers={"Idempotency-Key": str(uuid.uuid4())})
    url = urllib.parse.urlparse(start.get("checkoutUrl", ""))
    if url.path != DEMO_CHECKOUT_PATH:
        raise Fail(f"the checkout is not the demo gateway ({start.get('checkoutUrl')}). The stack must run with "
                   "WHISH_MODE=demo (compose: set it on `up`; Minikube: the overlay sets it)")
    external_id = urllib.parse.parse_qs(url.query)["externalId"][0]
    # DemoCheckoutController: GET the test page, then POST the approved test card (form) -> 303 to the return URL
    page = brand.request("GET", f"{url.path}?{url.query}", headers={"Accept": "text/html"})
    if page.status != 200 or "demo checkout" not in page.text:
        raise Fail(f"demo checkout page -> {page.status}")
    form = urllib.parse.urlencode({"externalId": external_id, "card": APPROVED_CARD}).encode()
    paid = brand.request("POST", url.path, raw=form, content_type="application/x-www-form-urlencoded")
    location = paid.headers.get("Location", "")
    if paid.status != 303 or not location.startswith("/api/public/payments/return"):
        raise Fail(f"approving the test card -> {paid.status} {location} {paid.short()}")
    # PaymentCallbackController GET /api/public/payments/return -> 302 back to the campaign page in the SPA
    back = brand.request("GET", location)
    if back.status != 302 or not back.headers.get("Location", "").startswith("/brand/campaigns"):
        raise Fail(f"the return URL -> {back.status} {back.headers.get('Location')}")
    poll("escrow HELD and campaign ACTIVE",
         lambda: escrow_of(ctx).get("status") == "HELD" and campaign_status(ctx) == "ACTIVE", 60)
    ctx.set("paid", True)
    return f"demo checkout paid ({external_id}); escrow HELD, campaign ACTIVE"


# ---- 7. offer claim and scan ---------------------------------------------------------------------------------------------

def diner_claims_offer(ctx):
    # OfferClaimController (offer service): POST /api/public/offers/{offerId}/claims, ClaimRequest {phone, consentAccepted}
    # -> ClaimResponse {qrToken, status UNUSED}. No account; CSRF still applies. The offer service learns that the campaign
    # is ACTIVE from campaign's events, so a 404 or 409 right after the payment is retried for a while.
    diner = _session(ctx, "diner")
    diner.prime()
    phone = "+96171" + "".join(random.choice("0123456789") for _ in range(6))  # a Lebanese mobile number
    path = f"/api/public/offers/{ctx.get('offer_id')}/claims"
    seen = []

    def attempt():
        r = diner.request("POST", path, {"phone": phone, "consentAccepted": True})
        if r.status == 200:
            return r.json()
        if r.status not in (404, 409):
            raise Fail(f"POST {path} -> {r.status}: {r.short()}")
        seen.append(f"{r.status} {r.short()[:80]}")
        return None

    claim = poll("the offer to be live for diners (offer's copy of the campaign status)", attempt, 60)
    token = claim.get("qrToken") or ""
    if claim.get("status") != "UNUSED" or len(token) != 43:
        raise Fail(f"unexpected claim: status {claim.get('status')}, token length {len(token)}")
    # OfferClaimController GET /api/public/claims, header X-Claim-Token: what the diner's QR page shows
    shown = diner.call("GET", "/api/public/claims", headers={"X-Claim-Token": token})
    if shown.get("status") != "UNUSED" or shown.get("qrToken") is not None:
        raise Fail(f"the QR page shows {shown}")
    ctx.set("qr_token", token)
    return "QR code issued (status UNUSED)" + (f" after {len(seen)} retries" if seen else "")


def _discount(bill_cents, percent):
    # RedemptionService: bill x percent / 100, rounded to the nearest cent, an exact half cent up.
    return (bill_cents * percent + 50) // 100


def _scan(session, token, branch_id, bill_cents=BILL_CENTS):
    # RedemptionScanRequest {qrToken, branchId, billCents}. The brand comes from the login, never from the body.
    return session.request("POST", SCAN_PATH, {"qrToken": token, "branchId": branch_id, "billCents": bill_cents})


def _refused(r, status, reason):
    """Is this the answer EEC-49 gives to a refused scan? A Problem Detail with this status and this `reason`
    (ScanRejectedException.Reason, OfferExceptionHandler)."""
    return r.status == status and (r.json() or {}).get("reason") == reason


def brand_scans_qr(ctx):
    # BrandRedemptionController (offer service, EEC-49). The cashier uses the brand's own login (role BRAND) and picks one
    # of the brand's branches, as the Scan QR page does:
    #   POST /api/brand/redemptions/scan/check {qrToken, branchId}         -> 204: the code is this brand's
    #   POST /api/brand/redemptions/scan {qrToken, branchId, billCents}    -> 201 RedemptionService.Confirmation
    #        {redemptionId, billCents, discountPercent, discountCents, finalCents, redeemedAt}
    brand = ctx.get("brand")
    token = ctx.get("qr_token")
    branch_id = brand.call("GET", "/api/brand/branches")[0]["id"]  # BrandBranchController (brand service)
    r = brand.request("POST", SCAN_CHECK_PATH, {"qrToken": token, "branchId": branch_id})
    if r.status != 204:
        raise Fail(f"checking the diner's code: POST {SCAN_CHECK_PATH} -> {r.status}: {r.short()}")
    r = _scan(brand, token, branch_id)
    if r.status != 201:
        raise Fail(f"POST {SCAN_PATH} -> {r.status}: {r.short()}")
    done = r.json() or {}
    discount = _discount(BILL_CENTS, OFFER_PERCENT)
    expected = {"billCents": BILL_CENTS, "discountPercent": OFFER_PERCENT, "discountCents": discount,
                "finalCents": BILL_CENTS - discount}
    seen = {key: done.get(key) for key in expected}
    if seen != expected or not done.get("redemptionId") or "qrToken" in done:
        raise Fail(f"the scan answered {done}, expected {expected} and a redemptionId")
    # OfferClaimController GET /api/public/claims, header X-Claim-Token: the diner's QR page now shows REDEEMED.
    shown = _session(ctx, "diner").call("GET", "/api/public/claims", headers={"X-Claim-Token": token})
    if shown.get("status") != "REDEEMED":
        raise Fail(f"after the scan the QR page shows {shown.get('status')}, expected REDEEMED")
    # The same code again, with another bill: refused with 409 ALREADY_USED, and the first redemption stays.
    again = _scan(brand, token, branch_id, BILL_CENTS * 2)
    if not _refused(again, 409, "ALREADY_USED"):
        raise Fail(f"scanning the same code twice must answer 409 ALREADY_USED, got {again.status}: {again.short()}")
    ctx.set("scanned", True)
    return (f"code checked (204); redemption {done['redemptionId']}: bill {BILL_CENTS} cents, {OFFER_PERCENT}% = "
            f"{discount} off, {BILL_CENTS - discount} to pay (201); QR page REDEEMED; same code again -> 409 ALREADY_USED")


def other_brand_scan_refused(ctx):
    """EEC-49: another brand's real code must get exactly the same answer as an unknown code (400 INVALID_TOKEN), so a
    brand cannot find out which codes exist. A second brand is registered for this, the same way as the first."""
    sfx = _suffix(ctx)
    email = f"e2e-brand2-{sfx}@example.com"
    _new_brand(ctx, email, f"E2E Other Kitchen {sfx}")
    other = _login(ctx, "second brand", email, "BRAND")
    branch_id = other.call("GET", "/api/brand/branches")[0]["id"]
    foreign = _scan(other, ctx.get("qr_token"), branch_id)
    unknown = _scan(other, uuid.uuid4().hex + uuid.uuid4().hex[:11], branch_id)  # 43 characters, like a real code
    for what, r in (("the first brand's code", foreign), ("an unknown code", unknown)):
        if not _refused(r, 400, "INVALID_TOKEN"):
            raise Fail(f"a second brand scanning {what} must get 400 INVALID_TOKEN, got {r.status}: {r.short()}")
    if foreign.json() != unknown.json():
        raise Fail(f"the two refusals differ: {foreign.short()} / {unknown.short()}")
    return "a second brand gets 400 INVALID_TOKEN for the first brand's code, the same answer as for an unknown code"


def brand_sees_redemption(ctx):
    # BrandCampaignAnalyticsController (campaign = backend, EEC-51): GET /api/brand/campaigns/{id}/analytics ->
    # BrandCampaignAnalyticsResponse. It reads the offer service's redemption totals on every call, so the scan shows now.
    path = f"/api/brand/campaigns/{ctx.get('campaign_id')}/analytics"
    r = ctx.get("brand").request("GET", path)
    if r.status != 200:
        raise Fail(f"GET {path} -> {r.status}: {r.short()}")
    body = r.json() or {}
    results = body.get("results") or {}
    discount = _discount(BILL_CENTS, OFFER_PERCENT)
    expected = {"redemptions": 1, "revenueCents": BILL_CENTS, "discountCents": discount, "qrCodesIssued": 1}
    seen = {key: results.get(key) for key in expected}
    if seen != expected:
        raise Fail(f"the campaign results show {seen}, expected {expected}")
    recent = body.get("recentRedemptions") or []
    if len(recent) != 1 or recent[0].get("billCents") != BILL_CENTS or recent[0].get("discountCents") != discount:
        raise Fail(f"the list of redemptions shows {recent}, expected the one scan")
    return (f"1 redemption, revenue {BILL_CENTS} cents, discounts {discount} cents, 1 QR code issued; "
            f"cost {results.get('costCents')} cents, ROI {results.get('roiPercent')}%")


# ---- 8. proof and release ------------------------------------------------------------------------------------------------

def creator_submits_proof(ctx):
    campaign_id = ctx.get("campaign_id")
    # DeliveryProofController (proof service): POST /api/creator/campaigns/{id}/proof/submit, multipart with a JSON part
    # "proof" (ProofDraftRequest {links, retainedFileIds}); screenshots are optional for this campaign.
    body, ctype = multipart([("proof", "proof.json", "application/json",
                              b'{"links": ["https://www.instagram.com/p/flavors-e2e/"]}')])
    proof = ctx.get("creator").call("POST", f"/api/creator/campaigns/{campaign_id}/proof/submit", raw=body,
                                    content_type=ctype, expect=(201,))
    submitted = [s for s in proof.get("submissions", []) if s.get("status") == "SUBMITTED"]
    if not submitted:
        raise Fail(f"no SUBMITTED submission in {proof}")
    poll("campaign PROOF_SUBMITTED (campaign accepted the proof event)",
         lambda: campaign_status(ctx) == "PROOF_SUBMITTED", 60)
    ctx.set("submission_id", int(submitted[0]["id"]))
    return f"submission {submitted[0]['id']} sent; campaign PROOF_SUBMITTED"


def brand_gets_proof_notification(ctx):
    """EEC-103: campaign publishes its status change, and the notification service (NotificationMessaging) reads it from
    RabbitMQ and writes one PROOF_SUBMITTED notification for the brand. There is no HTTP read yet (EEC-59), so this reads
    the shared `notification` table (backend V5) with SQL. The event is asynchronous: wait up to 20 s."""
    if ctx.stack.tool_missing():
        raise Skip(f"`{ctx.stack.tool()}` is not on PATH, so the notification table cannot be read")
    sql = (f"SELECT count(*) FROM notification WHERE user_id = {ctx.get('brand_id')} "
           f"AND campaign_id = {ctx.get('campaign_id')} AND type = 'PROOF_SUBMITTED'")

    def count():
        return int(ctx.stack.psql(sql).splitlines()[0])  # a psql error is a FAIL (Stack.psql raises it)

    deadline = time.time() + 20
    found = count()
    while found == 0 and time.time() < deadline:
        time.sleep(2)
        found = count()
    if found == 1:
        time.sleep(3)  # a second copy of the event would arrive by now
        found = count()
    if found == 0:
        raise Fail("no PROOF_SUBMITTED notification for the brand after 20 s: is the notification service running and "
                   "connected to RabbitMQ? (EEC-103)")
    if found != 1:
        raise Fail(f"{found} PROOF_SUBMITTED notifications for the brand and this campaign, expected exactly 1")
    return "exactly 1 PROOF_SUBMITTED notification for the brand (written by the notification service, read with SQL)"


def brand_approves_proof(ctx):
    # ProofReviewController (campaign = backend): POST /api/brand/campaigns/{id}/proof/{submissionId}/review
    # ProofReviewRequest {decision: APPROVED}
    path = f"/api/brand/campaigns/{ctx.get('campaign_id')}/proof/{ctx.get('submission_id')}/review"
    ctx.get("brand").call("POST", path, {"decision": "APPROVED"})
    ctx.set("proof_approved", True)
    return "proof APPROVED"


def release_and_payout(ctx):
    """Approval authorizes the release; payment's payout job (every minute) pays the creator (simulated payouts) and the
    campaign completes."""
    escrow = escrow_of(ctx)
    if escrow.get("payoutAvailable") is False:
        raise Fail("payouts are switched off: the stack must run with FLAVORS_PAYOUT_MODE=simulated "
                   "(compose: set it on `up`; Minikube: the overlay sets it)")
    poll("escrow RELEASED and campaign COMPLETED (the payout job runs every minute)",
         lambda: escrow_of(ctx).get("status") == "RELEASED" and campaign_status(ctx) == "COMPLETED",
         ctx.args.payout_wait, interval=5)
    escrow = escrow_of(ctx)
    # EscrowResponse: the payout is confirmed, and the 15% platform fee is taken once from the price (rounded half up).
    fee = (CAMPAIGN_PRICE_CENTS * PLATFORM_FEE_PERCENT + 50) // 100
    expected = {"amountCents": CAMPAIGN_PRICE_CENTS, "payoutStatus": "CONFIRMED", "feeCents": fee,
                "creatorNetCents": CAMPAIGN_PRICE_CENTS - fee}
    seen_money = {key: escrow.get(key) for key in expected}
    if seen_money != expected:
        raise Fail(f"after the release the escrow shows {seen_money}, expected {expected}")
    # CreatorPaymentController (campaign = backend, EEC-53): GET /api/creator/payments/{campaignId}
    seen = ctx.get("creator").call("GET", f"/api/creator/payments/{ctx.get('campaign_id')}")
    seen_escrow = (seen.get("escrow") or {}).get("status")
    if seen.get("campaignStatus") != "COMPLETED" or seen_escrow != "RELEASED":
        raise Fail(f"the creator's payment page shows {seen.get('campaignStatus')} / {seen_escrow}")
    return (f"escrow RELEASED, payout CONFIRMED, price {CAMPAIGN_PRICE_CENTS} cents = creator net "
            f"{CAMPAIGN_PRICE_CENTS - fee} + fee {fee} ({PLATFORM_FEE_PERCENT}%); campaign COMPLETED; the creator sees it")


# (step name, function, values it needs from earlier steps)
STEPS = [
    ("health: gateway and every service answer", health, ()),
    ("no token -> 401 on every service", no_token_401, ()),
    ("register a brand", register_brand, ()),
    ("register a creator", register_creator, ()),
    ("brand logs in", login_brand, ("brand_email",)),
    ("creator logs in", login_creator, ("creator_email",)),
    ("admin logs in with a second factor", admin_login, ("brand_id",)),
    ("admin approves the creator", admin_approves_creator, ("creator_id",)),
    ("creator calls a brand endpoint -> 403", creator_calls_brand_403, ("creator",)),
    ("brand calls an admin endpoint -> 403", brand_calls_admin_403, ("brand",)),
    ("brand creates and sends a campaign", brand_sends_campaign, ("brand", "creator_id", "approved")),
    ("brand sets up the follower offer", brand_sets_up_offer, ("brand", "campaign_id")),
    ("creator accepts the campaign", creator_accepts, ("creator", "campaign_id")),
    ("brand pays with the demo gateway", brand_pays_demo, ("brand", "accepted")),
    ("diner claims the offer and gets a QR code", diner_claims_offer, ("offer_id", "paid")),
    ("brand scans the QR code (EEC-49)", brand_scans_qr, ("brand", "qr_token")),
    ("another brand scans the code -> INVALID_TOKEN (EEC-49)", other_brand_scan_refused, ("qr_token", "scanned")),
    ("brand sees the redemption in the campaign results (EEC-51)", brand_sees_redemption,
     ("brand", "campaign_id", "scanned")),
    ("creator submits proof", creator_submits_proof, ("creator", "paid")),
    ("brand gets one PROOF_SUBMITTED notification (EEC-103)", brand_gets_proof_notification,
     ("brand_id", "campaign_id", "submission_id")),
    ("brand approves the proof", brand_approves_proof, ("brand", "submission_id")),
    ("release and payout", release_and_payout, ("brand", "creator", "proof_approved")),
]
