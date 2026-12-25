"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { useApi } from "@/lib/api";

interface Overview {
  totals: { syncs: number; downloads: number; crashes: number };
  rollups: Array<{ id: string; date: string; appVersionCode: number; ramTier: string; syncCount: number; downloadCount: number; crashCount: number }>;
}

export default function TelemetryPage() {
  const { data, error, loading } = useApi<Overview>("/api/v1/admin/analytics/overview");
  const [preset, setPreset] = useState("ALL");
  const rows = (data?.rollups ?? []).filter((r) =>
    preset === "ALL" ? true
    : preset === "CRASHES" ? r.crashCount > 0
    : preset === "ECO" ? r.ramTier === "ECO"
    : r.crashCount / Math.max(r.syncCount, 1) > 0.02);
  return (
    <Shell title="Crash Explorer">
      <State loading={loading} error={error} />
      <div className="kpis">
        <div className="kpi"><div className="label">Syncs (30d)</div><div className="value">{data?.totals.syncs ?? "—"}</div></div>
        <div className="kpi"><div className="label">Crashes (30d)</div><div className="value">{data?.totals.crashes ?? "—"}</div></div>
        <div className="kpi"><div className="label">Crash rate</div>
          <div className="value">{data && data.totals.syncs
            ? `${((data.totals.crashes / data.totals.syncs) * 100).toFixed(2)}%` : "—"}</div></div>
        <div className="kpi"><div className="label">Downloads (30d)</div><div className="value">{data?.totals.downloads ?? "—"}</div></div>
      </div>
      <Card title="Daily rollups by version & RAM tier"
        action={
          <span style={{ display: "flex", gap: 8 }}>
            <select aria-label="Saved filter preset" value={preset} onChange={(e) => setPreset(e.target.value)}
              style={{ width: 220, padding: "6px 10px" }}>
              <option value="ALL">All rollups</option>
              <option value="CRASHES">Only with crashes</option>
              <option value="ECO">Eco RAM tier</option>
              <option value="HOT">Crash rate above 2%</option>
            </select>
            <button className="btn" style={{ padding: "6px 12px" }} onClick={() => {
              const blob = new Blob([JSON.stringify(rows, null, 2)], { type: "application/json" });
              const a = document.createElement("a");
              a.href = URL.createObjectURL(blob); a.download = "shadow-telemetry.json"; a.click();
            }}>Export JSON</button>
          </span>
        }>
        <table className="list">
          <thead><tr><th>Date</th><th>Version code</th><th>RAM tier</th><th>Syncs</th><th>Downloads</th><th>Crashes</th><th>Rate</th></tr></thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.id}>
                <td>{String(r.date).slice(0, 10)}</td><td>{r.appVersionCode}</td><td>{r.ramTier}</td>
                <td>{r.syncCount}</td><td>{r.downloadCount}</td><td>{r.crashCount}</td>
                <td style={{ color: r.crashCount / Math.max(r.syncCount, 1) > 0.02 ? "var(--red)" : undefined }}>
                  {r.syncCount ? `${((r.crashCount / r.syncCount) * 100).toFixed(2)}%` : "—"}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {rows.length === 0 && <p className="small">No rollups match. Raw telemetry aggregates nightly; canary checks run every 10 minutes.</p>}
      </Card>
    </Shell>
  );
}
