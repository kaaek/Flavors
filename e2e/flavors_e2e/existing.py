"""The two money-journey checks of EEC-95 (deploy/compose/e2e), run unchanged as part of the suite.

money_flow_e2e.py     pay -> proof -> approve -> release -> complete, and pay -> proof -> reject -> freeze (dispute)
race_contract_e2e.py  the contract and race subset (C1, C2, X1, R1-R4, D1)

Each runs in its own process with the same base URL and target (`--gateway <base URL> --target compose|k8s`); its output
is shown as it runs. The step passes only when the script exits with 0 AND none of its cases was skipped: the race
script marks a case it could not run `[SKIPPED]` and still exits with 0, so a skipped case makes the step SKIP here,
and the whole run INCOMPLETE instead of PASS.
"""
import os
import re
import subprocess
import sys
import threading

from .results import Fail, Skip

SCRIPTS = os.path.join("deploy", "compose", "e2e")
TIMEOUT = 45 * 60
# race_contract_e2e.py record(): "  [SKIPPED] R2 Timer B vs a late payment (--skip-timer-b)"
SKIPPED_CASE = re.compile(r"^\s*\[SKIP(?:PED)?\]\s+(.+?)\s*$")


def _run(ctx, script, extra):
    # -u: the script prints line by line even though its output goes through this pipe.
    argv = [sys.executable, "-u", os.path.join(SCRIPTS, script), "--gateway", ctx.args.base_url.rstrip("/"),
            "--target", ctx.args.target, "--payout-wait", str(ctx.args.payout_wait)] + extra
    print(f"---- {' '.join(argv[2:])}")
    sys.stdout.flush()
    skipped = []
    proc = subprocess.Popen(argv, cwd=ctx.stack.repo_root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                            bufsize=1)
    timer = threading.Timer(TIMEOUT, proc.kill)
    timer.start()
    try:
        for line in proc.stdout:  # show the script's output as it runs, and note every skipped case
            sys.stdout.write(line)
            sys.stdout.flush()
            m = SKIPPED_CASE.match(line)
            if m:
                skipped.append(m.group(1))
        code = proc.wait()
    finally:
        timer.cancel()
    print(f"---- end of {script}")
    if code < 0:
        raise Fail(f"{script} was stopped after {TIMEOUT // 60} minutes, or killed (exit {code})")
    if code != 0:
        raise Fail(f"{script} exited with {code} (its output is above)")
    if skipped:
        raise Skip(f"{script} exited with 0 but skipped {len(skipped)} required case(s): " + "; ".join(skipped))
    return f"{script} exited with 0, no case skipped"


def money_flow(ctx):
    return _run(ctx, "money_flow_e2e.py", [])


def race_contract(ctx):
    return _run(ctx, "race_contract_e2e.py", ["--skip-timer-b"] if ctx.args.skip_timer_b else [])


STEPS = [
    ("money flow script (deploy/compose/e2e/money_flow_e2e.py)", money_flow, ()),
    ("race and contract script (deploy/compose/e2e/race_contract_e2e.py)", race_contract, ()),
]
