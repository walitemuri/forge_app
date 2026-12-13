# Forge dashboard

Next.js frontend and a restricted template-launch API for the Forge Java/C++
workflow engine. The catalog is defined in `src/lib/workflow-templates.ts`;
server-side command builders are in `src/lib/template-workflows.ts`.

Start the complete system from the repository root with `docker compose up -d
--build`, then open http://localhost:3000/templates.

For frontend development:

```bash
npm ci
npm run dev
```

`FORGE_API_URL` defaults to `http://127.0.0.1:8080`. Docker configures the internal
controller address automatically. Local video artifacts are served by the Docker
dashboard, which mounts the shared artifact volume; a host-only dev server has
no access to that volume unless you explicitly mount it.

## Monitor Codex assignments

Open [Agents](http://localhost:3000/agents) on a **private** Forge installation.
The dashboard displays assignment instructions (up to 4,000 characters), device
names and runner reports to anyone who can access it. Keep credentials and
sensitive input out of prompts and reports. The dashboard does not perform
Codex login or display account allowances.

The page polls Forge every two seconds for coding workflows and worker
heartbeats. It groups parallel assignments and the integration step under
the parent workflow. Expand **Assignment instructions** for the task brief.
Select the workflow name for dependencies and the durable execution timeline.
Finished assignments show the commit, artifact key and tests reported by
the runner. The page lists active workflows and three recent finished runs.
Older results remain accessible from the workflow detail URL.

Status comes from the controller. **Last observed** is the most recent
worker phase or event type matching the device, task and attempt. Short-lived
events can fall between samples. After a minute without an event the view
flags the gap, which by itself does not indicate failure. A heartbeat older
than 15 seconds, an offline device or a disconnected command stream is flagged
separately. Keep device clocks synchronized. Slot counts are advertised
capacity, including occupied slots. The page does not inspect internal Codex
subagents, transcripts, or command output.

```bash
npm test
npm run lint
npm run build
```

Tests cover the full catalog, DAG structure, fixed command admission, public
budgets, concurrent launch protection, and private chaos routes. Run
`node scripts/dashboard_templates_smoke_test.mjs` from the repository root for
real worker execution against the local stack.

For public HTTPS hosting, resource bounds, operating instructions, and expected
template outcomes, see [Deployment](../docs/deployment.md). The complete demo
requires a persistent Docker host; a standalone frontend deployment cannot run
the Java/C++ workers or serve their shared artifacts.
