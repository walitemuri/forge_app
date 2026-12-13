# One coding task across two Macs

This integration coordinates one overall coding goal across native Mac workers.
The person providing the task (or a master agent acting for them) first defines
independent scopes. Forge runs those assignments and releases an integration
assignment after they succeed. Each Mac runs Codex CLI under its own macOS user
and ChatGPT login. No account tokens, auth files, account identities, or
subscription balances enter the Forge protocol. Existing shell-command tasks
continue to work.

## End-to-end workflow

```mermaid
flowchart TD
    U["User sets the overall goal"] --> M["Master agent or user defines independent scopes"]
    M --> H["scripts/codex_workflow.py builds a DAG from explicit --part scopes"]
    H --> P["Forge controller persists parent workflow and assignment tasks"]
    P --> S["Scheduler reserves a ready worker for each assignment"]
    S --> A["Mac A worker<br/>local ChatGPT-authenticated Codex CLI"]
    S --> B["Mac B worker<br/>local ChatGPT-authenticated Codex CLI"]
    A --> WA["Isolated clone, scoped edits, tests,<br/>commit + Git bundle"]
    B --> WB["Isolated clone, scoped edits, tests,<br/>commit + Git bundle"]
    WA --> G["Shared artifact store<br/>checksummed bundle + receipt"]
    WB --> G
    G --> J{"All prerequisite assignments succeeded?"}
    J -->|yes| I["Dependent combine runner fetches commits,<br/>resolves integration, tests the whole goal"]
    J -->|no| R["Workflow is blocked or failed<br/>review required"]
    I --> O["Combined commit and artifact"]
    O --> V["User reviews result and release checks"]
    V --> U
    S -. "2-second dashboard refresh" .-> UI["Forge /agents view<br/>observed activity, device, status, result"]
    A -. "Heartbeat metadata only" .-> P
    B -. "Heartbeat metadata only" .-> P
```

**Implemented today.** The user or master agent supplies two or more independent
scopes using repeated `--part` arguments. The helper creates parallel DAG nodes
and a dependent `combine` node. Forge schedules those tasks to Codex-ready workers,
tracks observed activity by task and attempt, collects scoped commits and bundles,
and releases the integration runner only after prerequisites succeed. The user
reviews the combined result.

**Not implemented today.** Forge does not have a master-agent service that reads
an arbitrary goal, chooses file scopes, and delegates them automatically. That
planning remains a user or external master-agent step. The helper transports the
explicit scopes and constructs the workflow. It does not split prompts on its own.

Each UI runner card is one Forge assignment process. Codex may use internal tools,
but Forge's telemetry does not report nested Codex subagents. The UI does not
invent subagent cards or progress percentages.

## Prepare each Mac

Install Git, Python 3, CMake, Protobuf, gRPC, and Codex CLI. For example, native
worker dependencies can be installed with `brew install cmake protobuf grpc`.
Use the [official Codex installation instructions](https://developers.openai.com/codex/cli).
On **each Mac**, run `codex login` and choose its own ChatGPT account, then
`codex login status`. Run the worker under that same user. API-key authentication
is intentionally rejected by this adapter. Do not copy `~/.codex` between Macs.

Clone the target repository on both Macs and fetch the exact same immutable base
commit. Forge uses a local alias, never a controller-supplied clone URL or path.
Only run trusted coding assignments: the existing controller is a trusted-LAN
service with unauthenticated REST and insecure gRPC, as documented in SECURITY.md.

Mount the **same shared artifact directory** on both Macs, for example an SMB
share `/Volumes/ForgeArtifacts`. This must support cross-client POSIX advisory
locking, atomic rename, and file/directory fsync; verify the mount's locking and
durability configuration. Do not use
an eventually consistent sync folder such as iCloud/Dropbox. The share contains
Git bundles and metadata, never Codex credentials. Bundle history includes the
repository's reachable history, so grant access only to trusted collaborators.

Create a worker-local configuration outside the repository on each Mac:

```json
{
  "repositories": {"app": "/Users/yourname/src/target-app"},
  "state_dir": "/Users/yourname/Library/Application Support/Forge/codex",
  "artifact_dir": "/Volumes/ForgeArtifacts",
  "codex": "codex",
  "slots": 1
}
```

Use different `state_dir` paths/users on each device. `slots: 1` is recommended
for two Macs: the first two independent tasks reserve different available workers.
`model` is optional and otherwise the installed CLI's configured default applies.
The local config may use an absolute Codex executable path if service PATH differs.

Build Forge's worker and launch it on each Mac with different stable IDs:

```bash
cmake -S worker -B worker/build -DCMAKE_PREFIX_PATH="$(brew --prefix)"
cmake --build worker/build --parallel
export FORGE_CODEX_CONFIG="/absolute/path/worker-config.json"
export FORGE_CODEX_RUNNER="$PWD/worker/codex/runner.py"
export FORGE_WORKER_ID="mac-a" # use mac-b on the other Mac
python3 "$FORGE_CODEX_RUNNER" probe
./worker/build/forge-worker --controller=CONTROLLER_LAN_IP:50051
```

Probe prints the configured ready slot count (or zero), followed by metadata-only
activity records. Before advertising readiness it checks repository directories
and the local/shared storage lock, rename, and fsync primitives. It cannot prove
cross-client locking or that both Macs mounted the same share; verify those during
setup. A failed storage preflight advertises no slots. The worker sends readiness
and observations through heartbeats. Capacity uses
controller reservations, not just delayed running counts. Legacy workers advertise
zero Codex slots. Each local runner also takes a filesystem slot lock. General
tasks count conservatively against Codex slots.

Run PostgreSQL, the controller, and the existing dashboard as described in
[development](development.md). Use the private controller, not the restricted
public demo workflow-template proxy.

## Submit one goal, two independent scopes, one combined result

Decomposition is explicit: choose independent file boundaries for the parts.
Forge constructs and coordinates the DAG; it does not pretend arbitrary prompts
can be decomposed safely without knowing their dependencies. For example:

```bash
python3 scripts/codex_workflow.py \
  --goal "Add profile validation with server and client tests" \
  --part "Implement server validation and tests. Edit server/ only." \
  --part "Implement client validation and tests. Edit client/ only." \
  --repo app --base FULL_40_CHARACTER_BASE_SHA \
  --controller http://CONTROLLER_LAN_IP:8080 --submit
```

Omit `--submit` to inspect the generated workflow JSON. The helper submits two
parallel `forge-codex` nodes plus a `combine` node depending on both. With both
workers ready and one slot each, independent parts run concurrently on the two
Macs. If a Mac is unavailable, Forge can run the scopes serially on the remaining
Mac as capacity becomes available. Upstream failure prevents combination.

Each assignment gets an independent clone/index with a detached base. Codex runs
noninteractively with `--ask-for-approval never`, `exec --sandbox workspace-write`,
`--json`, `--output-schema`, and `--output-last-message`. The adapter captures
local JSONL events, validates the final report, squashes changes into one commit,
and publishes a checksummed Git bundle plus manifest. It never pushes. The combine
node fetches and cherry-picks both commits in order, runs Codex to verify the full
goal and fix integration gaps, then publishes the combined commit/bundle.
Cherry-pick conflicts stop for review rather than silently dropping a part.

Open the dashboard's **Agents** view for observed phases, device connectivity,
assignment/workflow status, and available commits/artifacts. These are assignment
runners, not invented nested Codex subagents. Heartbeat polling introduces delay;
timestamps distinguish recent observed activity from stale/disconnected workers.
Command contents and raw Codex logs stay on the Mac in the assignment state directory.

To review the final bundle in another checkout:

```bash
git fetch /Volumes/ForgeArtifacts/ARTIFACT_KEY.bundle refs/heads/forge-result
git switch -c review-forge-result FETCH_HEAD
```

## Retries, recovery, and limits

The immutable task ID/input hash and durable local journal prevent a second Codex
execution of completed or interrupted work. A shared per-artifact lock and intent
marker protect duplicate dispatch across devices; a matching completed receipt is
replayed. Reusing an artifact key for different input fails before Codex starts.
Controller retries remain pinned to the prior worker. Keep worker state, outbox,
shared intent markers, and bundles until results have been reviewed and retained.

After timeout, cancellation, agent failure, or crash, incomplete work fails closed
on retry as `needs_review`; it is **not automatically executed again**. A forced
timeout or cancellation may first return a process exit code rather than a JSON
receipt. A zero timeout retains Forge's existing unlimited-time convention. Inspect the workspace,
`started.json`, `events.jsonl`, `stderr.log`, final report, and shared manifest on
the originating Mac. Preserve/export useful changes. Submit a **new** workflow with
a new base/keys after review. Never delete an intent marker to force a blind retry.
The helper defaults to one attempt per node for this reason. Existing worker process
groups enforce cancellation/timeouts for the runner and Codex descendants.

Login status is readiness, not a quota API. Forge cannot query or pool remaining
ChatGPT subscription allowance. An allowance/rate-limit failure stops the assignment
for review; this integration does not silently switch accounts or API billing.
Structured test reports are model-reported; review the actual local logs and run
your release checks before merging. No automatic push, PR, merge, or deployment occurs.

The supported CLI interface was checked against the official
[noninteractive guide](https://developers.openai.com/codex/noninteractive) and
[CLI reference](https://developers.openai.com/codex/cli/reference). Pin and test
your installed CLI version; this adapter does not use the removed `--full-auto` flag.

## Local proof without account usage

```bash
python3 -m unittest discover -s worker/codex/tests -v
python3 -m unittest discover -s scripts/tests -v
cmake -S worker -B worker/build -DBUILD_TESTING=ON
cmake --build worker/build --parallel
ctest --test-dir worker/build --output-on-failure
(cd controller && ./gradlew test)  # requires the configured PostgreSQL test database
```

The Python proof uses fake Codex processes and real temporary Git repositories.
It checks independent commits, bundle combination, authentication gating, receipt
replay, and interrupted-run protection. It does not verify paid live Codex execution
or Mac-specific package installations; perform a small real two-Mac goal after setup.

### End-to-end dashboard demo

On Ubuntu with Java 21, PostgreSQL and `pg_virtualenv` from `postgresql-common`,
run these commands from the repository root after building the C++ worker above.
Use an isolated development machine because the Forge gRPC listener accepts worker
connections. The script starts a temporary database, a real controller, and two
worker processes on one host. Only the Codex executable is simulated.

```bash
(cd controller && ./gradlew bootJar)
pg_virtualenv -t python3 -B scripts/codex_e2e.py \
  --jar controller/build/libs/controller-0.0.1-SNAPSHOT.jar \
  --worker worker/build/forge-worker
```

The proof checks that two distinct workers run the parallel assignments, matches
observed activity to all three running attempts, then checks out the combined
bundle and reruns its pricing test. To watch in the dashboard, append
`--http-port 18080 --step-seconds 50 --hold-seconds 300` to the last command.
Start the dashboard with `FORGE_API_URL=http://127.0.0.1:18080` and open
`/agents`. The demo API and artifacts expire after the hold period.
