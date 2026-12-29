"use client";
import Link from "next/link";
import Shell from "@/components/Shell";
import { Card, State, Toggle, runToast } from "@/components/ui";
import { api, useApi, type Page } from "@/lib/api";

interface Flag { id: string; key: string; description: string; isEnabled: boolean; rolloutPercentage: number }

export default function FlagsPage() {
  const { data, error, loading, reload } = useApi<Page<Flag>>("/api/v1/admin/feature-flags?limit=100");
  return (
    <Shell title="Feature Flags">
      <p className="small">Flags also live in <Link href="/remote-config">Remote Config</Link> with default model, banner and version rules.</p>
      <State loading={loading} error={error} />
      <Card title="Flags (snapshot captured on every change)">
        <div className="table-wrap"><table className="list">
          <thead><tr><th>Key</th><th>Description</th><th>Rollout</th><th>Enabled</th><th /></tr></thead>
          <tbody>
            {(data?.data ?? []).map((f) => (
              <tr key={f.id}>
                <td className="mono">{f.key}</td><td>{f.description}</td>
                <td>{f.rolloutPercentage}%</td>
                <td><Toggle label={`Toggle ${f.key}`} on={f.isEnabled} onChange={(next) => {
                    void runToast(async () => {
                      await api(`/api/v1/admin/feature-flags/${f.id}`, {
                        method: "PUT", body: JSON.stringify({ isEnabled: next }),
                      }); await reload();
                    }, `${f.key} ${next ? "enabled" : "disabled"}`);
                  }} /> {f.isEnabled ? "On" : "Off"}</td>
                <td style={{ whiteSpace: "nowrap" }}>
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    if (!confirm(`Delete flag ${f.key}?`)) return;
                    await api(`/api/v1/admin/feature-flags/${f.id}`, { method: "DELETE" }); await reload();
                  }}>Delete</button>
                </td>
              </tr>
            ))}
          </tbody>
        </table></div>
        {data?.data.length === 0 && <p className="small">No flags yet.</p>}
      </Card>
      <Card title="Create flag">
        <form onSubmit={async (e) => {
          e.preventDefault();
          const f = new FormData(e.currentTarget);
          await api("/api/v1/admin/feature-flags", {
            method: "POST",
            body: JSON.stringify({
              key: f.get("key"), description: f.get("description"),
              isEnabled: Boolean(f.get("isEnabled")),
              rolloutPercentage: Number(f.get("rolloutPercentage") || 100),
            }),
          });
          e.currentTarget.reset(); await reload();
        }}>
          <div className="filters">
            <input name="key" placeholder="flag_key" required />
            <input name="description" placeholder="Description" />
            <input name="rolloutPercentage" placeholder="Rollout %" type="number" min={0} max={100} />
          </div>
          <label style={{ display: "flex", gap: 8, alignItems: "center", marginBottom: 14 }}>
            <input type="checkbox" name="isEnabled" style={{ width: "auto" }} /> Enabled
          </label>
          <button className="btn primary" type="submit">Create</button>
        </form>
      </Card>
    </Shell>
  );
}
