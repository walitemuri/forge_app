#!/usr/bin/env python3
"""Offline CLI double installed inside each test device's temporary directory."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time


device = Path(__file__).resolve().parent
args = sys.argv[1:]
if args == ["login", "status"]:
    print(os.getenv("FAKE_LOGIN", "Logged in using ChatGPT"), file=sys.stderr)
    sys.exit(0)


def option(name):
    return args[args.index(name) + 1]


assert "exec" in args and "--json" in args
assert option("--ask-for-approval") == "never"
assert option("--sandbox") == "workspace-write"
workspace = Path(option("--cd"))
schema = json.loads(Path(option("--output-schema")).read_text())
assert set(schema["required"]) == {"success", "summary", "tests"}
prompt = sys.stdin.read() if args[-1] == "-" else args[-1]
step = prompt.strip().splitlines()[-1]
with (device / "calls").open("a") as calls:
    calls.write(step + "\n")
print(json.dumps({"type": "item.completed", "item": {
    "type": "agent_message", "text": "private event text"}}), flush=True)
print("private diagnostic", file=sys.stderr)
time.sleep(float(os.getenv("FAKE_STEP_DELAY", "0")))

tests = []
if step in ("implement", "test"):
    # A serial dispatcher cannot pass this barrier.
    (device.parent / step).touch()
    peer = "test" if step == "implement" else "implement"
    deadline = time.monotonic() + 10
    while not (device.parent / peer).exists():
        if time.monotonic() > deadline:
            sys.exit("parallel assignment never arrived")
        time.sleep(0.05)
    assert not (workspace / "price.py").exists()
    assert not (workspace / "test_price.py").exists()
    if step == "implement":
        (workspace / "price.py").write_text("def total(price, count):\n    return price * count\n")
        # Exercise an agent-created commit as well as ordinary uncommitted edits.
        subprocess.run(["git", "add", "price.py"], cwd=workspace, check=True)
        subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@localhost",
                        "commit", "-qm", "Add price calculation"], cwd=workspace, check=True)
    else:
        (workspace / "test_price.py").write_text(
            "from price import total\nassert total(4, 5) == 20\n")
elif step == "combine":
    subprocess.run([sys.executable, "-B", "test_price.py"], cwd=workspace, check=True)
    tests.append("test_price.py")
elif step == "interrupt":
    (workspace / "partial").write_text("retain for review")
    sys.exit(17)
elif step == "timeout":
    # Model a tool that outlives a killed CLI. The OS releases its lock on exit,
    # even if the orphan remains visible in the process table as a zombie.
    child = subprocess.Popen([sys.executable, "-c", """
import fcntl, os, sys, time
with open(sys.argv[1], "w") as marker:
    fcntl.flock(marker, fcntl.LOCK_EX)
    print(os.getpid(), file=marker, flush=True)
    time.sleep(15)
""", str(device / "tool.pid")])
    child.wait()
elif step in ("edit", "alternate"):
    (workspace / "edit").write_text(step)
elif step == "hold":
    deadline = time.monotonic() + 15
    while not (device / "release").exists():
        if time.monotonic() > deadline:
            sys.exit("test did not release slot")
        time.sleep(0.05)
else:
    assert step == "blocked"

Path(option("--output-last-message")).write_text(json.dumps({
    "success": step != "blocked", "summary": step, "tests": tests}))
