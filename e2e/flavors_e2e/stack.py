"""The only part of the suite that depends on where the stack runs: how a command reaches the shared database.

compose: `docker compose -f deploy/compose/docker-compose.yml exec -T monolith-db psql ...`
k8s:     `kubectl -n flavors exec monolith-db-0 -c postgres -- psql ...` (StatefulSet monolith-db in deploy/k8s/base/campaign.yaml)

Both are the same Postgres image with the same database and user (monolith / monolith), so the SQL is the same.
"""
import shutil
import subprocess

from .results import Fail

COMPOSE_FILE = "deploy/compose/docker-compose.yml"
NAMESPACE = "flavors"
# compose service name -> (pod, container) on Kubernetes
K8S_PODS = {"monolith-db": ("monolith-db-0", "postgres"), "rabbitmq": ("rabbitmq-0", "rabbitmq")}


class Stack:
    def __init__(self, target, repo_root):
        self.target = target
        self.repo_root = repo_root

    def tool(self):
        return "kubectl" if self.target == "k8s" else "docker"

    def tool_missing(self):
        return shutil.which(self.tool()) is None

    def exec_argv(self, service, argv):
        if self.target == "k8s":
            pod, container = K8S_PODS.get(service, (f"deploy/{service}", service))
            return ["kubectl", "-n", NAMESPACE, "exec", pod, "-c", container, "--"] + argv
        return ["docker", "compose", "-f", COMPOSE_FILE, "exec", "-T", service] + argv

    def psql(self, sql):
        """Runs one SQL statement on the monolith's database and returns psql's unaligned output (fields split by |)."""
        argv = self.exec_argv("monolith-db", ["psql", "-U", "monolith", "-d", "monolith", "-At", "-F", "|", "-c", sql])
        try:
            out = subprocess.run(argv, cwd=self.repo_root, capture_output=True, text=True, timeout=60,
                                 stdin=subprocess.DEVNULL)
        except (OSError, subprocess.TimeoutExpired) as e:
            raise Fail(f"could not run {' '.join(argv[:6])} ...: {e}")
        if out.returncode != 0:
            raise Fail(f"psql through {self.tool()} failed: {out.stderr.strip()[:300]}")
        return out.stdout.strip()
