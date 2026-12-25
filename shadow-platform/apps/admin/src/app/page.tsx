"use client";
import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { API_BASE, api, getSession, useApi, type Page } from "@/lib/api";

interface Overview {
  totals: { syncs: number; downloads: number; crashes: number };
  rollups: Array<{ date: string; syncCount: number; downloadCount: number; crashCount: number; ramTier: string }>;
  models: Array<{ slug: string; name: string; downloadCount: number }>;
  openTickets: number;
  releases: Array<{ id: string; versionName: string; rolloutPercentage: number; autoHaltedAt: string | null; channel: string }>;
}
interface Status { maintenanceMode: boolean; mirrorUptime: number | null; mirrors: Array<{ url: string; isHealthy: boolean; latencyMs: number }> }

function Sparkline({ values }: { values: number[] }) {
  if (values.length < 2) return <p className="small">Not enough rollup data yet.</p>;
  const max = Math.max(...values, 1);
  const points = values.map((v, i) =>
    `${(i / (values.length - 1)) * 100},${36 - (v / max) * 32}`).join(" ");
  return (
    <svg viewBox="0 0 100 40" preserveAspectRatio="none" style={{ width: "100%", height: 120 }}
      role="img" aria-label="Syncs over time">
      <polyline points={points} fill="none" stroke="#e4e4e7" strokeWidth="0.7" />
    </svg>
  );
}

function SseFeed() {
  const [events, setEvents] = useState<Array<{ id: string; action: string; entityType: string; createdAt: string }>>([]);
  const [paused, setPaused] = useState(false);
  const [filter, setFilter] = useState("");
  const pausedRef = useRef(false);
  pausedRef.current = paused;

  useEffect(() => {
    const session = getSession();
    if (!session) return;
    const controller = new AbortController();
    (async () => {
      try {
        const res = await fetch(`${API_BASE}/api/v1/admin/events/stream`, {
          headers: { Authorization: `Bearer ${session.accessToken}` },
          signal: controller.signal,
        });
        const reader = res.body?.getReader();
        if (!reader) return;
        const decoder = new TextDecoder();
        let buffer = "";
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          const chunks = buffer.split("\n\n");
          buffer = chunks.pop() ?? "";
          for (const chunk of chunks) {
            const dataLine = chunk.split("\n").find((l) => l.startsWith("data:"));
            if (!dataLine || pausedRef.current) continue;
            try {
              const event = JSON.parse(dataLine.slice(5));
              if (event.action) setEvents((prev) => [event, ...prev].slice(0, 50));
            } catch { /* heartbeat */ }
          }
        }
      } catch { /* stream closed; dashboard data still live via REST */ }
    })();
    return () => controller.abort();
  }, []);

  const shown = events.filter((e) => !filter || e.action.includes(filter));
  return (
    <Card title="Live SSE Operations Feed" action={
      <span style={{ display: "flex", gap: 8 }}>
        <input aria-label="Filter events" placeholder="Filter…" value={filter}
          onChange={(e) => setFilter(e.target.value)} style={{ width: 130, padding: "5px 10px" }} />
        <button className="btn" style={{ padding: "5px 12px" }} onClick={() => setPaused(!paused)}>
          {paused ? "Resume" : "Pause"}
        </button>
      </span>
    }>
      {shown.length === 0
        ? <p className="small"><span className="dot" /> Streaming — events appear as admins and cron jobs act.</p>
        : shown.map((e) => (
          <p key={e.id} className="mono" style={{ margin: "6px 0" }}>
            {new Date(e.createdAt).toLocaleTimeString("en-IN")} · {e.action} · {e.entityType}
          </p>
        ))}
    </Card>
  );
}

export default function MissionControl() {
  const overview = useApi<Overview>("/api/v1/admin/analytics/overview");
  const status = useApi<Status>("/api/v1/public/status");
  const approvals = useApi<Page<{ id: string; status: string }>>("/api/v1/admin/change-requests?limit=100");
  const o = overview.data;
  const healthy = status.data?.mirrors.filter((m) => m.isHealthy).length ?? 0;
  const totalMirrors = status.data?.mirrors.length ?? 0;
  const canary = o?.releases.find((r) => r.rolloutPercentage > 0 && r.rolloutPercentage < 100);
  const pending = approvals.data?.data.filter((c) => c.status === "PENDING").length ?? 0;
  const byDay = new Map<string, number>();
  for (const r of o?.rollups ?? []) {
    const day = String(r.date).slice(0, 10);
    byDay.set(day, (byDay.get(day) ?? 0) + r.syncCount);
  }

  return (
    <Shell title="Mission Control">
      <State loading={overview.loading} error={overview.error} />
      {canary?.autoHaltedAt && (
        <div className="banner" role="alert" style={{ marginBottom: 16 }}>
          <span className="sev" style={{ color: "var(--red)" }}>Canary auto-halt</span>
          v{canary.versionName} rollout frozen at {canary.rolloutPercentage}% — crash rate exceeded 2%.
          <Link href="/releases">Review release</Link>
        </div>
      )}
      <div className="kpis">
        <div className="kpi"><div className="label">Syncs (30d)</div>
          <div className="value">{o ? o.totals.syncs.toLocaleString("en-IN") : "—"}</div>
          <div className="small">{o ? `${o.totals.crashes} crashes` : ""}</div></div>
        <div className="kpi"><div className="label">Model downloads (30d)</div>
          <div className="value">{o ? o.totals.downloads.toLocaleString("en-IN") : "—"}</div></div>
        <div className="kpi"><div className="label">Healthy mirrors</div>
          <div className="value">{totalMirrors ? `${healthy} / ${totalMirrors}` : "—"}{" "}
            <span className={`dot${healthy === totalMirrors && totalMirrors ? "" : " amber"}`} /></div>
          <div className="small">{status.data?.mirrorUptime != null
            ? `${Math.round(status.data.mirrorUptime * 100)}% uptime (24h)` : "probes every 15m"}</div></div>
        <div className="kpi"><div className="label">Pending approvals</div>
          <div className="value">{pending} {pending > 0 && <span className="dot amber" />}</div>
          <div className="small">{o ? `${o.openTickets} open tickets` : ""}</div></div>
      </div>
      <div className="grid2" style={{ margin: 0 }}>
        <Card title="Syncs over time (daily rollup)">
          <Sparkline values={[...byDay.values()]} />
          <p className="small">Top models: {(o?.models ?? []).slice(0, 3)
            .map((m) => `${m.name} (${m.downloadCount})`).join(" · ") || "no downloads yet"}</p>
          {canary && <p className="small">Canary v{canary.versionName}: {canary.rolloutPercentage}% rollout
            {canary.autoHaltedAt ? " · AUTO-HALTED" : " · healthy"}</p>}
        </Card>
        <SseFeed />
      </div>
    </Shell>
  );
}
