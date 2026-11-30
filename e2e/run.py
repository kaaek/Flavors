#!/usr/bin/env python3
"""Flavors end-to-end suite (EEC-105): the main journey through the gateway, plus the two EEC-95 money scripts.

Runs unchanged against the compose stack and against Minikube. The only difference is how the few SQL shortcuts reach
the database (`docker compose exec` or `kubectl exec`); every other call is HTTP to --base-url.

    python3 e2e/run.py                                                   # compose, gateway on http://localhost:8088
    python3 e2e/run.py --base-url http://localhost:8088 --target k8s    # Minikube, Ingress port-forwarded to 8088

Each step prints PASS, FAIL or SKIP with a one-line reason; the run ends with a summary and exits with 1 if any step
failed. Standard library only. See e2e/README.md.
"""
import argparse
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from flavors_e2e import existing, journey  # noqa: E402
from flavors_e2e.results import Context, Results  # noqa: E402
from flavors_e2e.stack import Stack  # noqa: E402

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))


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
                        help="passed to race_contract_e2e.py: skip R2, which waits for the minute-by-minute Timer B")
    args = parser.parse_args()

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
    sys.exit(1 if results.failed() else 0)


if __name__ == "__main__":
    main()
