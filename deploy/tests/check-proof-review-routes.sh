#!/usr/bin/env bash
# Route-table check for the proof review routes (EEC-95 routing, QA finding F4): review decisions and review history are
# served by campaign for the brand, creator and admin roles, evidence stays with proof, in both the gateway (nginx.conf)
# and the in-cluster Ingress (ingress.yaml).
# This is a STATIC route-table check: it parses the real files (active nginx `location ~` blocks, ingress paths via a YAML
# parser; comments ignored), resolves each route's upstream, and evaluates the extracted patterns in declared order with
# Python's regex engine against sample paths. It does not run nginx or the Ingress controller; real routing is verified by
# the Minikube end-to-end run and the browser retest. Needs python3 with PyYAML.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
exec python3 -I - "$root/deploy/gateway/nginx.conf" "$root/deploy/k8s/base/ingress.yaml" <<'PY'
import re, sys, yaml

nginx_path, ingress_path = sys.argv[1:3]

text = "\n".join(re.sub(r"#.*", "", l) for l in open(nginx_path).read().splitlines())
table = {m[0]: m[1].split(":")[0] for m in re.findall(r'set\s+(\$up_\w+)\s+"([^"]+)"\s*;', text)}
nginx = []
for m in re.finditer(r"location\s+~\s+(\S+)\s*\{([^}]*)\}", text):
    up = re.search(r"set\s+\$upstream\s+(\$up_\w+)\s*;", m.group(2))
    if up:
        nginx.append((m.group(1), table[up.group(1)]))

doc = yaml.safe_load(open(ingress_path))
ingress = []
for rule in doc["spec"]["rules"]:
    for p in rule["http"]["paths"]:
        if p.get("pathType") == "ImplementationSpecific":
            ingress.append((p["path"], p["backend"]["service"]["name"]))

def route(routes, path):
    for pattern, svc in routes:
        if re.match(pattern, path):
            return svc
    return None

cases = {}
for role in ("brand", "creator", "admin"):
    b = f"/api/{role}/campaigns/13/proof"
    cases[f"{b}/reviews"] = "campaign"
    cases[f"{b}/7/review"] = "campaign"
    cases[b] = "proof"
    cases[f"{b}/draft"] = "proof"
    cases[f"{b}/submit"] = "proof"
cases["/api/proof-files/abc"] = "proof"

bad = []
for name, routes in (("nginx.conf", nginx), ("ingress.yaml", ingress)):
    if not routes:
        bad.append(f"{name}: no active routes parsed")
    for path, want in cases.items():
        got = route(routes, path)
        if got != want:
            bad.append(f"{name}: {path} -> {got}, want {want}")
if bad:
    print("FAIL:\n" + "\n".join(bad), file=sys.stderr)
    sys.exit(1)
print("ok: proof review routes go to campaign and evidence to proof in nginx.conf and ingress.yaml (static route table)")
PY
