#!/usr/bin/env python3
"""POSIX/macOS local Codex adapter. Never handles or exports authentication files."""
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import threading
import tempfile


def atomic_json(path, value):
    tmp = path.with_suffix('.tmp')
    with tmp.open('w') as stream:
        json.dump(value, stream)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(tmp, path)
    fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def config():
    return json.loads(Path(os.environ['FORGE_CODEX_CONFIG']).read_text())


def authenticated(cfg):
    # Saved ChatGPT login only. Do not silently charge a worker's API organization.
    if os.environ.get('OPENAI_API_KEY') or os.environ.get('CODEX_API_KEY'):
        return False
    p = subprocess.run([cfg.get('codex', 'codex'), 'login', 'status'],
                       capture_output=True, text=True, timeout=4)
    return p.returncode == 0 and any(line.strip().lower() == 'logged in using chatgpt'
        for line in (p.stdout + '\n' + p.stderr).splitlines())


def checksum(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def preflight(cfg):
    # Fail closed before advertising slots if local storage or the share cannot
    # implement the durability primitives required by the assignment journal.
    root = Path(cfg['state_dir']).resolve()
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    artifacts = Path(cfg['artifact_dir']).resolve(strict=True)
    if not cfg['repositories'] or any(not Path(repo).is_dir()
                                      for repo in cfg['repositories'].values()):
        raise RuntimeError('Local repository configuration unavailable')
    for directory in (root, artifacts):
        with tempfile.TemporaryDirectory(prefix='.forge-probe-', dir=directory) as temp:
            path = Path(temp)
            with lock(path / 'lock'):
                atomic_json(path / 'ready.json', {'ready': True})


@contextlib.contextmanager
def lock(path):
    with path.open('a') as stream:
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


@contextlib.contextmanager
def slot(root, count):
    for number in range(count):
        with contextlib.ExitStack() as stack:
            try:
                stack.enter_context(lock(root / ('slot-%d.lock' % number)))
            except BlockingIOError:
                continue
            yield
            return
    raise RuntimeError('No local Codex slot available')


def key(value):
    if not isinstance(value, str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,120}', value):
        raise ValueError('Invalid artifact or task key')
    return value


def execute(cfg, task_id, attempt_id, timeout, spec):
    key(task_id)
    key(attempt_id)
    if set(spec) - {'repo', 'base', 'prompt', 'publish', 'inputs', 'mode'}:
        raise ValueError('Unknown assignment fields')
    base = spec['base']
    if not re.fullmatch(r'[0-9a-f]{40}', base):
        raise ValueError('base must be an immutable full Git SHA')
    repo = Path(cfg['repositories'][spec['repo']]).resolve(strict=True)
    mode = spec.get('mode', 'code')
    if mode not in ('code', 'integrate'):
        raise ValueError('Invalid mode')
    publish = key(spec['publish'])
    inputs = [key(item) for item in spec.get('inputs', [])]
    if mode == 'code' and inputs:
        raise ValueError('Only integration assignments accept inputs')
    root = Path(cfg['state_dir']).resolve()
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    artifacts = Path(cfg['artifact_dir']).resolve(strict=True)
    identity = hashlib.sha256(json.dumps(spec, sort_keys=True).encode()).hexdigest()
    job = root / task_id
    job.mkdir(mode=0o700, exist_ok=True)
    with lock(job / 'lock'), lock(artifacts / (publish + '.lock')):
        receipt = job / 'result.json'
        journal = job / 'started.json'
        shared_receipt = artifacts / (publish + '.json')
        shared_intent = artifacts / (publish + '.intent.json')
        expected = dict(identity=identity, task_id=task_id)
        if shared_intent.exists():
            if json.loads(shared_intent.read_text()) != expected:
                raise RuntimeError('Artifact key belongs to another assignment')
            if shared_receipt.exists():
                saved = json.loads(shared_receipt.read_text())
                if (saved['task_id'] != task_id or saved['artifact'] != publish
                        or saved['repo'] != spec['repo'] or saved['base'] != base
                        or checksum(artifacts / (publish + '.bundle')) != saved['bundle_sha256']):
                    raise RuntimeError('Completed artifact integrity check failed')
                return saved
            raise RuntimeError('needs_review: interrupted shared assignment')
        if shared_receipt.exists():
            raise RuntimeError('Artifact key already exists')
        if journal.exists() and json.loads(journal.read_text())['identity'] != identity:
            raise RuntimeError('Task identity reused with different input')
        if receipt.exists():
            raise RuntimeError('Completed local job has no shared artifact manifest; needs_review')
        if journal.exists():
            raise RuntimeError('needs_review: interrupted assignment; inspect retained workspace, never rerun blindly')
        if not authenticated(cfg):
            raise RuntimeError('Local ChatGPT login unavailable')
        with slot(root, max(1, min(4, int(cfg.get('slots', 1))))):
            # Durable intent precedes any change, including workspace creation.
            atomic_json(journal, dict(identity=identity, attempt=attempt_id, started=time.time()))
            atomic_json(shared_intent, expected)
            def activity(phase):
                atomic_json(job / 'activity.json', dict(task_id=task_id, attempt_id=attempt_id,
                    phase=phase, updated_at_unix_ms=int(time.time() * 1000)))
            activity('preparing')
            workspace = job / 'workspace'
            deadline = time.monotonic() + max(1, timeout - 3) if timeout > 0 else None

            def run(args, cwd=None, **kwargs):
                try:
                    return subprocess.run(args, cwd=cwd, check=True,
                                          timeout=max(.1, deadline - time.monotonic())
                                          if deadline is not None else None, **kwargs)
                except subprocess.TimeoutExpired:
                    # Killing only the CLI parent can leave its shell/tool descendants running.
                    # main() owns this process group; durable intent already fences retries.
                    if os.getpgrp() == os.getpid():
                        os.killpg(os.getpgrp(), signal.SIGKILL)
                    raise

            def git(*args, capture=False):
                p = run(['git', '-c', 'core.hooksPath=/dev/null', *args], cwd=workspace,
                        stdout=subprocess.PIPE if capture else subprocess.DEVNULL,
                        stderr=subprocess.PIPE, text=True)
                return p.stdout.strip() if capture else None

            # Independent clone, not a shared worktree/index or shared writable Git metadata.
            run(['git', 'clone', '--no-hardlinks', '--no-checkout', '--', str(repo), str(workspace)],
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            git('checkout', '--detach', base)
            git('remote', 'remove', 'origin')
            if mode == 'integrate':
                for item in inputs:
                    metadata = json.loads((artifacts / (item + '.json')).read_text())
                    if metadata['base'] != base or metadata['repo'] != spec['repo']:
                        raise RuntimeError('Incompatible integration artifact')
                    commit = metadata['commit']
                    if not re.fullmatch(r'[0-9a-f]{40}', commit):
                        raise ValueError('Invalid artifact commit')
                    bundle = artifacts / (item + '.bundle')
                    if checksum(bundle) != metadata['bundle_sha256']:
                        raise RuntimeError('Artifact checksum mismatch')
                    git('fetch', '--', str(bundle), commit)
                    # The code assignment publishes one squashed commit relative to the common base.
                    if commit != base:
                        git('-c', 'user.name=Forge', '-c', 'user.email=forge@localhost',
                            'cherry-pick', commit)
            schema = job / 'schema.json'
            atomic_json(schema, {'type': 'object', 'properties': {
                'summary': {'type': 'string'}, 'tests': {'type': 'array', 'items': {'type': 'string'}},
                'success': {'type': 'boolean'}},
                'required': ['summary', 'tests', 'success'], 'additionalProperties': False})
            final = job / 'final.json'
            prompt = ('Complete this assignment. Run relevant tests. Do not push, publish, or access '
                      'credentials. Leave changes in this repository. Report success=false if blocked.\n'
                      + spec['prompt'])
            command = [cfg.get('codex', 'codex'), '--ask-for-approval', 'never', 'exec',
                       '--sandbox', 'workspace-write', '--json', '--cd', str(workspace),
                       '--output-schema', str(schema), '--output-last-message', str(final)]
            if cfg.get('model'):
                command += ['--model', cfg['model']]
            command += [prompt]
            # Logs stay local: repository output may contain private data. Only the receipt is returned.
            with (job / 'events.jsonl').open('w') as out, (job / 'stderr.log').open('w') as err:
                activity('codex_running')
                stopped = threading.Event()
                def observe():
                    with (job / 'events.jsonl').open() as events:
                        while not stopped.is_set():
                            line = events.readline()
                            if not line:
                                stopped.wait(.25)
                                continue
                            try:
                                event = json.loads(line)
                                kind = event.get('item', {}).get('type', event.get('type', ''))
                                if kind in ('command_execution', 'file_change', 'agent_message',
                                            'mcp_tool_call', 'web_search', 'turn.started',
                                            'turn.completed', 'turn.failed', 'error'):
                                    activity('observed:' + kind)
                            except (ValueError, TypeError, AttributeError):
                                pass
                observer = threading.Thread(target=observe, daemon=True)
                observer.start()
                try:
                    run(command, stdout=out, stderr=err, stdin=subprocess.DEVNULL)
                finally:
                    stopped.set()
                    observer.join()
            activity('finalizing')
            report = json.loads(final.read_text())
            if (report.get('success') is not True or not isinstance(report.get('summary'), str)
                    or not isinstance(report.get('tests'), list)
                    or not all(isinstance(test, str) for test in report['tests'])):
                raise RuntimeError('Codex did not report a successful structured result; needs_review')
            # Include agent-created commits as well as uncommitted changes in one portable patch commit.
            git('reset', '--soft', base)
            git('add', '-A')
            if git('diff', '--cached', '--name-only', capture=True):
                git('-c', 'user.name=Forge', '-c', 'user.email=forge@localhost',
                    'commit', '-m', 'Forge assignment ' + task_id)
            commit = git('rev-parse', 'HEAD', capture=True)
            git('update-ref', 'refs/heads/forge-result', commit)
            with contextlib.nullcontext():
                if (artifacts / (publish + '.json')).exists():
                    raise RuntimeError('Artifact key already published; needs_review')
                bundle = artifacts / (publish + '.bundle')
                temp_bundle = job / 'result.bundle'
                git('bundle', 'create', str(temp_bundle), 'refs/heads/forge-result')
                # Copy then rename on the shared filesystem; consumers only see the manifest last.
                import shutil
                tmp = artifacts / (publish + '.bundle.tmp')
                with temp_bundle.open('rb') as src, tmp.open('wb') as dst:
                    shutil.copyfileobj(src, dst)
                    dst.flush()
                    os.fsync(dst.fileno())
                os.replace(tmp, bundle)
                result = dict(task_id=task_id, attempt_id=attempt_id, repo=spec['repo'], base=base,
                              commit=commit, artifact=publish, inputs=inputs, report=report,
                              bundle_sha256=checksum(bundle))
                atomic_json(artifacts / (publish + '.json'), result)
            atomic_json(receipt, result)
            activity('completed')
            return result


def main():
    try:
        cfg = config()
        if sys.argv[1] == 'probe':
            preflight(cfg)
            print(max(1, min(4, int(cfg.get('slots', 1)))) if authenticated(cfg) else 0)
            root = Path(cfg['state_dir'])
            # Bounded, metadata-only telemetry. Old interrupted work remains marked stale in UI.
            for path in sorted(root.glob('*/activity.json'), key=lambda p: p.stat().st_mtime,
                               reverse=True)[:32]:
                try:
                    item = json.loads(path.read_text())
                    print('{task_id}\t{attempt_id}\t{phase}\t{updated_at_unix_ms}'.format(**item))
                except (ValueError, KeyError, OSError):
                    continue
        elif sys.argv[1] == 'run':
            # Also isolate direct invocations/tests; worker ProcessExecutor already does this.
            if os.getpgrp() != os.getpid():
                os.setpgid(0, 0)
            print(json.dumps(execute(cfg, sys.argv[2], sys.argv[3], int(sys.argv[4]),
                                     json.loads(sys.argv[5]))))
        else:
            raise ValueError('Expected probe or run')
    except Exception as exc:
        # Avoid forwarding subprocess output or local configuration to the controller.
        print(json.dumps({'status': 'needs_review', 'error': type(exc).__name__,
                          'reason': str(exc) if isinstance(exc, RuntimeError)
                          else type(exc).__name__}), file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
