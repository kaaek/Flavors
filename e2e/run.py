#!/usr/bin/env python3
"""Flavors end-to-end suite (EEC-105): the main journey through the gateway, plus the two EEC-95 money scripts.

Runs unchanged against the compose stack and against Minikube. The only difference is how the few SQL shortcuts reach
the database (`docker compose exec` or `kubectl exec`); every other call is HTTP to --base-url.

    python3 e2e/run.py                                                   # compose, gateway on http://localhost:8088
    python3 e2e/run.py --base-url http://localhost:8088 --target k8s    # Minikube, Ingress port-forwarded to 8088

Each step prints PASS, FAIL or SKIP with a one-line reason. The run ends with a summary and a result: PASS (exit 0) only
if every step passed, FAIL (exit 1) if a step failed, INCOMPLETE (exit 2) if a step was skipped. Standard library only.

Only for a throwaway development stack: the suite changes database rows with SQL and pauses RabbitMQ (R4). It refuses to
run unless the base URL is this machine and, with --target k8s, kubectl points at a local cluster. See e2e/README.md.
"""
import argparse
import os
import subprocess
import sys
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from flavors_e2e import existing, journey  # noqa: E402
from flavors_e2e.results import Context, Results  # noqa: E402
from flavors_e2e.stack import Stack  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
LOCAL_HOSTS = ("localhost", "127.0.0.1", "::1")
# kubectl contexts of clusters that run on this machine: Minikube (profile "flavors" in deploy/k8s/README.md, or the
# default "minikube"), Docker Desktop, Rancher Desktop, OrbStack, kind and k3d.
LOCAL_CONTEXTS = ("flavors", "minikube", "docker-desktop", "rancher-desktop", "orbstack")
LOCAL_CONTEXT_PREFIXES = ("kind-", "k3d-")


def refuse_unless_disposable(args):
    """The suite creates accounts, edits rows with SQL (an admin account, deadlines, the whole outbox) and stops
    RabbitMQ for a while. That is fine on a throwaway local stack and never fine anywhere else, so check before step 1."""
    if args.allow_non_local:
        print("   --allow-non-local: not checking that the stack is local. It must still be a throwaway copy.")
        return
    host = urllib.parse.urlparse(args.base_url).hostname or ""
    if host not in LOCAL_HOSTS:
        sys.exit(f"refusing to run: --base-url {args.base_url} is not on this machine ({', '.join(LOCAL_HOSTS)}). "
                 "The suite changes data and pauses RabbitMQ, so it only runs against a throwaway local stack. "
                 "See e2e/README.md.")
    if args.target == "k8s":
        try:
            context = subprocess.run(["kubectl", "config", "current-context"], capture_output=True, text=True,
                                     timeout=20).stdout.strip()
        except (OSError, subprocess.TimeoutExpired):
            context = ""
        if context not in LOCAL_CONTEXTS and not context.startswith(LOCAL_CONTEXT_PREFIXES):
            sys.exit(f"refusing to run: kubectl's current context is '{context or '(none)'}', which is not a local "
                     f"cluster ({', '.join(LOCAL_CONTEXTS)}, kind-*, k3d-*). For the Minikube of deploy/k8s/README.md: "
                     "kubectl config use-context flavors")


def main():
    parser = argparse.ArgumentParser(description="Flavors end-to-end suite (EEC-105)")
    parser.add_argument("--base-url", default="http://localhost:8088",
                        help="the gateway (compose) or the Ingress (Minikube); default http://localhost:8088")
    parser.add_argument("--target", choices=("compose", "k8s"), default="compose",
                        help="where the SQL shortcuts run: docker compose exec (default) or kubectl exec -n flavors")
    parser.add_argument("--wait", type=int, default=180,
                        help="seconds to wait for the stack to answer before the first step fails (default 180)")
    parser.add_argument("--payout-wait", type=int, default=180,
                        help="seconds to wait for the payout job, which runs every minute (default 180)")
    parser.add_argument("--no-money-scripts", action="store_true",
                        help="run only the journey, not money_flow_e2e.py and race_contract_e2e.py (saves about 10 min)")
    parser.add_argument("--skip-timer-b", action="store_true",
                        help="passed to race_contract_e2e.py: skip R2, which waits for the minute-by-minute Timer B "
                             "(the result is then INCOMPLETE, not PASS)")
    parser.add_argument("--allow-non-local", action="store_true",
                        help="skip the local-stack check, for a throwaway stack on another machine. Never production.")
    args = parser.parse_args()
    refuse_unless_disposable(args)

    stack = Stack(args.target, REPO_ROOT)
    ctx = Context(args, stack)
    results = Results()
    print(f"== Flavors end-to-end suite: target {args.target}, base URL {args.base_url}")
    if stack.tool_missing():
        print(f"   warning: `{stack.tool()}` is not on PATH, so the steps that use SQL will fail")
    sys.stdout.flush()

    for name, func, needs in journey.STEPS:
        results.run(name, func, ctx, needs)
    if not args.no_money_scripts:
        for name, func, needs in existing.STEPS:
            results.run(name, func, ctx, needs)

    results.summary()
    sys.exit(results.result()[1])


if __name__ == "__main__":
    main()
