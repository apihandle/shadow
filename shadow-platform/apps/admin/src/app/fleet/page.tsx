"use client";
import { useMemo, useState } from "react";
import Shell from "@/components/Shell";
import { BarList, Card, Kpi, State, StatusPill, runToast, toast, toPoints } from "@/components/ui";
import {
  API_BASE, api, asArray, asRec, downloadFile, fmtDate, fmtNum, getSession,
  num, pick, str, toCsv, useApi, type Rec,
} from "@/lib/api";

const CRASH_STATUSES = ["NEW", "TRIAGED", "RESOLVED", "IGNORED"];

function cell(r: Rec, ...keys: string[]): string {
  for (const k of keys) { const v = str(r[k]); if (v) return v; }
  return "—";
}

export default function FleetPage() {
  const [search, setSearch] = useState("");
  const [versionFilter, setVersionFilter] = useState("");
  const [abiFilter, setAbiFilter] = useState("");
  const [crashStatus, setCrashStatus] = useState("");
  const fleetPath = `/api/v1/admin/fleet?limit=200${search ? `&search=${encodeURIComponent(search)}` : ""}`;
  const fleet = useApi<Rec>(fleetPath);
  const crashes = useApi<Rec>(`/api/v1/admin/crashes?limit=100${crashStatus ? `&status=${crashStatus}` : ""}`);
  const [exporting, setExporting] = useState("");

  const fleetRec = asRec(fleet.data);
  const allInstalls = asArray(pick(fleetRec, "installs", "devices") ?? fleet.data);
  const installs = allInstalls.filter((r) => {
    const v = cell(r, "versionName", "appVersion", "version");
    const abi = cell(r, "abi", "architecture", "cpuAbi");
    return (!versionFilter || v === versionFilter) && (!abiFilter || abi === abiFilter);
  });
  const crashRows = asArray(crashes.data);
  const versions = useMemo(() => [...new Set(allInstalls.map((r) =>
    cell(r, "versionName", "appVersion", "version")).filter((v) => v !== "—"))], [allInstalls]);
  const abis = useMemo(() => [...new Set(allInstalls.map((r) =>
    cell(r, "abi", "architecture", "cpuAbi")).filter((v) => v !== "—"))], [allInstalls]);
  const total = pick(fleetRec, "total", "totalInstalls", "count", "summary.total");
  const active24h = pick(fleetRec, "active24h", "installs24h", "summary.active24h");
  const openCrashes = crashRows.filter((c) =>
    !/RESOLVED|IGNORED|CLOSED/i.test(str(c.status ?? "OPEN"))).length;

  /** Prefer server export; fall back to exporting the rows already loaded. */
  async function exportFleet(format: "csv" | "json") {
    setExporting(format);
    try {
      const session = getSession();
      const res = await fetch(`${API_BASE}/api/v1/admin/fleet/export?format=${format}`, {
        headers: session ? { Authorization: `Bearer ${session.accessToken}` } : {},
      });
      if (!res.ok) throw new Error(`export endpoint ${res.status}`);
      const text = await res.text();
      downloadFile(`nova-fleet.${format}`, text, format === "csv" ? "text/csv" : "application/json");
      toast(`Fleet ${format.toUpperCase()} exported from server`);
    } catch {
      if (!installs.length) { toast("No fleet rows loaded to export", "bad"); }
      else {
        downloadFile(`nova-fleet.${format}`,
          format === "csv" ? toCsv(installs) : JSON.stringify(installs, null, 2),
          format === "csv" ? "text/csv" : "application/json");
        toast(`Exported ${installs.length} loaded row(s) — server export unavailable`, "info");
      }
    } finally { setExporting(""); }
  }

  async function setCrash(id: string, status: string) {
    await runToast(async () => {
      await api(`/api/v1/admin/crashes/${id}`, { method: "PATCH", body: JSON.stringify({ status }) });
      await crashes.reload();
    }, `Crash marked ${status}`);
  }

  return (
    <Shell title="Fleet & Crashes">
      <div className="kpis">
        <Kpi label="Total installs" value={fmtNum(total ?? (allInstalls.length || undefined))}
          sub={total === undefined && allInstalls.length ? "Rows loaded (server total not reported)" : undefined} />
        <Kpi label="Active / new (24h)" value={fmtNum(active24h)}
          sub={active24h === undefined ? "Awaiting fleet telemetry" : undefined} />
        <Kpi label="Versions in fleet" value={versions.length || "—"} sub={versions.slice(0, 4).join(" · ")} />
        <Kpi label="Open crashes (loaded)" value={crashRows.length ? openCrashes : "—"}
          tone={openCrashes > 0 ? "warn" : "ok"} />
      </div>

      <Card title="Installs" action={
        <span style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
          <button className="btn btn-sm" disabled={exporting !== ""} onClick={() => exportFleet("csv")}>
            {exporting === "csv" ? "Exporting…" : "Export CSV"}</button>
          <button className="btn btn-sm" disabled={exporting !== ""} onClick={() => exportFleet("json")}>
            {exporting === "json" ? "Exporting…" : "Export JSON"}</button>
        </span>}>
        <div className="filters">
          <input placeholder="Search install / device id…" value={search} aria-label="Search fleet"
            onChange={(e) => setSearch(e.target.value)} />
          <select value={versionFilter} aria-label="Filter by version" onChange={(e) => setVersionFilter(e.target.value)}>
            <option value="">All versions</option>
            {versions.map((v) => <option key={v} value={v}>v{v}</option>)}
          </select>
          <select value={abiFilter} aria-label="Filter by ABI" onChange={(e) => setAbiFilter(e.target.value)}>
            <option value="">All ABIs</option>
            {abis.map((a) => <option key={a} value={a}>{a}</option>)}
          </select>
        </div>
        <State loading={fleet.loading} error={fleet.error} />
        {!fleet.loading && !fleet.error && installs.length === 0 && (
          <p className="small">No installs reported yet. Rows appear once devices sync fleet telemetry — nothing here is sample data.</p>)}
        {installs.length > 0 && (
          <div className="table-wrap"><table className="list">
            <thead><tr><th>Install</th><th>Version</th><th>ABI</th><th>Android</th><th>RAM tier</th><th>First seen</th><th>Last seen</th></tr></thead>
            <tbody>
              {installs.map((r, i) => (
                <tr key={cell(r, "id", "installId", "deviceId") + i}>
                  <td className="mono">{cell(r, "installId", "deviceId", "id").slice(0, 18)}</td>
                  <td>{cell(r, "versionName", "appVersion", "version")}
                    {r.versionCode ? <span className="small"> ({str(r.versionCode)})</span> : null}</td>
                  <td>{cell(r, "abi", "architecture", "cpuAbi")}</td>
                  <td>{cell(r, "androidVersion", "osVersion", "sdkVersion")}</td>
                  <td>{cell(r, "ramTier", "tier")}</td>
                  <td>{fmtDate(r.firstSeenAt ?? r.createdAt ?? r.installedAt)}</td>
                  <td>{fmtDate(r.lastSeenAt ?? r.updatedAt ?? r.lastSyncAt)}</td>
                </tr>))}
            </tbody>
          </table></div>)}
        <p className="small">Showing {installs.length} of {allInstalls.length} loaded install(s).</p>
      </Card>

      <div className="grid2" style={{ margin: 0 }}>
        <Card title="Version adoption">
          <BarList empty="No adoption data yet."
            items={toPoints(pick(fleetRec, "byVersion", "versionAdoption")) .length
              ? toPoints(pick(fleetRec, "byVersion", "versionAdoption"))
              : versions.map((v) => ({ label: `v${v}`, value: allInstalls.filter((r) =>
                  cell(r, "versionName", "appVersion", "version") === v).length }))} />
        </Card>
        <Card title="ABI breakdown">
          <BarList empty="No ABI data yet."
            items={toPoints(pick(fleetRec, "byAbi", "abiBreakdown")).length
              ? toPoints(pick(fleetRec, "byAbi", "abiBreakdown"))
              : abis.map((a) => ({ label: a, value: allInstalls.filter((r) =>
                  cell(r, "abi", "architecture", "cpuAbi") === a).length }))} />
        </Card>
      </div>

      <Card title="Crash triage" action={
        <select value={crashStatus} aria-label="Filter crashes by status"
          style={{ width: 190, padding: "6px 10px" }} onChange={(e) => setCrashStatus(e.target.value)}>
          <option value="">All statuses</option>
          {CRASH_STATUSES.map((s) => <option key={s} value={s}>{s}</option>)}
        </select>}>
        <State loading={crashes.loading} error={crashes.error} />
        {!crashes.loading && !crashes.error && crashRows.length === 0 && (
          <p className="small">No crashes reported{crashStatus ? ` with status ${crashStatus}` : ""}. Good news is shown as empty, never invented.</p>)}
        {crashRows.map((c, i) => {
          const id = cell(c, "id", "crashId");
          const status = str(c.status) || "OPEN";
          const count = num(c.count ?? c.occurrences ?? c.eventCount);
          return (
            <details key={id + i} style={{ borderBottom: "1px solid var(--border)", padding: "10px 0" }}>
              <summary style={{ cursor: "pointer", display: "flex", gap: 10, flexWrap: "wrap", alignItems: "center" }}>
                <StatusPill status={status} />
                <span>{cell(c, "title", "message", "exception", "signature")}</span>
                <span className="small">
                  v{cell(c, "versionName", "appVersion", "version")}
                  {count !== null ? ` · ${count} occurrence(s)` : ""}
                  {" · "}{fmtDate(c.lastSeenAt ?? c.createdAt)}
                </span>
              </summary>
              <div style={{ marginTop: 10 }}>
                {str(c.stackTrace ?? c.stack) && (
                  <pre className="mono json-block" style={{ maxHeight: 240 }}>{str(c.stackTrace ?? c.stack)}</pre>)}
                <p className="small">
                  {c.abi ? `ABI ${str(c.abi)} · ` : ""}
                  {c.androidVersion ? `Android ${str(c.androidVersion)} · ` : ""}
                  {c.installId || c.deviceId ? `install ${cell(c, "installId", "deviceId")}` : ""}
                </p>
                <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                  {CRASH_STATUSES.filter((s) => s !== status.toUpperCase()).map((s) => (
                    <button key={s} className="btn btn-sm" disabled={id === "—"}
                      onClick={() => void setCrash(id, s)}>Mark {s.toLowerCase()}</button>))}
                </div>
              </div>
            </details>);
        })}
      </Card>
    </Shell>
  );
}
