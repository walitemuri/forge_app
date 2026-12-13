import assert from "node:assert/strict";
import test from "node:test";
import { renderToStaticMarkup } from "react-dom/server";
import { load } from "./load.mjs";

const { connectionState, lastObservation } = load("lib/codex");
const now = Date.now();
const task = {
  taskId: "a", attemptId: "attempt1", workerId: "mac-1", status: "RUNNING",
  key: "schema", kind: "CODEX", dependsOn: [], assignment: "Implement <search> schema",
};
const event = {
  taskId: "a", attemptId: "attempt1", updatedAtUnixMs: now, phase: "observed:file_change",
};
const worker = {
  id: "mac-1", hostname: "studio", lastHeartbeat: now, online: true,
  commandStreamConnected: true, codexSlots: 1, codexActivity: [event],
};
const run = { id: "parent", name: "Search", status: "RUNNING", codex: true };

async function render(forgeFetch) {
  const page = load("app/agents/page", {
    "@/lib/forge": { forgeFetch },
    "@/components/auto-refresh": { AutoRefresh: ({ enabled, intervalMs }) => {
      assert.equal(enabled, true);
      assert.equal(intervalMs, 2000);
      return null;
    } },
    "next/link": { default: "a" },
  });
  return renderToStaticMarkup(await page.default());
}

test("two concurrent assignments share a parent and a blocked integration runner", async () => {
  const html = await render(async path => {
    if (path === "/api/workers") return [worker, {
      ...worker, id: "mac-2", hostname: "air", commandStreamConnected: false,
      codexActivity: [{ ...event, taskId: "b", attemptId: "attempt2", phase: "observed:command_execution" }],
    }];
    if (path === "/api/workflows") return [run, { id: "legacy" }];
    return { ...run, tasks: [
      task,
      { ...task, taskId: "b", key: "search-ui", workerId: "mac-2", attemptId: "attempt2" },
      { taskId: "c", kind: "COMBINE", key: "join", status: "BLOCKED", dependsOn: ["schema", "search-ui"] },
      { taskId: "d", kind: "COMMAND", key: "ordinary-task" },
    ] };
  });
  assert.match(html, /href="\/workflows\/parent"/);
  assert.match(html, /Search/);
  assert.match(html, /Steps succeeded · 0\/3/);
  assert.match(html, /attempt1.*schema.*studio.*mac-1.*File change/);
  assert.match(html, /<details.*Assignment instructions.*Implement &lt;search&gt; schema.*<\/details>/);
  assert.match(html, /attempt2.*search-ui.*air.*mac-2.*Disconnected.*Command execution/);
  assert.match(html, /Integration runner.*BLOCKED.*Depends on schema, search-ui/);
  assert.doesNotMatch(html, /legacy|ordinary-task/);
});

test("observations cannot follow retries, worker reassignments or other tasks", () => {
  assert.equal(lastObservation({ ...task, attemptId: "retry" }, worker, now), null);
  assert.equal(lastObservation({ ...task, workerId: "mac-2" }, worker, now), null);
  assert.equal(lastObservation({ ...task, taskId: "b" }, worker, now), null);
  assert.equal(lastObservation(task, { ...worker, codexActivity: undefined }, now), null);
  assert.equal(lastObservation(task, worker, now).warning, null);
  assert.match(lastObservation(task, worker, now + 61_000).warning, /No update/);
  assert.match(lastObservation(task, worker, now - 30_000).warning, /clock/);
  assert.equal(connectionState(worker, now + 15_001), "Stale heartbeat");
  assert.equal(connectionState({ ...worker, online: false }, now), "Offline");
});

test("finished runs display receipts and reported tests without stale observations or executable HTML", async () => {
  const html = await render(async path => {
    if (path === "/api/workers") return [worker];
    if (path === "/api/workflows") return [run];
    return { ...run, status: "SUCCEEDED", tasks: [{
      ...task, status: "SUCCEEDED", summary: "<script>report</script>", tests: ["npm test"],
      artifact: "bundle-1", commit: "a".repeat(40),
    }] };
  });
  assert.match(html, /&lt;script&gt;report/);
  assert.match(html, /Steps succeeded · 1\/1/);
  assert.match(html, /a{40}.*bundle-1.*npm test/);
  assert.doesNotMatch(html, /File change|<script>/);
});

test("offline telemetry and unavailable workflow details stay distinct from empty results", async () => {
  const html = await render(async path => {
    if (path === "/api/workflows") return [run];
    throw new Error("unavailable");
  });
  assert.match(html, /Worker telemetry unavailable/);
  assert.match(html, /Assignment details unavailable/);
  assert.doesNotMatch(html, /No Codex workflows yet|No devices registered/);
});

test("older failed workflows stay visible while siblings run, with bounded finished history", async () => {
  const { getCodingWorkflows } = load("lib/codex", {
    "@/lib/forge": { forgeFetch: async path => {
      if (path !== "/api/workflows") return { tasks: [] };
      return Array.from({ length: 6 }, (_, i) => ({
        ...run, id: String(i), createdAt: new Date(i * 1000).toISOString(),
        status: "FAILED", active: i === 0,
      }));
    } },
  });
  assert.deepEqual((await getCodingWorkflows()).map(({ run }) => run.id), ["0", "5", "4", "3"]);
});
