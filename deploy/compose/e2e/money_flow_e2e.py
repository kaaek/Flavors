#!/usr/bin/env python3
"""End-to-end run of the money flow on the docker compose stack (EEC-95 P2b).

Two real flows through the gateway, across the monolith (campaign), the payment service (since the EEC-95 payment cutover it
executes every money action; the monolith runs with it switched off), the proof service, identity and RabbitMQ:

  1. pay -> proof submitted -> approve -> release -> payout confirmed -> campaign COMPLETED
  2. pay -> proof submitted -> reject -> escrow FROZEN, and the rejection opens the dispute (campaign DISPUTED, EEC-54)

Needs the stack up with the demo payment gateway and the simulated payout adapter:

    WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \
        docker compose -f deploy/compose/docker-compose.yml up -d --build

Usage:  deploy/compose/e2e/money_flow_e2e.py [--gateway http://localhost:8088] [--payout-wait 150] [--target compose|k8s]

Only the standard library is used. Accounts are created through the public registration endpoints; the campaign is put in
AWAITING_PAYMENT with SQL (the sending and acceptance steps are not what this run is about), and the creator is approved
with SQL (admin approval needs a second factor). Everything after that is HTTP.

--target k8s runs the same SQL through `kubectl exec` in the Minikube namespace (deploy/k8s) instead of `docker compose exec`;
the gateway URL is then the Ingress (see e2e/README.md). Nothing else changes.
"""
import argparse
import base64
import http.cookiejar
import json
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

COMPOSE = ["docker", "compose", "-f", "deploy/compose/docker-compose.yml"]

# --target k8s (EEC-105): the same commands through kubectl in the namespace of deploy/k8s. Compose service name -> (pod,
# container). The database and the broker are StatefulSets (pod <name>-0); any other name is a Deployment of that name.
K8S_NAMESPACE = "flavors"
K8S_PODS = {"monolith-db": ("monolith-db-0", "postgres"), "rabbitmq": ("rabbitmq-0", "rabbitmq")}
TARGET = "compose"


def exec_command(service, argv, env=None):
    """The command line that runs argv inside a service: `docker compose exec -T`, or `kubectl exec` for --target k8s."""
    env = env or {}
    if TARGET == "k8s":
        pod, container = K8S_PODS.get(service, (f"deploy/{service}", service))
        # kubectl exec has no -e: the variables are passed through `env`.
        prefix = ["env"] + [f"{name}={value}" for name, value in env.items()] if env else []
        return ["kubectl", "-n", K8S_NAMESPACE, "exec", pod, "-c", container, "--"] + prefix + argv
    flags = [arg for name, value in env.items() for arg in ("-e", f"{name}={value}")]
    return COMPOSE + ["exec", "-T"] + flags + [service] + argv


def k8s_secret(key):
    """One value of the flavors-secrets Secret (deploy/k8s/base/secret.yaml), e.g. the internal API key."""
    out = subprocess.run(["kubectl", "-n", K8S_NAMESPACE, "get", "secret", "flavors-secrets", "-o", "json"],
                         capture_output=True, text=True)
    if out.returncode != 0:
        fail(f"kubectl get secret failed: {out.stderr.strip()}")
    return base64.b64decode(json.loads(out.stdout)["data"][key]).decode()


class Session:
    """A browser-like HTTP session: cookies, and the double-submit CSRF header the platform expects."""

    def __init__(self, gateway):
        self.gateway = gateway
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self.jar), NoRedirect())

    def csrf(self):
        for cookie in self.jar:
            if cookie.name == "XSRF-TOKEN":
                return urllib.parse.unquote(cookie.value)
        return None

    def request(self, method, path, body=None, headers=None, raw=None, content_type=None):
        result = self._send(method, path, body, headers, raw, content_type)
        # Identity's access token lives 5 minutes and a full run takes longer (slower still on Minikube). Like the SPA,
        # a 401 on a logged-in session refreshes the token once (the refresh cookie) and repeats the request.
        if result[0] == 401 and not path.startswith("/api/auth/") \
                and any(cookie.name == "flavors_refresh" for cookie in self.jar):
            if self._send("POST", "/api/auth/refresh")[0] == 200:
                result = self._send(method, path, body, headers, raw, content_type)
        return result

    def _send(self, method, path, body=None, headers=None, raw=None, content_type=None):
        headers = dict(headers or {})
        data = raw
        if body is not None:
            data = json.dumps(body).encode()
            content_type = "application/json"
        if content_type:
            headers["Content-Type"] = content_type
        if method != "GET" and self.csrf():
            headers["X-XSRF-TOKEN"] = self.csrf()
        req = urllib.request.Request(self.gateway + path, data=data, method=method, headers=headers)
        try:
            with self.opener.open(req, timeout=30) as response:
                return response.status, response.read().decode(), dict(response.headers)
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode(), dict(e.headers)

    def json(self, method, path, body=None, expect=(200, 201), **kw):
        status, text, _ = self.request(method, path, body, **kw)
        if status not in expect:
            fail(f"{method} {path} -> {status}: {text[:300]}")
        return json.loads(text) if text else None


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def fail(message):
    print(f"FAIL: {message}")
    sys.exit(1)


def psql(sql):
    out = subprocess.run(exec_command("monolith-db", ["psql", "-U", "monolith", "-d", "monolith",
                                                      "-At", "-F", "|", "-c", sql]), capture_output=True, text=True)
    if out.returncode != 0:
        fail(f"psql failed: {out.stderr.strip()}")
    return out.stdout.strip()


def wait_for(description, check, timeout, interval=2.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = check()
        if last:
            print(f"  ok: {description}")
            return last
        time.sleep(interval)
    fail(f"timed out after {timeout}s waiting for: {description} (last value: {last!r})")


def register(gateway, kind):
    suffix = uuid.uuid4().hex[:8]
    email = f"e2e-{kind}-{suffix}@example.com"
    password = "e2e-Passw0rd!"
    public = Session(gateway)
    public.json("GET", "/api/me", expect=(200, 401))  # picks up the CSRF cookie
    if kind == "brand":
        public.json("POST", "/api/public/auth/register/brand", {
            "businessName": f"E2E Kitchen {suffix}", "contactPerson": "Karim", "email": email, "phone": "+9611234567",
            "password": password, "branches": [{"name": "Main", "location": "Beirut"}],
            "cuisine": "Lebanese", "description": "end-to-end"})
    else:
        public.json("POST", "/api/public/auth/register/creator", {
            "name": f"E2E Creator {suffix}", "email": email, "password": password, "foodCategory": "Street food",
            "location": "Beirut", "priceMinCents": 10000, "priceMaxCents": 30000, "bio": "end-to-end",
            "socialAccounts": [{"platform": "INSTAGRAM", "externalId": f"e2e_{suffix}"}]})
    session = Session(gateway)
    session.json("GET", "/api/me", expect=(200, 401))
    me = session.json("POST", "/api/public/auth/login", {"email": email, "password": password})
    session.json("GET", "/api/me")
    return session, me["id"] if "id" in me else int(psql(f"SELECT id FROM app_user WHERE email = '{email}'"))


def new_campaign(brand_id, creator_id):
    psql(f"UPDATE creator_profile SET verification_status = 'APPROVED' WHERE user_id = {creator_id}")
    return int(psql(f"""
        INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents, start_date,
                              last_posting_date, sent_at, accepted_at, payment_deadline)
        VALUES ({brand_id}, {creator_id}, 'E2E money flow', 'AWAITING_PAYMENT', 20000, 20000, current_date - 1,
                current_date + 7, now() - interval '1 hour', now() - interval '30 minutes', now() + interval '2 days')
        RETURNING id""").splitlines()[0])


def pay(brand, campaign_id, gateway):
    status, text, _ = brand.request("POST", f"/api/brand/campaigns/{campaign_id}/payment",
                                    headers={"Idempotency-Key": str(uuid.uuid4())})
    if status not in (200, 201):
        fail(f"start payment -> {status}: {text[:300]}")
    checkout = json.loads(text)["checkoutUrl"]
    path = urllib.parse.urlparse(checkout).path + "?" + urllib.parse.urlparse(checkout).query
    status, html, _ = brand.request("GET", path, headers={"Accept": "text/html"})
    if status != 200:
        fail(f"demo checkout page -> {status}")
    external_id = urllib.parse.parse_qs(urllib.parse.urlparse(checkout).query)["externalId"][0]
    form = urllib.parse.urlencode({"externalId": external_id, "card": "4242424242424242"}).encode()
    status, _, headers = brand.request("POST", urllib.parse.urlparse(checkout).path, raw=form,
                                       content_type="application/x-www-form-urlencoded")
    if status not in (200, 303):
        fail(f"demo checkout approve -> {status}")


def submit_proof(creator, campaign_id):
    boundary = "----e2e" + uuid.uuid4().hex
    proof = json.dumps({"links": ["https://www.instagram.com/p/e2e-money-flow/"]})
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"proof\"; filename=\"proof.json\"\r\n"
            f"Content-Type: application/json\r\n\r\n{proof}\r\n--{boundary}--\r\n").encode()
    status, text, _ = creator.request("POST", f"/api/creator/campaigns/{campaign_id}/proof/submit", raw=body,
                                      content_type=f"multipart/form-data; boundary={boundary}")
    if status not in (200, 201):
        fail(f"submit proof -> {status}: {text[:300]}")
    return json.loads(text)


def campaign_status(campaign_id):
    return psql(f"SELECT status FROM campaign WHERE id = {campaign_id}")


def escrow_status(campaign_id):
    return psql(f"SELECT status FROM escrow_payment WHERE campaign_id = {campaign_id}")


def main():
    global TARGET
    parser = argparse.ArgumentParser()
    parser.add_argument("--gateway", default="http://localhost:8088")
    parser.add_argument("--payout-wait", type=int, default=150, help="seconds to wait for the payout job (runs every minute)")
    parser.add_argument("--target", choices=("compose", "k8s"), default="compose",
                        help="where the SQL runs: docker compose exec (default) or kubectl exec in namespace flavors")
    args = parser.parse_args()
    TARGET = args.target

    print("== Flow 1: pay -> proof -> approve -> release -> complete")
    brand, brand_id = register(args.gateway, "brand")
    creator, creator_id = register(args.gateway, "creator")
    campaign = new_campaign(brand_id, creator_id)
    print(f"  campaign {campaign} AWAITING_PAYMENT, brand {brand_id}, creator {creator_id}")

    pay(brand, campaign, args.gateway)
    wait_for("escrow HELD and campaign ACTIVE (saga S1: payment asked campaign to activate)",
             lambda: escrow_status(campaign) == "HELD" and campaign_status(campaign) == "ACTIVE", 30)
    wait_for("campaign.activated event published", lambda: psql(
        f"SELECT count(*) FROM outbox WHERE type = 'campaign.activated' AND payload->>'campaignId' = '{campaign}' "
        "AND published_at IS NOT NULL") == "1", 30)

    submit_proof(creator, campaign)
    wait_for("campaign PROOF_SUBMITTED (saga S2: proof.submission-submitted accepted)",
             lambda: campaign_status(campaign) == "PROOF_SUBMITTED", 30)

    submission = int(psql(f"SELECT id FROM proof_submission WHERE campaign_id = {campaign} AND status = 'SUBMITTED'"))
    brand.json("POST", f"/api/brand/campaigns/{campaign}/proof/{submission}/review", {"decision": "APPROVED"})
    wait_for("release operation AUTHORIZED in payment (campaign decided, payment executed the command)",
             lambda: psql(f"SELECT count(*) FROM escrow_release_operation o JOIN escrow_payment e ON e.id = o.escrow_id "
                          f"WHERE e.campaign_id = {campaign}") == "1", 30)
    wait_for("payout confirmed, escrow RELEASED, campaign COMPLETED (saga S4)",
             lambda: campaign_status(campaign) == "COMPLETED" and escrow_status(campaign) == "RELEASED",
             args.payout_wait, interval=5)
    print("  amounts:", psql(f"SELECT amount_cents, fee_cents, creator_net_cents, refunded_cents FROM escrow_payment "
                              f"WHERE campaign_id = {campaign}"))

    print("== Flow 2: pay -> proof -> reject -> freeze")
    campaign2 = new_campaign(brand_id, creator_id)
    pay(brand, campaign2, args.gateway)
    wait_for("escrow HELD and campaign ACTIVE", lambda: escrow_status(campaign2) == "HELD"
             and campaign_status(campaign2) == "ACTIVE", 30)
    submit_proof(creator, campaign2)
    wait_for("campaign PROOF_SUBMITTED", lambda: campaign_status(campaign2) == "PROOF_SUBMITTED", 30)
    submission2 = int(psql(f"SELECT id FROM proof_submission WHERE campaign_id = {campaign2} AND status = 'SUBMITTED'"))
    brand.json("POST", f"/api/brand/campaigns/{campaign2}/proof/{submission2}/review",
               {"decision": "REJECTED", "reason": "The post does not show the dish."})
    wait_for("escrow FROZEN (campaign decided, payment executed FreezeEscrow)",
             lambda: escrow_status(campaign2) == "FROZEN", 30)
    # EEC-54: a rejection opens a dispute (the campaign is DISPUTED, one OPEN dispute of origin REJECTION) and the freeze
    # names it. This used to assert "stays PROOF_SUBMITTED, no dispute yet", which predates EEC-54 and was not updated.
    if campaign_status(campaign2) != "DISPUTED":
        fail("a rejection must open a dispute and leave the campaign DISPUTED (EEC-54)")
    if psql(f"SELECT status || '/' || origin FROM dispute WHERE campaign_id = {campaign2}") != "OPEN/REJECTION":
        fail("a rejection must leave exactly one OPEN dispute of origin REJECTION")
    if psql(f"SELECT count(*) FROM escrow_release_operation o JOIN escrow_payment e ON e.id = o.escrow_id "
            f"WHERE e.campaign_id = {campaign2}") != "0":
        fail("a rejected campaign must have no release operation")

    print("== Broker state")
    print("  unpublished outbox rows:", psql("SELECT count(*) FROM outbox WHERE published_at IS NULL"))
    print("  dead letters: see `"
          + " ".join(exec_command("rabbitmq", ["rabbitmqctl", "list_queues", "name", "messages"])) + " | grep dlq`")
    print("PASS: both flows completed")


if __name__ == "__main__":
    main()
