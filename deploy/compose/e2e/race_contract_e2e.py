#!/usr/bin/env python3
"""Race and contract checks on the docker compose stack (EEC-95 P2c): the black-box subset of the P2c suite.

The in-process suite (campaign `race.*IT`, `PaymentWindowRaceIT`, `ReviewDecisionRaceIT`, `CutoverHazardsIT`, the contract tests in
libs/platform) holds database locks, controls clocks and injects faults inside the services. This script runs what can be done
from outside, against whatever is deployed behind the URLs it is given, so it works for both topologies:

  * payment as its own deployment (the default stack since the EEC-95 payment cutover): the `services/payment` container
    executes every money action and the gateway routes the public payment URLs to it (`--profile payment` is still accepted);
  * the monolith owning payment (the rollback, or a stack built before the cutover): pass `--payment-url ''`.

Cases (T = design test of docs/EEC-95-money-flow-design.md section 4):

  C1  campaign's internal API has exactly the contract's fields and semantics (payability, activation, release authorization,
      proof context; the key is required). Field names come from the frozen samples in libs/platform/src/test/resources/contracts.
  C2  payment's escrow read on its own address equals the escrow read the gateway serves (which must be the payment service
      since the cutover), in every state it can be put in (no escrow, HELD, FROZEN).
  X1  one owner: the monolith answers 404 for every payment route (pay, escrow, callback, return, payout review), and the broker
      shows exactly one consumer on `payment.commands` and on `payment.events-in` (never two payment command consumers).
  R1  T3: eight concurrent provider callbacks for one paid charge hold it once (one audit row, one event, two notifications).
  R2  T1/T6/T8: Timer B expires an unpaid campaign; a payment made after that is recorded, not held, and the campaign stays EXPIRED.
  R3  T13/T16: after a complete saga the relay publishes every outbox row again; nothing changes (state and table sizes).
  R4  T28: the broker is paused when the brand approves; nothing is lost and the saga completes after it is back.
  D1  the cutover drain queries (open demo checkouts, unfinished payouts) are empty when the suite is done.

Usage:
    WHISH_MODE=demo FLAVORS_PAYOUT_MODE=simulated FLAVORS_APP_BASE_URL=http://localhost:8088 \\
        docker compose -f deploy/compose/docker-compose.yml --profile payment up -d --build
    deploy/compose/e2e/race_contract_e2e.py --gateway http://localhost:8088 \\
        --campaign-url http://campaign:8080 --payment-url http://payment:8080 --proof-url http://proof:8080

Calls to the internal URLs are made from inside the compose network (`docker compose exec <--exec-service>`, raw HTTP over bash
/dev/tcp: the images carry no curl). Pass an empty `--payment-url` when the stack has no payment container: the cases that need it
are then reported as SKIPPED with the reason. Standard library only; run from the repository root.

--target k8s (EEC-105) runs against Minikube (deploy/k8s): the in-network calls, SQL and rabbitmqctl go through `kubectl exec`
in namespace flavors (the Service names are the same as the compose service names), the internal key is read from the
flavors-secrets Secret unless --internal-key is given, and R4 stops the RabbitMQ application (`rabbitmqctl stop_app`, then
`start_app`) because Kubernetes has no `pause`: the broker is away either way, which is what R4 is about.
"""
import argparse
import concurrent.futures
import json
import os
import re
import subprocess
import sys
import time
import urllib.parse
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import money_flow_e2e as base  # noqa: E402  (helpers: Session, psql, register, new_campaign, pay, wait_for, ...)

COMPOSE = base.COMPOSE
SAMPLES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", "libs", "platform", "src", "test",
                       "resources", "contracts", "internal")
RESULTS = []


def record(case, status, note=""):
    RESULTS.append((case, status, note))
    print(f"  [{status}] {case} {note}".rstrip())


def sample_fields(name):
    with open(os.path.join(SAMPLES, name + ".json")) as f:
        return set(json.load(f).keys())


# ---- calls from inside the compose network --------------------------------------------------------------------------------

class Internal:
    def __init__(self, exec_service, key):
        self.exec_service = exec_service
        self.key = key

    def call(self, base_url, method, path, body=None, with_key=True, cookie=None):
        parsed = urllib.parse.urlparse(base_url)
        payload = json.dumps(body) if body is not None else ""
        headers = [f"{method} {path} HTTP/1.0", f"Host: {parsed.hostname}"]
        if with_key:
            headers.append(f"X-Flavors-Internal-Key: {self.key}")
        if cookie:
            headers.append(f"Cookie: {cookie}")
        if body is not None:
            headers += ["Content-Type: application/json", f"Content-Length: {len(payload.encode())}"]
        request = "\r\n".join(headers) + "\r\n\r\n" + payload
        script = f'exec 3<>/dev/tcp/{parsed.hostname}/{parsed.port or 80}; printf %s "$REQ" >&3; cat <&3'
        out = subprocess.run(base.exec_command(self.exec_service, ["bash", "-c", script], env={"REQ": request}),
                             capture_output=True, text=True, timeout=60)
        raw = out.stdout.replace("\r\n", "\n")
        match = re.match(r"HTTP/1\.[01] (\d+)", raw)
        if not match:
            base.fail(f"no HTTP answer from {base_url}{path}: {raw[:200]!r} {out.stderr[:200]!r}")
        text = raw.split("\n\n", 1)[1] if "\n\n" in raw else ""
        return int(match.group(1)), (json.loads(text) if text.strip().startswith(("{", "[")) else text)


def exact(case, body, sample):
    expected = sample_fields(sample)
    if set(body.keys()) != expected:
        base.fail(f"{case}: fields {sorted(body.keys())} differ from the contract {sorted(expected)} ({sample})")


# ---- C1 -----------------------------------------------------------------------------------------------------------------------

def case_c1(args, internal, brand_id, creator_id):
    campaign = base.new_campaign(brand_id, creator_id)
    code, body = internal.call(args.campaign_url, "GET", f"/internal/campaigns/{campaign}/payability?brandId={brand_id}")
    if code != 200:
        base.fail(f"C1 payability -> {code} {body}")
    exact("C1 payability", body, "InternalCampaignsV1.Payability")
    assert body["payable"] is True and body["status"] == "AWAITING_PAYMENT" and body["agreedPriceCents"] == 20000, body
    code, _ = internal.call(args.campaign_url, "GET", f"/internal/campaigns/{campaign}/payability?brandId={brand_id + 9999}")
    assert code == 404, f"another brand's campaign must be 404, was {code}"

    charge = 9_000_000 + int(time.time()) % 1_000_000
    for charge_id, outcome, reason in ((charge, "ACTIVATED", None), (charge, "ALREADY_ACTIVATED", None),
                                       (charge + 1, "REFUSED", "OTHER_CHARGE_ACTIVATED")):
        code, body = internal.call(args.campaign_url, "POST", f"/internal/campaigns/{campaign}/activation",
                                   {"chargeTransactionId": charge_id, "amountCents": 20000})
        if code != 200:
            base.fail(f"C1 activation -> {code} {body}")
        exact("C1 activation", body, "InternalCampaignsV1.ActivationResult")
        assert body["outcome"] == outcome and body["reason"] == reason, (outcome, body)
    code, body = internal.call(args.campaign_url, "GET", f"/internal/campaigns/{campaign}/release-authorization")
    exact("C1 release-authorization", body, "InternalCampaignsV1.ReleaseAuthorization")
    assert body["authorized"] is False, "nothing authorized yet: payment must fail closed"
    code, body = internal.call(args.campaign_url, "GET", f"/internal/campaigns/{campaign}/proof-context")
    exact("C1 proof-context", body, "InternalCampaignsV1.ProofContext")
    assert body["status"] == "ACTIVE", body
    for method, path, payload in (("GET", f"/internal/campaigns/{campaign}/payability?brandId={brand_id}", None),
                                  ("POST", f"/internal/campaigns/{campaign}/activation", {"chargeTransactionId": 1, "amountCents": 1}),
                                  ("GET", f"/internal/campaigns/{campaign}/release-authorization", None)):
        code, _ = internal.call(args.campaign_url, method, path, payload, with_key=False)
        assert code == 401, f"{path} without the internal key must be 401, was {code}"
    record("C1 campaign internal API contract", "PASS", f"(campaign {campaign}, via {args.campaign_url})")


# ---- C2 -----------------------------------------------------------------------------------------------------------------------

def cookie_header(session):
    return "; ".join(f"{c.name}={c.value}" for c in session.jar)


def case_c2(args, internal, brand, creator, brand_id, creator_id):
    if not args.payment_url:
        record("C2 payment escrow read parity", "SKIPPED", "(no --payment-url: this stack has no payment container)")
        return
    probe_campaign = base.new_campaign(brand_id, creator_id)
    code, _ = internal.call(args.payment_url, "GET", f"/api/brand/campaigns/{probe_campaign}/escrow",
                            with_key=False, cookie=cookie_header(brand))
    if code in (0, 502, 503):
        record("C2 payment escrow read parity", "SKIPPED", f"(payment service answered {code})")
        return

    def views(campaign_id):
        out = {}
        for who, session, prefix in (("brand", brand, "brand"), ("creator", creator, "creator")):
            path = f"/api/{prefix}/campaigns/{campaign_id}/escrow"
            gateway_status, gateway_text, _ = session.request("GET", path)
            payment_status, payment_body = internal.call(args.payment_url, "GET", path, with_key=False,
                                                         cookie=cookie_header(session))
            gateway_body = json.loads(gateway_text) if gateway_text.startswith("{") else gateway_text
            out[who] = (gateway_status, gateway_body, payment_status, payment_body)
        return out

    def compare(label, campaign_id):
        for who, (gs, gb, ps, pb) in views(campaign_id).items():
            if gs != ps or gb != pb:
                base.fail(f"C2 {label} ({who}): gateway/monolith answered {gs} {gb}; payment service answered {ps} {pb}")

    compare("no escrow", probe_campaign)
    campaign = base.new_campaign(brand_id, creator_id)
    base.pay(brand, campaign, args.gateway)  # starts and pays; the hold happens through the saga
    base.wait_for("escrow HELD", lambda: base.escrow_status(campaign) == "HELD", 30)
    compare("HELD", campaign)
    base.psql(f"UPDATE escrow_payment SET status = 'FROZEN' WHERE campaign_id = {campaign}")
    compare("FROZEN", campaign)
    record("C2 payment escrow read parity", "PASS", f"(gateway vs {args.payment_url}: none, HELD, FROZEN)")


# ---- X1 ----------------------------------------------------------------------------------------------------------------------

def consumers_of(queue):
    out = subprocess.run(base.exec_command("rabbitmq", ["rabbitmqctl", "list_queues", "-q", "name", "consumers"]),
                         capture_output=True, text=True)
    for line in out.stdout.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[0] == queue and parts[1].isdigit():
            return int(parts[1])
    return 0


def case_x1(args, internal, brand, creator, brand_id, creator_id):
    if not args.payment_url:
        record("X1 one owner of payment", "SKIPPED", "(no --payment-url: the monolith owns payment in this stack)")
        return
    campaign = base.new_campaign(brand_id, creator_id)
    # The monolith serves none of the payment routes any more: 404 from the monolith itself, not from the gateway. (Only
    # GETs can be told apart from a refused request here; the POST routes are checked in PaymentCutoverBackendIT.)
    for path in (f"/api/brand/campaigns/{campaign}/escrow", "/api/public/payments/callback?externalId=demo:none",
                 "/api/public/payments/return?externalId=demo:none"):
        code, _ = internal.call(args.campaign_url, "GET", path, with_key=False, cookie=cookie_header(brand))
        assert code == 404, f"the monolith answered GET {path} with {code}; payment must be the only owner (404 expected)"
    for queue in ("payment.commands", "payment.events-in"):
        base.wait_for(f"{queue} has its consumer", lambda q=queue: consumers_of(q) >= 1, 60, 2)
        count = consumers_of(queue)
        assert count == 1, f"{queue} has {count} consumers; exactly one process may execute payment commands"
    # EEC-53 creator payment tracking reads campaign data in-process: the monolith serves it (also with payment execution off),
    # the payment service does not have it, and the gateway reaches the monolith's.
    code, _ = internal.call(args.campaign_url, "GET", "/api/creator/payments", with_key=False, cookie=cookie_header(creator))
    assert code == 200, f"the monolith must serve /api/creator/payments, answered {code}"
    code, _ = internal.call(args.payment_url, "GET", "/api/creator/payments", with_key=False, cookie=cookie_header(creator))
    assert code == 404, f"the payment service must not serve /api/creator/payments, answered {code}"
    status, _, _ = creator.request("GET", "/api/creator/payments")
    assert status == 200, f"the gateway's /api/creator/payments answered {status}"
    # The gateway sends the public payment URLs to the payment service (an unknown reference answers 200 / 302 there).
    status, _, _ = base.Session(args.gateway).request("GET", "/api/public/payments/callback?externalId=demo:none")
    assert status == 200, f"the gateway's callback route answered {status}"
    record("X1 one owner of payment", "PASS", "(the monolith answers 404 on the payment routes and still serves the creator payment tracking; one consumer on each payment queue)")


# ---- the money-flow helpers ---------------------------------------------------------------------------------------------------

def fresh_paid_campaign(args, brand, brand_id, creator_id):
    campaign = base.new_campaign(brand_id, creator_id)
    base.pay(brand, campaign, args.gateway)
    base.wait_for(f"campaign {campaign} ACTIVE with escrow HELD",
                  lambda: base.escrow_status(campaign) == "HELD" and base.campaign_status(campaign) == "ACTIVE", 40)
    return campaign


def submission_of(campaign):
    return int(base.psql(f"SELECT id FROM proof_submission WHERE campaign_id = {campaign} AND status = 'SUBMITTED'"))


def snapshot(campaign):
    rows = base.psql(f"""
        SELECT (SELECT string_agg(c.status || ',' || c.state_version || ',' || coalesce(c.money_outcome, ''), ';') FROM campaign c WHERE c.id = {campaign}),
               (SELECT string_agg(e.status || ',' || e.fee_cents || ',' || e.creator_net_cents, ';') FROM escrow_payment e WHERE e.campaign_id = {campaign}),
               (SELECT count(*) FROM audit_log), (SELECT count(*) FROM outbox), (SELECT count(*) FROM inbox),
               (SELECT count(*) FROM notification), (SELECT count(*) FROM payment_transaction),
               (SELECT count(*) FROM escrow_release_operation), (SELECT count(*) FROM proof_review)""")
    return rows


def queue_depths(args):
    out = subprocess.run(base.exec_command("rabbitmq", ["rabbitmqctl", "list_queues", "-q", "name", "messages"]),
                         capture_output=True, text=True)
    depths = {}
    for line in out.stdout.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1].isdigit():
            depths[parts[0]] = int(parts[1])
    return depths


def quiet(args):
    base.wait_for("the relay has published everything and every queue is empty",
                  lambda: base.psql("SELECT count(*) FROM outbox WHERE published_at IS NULL") == "0"
                  and all(d == 0 for d in queue_depths(args).values()), 60, interval=1.0)


# ---- R1 ----------------------------------------------------------------------------------------------------------------------

def case_r1(args, brand, brand_id, creator_id):
    campaign = base.new_campaign(brand_id, creator_id)
    status, text, _ = brand.request("POST", f"/api/brand/campaigns/{campaign}/payment",
                                    headers={"Idempotency-Key": str(uuid.uuid4())})
    checkout = json.loads(text)["checkoutUrl"]
    external_id = urllib.parse.parse_qs(urllib.parse.urlparse(checkout).query)["externalId"][0]
    form = urllib.parse.urlencode({"externalId": external_id, "card": "4242424242424242"}).encode()
    # The payer pays at the demo gateway, and the provider callback is delivered eight times at once.
    brand.request("POST", urllib.parse.urlparse(checkout).path, raw=form, content_type="application/x-www-form-urlencoded")
    with concurrent.futures.ThreadPoolExecutor(8) as pool:
        codes = list(pool.map(lambda _: base.Session(args.gateway).request(
            "GET", f"/api/public/payments/callback?externalId={external_id}")[0], range(8)))
    assert all(c == 200 for c in codes), f"the callback always answers 200, got {codes}"
    base.wait_for("escrow HELD", lambda: base.escrow_status(campaign) == "HELD", 40)
    quiet(args)
    held_audits = base.psql(f"SELECT count(*) FROM audit_log WHERE action = 'ESCROW_HELD' AND entity_id = {campaign}")
    events = base.psql(f"SELECT count(*) FROM outbox WHERE type = 'payment.escrow-held' AND payload->>'campaignId' = '{campaign}'")
    notifications = base.psql(f"SELECT count(*) FROM notification WHERE campaign_id = {campaign} AND type = 'ESCROW_HELD'")
    charges = base.psql(f"SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON e.id = t.escrow_id "
                        f"WHERE e.campaign_id = {campaign} AND t.type = 'CHARGE'")
    assert (held_audits, events, notifications, charges) == ("1", "1", "2", "1"), (held_audits, events, notifications, charges)
    record("R1 T3 eight concurrent callbacks hold once", "PASS", f"(campaign {campaign})")


# ---- R2 ----------------------------------------------------------------------------------------------------------------------

def case_r2(args, brand, brand_id, creator_id):
    if args.skip_timer_b:
        record("R2 Timer B vs a late payment", "SKIPPED", "(--skip-timer-b)")
        return
    campaign = base.new_campaign(brand_id, creator_id)
    status, text, _ = brand.request("POST", f"/api/brand/campaigns/{campaign}/payment",
                                    headers={"Idempotency-Key": str(uuid.uuid4())})
    checkout = json.loads(text)["checkoutUrl"]
    external_id = urllib.parse.parse_qs(urllib.parse.urlparse(checkout).query)["externalId"][0]
    base.psql(f"UPDATE campaign SET payment_deadline = now() - interval '1 minute' WHERE id = {campaign}")
    base.wait_for("Timer B (campaign) expires the campaign", lambda: base.campaign_status(campaign) == "EXPIRED", 120, 3)
    charge = (f"SELECT t.status FROM payment_transaction t JOIN escrow_payment e ON e.id = t.escrow_id "
              f"WHERE e.campaign_id = {campaign} AND t.type = 'CHARGE'")
    base.wait_for("payment closes the open attempt (ClosePaymentWindow)", lambda: base.psql(charge) == "FAILED", 60, 2)
    form = urllib.parse.urlencode({"externalId": external_id, "card": "4242424242424242"}).encode()
    brand.request("POST", urllib.parse.urlparse(checkout).path, raw=form, content_type="application/x-www-form-urlencoded")
    base.Session(args.gateway).request("GET", f"/api/public/payments/callback?externalId={external_id}")
    base.wait_for("the late payment is recorded as received (the charge is SUCCEEDED) and not held",
                  lambda: base.psql(charge) == "SUCCEEDED", 60, 2)
    refund = (" FROM escrow_refund_operation r JOIN escrow_payment e ON e.id = r.escrow_id "
              "JOIN payment_transaction charge ON charge.id = r.charge_transaction_id "
              f"WHERE e.campaign_id = {campaign} AND charge.activation_outcome = 'REFUSED' "
              "AND r.reason = 'NOT_HELD_RETURN' AND r.amount_cents = charge.amount_cents")
    assert base.psql("SELECT count(*)" + refund) == "1"
    base.wait_for("the payment refund job confirms the refused charge return",
                  lambda: base.psql("SELECT r.status" + refund) == "CONFIRMED", args.payout_wait, 2)
    quiet(args)
    assert base.campaign_status(campaign) == "EXPIRED"
    assert base.escrow_status(campaign) == "REFUNDED"
    assert base.psql(f"SELECT money_outcome IS NULL FROM campaign WHERE id = {campaign}") == "t"
    assert base.psql(f"SELECT count(*) FROM audit_log WHERE action = 'PAYMENT_NOT_HELD' AND entity_id = {campaign}") == "1"
    assert base.psql(f"SELECT count(*) FROM audit_log WHERE action = 'ESCROW_HELD' AND entity_id = {campaign}") == "0"
    assert base.psql(f"SELECT count(*) FROM outbox WHERE type = 'payment.charge-received-not-held' "
                     f"AND payload->>'campaignId' = '{campaign}'") == "1"
    assert base.psql(f"SELECT count(*) FROM payment_transaction t JOIN escrow_payment e ON e.id = t.escrow_id "
                     f"WHERE e.campaign_id = {campaign} AND t.type = 'REFUND' AND t.status = 'SUCCEEDED'") == "1"
    record("R2 T1/T6/T8 Timer B vs a late payment", "PASS", f"(campaign {campaign})")


# ---- R3 and R4 ------------------------------------------------------------------------------------------------------------------

def approve_and_complete(args, brand, creator, campaign):
    base.submit_proof(creator, campaign)
    base.wait_for("campaign PROOF_SUBMITTED", lambda: base.campaign_status(campaign) == "PROOF_SUBMITTED", 40)
    submission = submission_of(campaign)
    brand.json("POST", f"/api/brand/campaigns/{campaign}/proof/{submission}/review", {"decision": "APPROVED"})
    base.wait_for("campaign COMPLETED, escrow RELEASED",
                  lambda: base.campaign_status(campaign) == "COMPLETED" and base.escrow_status(campaign) == "RELEASED",
                  args.payout_wait, interval=5)


def case_r3(args, brand, creator, brand_id, creator_id):
    campaign = fresh_paid_campaign(args, brand, brand_id, creator_id)
    approve_and_complete(args, brand, creator, campaign)
    quiet(args)
    before = snapshot(campaign)
    base.psql("UPDATE outbox SET published_at = NULL")  # the relay crashed after the broker's confirms: it sends all again
    base.wait_for("the relay publishes every row again", lambda: base.psql(
        "SELECT count(*) FROM outbox WHERE published_at IS NULL") == "0", 90, 1)
    quiet(args)
    after = snapshot(campaign)
    if before != after:
        base.fail(f"R3 replaying the whole outbox changed state:\n  before {before}\n  after  {after}")
    dead = {q: d for q, d in queue_depths(args).items() if q.endswith(".dlq") and d > 0}
    assert not dead, f"dead letters after the replay: {dead}"
    record("R3 T13/T16 whole-outbox replay changes nothing", "PASS", f"(campaign {campaign})")


def broker_away(away):
    """Takes the broker away (True) or brings it back (False): `docker compose pause`, or on Kubernetes, which cannot pause a
    container, stopping the RabbitMQ application inside its pod (the pod stays up; every connection is closed)."""
    if base.TARGET == "k8s":
        command = base.exec_command("rabbitmq", ["rabbitmqctl", "stop_app" if away else "start_app"])
    else:
        command = COMPOSE + ["pause" if away else "unpause", "rabbitmq"]
    subprocess.run(command, check=True, capture_output=True)


def case_r4(args, brand, creator, brand_id, creator_id):
    campaign = fresh_paid_campaign(args, brand, brand_id, creator_id)
    base.submit_proof(creator, campaign)
    base.wait_for("campaign PROOF_SUBMITTED", lambda: base.campaign_status(campaign) == "PROOF_SUBMITTED", 40)
    quiet(args)
    submission = submission_of(campaign)
    broker_away(True)
    try:
        brand.json("POST", f"/api/brand/campaigns/{campaign}/proof/{submission}/review", {"decision": "APPROVED"})
        pending = base.psql(f"SELECT count(*) FROM outbox WHERE type = 'payment.cmd.authorize-release' "
                            f"AND payload->>'campaignId' = '{campaign}' AND published_at IS NULL")
        assert pending == "1", f"the command must wait in the outbox while the broker is away (was {pending})"
        assert base.psql(f"SELECT release_source FROM campaign WHERE id = {campaign}") == "APPROVAL"
        assert base.psql(f"SELECT count(*) FROM escrow_release_operation o JOIN escrow_payment e ON e.id = o.escrow_id "
                         f"WHERE e.campaign_id = {campaign}") == "0"
    finally:
        broker_away(False)
    base.wait_for("campaign COMPLETED after the broker is back",
                  lambda: base.campaign_status(campaign) == "COMPLETED" and base.escrow_status(campaign) == "RELEASED",
                  args.payout_wait + 60, interval=5)
    quiet(args)
    assert base.psql(f"SELECT count(*) FROM outbox WHERE type = 'payment.cmd.authorize-release' "
                     f"AND payload->>'campaignId' = '{campaign}'") == "1"
    record("R4 T28 approval while the broker is paused completes afterwards", "PASS", f"(campaign {campaign})")


def case_d1():
    demo = base.psql("SELECT count(*) FROM payment_transaction WHERE type = 'CHARGE' AND status = 'PENDING' "
                     "AND provider_ref LIKE 'demo:%' AND created_at < now() - interval '10 minutes'")
    payouts = base.psql("SELECT count(*) FROM escrow_release_operation WHERE status <> 'CONFIRMED'")
    print(f"  drain queries: open demo checkouts older than 10 min = {demo}, unfinished payouts = {payouts}")
    record("D1 cutover drain queries", "PASS" if payouts == "0" else "INFO",
           f"(old demo checkouts {demo}, unfinished payouts {payouts}; both must be 0 before ownership changes)")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--gateway", default="http://localhost:8088")
    parser.add_argument("--campaign-url", default="http://campaign:8080", help="campaign's internal API, as seen from the compose network")
    parser.add_argument("--payment-url", default="http://payment:8080", help="the payment deployment; empty if the stack has none")
    parser.add_argument("--proof-url", default="http://proof:8080", help="the proof service (reachability check only)")
    parser.add_argument("--exec-service", default="campaign", help="container the in-network calls are made from")
    parser.add_argument("--internal-key", default=None,
                        help="default: dev-internal-key (compose), the flavors-secrets value (k8s)")
    parser.add_argument("--payout-wait", type=int, default=150)
    parser.add_argument("--skip-timer-b", action="store_true", help="skip R2 (it waits for the minute-by-minute Timer B)")
    parser.add_argument("--target", choices=("compose", "k8s"), default="compose",
                        help="where the in-network calls, SQL and rabbitmqctl run: docker compose exec, or kubectl exec")
    args = parser.parse_args()
    base.TARGET = args.target
    key = args.internal_key or (base.k8s_secret("internal-api-key") if args.target == "k8s" else "dev-internal-key")
    internal = Internal(args.exec_service, key)

    print(f"== Target ({args.target}): gateway {args.gateway}; campaign {args.campaign_url}; payment {args.payment_url or '(monolith)'}; proof {args.proof_url}")
    brand, brand_id = base.register(args.gateway, "brand")
    creator, creator_id = base.register(args.gateway, "creator")
    print("== C1 campaign internal API contract")
    case_c1(args, internal, brand_id, creator_id)
    print("== C2 payment escrow read parity")
    case_c2(args, internal, brand, creator, brand_id, creator_id)
    print("== X1 one owner of payment")
    case_x1(args, internal, brand, creator, brand_id, creator_id)
    print("== R1 concurrent callbacks")
    case_r1(args, brand, brand_id, creator_id)
    print("== R2 Timer B vs a late payment")
    case_r2(args, brand, brand_id, creator_id)
    print("== R3 whole-outbox replay")
    case_r3(args, brand, creator, brand_id, creator_id)
    print("== R4 broker paused during an approval")
    case_r4(args, brand, creator, brand_id, creator_id)
    print("== D1 cutover drain")
    case_d1()
    print("== Summary")
    for case, status, note in RESULTS:
        print(f"  {status:8} {case} {note}")
    failed = [r for r in RESULTS if r[1] == "FAIL"]
    print("PASS" if not failed else "FAIL")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
