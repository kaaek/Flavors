"""PASS / FAIL / SKIP bookkeeping: each step prints one line as it finishes, and the run ends with a summary."""
import sys
import time


class Skip(Exception):
    """The step cannot run here. The message says why (for example: the endpoint is not on develop yet)."""


class Fail(Exception):
    """The step ran and something was wrong. The message says what."""


class Context:
    """What the steps hand to each other (sessions, ids). A step that needs a value nobody set is skipped."""

    def __init__(self, args, stack):
        self.args = args
        self.stack = stack
        self.values = {}

    def set(self, name, value):
        self.values[name] = value

    def get(self, name):
        return self.values[name]

    def has(self, name):
        return name in self.values


class Results:
    def __init__(self):
        self.rows = []

    def run(self, name, func, ctx, needs=()):
        missing = [n for n in needs if not ctx.has(n)]
        if missing:
            self._record("SKIP", name, f"needs {', '.join(missing)}, which an earlier step did not provide", 0)
            return
        started = time.time()
        try:
            note = func(ctx) or ""
            self._record("PASS", name, note, time.time() - started)
        except Skip as e:
            self._record("SKIP", name, str(e), time.time() - started)
        except Fail as e:
            self._record("FAIL", name, str(e), time.time() - started)
        except Exception as e:  # a bug in the step or an answer it did not expect: still one line, never a traceback
            self._record("FAIL", name, f"unexpected {type(e).__name__}: {e}", time.time() - started)

    def _record(self, status, name, note, seconds):
        self.rows.append((status, name, note))
        print(f"{status:4}  {name}  ({seconds:.0f} s){': ' + note if note else ''}")
        sys.stdout.flush()

    def failed(self):
        return [row for row in self.rows if row[0] == "FAIL"]

    def result(self):
        """PASS only when every step passed. A skipped step means part of the platform was not checked, so the run is
        INCOMPLETE, never PASS. Exit codes: PASS 0, FAIL 1, INCOMPLETE 2."""
        statuses = {row[0] for row in self.rows}
        if "FAIL" in statuses:
            return "FAIL", 1
        if "SKIP" in statuses:
            return "INCOMPLETE", 2
        return "PASS", 0

    def summary(self):
        counts = {s: sum(1 for row in self.rows if row[0] == s) for s in ("PASS", "FAIL", "SKIP")}
        print()
        print(f"== Summary: {counts['PASS']} PASS, {counts['FAIL']} FAIL, {counts['SKIP']} SKIP")
        for status, name, note in self.rows:
            if status != "PASS":
                print(f"  {status:4}  {name}: {note}")
        result, _ = self.result()
        print("RESULT:", result + ("  (a step was skipped, so the platform was not fully checked)"
                                   if result == "INCOMPLETE" else ""))
