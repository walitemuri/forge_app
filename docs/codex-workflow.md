# Forge Codex workflow

Forge runs independent coding scopes across devices and combines their changes under one user goal. A person or external master agent writes the scopes. Forge schedules, runs, combines, and reports them. This implementation does not automatically decompose an arbitrary goal.

## Workflow chart

```mermaid
flowchart TD
    U[User defines overall goal] --> M[User or external master agent defines independent scopes]
    M --> H[Workflow helper: explicit repeated --part arguments]
    H --> F[Forge controller stores parent workflow and DAG]
    F --> S[Scheduler reserves available Codex capacity]
    S --> A[Mac A worker]
    S --> B[Mac B worker]
    A --> CA[Local ChatGPT authenticated Codex CLI]
    B --> CB[Local ChatGPT authenticated Codex CLI]
    CA --> WA[Isolated clone, scoped edits, tests]
    CB --> WB[Isolated clone, scoped edits, tests]
    WA --> GA[Commit, Git bundle, receipt]
    WB --> GB[Commit, Git bundle, receipt]
    GA --> SH[Shared artifact directory]
    GB --> SH
    SH --> G{All scopes succeeded?}
    G -->|yes| I[Dependent integration assignment combines commits and tests whole goal]
    G -->|no| R[Blocked or failed workflow needs review]
    I --> O[Combined commit and bundle]
    O --> V[User reviews result and release checks]
    V --> U
    F -. task and attempt status .-> UI[Forge /agents dashboard]
    A -. metadata-only heartbeat .-> F
    B -. metadata-only heartbeat .-> F
```

The chart describes the implementation on `feature/codex-multi-device`. The helper creates a parallel task for each explicit scope plus a final integration task that depends on all scopes. Two available workers can run independent assignments concurrently. One worker can run them serially.

## Master-agent role today

The user or an external master agent reads the goal, identifies scopes that can be worked independently, and provides them explicitly. The helper sends the shared goal to each assignment and asks each runner to stay within its scope. It does not invoke a planner, infer file boundaries, or prove the scopes are independent. The final integration assignment checks the combined result and can fix conflicts or integration gaps.

## Submit a goal

Start PostgreSQL, the Forge controller, worker processes, and dashboard using [development setup](development.md). Each Mac must have a clone of the target repository at the same immutable base commit and a local repository alias in its runner configuration. Follow [two-Mac setup](codex-two-macs.md) to install the native worker and configure the shared artifact directory.

Each Mac runs Codex CLI under its own user with that user's own ChatGPT login. Keep each login local to the Mac. Forge receives task and attempt metadata only. It does not receive credentials, account identities, or subscription balances. The adapter rejects API-key environment variables. The optional worker-local `model` setting overrides that Mac's configured Codex default. Without it, the local default is used.

From the Forge repository, review the workflow JSON first:

```bash
python3 scripts/codex_workflow.py \
  --goal "Add profile validation with server and client tests" \
  --part "Implement server validation and tests. Edit server/ only." \
  --part "Implement client validation and tests. Edit client/ only." \
  --repo app --base FULL_40_CHARACTER_BASE_SHA \
  --controller http://CONTROLLER_LAN_IP:8080
```

Add `--submit` to post it. Forge creates two parallel part nodes and a dependent `combine` node. The combine node waits for both scopes to succeed. Open `/agents` to view assignment, device, attempt status, latest observed event and timestamp, and saved results. The view reflects Forge assignment runners. Codex nested subagents are not exposed individually by the event telemetry, so they do not appear as separate runners.

## Artifacts and recovery

Every assignment uses a separate clone and Git index at the shared base SHA. Codex runs in a writable workspace sandbox. The runner stores JSONL activity and diagnostics locally, validates the structured final response, commits changes, and publishes a checksummed Git bundle and receipt. It never pushes automatically. The integration assignment fetches each prerequisite bundle, combines the commits, runs integration checks, and produces the final bundle for user review.

Forge reserves per-worker task capacity before dispatch. Task and attempt IDs associate observed activity with the current run and worker. Local journals and shared artifact intent records allow completed results to be replayed safely. Interrupted runs stop for review rather than being rerun blindly. Inspect the originating Mac's journal, workspace, and logs, then submit reviewed work as a new workflow. Conflicts and failed prerequisites block integration.

## Current limits

This feature uses Forge's existing trusted-network REST and gRPC services. It does not add tenant isolation. The person creating the workflow must supply independent scopes. Subscription allowance is not queried or pooled. Dashboard activity comes from observed CLI events and heartbeats, not estimated percentages. Reported test summaries are model output and need verification before release.

Validation used Ubuntu WSL, fake Codex commands, real temporary Git repositories, a PostgreSQL-backed controller, and two worker processes. Native macOS setup and real authenticated two-account runs remain to be checked on the target Macs.
