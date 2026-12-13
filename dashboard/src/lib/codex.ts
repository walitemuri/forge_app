import { forgeFetch } from "@/lib/forge";
import type { ForgeWorker, ForgeWorkflow, ForgeWorkflowDetail, ForgeWorkflowTask } from "@/lib/types";

export function isAssignment(task: ForgeWorkflowTask) {
  return task.kind === "CODEX" || task.kind === "COMBINE";
}

export function connectionState(worker: ForgeWorker, now: number) {
  if (!worker.online) return "Offline";
  if (!worker.commandStreamConnected) return "Disconnected";
  // Match WorkerHealthMonitor even between its periodic sweeps.
  if (!worker.lastHeartbeat || now - worker.lastHeartbeat > 15_000) return "Stale heartbeat";
  return "Connected";
}

const phases = new Map([
  ["preparing", "Preparing workspace"],
  ["codex_running", "Starting Codex"],
  ["finalizing", "Finalizing result"],
  ["completed", "Result saved"],
  ["observed:command_execution", "Command execution"],
  ["observed:file_change", "File change"],
  ["observed:agent_message", "Agent message"],
  ["observed:mcp_tool_call", "MCP tool call"],
  ["observed:web_search", "Web search"],
  ["observed:turn.started", "Turn started"],
  ["observed:turn.completed", "Turn completed"],
  ["observed:turn.failed", "Turn failed"],
  ["observed:error", "Error"],
]);

export function lastObservation(task: ForgeWorkflowTask, worker: ForgeWorker, now: number) {
  if (!task.attemptId || worker.id !== task.workerId) return null;
  const event = worker.codexActivity?.find(
    activity => activity.taskId === task.taskId && activity.attemptId === task.attemptId,
  );
  if (!event || !event.updatedAtUnixMs) return null;
  const age = now - event.updatedAtUnixMs;
  return {
    label: phases.get(event.phase) ?? "Unknown worker phase",
    timestamp: event.updatedAtUnixMs,
    warning: age < -15_000 ? "Check device clock" : age > 60_000 ? "No update for over 1 min" : null,
  };
}

export function getWorkers() {
  return forgeFetch<ForgeWorker[]>("/api/workers", {
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
}

export async function getCodingWorkflows() {
  const workflows = await forgeFetch<ForgeWorkflow[]>("/api/workflows", {
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
  if (!workflows) return null;

  const coding = workflows.filter(run => run.codex)
    .sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt));
  // A failed sibling can mark the parent FAILED while other runners are active.
  const active = (run: ForgeWorkflow) => run.active ?? ["PENDING", "RUNNING"].includes(run.status);
  const selected = [
    ...coding.filter(active),
    ...coding.filter(run => !active(run)).slice(0, 3),
  ];
  return Promise.all(selected.map(async run => {
    const detail = await forgeFetch<ForgeWorkflowDetail>(`/api/workflows/${encodeURIComponent(run.id)}`, {
      signal: AbortSignal.timeout(3000),
    }).catch(() => null);
    return { run, detail };
  }));
}
