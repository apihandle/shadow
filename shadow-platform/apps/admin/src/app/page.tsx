"use client";
import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import Shell from "@/components/Shell";
import { BarList, Card, Kpi, LineChart, Skeleton, StatusPill, runToast, toast, toPoints } from "@/components/ui";
import {
  API_BASE, api, asArray, asRec, fmtDate, fmtNum, formatBytes, getSession,
  num, pick, str, useApi, type Page, type Rec,
} from "@/lib/api";

interface Overview {
  totals?: { syncs: number; downloads: number; crashes: number };
  rollups?: Array<{ date: string; syncCount: number; downloadCount: number; crashCount: number; ramTier: string }>;
  models?: Array<{ slug: string; name: string; downloadCount: number }>;
  openTickets?: number;
  releases?: Array<{ id: string; versionName: string; rolloutPercentage: number; autoHaltedAt: string | null; channel: string }>;
}
interface Status { maintenanceMode?: boolean; mirrorUptime?: number | null; mirrors?: Array<{ url: string; isHealthy: boolean; latencyMs: number }> }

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
    <Card title="Live operations feed" action={
      <span style={{ display: "flex", gap: 8 }}>
        <input aria-label="Filter events" placeholder="Filter…" value={filter}
          onChange={(e) => setFilter(e.target.value)} style={{ width: 120, padding: "5px 10px" }} />
        <button className="btn btn-sm" onClick={() => setPaused(!paused)}>{paused ? "Resume" : "Pause"}</button>
      </span>}>
      {shown.length === 0
        ? <p className="small"><span className="dot" /> Streaming — events appear as admins and cron jobs act.</p>
        : shown.map((e) => (
          <p key={e.id} className="mono" style={{ margin: "6px 0" }}>
            {new Date(e.createdAt).toLocaleTimeString("en-IN")} · {e.action} · {e.entityType}
          </p>))}
    </Card>
  );
}

export default function MissionControl() {
  // New aggregate endpoint; older endpoints remain as honest fallbacks.
  const dash = useApi<Rec>("/api/v1/admin/dashboard");
  const overview = useApi<Overview>("/api/v1/admin/analytics/overview");
  const status = useApi<Status>("/api/v1/public/status");
  const approvals = useApi<Page<{ id: string; status: string }>>("/api/v1/admin/change-requests?limit=100");
  const [busy, setBusy] = useState("");

  const d = asRec(dash.data);
  const o = overview.data;
  const published = asRec(pick(d, "publishedApk", "publishedRelease", "latestRelease", "release", "apk"));
  const catalog = asRec(pick(d, "catalog", "catalogHealth"));
  const signing = asRec(pick(d, "signing", "ed25519", "keys"));
  const db = asRec(pick(d, "database", "db", "dbHealth"));
  const installs24h = pick(d, "installs24h", "kpis.installs24h", "installs.last24h", "fleet.installs24h", "totals.installs24h");
  const installs7d = pick(d, "installs7d", "kpis.installs7d", "installs.last7d", "fleet.installs7d", "totals.installs7d");
  const releaseCount = pick(d, "releaseCount", "releases.total", "kpis.releases", "totals.releases")
    ?? (o?.releases ? o.releases.length : undefined);
  const catalogOk = pick(catalog, "healthy", "ok", "verified", "valid") ?? pick(d, "catalogHealthy", "catalogVerified");
  const catalogLatency = num(pick(catalog, "latencyMs", "latency", "responseMs") ?? pick(d, "catalogLatencyMs"));
  const signingOk = pick(signing, "healthy", "ok", "active", "verified") ?? pick(d, "ed25519Healthy", "signingHealthy");
  const dbOk = pick(db, "healthy", "ok", "connected") ?? pick(d, "dbHealthy", "databaseHealthy");
  const dbLatency = num(pick(db, "latencyMs", "latency"));
  const healthy = status.data?.mirrors?.filter((m) => m.isHealthy).length ?? 0;
  const totalMirrors = status.data?.mirrors?.length ?? 0;
  const canary = o?.releases?.find((r) => r.rolloutPercentage > 0 && r.rolloutPercentage < 100);
  const pending = approvals.data?.data?.filter((c) => c.status === "PENDING").length ?? 0;

  const byDay = new Map<string, number>();
  for (const r of o?.rollups ?? []) {
    const day = String(r.date).slice(0, 10);
    byDay.set(day, (byDay.get(day) ?? 0) + r.syncCount);
  }
  const traffic = toPoints(pick(d, "traffic", "series", "installsSeries", "syncSeries", "daily"))
    .map((p) => ({ ...p, label: p.label.slice(0, 10) }));
  const trafficPoints = traffic.length >= 2 ? traffic
    : [...byDay.entries()].map(([label, value]) => ({ label, value }));
  const adoption = toPoints(pick(d, "versionAdoption", "adoption", "versions", "fleet.byVersion"));
  const abi = toPoints(pick(d, "abiBreakdown", "abi", "fleet.byAbi", "architectures"));
  const recent: Rec[] = asArray(pick(d, "recentReleases", "releases.latest"));

  async function quick(kind: "sync" | "verify") {
    setBusy(kind);
    if (kind === "sync") {
      const r = await runToast(
        () => api<Rec>("/api/v1/admin/releases/sync-github", { method: "POST", body: "{}" }),
        "GitHub sync finished");
      if (r) {
        const n = num(pick(r, "synced", "imported", "created", "count"));
        if (n !== null) toast(`${n} release(s) synced from GitHub`, "info");
        await dash.reload();
      }
    } else {
      const r = await runToast(() => api<Rec>("/api/v1/admin/catalog/inspector"), "Catalog fetched");
      if (r) {
        const ok = pick(r, "verified", "valid", "signatureValid", "catalog.verified");
        toast(ok === undefined ? "Catalog inspector returned data — see Releases for detail"
          : ok ? "Signed catalog verified" : "Catalog signature NOT verified", ok ? "ok" : "bad");
      }
    }
    setBusy("");
  }

  const loading = dash.loading && overview.loading;
  return (
    <Shell title="Mission Control">
      {dash.error && !overview.data && (
        <div className="banner" role="alert" style={{ marginBottom: 16 }}>
          <span className="sev">Dashboard API</span>{dash.error}
          <span className="small">Showing whatever live endpoints respond; empty KPIs mean no data, not zeros.</span>
        </div>)}
      {canary?.autoHaltedAt && (
        <div className="banner" role="alert" style={{ marginBottom: 16 }}>
          <span className="sev" style={{ color: "var(--red)" }}>Canary auto-halt</span>
          v{canary.versionName} rollout frozen at {canary.rolloutPercentage}%.
          <Link href="/releases">Review release</Link>
        </div>)}
      <div className="quick-actions">
        <button className="btn primary" disabled={busy !== ""} onClick={() => quick("sync")}>
          {busy === "sync" ? "Syncing…" : "Sync releases from GitHub"}</button>
        <button className="btn" disabled={busy !== ""} onClick={() => quick("verify")}>
          {busy === "verify" ? "Verifying…" : "Verify signed catalog"}</button>
        <Link className="btn" href="/announcements">New announcement</Link>
        <Link className="btn" href="/releases#rollback">Rollback a release</Link>
        <Link className="btn" href="/fleet">Fleet &amp; crashes</Link>
        <button className="btn" onClick={() => { void dash.reload(); void overview.reload(); void status.reload(); }}>
          Refresh</button>
      </div>

      {loading ? <div className="card"><Skeleton rows={4} /></div> : (
        <>
          <div className="kpis">
            <Kpi label="Published APK"
              value={str(pick(published, "versionName", "version")) ? `v${str(pick(published, "versionName", "version"))}` : "—"}
              sub={published.versionCode || published.sizeBytes
                ? `code ${str(published.versionCode) || "—"} · ${formatBytes(str(published.sizeBytes) || null)} · ${str(published.channel) || "STABLE"}`
                : "No published release reported yet"}
              tone={published.versionName || published.version ? "ok" : "gray"} />
            <Kpi label="Releases" value={fmtNum(releaseCount)}
              sub={canary ? `Canary v${canary.versionName} at ${canary.rolloutPercentage}%` : "No active canary rollout"} />
            <Kpi label="Installs (24h)" value={fmtNum(installs24h)}
              sub={installs24h === undefined ? "Awaiting fleet telemetry" : "New installs, last 24 hours"} />
            <Kpi label="Installs (7d)" value={fmtNum(installs7d)}
              sub={o?.totals ? `${o.totals.syncs.toLocaleString("en-IN")} syncs · ${o.totals.crashes} crashes (30d)` : "Awaiting fleet telemetry"} />
            <Kpi label="Catalog health"
              value={catalogOk === undefined ? (totalMirrors ? `${healthy}/${totalMirrors} mirrors` : "—")
                : catalogOk ? "Healthy" : "Unhealthy"}
              tone={catalogOk === undefined ? (totalMirrors && healthy === totalMirrors ? "ok" : "gray") : catalogOk ? "ok" : "bad"}
              sub={catalogLatency !== null ? `${Math.round(catalogLatency)} ms catalog latency`
                : status.data?.mirrorUptime != null
                  ? `${Math.round(status.data.mirrorUptime * 100)}% mirror uptime (24h)` : "Latency not reported"} />
            <Kpi label="Ed25519 signing"
              value={signingOk === undefined ? "—" : signingOk ? "Active" : "Problem"}
              tone={signingOk === undefined ? "gray" : signingOk ? "ok" : "bad"}
              sub={str(pick(signing, "kid", "keyId", "activeKid"))
                ? `kid ${str(pick(signing, "kid", "keyId", "activeKid"))}` : "See Security & Keys"} />
            <Kpi label="Database"
              value={dbOk === undefined ? "—" : dbOk ? "Healthy" : "Unhealthy"}
              tone={dbOk === undefined ? "gray" : dbOk ? "ok" : "bad"}
              sub={dbLatency !== null ? `${Math.round(dbLatency)} ms query latency` : "Health not reported by API yet"} />
            <Kpi label="Pending approvals" value={pending}
              tone={pending > 0 ? "warn" : "ok"}
              sub={o?.openTickets != null ? `${o.openTickets} open support tickets` : undefined} />
          </div>

          <div className="grid2" style={{ margin: 0 }}>
            <Card title="Traffic (daily)">
              <LineChart points={trafficPoints} label="Traffic over time" />
              <p className="small">Top models: {(o?.models ?? []).slice(0, 3)
                .map((m) => `${m.name} (${m.downloadCount})`).join(" · ") || "no downloads yet"}</p>
            </Card>
            <SseFeed />
          </div>
          <div className="grid2" style={{ margin: 0 }}>
            <Card title="Version adoption">
              <BarList items={adoption} empty="No version adoption data yet — installs will appear here once fleet telemetry lands." />
            </Card>
            <Card title="ABI breakdown">
              <BarList items={abi} empty="No ABI data yet — device architecture split appears with fleet telemetry." />
            </Card>
          </div>
          {recent.length > 0 && (
            <Card title="Recent releases" action={<Link className="btn btn-sm" href="/releases">All releases</Link>}>
              <div className="table-wrap"><table className="list">
                <thead><tr><th>Version</th><th>Channel</th><th>Status</th><th>Rollout</th><th>Published</th></tr></thead>
                <tbody>{recent.slice(0, 6).map((r, i) => (
                  <tr key={str(r.id) || i}>
                    <td>v{str(r.versionName ?? r.version)}</td><td>{str(r.channel) || "—"}</td>
                    <td><StatusPill status={r.status ?? (r.publishedAt ? "PUBLISHED" : "DRAFT")} /></td>
                    <td>{fmtNum(r.rolloutPercentage)}%</td><td>{fmtDate(r.publishedAt)}</td>
                  </tr>))}</tbody>
              </table></div>
            </Card>)}
        </>)}
    </Shell>
  );
}
