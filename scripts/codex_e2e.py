#!/usr/bin/env python3
"""Run under pg_virtualenv on Linux with a built controller and worker. No Codex login needed."""
import argparse
from contextlib import ExitStack, contextmanager
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

from codex_workflow import build_workflow


RUNNER = Path(__file__).resolve().parents[1] / "worker" / "codex" / "runner.py"


@contextmanager
def service(command, env, log):
    with log.open("w") as output:
        proc = subprocess.Popen(command, env=env, cwd=log.parent, stdout=output, stderr=output)
        try:
            yield proc
        except Exception:
            print(log.read_text()[-3000:], file=sys.stderr)
            raise
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def wait_for(check, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            result = check()
            if result:
                return result
        except urllib.error.URLError as error:
            if not isinstance(error.reason, ConnectionRefusedError):
                raise
        time.sleep(0.3)
    raise TimeoutError(check.__name__)


def proof(args, root):
    if not os.environ.get("PG_CLUSTER_CONF_ROOT"):
        raise RuntimeError("Run with pg_virtualenv -t to supply a disposable database")
    with socket.socket() as http, socket.socket() as grpc:
        http.bind(("127.0.0.1", args.http_port))
        grpc.bind(("127.0.0.1", 0))
        port = http.getsockname()[1]
        worker_port = grpc.getsockname()[1]

    def api(path, body=None):
        request = urllib.request.Request(f"http://127.0.0.1:{port}/api/" + path,
                                         data=json.dumps(body).encode() if body else None,
                                         headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response)

    env = dict(HOME=str(root), PATH=os.environ["PATH"], GIT_CONFIG_NOSYSTEM="1")
    db = dict(SPRING_DATASOURCE_URL=f"jdbc:postgresql://127.0.0.1:{os.environ['PGPORT']}/postgres",
              SPRING_DATASOURCE_USERNAME=os.environ["PGUSER"],
              SPRING_DATASOURCE_PASSWORD=os.environ["PGPASSWORD"])

    def git(*command):
        return subprocess.check_output(["git", *command], env=env, text=True).strip()

    shared, seed = root / "artifacts", root / "seed"
    shared.mkdir()
    git("init", "-q", seed)
    git("-C", seed, "-c", "user.name=Demo", "-c", "user.email=demo@localhost",
        "commit", "--allow-empty", "-qm", "Base")
    base = git("-C", seed, "rev-parse", "HEAD")
    with ExitStack() as stack:
        stack.enter_context(service(
            ["java", "-jar", args.jar.resolve(), "--server.address=127.0.0.1",
             f"--server.port={port}", f"--forge.grpc.port={worker_port}"],
            dict(env, **db), root / "controller.log"))
        wait_for(lambda: api("workers") == [])
        for name in ("mac-a", "mac-b"):
            device = root / name
            device.mkdir()
            git("clone", "-q", seed, device / "repo")
            fixture = device / "codex"
            shutil.copyfile(RUNNER.parent / "tests" / "fake_codex.py", fixture)
            fixture.chmod(0o700)
            config = device / "config.json"
            config.write_text(json.dumps(dict(codex=str(fixture), repositories={"demo": str(device / "repo")},
                                              slots=1, state_dir=str(device / "state"), artifact_dir=str(shared))))
            worker_env = dict(env, HOME=str(device), FORGE_WORKER_ID=name, FORGE_OUTBOX_DIR=str(device / "outbox"),
                              FORGE_CODEX_RUNNER=str(RUNNER), FORGE_CODEX_CONFIG=str(config),
                              FAKE_STEP_DELAY=str(args.step_seconds))
            stack.enter_context(service([args.worker.resolve(), f"--controller=127.0.0.1:{worker_port}"],
                                        worker_env, device / "worker.log"))

        def ready():
            workers = api("workers")
            return len(workers) == 2 and all(w["online"] and w["commandStreamConnected"]
                                             and w["codexSlots"] == 1 for w in workers)

        wait_for(ready)
        workflow = build_workflow("Offline demo · Test pricing", ["Implement price.py", "Write test_price.py"],
                                  "demo", base, timeout=45 + args.step_seconds)
        # The offline CLI accepts a deterministic step name as the prompt's last line.
        for task, step in zip(workflow["tasks"], ("implement", "test", "combine")):
            spec = json.loads(task["arguments"][0])
            spec["prompt"] += "\n" + step
            task["arguments"] = [json.dumps(spec)]
        path = "workflows/" + api("workflows", workflow)["id"]
        print(f"Offline fixture running at http://127.0.0.1:{port}/api/{path}", flush=True)
        observed = set()

        def finished():
            status = api(path)
            workers = {w["id"]: w for w in api("workers")}
            for task in status["tasks"]:
                if task["status"] != "RUNNING":
                    continue
                worker = workers[task["workerId"]]
                for event in worker["codexActivity"]:
                    if (event["taskId"] == task["taskId"] and event["attemptId"] == task["attemptId"]
                            and event["phase"] == "observed:agent_message"):
                        observed.add(task["key"])
            if status["status"] in ("FAILED", "CANCELLED"):
                raise RuntimeError(status)
            return status if status["status"] == "SUCCEEDED" else None

        results = {t["key"]: t for t in wait_for(finished, 60 + 2 * args.step_seconds)["tasks"]}
        assert {results[k]["workerId"] for k in ("part-1", "part-2")} == {"mac-a", "mac-b"}
        assert observed == set(results), observed
        assert all(t["commit"] and t["artifact"] for t in results.values())
        combined = results["combine"]
        assert combined["tests"] == ["test_price.py"]
        review = root / "review"
        git("clone", "-q", "--branch", "forge-result", shared / (combined["artifact"] + ".bundle"), review)
        assert git("-C", review, "rev-parse", "HEAD") == combined["commit"]
        assert git("-C", review, "rev-parse", "HEAD^") == base
        subprocess.run([sys.executable, "-B", "test_price.py"], cwd=review, env=env, check=True)
        print(json.dumps({key: [t["workerId"], t["commit"]] for key, t in results.items()}, indent=2))
        print("PASS: parallel workers, observed activity for all three attempts, combined bundle and pricing test",
              flush=True)
        if args.hold_seconds:
            time.sleep(args.hold_seconds)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--worker", type=Path, required=True)
    parser.add_argument("--http-port", type=int, default=0, help="Local dashboard API port (default: random)")
    parser.add_argument("--step-seconds", type=int, default=7, help="Delay each fake step for observation (>=7)")
    parser.add_argument("--hold-seconds", type=int, default=0, help="Keep the demo API available after the proof")
    args = parser.parse_args()
    if args.step_seconds < 7 or args.hold_seconds < 0:
        parser.error("step-seconds must be >=7, hold-seconds must be >=0")
    with tempfile.TemporaryDirectory() as directory:
        proof(args, Path(directory))
