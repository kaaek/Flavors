"""The two money-journey checks of EEC-95 (deploy/compose/e2e), run unchanged as part of the suite.

money_flow_e2e.py     pay -> proof -> approve -> release -> complete, and pay -> proof -> reject -> freeze (dispute)
race_contract_e2e.py  the contract and race subset (C1, C2, X1, R1-R4, D1)

Each runs in its own process with the same base URL and target (`--gateway <base URL> --target compose|k8s`); its output
is shown as it runs, and the step passes when the script exits with 0.
"""
import os
import subprocess
import sys

from .results import Fail

SCRIPTS = os.path.join("deploy", "compose", "e2e")


def _run(ctx, script, extra):
    argv = [sys.executable, os.path.join(SCRIPTS, script), "--gateway", ctx.args.base_url.rstrip("/"),
            "--target", ctx.args.target, "--payout-wait", str(ctx.args.payout_wait)] + extra
    print(f"---- {' '.join(argv[1:])}")
    sys.stdout.flush()
    try:
        code = subprocess.run(argv, cwd=ctx.stack.repo_root, timeout=45 * 60).returncode
    except subprocess.TimeoutExpired:
        raise Fail(f"{script} did not finish in 45 minutes")
    print(f"---- end of {script}")
    if code != 0:
        raise Fail(f"{script} exited with {code} (its output is above)")
    return f"{script} exited with 0"


def money_flow(ctx):
    return _run(ctx, "money_flow_e2e.py", [])


def race_contract(ctx):
    return _run(ctx, "race_contract_e2e.py", ["--skip-timer-b"] if ctx.args.skip_timer_b else [])


STEPS = [
    ("money flow script (deploy/compose/e2e/money_flow_e2e.py)", money_flow, ()),
    ("race and contract script (deploy/compose/e2e/race_contract_e2e.py)", race_contract, ()),
]
