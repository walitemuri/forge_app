"""Exercise the POSIX runner from its worker CLI boundary, with no network or account."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest


RUNNER = Path(__file__).resolve().parents[1] / "runner.py"
FAKE = Path(__file__).with_name("fake_codex.py")


@unittest.skipUnless(os.name == "posix", "Forge workers require POSIX")
class RunnerTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.shared = self.root / "shared artifacts"
        self.shared.mkdir()
        # Isolate Git configuration, saved logins, and API environment from the host.
        self.env = dict(PATH=os.environ["PATH"], HOME=str(self.root), GIT_CONFIG_NOSYSTEM="1")
        source = self.root / "seed"
        self.git("init", "-q", str(source))
        self.git("-C", str(source), "-c", "user.name=Test", "-c", "user.email=test@localhost",
                 "commit", "--allow-empty", "-qm", "Common base")
        self.base = self.git("-C", str(source), "rev-parse", "HEAD")
        self.a, self.b = self.root / "Mac A", self.root / "Mac B"
        for device in (self.a, self.b):
            device.mkdir()
            self.git("clone", "-q", str(source), str(device / "repo"))
            exe = device / "codex"
            exe.write_text(FAKE.read_text())
            exe.chmod(0o700)
            (device / "config.json").write_text(json.dumps({
                "codex": str(exe), "repositories": {"store": str(device / "repo")},
                "state_dir": str(device / "state"), "artifact_dir": str(self.shared),
                "slots": 1,
            }))

    def git(self, *args):
        return subprocess.check_output(["git", *args], env=self.env, text=True).strip()

    def invoke(self, device, *args, **env):
        result = subprocess.run(
            [sys.executable, str(RUNNER), *args], capture_output=True, text=True, timeout=30,
            start_new_session=True,
            env=dict(self.env, FORGE_CODEX_CONFIG=str(device / "config.json"), **env))
        for private in ("private diagnostic", "private event text", "dummy-key"):
            self.assertNotIn(private, result.stdout + result.stderr)
        return result

    def assign(self, device, task, step, *, attempt="first", publish=None,
               inputs=None, fails=False, **env):
        spec = {"repo": "store", "base": self.base, "prompt": step,
                "publish": publish or task, "mode": "code"}
        if inputs is not None:
            spec.update(mode="integrate", inputs=inputs)
        result = self.invoke(device, "run", task, attempt, "25", json.dumps(spec), **env)
        if fails:
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn("needs_review", result.stderr)
            return
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)

    def calls(self, device):
        log = device / "calls"
        return log.read_text().splitlines() if log.exists() else []

    def test_two_devices_work_concurrently_then_integrate_from_shared_bundles(self):
        with ThreadPoolExecutor(max_workers=2) as pool:
            code = pool.submit(self.assign, self.a, "part-a", "implement")
            test = pool.submit(self.assign, self.b, "part-b", "test")
            parts = [code.result(), test.result()]
        for device, part in zip((self.a, self.b), parts):
            self.assertEqual(part["base"], self.base)
            self.assertNotEqual(part["commit"], self.base)
            self.assertEqual(self.git("-C", str(device / "repo"), "status", "--porcelain"), "")
            self.assertEqual(self.git("-C", str(device / "repo"), "rev-parse", "HEAD"), self.base)

        inputs = [p["artifact"] for p in parts]
        result = self.assign(self.a, "final", "combine", inputs=inputs)
        self.assertEqual(result["inputs"], ["part-a", "part-b"])
        self.assertEqual(result["report"]["tests"], ["test_price.py"])
        self.assertEqual(json.loads((self.shared / "final.json").read_text()), result)
        output = self.root / "review"
        self.git("clone", "-q", "--branch", "forge-result", str(self.shared / "final.bundle"),
                 str(output))
        self.assertEqual(self.git("-C", str(output), "rev-parse", "HEAD"), result["commit"])
        self.assertEqual(self.git("-C", str(output), "rev-parse", "HEAD^"), self.base)
        subprocess.run([sys.executable, "-B", "test_price.py"], cwd=output,
                       env=self.env, check=True)
        self.assertEqual(self.calls(self.a), ["implement", "combine"])
        self.assertEqual(self.calls(self.b), ["test"])

    def test_replay_returns_receipt_and_rejects_changed_identity_before_exec(self):
        receipt = self.assign(self.a, "unit", "edit")
        for device in (self.a, self.b):
            retry = self.assign(device, "unit", "edit", attempt="second")
            self.assertEqual(retry, receipt)
            self.assign(device, "unit", "blocked", attempt="third", fails=True)
            self.assign(device, "other", "edit", publish="unit", fails=True)
        self.assertEqual(self.calls(self.a), ["edit"])
        self.assertEqual(self.calls(self.b), [])

    def test_interrupted_job_retains_workspace_and_refuses_automatic_rerun(self):
        self.assign(self.a, "unit", "interrupt", fails=True)
        partial = self.a / "state" / "unit" / "workspace" / "partial"
        self.assertEqual(partial.read_text(), "retain for review")
        for device in (self.a, self.b):
            self.assign(device, "unit", "interrupt", attempt="retry", fails=True)
        self.assertFalse((self.shared / "unit.json").exists())
        # Local durable intent also fences retries if the shared mount is replaced.
        self.shared.rename(self.root / "old share")
        self.shared.mkdir()
        self.assign(self.a, "unit", "interrupt", attempt="after-remount", fails=True)
        self.assertEqual(self.calls(self.a), ["interrupt"])
        self.assertEqual(self.calls(self.b), [])

    def test_zero_timeout_keeps_running_past_one_second(self):
        spec = dict(repo="store", base=self.base, prompt="edit", publish="unit", mode="code")
        result = self.invoke(self.a, "run", "unit", "first", "0", json.dumps(spec),
                             FAKE_STEP_DELAY="1.25")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(json.loads(result.stdout)["report"]["success"])

    def test_timeout_stops_tool_descendants_and_fences_retries(self):
        import fcntl

        spec = dict(repo="store", base=self.base, prompt="timeout", publish="unit", mode="code")
        result = self.invoke(self.a, "run", "unit", "first", "4", json.dumps(spec))
        self.assertEqual(result.returncode, -signal.SIGKILL, result.stderr)
        with (self.a / "tool.pid").open("r+") as marker:
            self.assertGreater(int(marker.read()), 0)
            deadline = time.monotonic() + 2
            while True:
                try:
                    fcntl.flock(marker, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except BlockingIOError:
                    if time.monotonic() >= deadline:
                        self.fail("Codex tool still holds its lock after timeout")
                    time.sleep(0.05)
        self.assertTrue((self.a / "state" / "unit" / "started.json").exists())
        self.assertTrue((self.shared / "unit.intent.json").exists())
        self.assertFalse((self.shared / "unit.json").exists())
        self.assign(self.b, "unit", "timeout", attempt="retry", fails=True)
        self.assertEqual(self.calls(self.a), ["timeout"])
        self.assertEqual(self.calls(self.b), [])

    def test_probe_reports_live_event_without_content_and_enforces_one_slot(self):
        with ThreadPoolExecutor(max_workers=1) as pool:
            job = pool.submit(self.assign, self.a, "unit", "hold")
            try:
                deadline = time.monotonic() + 8
                while time.monotonic() < deadline:
                    probe = self.invoke(self.a, "probe")
                    if "observed:agent_message" in probe.stdout:
                        break
                    time.sleep(0.1)
                else:
                    self.fail("probe missed live event")
                slots, line = probe.stdout.splitlines()
                self.assertEqual(slots, "1")
                self.assertRegex(line, r"^unit\tfirst\tobserved:agent_message\t\d+$")
                self.assign(self.a, "second", "edit", fails=True)
                self.assign(self.b, "unit", "hold", attempt="duplicate", fails=True)
                self.assertEqual(self.calls(self.a), ["hold"])
                self.assertEqual(self.calls(self.b), [])
            finally:
                (self.a / "release").touch()
            job.result()
        self.assertIn("unit\tfirst\tcompleted\t", self.invoke(self.a, "probe").stdout)
        self.assign(self.a, "second", "edit", attempt="retry")
        self.assertEqual(self.calls(self.a), ["hold", "edit"])

    def test_negative_structured_report_never_publishes(self):
        self.assign(self.a, "unit", "blocked", fails=True)
        self.assertEqual(self.calls(self.a), ["blocked"])
        self.assertFalse((self.shared / "unit.json").exists())
        self.assertFalse((self.shared / "unit.bundle").exists())

    def test_damaged_bundle_rejected_before_replay_or_integration_exec(self):
        self.assign(self.a, "unit", "edit")
        with (self.shared / "unit.bundle").open("ab") as bundle:
            bundle.write(b"corrupt")
        for device in (self.a, self.b):
            self.assign(device, "unit", "edit", attempt="retry", fails=True)
        self.assign(self.b, "final", "combine", inputs=["unit"], fails=True)
        self.assertEqual(self.calls(self.a), ["edit"])
        self.assertEqual(self.calls(self.b), [])
        self.assertFalse((self.shared / "final.json").exists())

    def test_missing_bundle_blocks_replay_on_both_devices(self):
        self.assign(self.a, "unit", "edit")
        (self.shared / "unit.bundle").unlink()
        for device in (self.a, self.b):
            self.assign(device, "unit", "edit", attempt="retry", fails=True)
        self.assertEqual(self.calls(self.a), ["edit"])
        self.assertEqual(self.calls(self.b), [])
        self.assertFalse((self.shared / "unit.bundle").exists())

    def test_local_receipt_does_not_mask_missing_shared_intent_and_manifest(self):
        result = self.assign(self.a, "unit", "edit")
        job = self.a / "state" / "unit"
        self.assertTrue((job / "started.json").is_file())
        self.assertEqual(json.loads((job / "result.json").read_text()), result)
        (self.shared / "unit.intent.json").unlink()
        (self.shared / "unit.json").unlink()
        self.assign(self.a, "unit", "edit", attempt="retry", fails=True)
        self.assertEqual(self.calls(self.a), ["edit"])
        self.assertTrue((self.shared / "unit.bundle").is_file())
        self.assertFalse((self.shared / "unit.json").exists())

    def test_conflicting_edits_leave_original_bundles_for_review(self):
        self.assign(self.a, "part-a", "edit")
        self.assign(self.b, "part-b", "alternate")
        self.assign(self.a, "final", "combine", inputs=["part-a", "part-b"], fails=True)
        self.assertEqual(self.calls(self.a), ["edit"])
        self.assertFalse((self.shared / "final.json").exists())
        self.assertTrue((self.shared / "part-a.bundle").is_file())
        self.assertTrue((self.shared / "part-b.bundle").is_file())

    def test_probe_and_execution_require_chatgpt_and_reject_api_keys(self):
        self.assertEqual(self.invoke(self.a, "probe").stdout.strip(), "1")
        for env in ({"OPENAI_API_KEY": "dummy-key"}, {"CODEX_API_KEY": "dummy-key"},
                    {"FAKE_LOGIN": "Logged in using an API key"},
                    {"FAKE_LOGIN": "Not logged in using ChatGPT"}):
            with self.subTest(env=env):
                self.assertEqual(self.invoke(self.a, "probe", **env).stdout.strip(), "0")
                self.assign(self.a, "unit", "edit", fails=True, **env)
        self.assertEqual(self.calls(self.a), [])


if __name__ == "__main__":
    unittest.main()
