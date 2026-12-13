import Link from "next/link";
import { ArrowUpRight } from "lucide-react";

import { AutoRefresh } from "@/components/auto-refresh";
import { AssignmentRunners, RunnerStatus, timestamp } from "@/components/assignment-runners";
import { connectionState, getCodingWorkflows, getWorkers, isAssignment } from "@/lib/codex";
import type { ForgeWorkflowTask } from "@/lib/types";

function Progress({ tasks }: { tasks: ForgeWorkflowTask[] }) {
  const steps = tasks.filter(isAssignment);
  const succeeded = steps.filter(step => step.status === "SUCCEEDED").length;
  return steps.length > 0 ? <span>Steps succeeded · {succeeded}/{steps.length}</span> : null;
}

async function snapshot() {
  const [workers, workflows] = await Promise.all([getWorkers(), getCodingWorkflows()]);
  return { workers, workflows, now: Date.now() };
}

export default async function AgentsPage() {
  const { workers, workflows, now } = await snapshot();
  return (
    <main className="text-zinc-100">
      <AutoRefresh enabled intervalMs={2000} />
      <div className="mx-auto max-w-7xl px-6">
        <header className="mb-8 flex flex-wrap items-center justify-between gap-4">
          <div>
            <h1 className="text-3xl font-semibold">Codex agents</h1>
            <p className="mt-2 text-sm text-zinc-500">
              Each runner represents a Forge assignment. Nested Codex agents are not tracked.
            </p>
          </div>
          <p className="text-xs text-zinc-500">
            Auto-refresh · 2s <br />
            <span className="font-mono">{timestamp(now)}</span>
          </p>
        </header>
        <section className="mb-10">
          <Link href="/workers" className="inline-flex items-center gap-1 text-sm text-cyan-300">
            Worker devices <ArrowUpRight size={15} />
          </Link>
          {workers === null ? (
            <p role="status" className="mt-3 text-sm text-amber-300">Worker telemetry unavailable. Retrying…</p>
          ) : workers.length === 0 ? (
            <p className="mt-3 text-sm text-zinc-500">No devices registered.</p>
          ) : (
            <div className="mt-3 flex flex-wrap gap-3">
              {workers.map(worker => {
                const state = connectionState(worker, now);
                return (
                  <div key={worker.id} className="rounded-lg border border-zinc-800 px-4 py-3 text-xs wrap-anywhere">
                    <p className="text-sm">{worker.hostname} · {worker.id}</p>
                    <p className="mt-1 text-zinc-500">
                      <span className={state === "Connected" ? "text-emerald-300" : "text-amber-300"}>{state}</span>
                      {" · Advertised Codex slots "}{worker.codexSlots ?? 0}
                    </p>
                  </div>
                );
              })}
            </div>
          )}
        </section>
        {workflows === null ? (
          <p role="status" className="text-sm text-amber-300">Workflow data unavailable. Retrying…</p>
        ) : workflows.length === 0 ? (
          <p className="text-sm text-zinc-500">No Codex workflows yet. Submitted assignments will appear here.</p>
        ) : (
          <>
            <p className="mb-5 text-xs text-zinc-500">
              Active workflows and the last three finished runs. Status comes from Forge.
              Activity shows the latest event reported by each worker.
            </p>
            {workflows.map(({ run, detail }) => (
              <section key={run.id} className="mb-9">
                <div className="mb-4 flex flex-wrap items-center justify-between gap-2">
                  <h2 className="text-lg font-semibold wrap-anywhere">
                    <Link href={`/workflows/${encodeURIComponent(run.id)}`} className="hover:underline">
                      {run.name || run.id} <ArrowUpRight size={16} className="inline text-cyan-300" />
                    </Link>
                    <span className="ml-2 font-mono text-xs text-zinc-500">{run.id.slice(0, 8)}</span>
                  </h2>
                  <div className="flex items-center gap-3 text-xs text-zinc-500">
                    {detail && <Progress tasks={detail.tasks} />}
                    <RunnerStatus status={detail?.status ?? run.status} />
                  </div>
                </div>
                {detail ? (
                  <AssignmentRunners tasks={detail.tasks} workers={workers} now={now} />
                ) : (
                  <p className="text-sm text-amber-300">Assignment details unavailable. Retrying…</p>
                )}
              </section>
            ))}
          </>
        )}
      </div>
    </main>
  );
}
