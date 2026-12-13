import { Bot, GitMerge, Monitor } from "lucide-react";

import { connectionState, isAssignment, lastObservation } from "@/lib/codex";
import type { ForgeWorker, ForgeWorkflowTask } from "@/lib/types";

export function timestamp(ms: number) {
  const date = new Date(ms);
  return Number.isFinite(date.valueOf())
    ? date.toISOString().slice(0, 19).replace("T", " ") + " UTC"
    : "Time unavailable";
}

export function RunnerStatus({ status }: { status: string }) {
  const color = status === "SUCCEEDED" ? "text-emerald-400"
    : ["FAILED", "LOST"].includes(status) ? "text-red-400"
    : ["DISPATCHED", "RUNNING"].includes(status) ? "text-cyan-300"
    : "text-zinc-400";
  return <span className={`font-mono text-xs ${color}`}>{status}</span>;
}

export function AssignmentRunners({
  tasks, workers, now,
}: {
  tasks: ForgeWorkflowTask[];
  workers: ForgeWorker[] | null;
  now: number;
}) {
  return (
    <div className="grid gap-3 lg:grid-cols-2">
      {tasks.filter(isAssignment).map(task => {
        const combine = task.kind === "COMBINE";
        const Icon = combine ? GitMerge : Bot;
        const active = ["RUNNING", "DISPATCHED"].includes(task.status);
        const worker = workers?.find(item => item.id === task.workerId);
        const connection = worker ? connectionState(worker, now) : "Worker unavailable";
        const observation = active && worker ? lastObservation(task, worker, now) : null;
        return (
          <article
            key={task.taskId}
            className={`min-w-0 rounded-xl border border-zinc-800 bg-zinc-950 p-5 wrap-anywhere ${combine ? "lg:col-span-2" : ""}`}
          >
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2 text-xs text-zinc-500">
                <Icon size={16} className="text-cyan-300" aria-hidden />
                {combine ? "Integration runner" : "Codex runner"}
                {task.attemptId && <code title={task.attemptId}>{task.attemptId.slice(0, 8)}</code>}
              </div>
              <RunnerStatus status={task.status} />
            </div>
            <h3 className="mt-3 font-medium">{task.key}</h3>
            {task.assignment && (
              <details className="mt-2 text-sm">
                <summary className="cursor-pointer text-xs text-cyan-300">Assignment instructions</summary>
                <p className="mt-2 whitespace-pre-wrap text-zinc-300">{task.assignment}</p>
              </details>
            )}
            {task.dependsOn.length > 0 && (
              <p className="mt-1 text-xs text-zinc-500">Depends on {task.dependsOn.join(", ")}</p>
            )}
            <div className="mt-3 flex flex-wrap items-center gap-2 text-sm text-zinc-300">
              <Monitor size={15} aria-hidden />
              {worker?.hostname && worker.hostname !== worker.id && <span>{worker.hostname}</span>}
              <code className="text-xs">{task.workerId || "Unassigned"}</code>
              {active && task.workerId && connection !== "Connected" && (
                <span className="text-xs text-amber-300">{connection}</span>
              )}
            </div>
            {active && (
              <div className="mt-4 border-t border-zinc-800 pt-3 text-xs text-zinc-500">
                {observation ? (
                  <>
                    Last observed · <span className="text-zinc-200">{observation.label}</span>
                    <p className="mt-1 font-mono">{timestamp(observation.timestamp)}</p>
                    {observation.warning && <p className="mt-1 text-amber-300">{observation.warning}</p>}
                  </>
                ) : "No activity reported for this attempt"}
              </div>
            )}
            {task.status === "SUCCEEDED" && (
              <div className="mt-4 space-y-2 border-t border-zinc-800 pt-3 text-xs text-zinc-500">
                {!task.commit && <p className="text-amber-300">Result receipt unavailable</p>}
                {task.summary && <p className="text-sm text-zinc-300">{task.summary}</p>}
                {task.commit && <p>Commit <code className="text-emerald-300">{task.commit}</code></p>}
                {task.artifact && <p>Artifact <code className="text-zinc-200">{task.artifact}</code></p>}
                {task.tests?.length ? (
                  <details>
                    <summary className="cursor-pointer">Reported tests ({task.tests.length})</summary>
                    <ul className="mt-2 list-disc pl-4 text-zinc-300">
                      {task.tests.map((test, i) => <li key={i}>{test}</li>)}
                    </ul>
                  </details>
                ) : <p>No tests reported</p>}
              </div>
            )}
          </article>
        );
      })}
    </div>
  );
}
