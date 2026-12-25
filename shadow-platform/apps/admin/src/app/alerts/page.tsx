"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { api, useApi, type Page } from "@/lib/api";

interface Hook {
  id: string; name: string; channelType: string; subscribedEvents: string[];
  isActive: boolean; lastTriggeredAt: string | null; lastStatusCode: number | null;
}
const EVENTS = ["mirror.down", "release.auto_halted", "release.published",
  "change_request.executed", "signing_key.rotated", "maintenance_mode.toggled",
  "support.ticket_created", "alert.test"];

export default function AlertsPage() {
  const { data, error, loading, reload } = useApi<Page<Hook>>("/api/v1/admin/alerts?limit=100");
  const [notice, setNotice] = useState("");
  return (
    <Shell title="Alert Webhooks">
      <State loading={loading} error={error} />
      {notice && <p className="ok">{notice}</p>}
      <Card title="Webhooks">
        <table className="list">
          <thead><tr><th>Name</th><th>Channel</th><th>Events</th><th>Last delivery</th><th /></tr></thead>
          <tbody>
            {(data?.data ?? []).map((h) => (
              <tr key={h.id}>
                <td>{h.name}</td><td>{h.channelType}</td>
                <td className="small">{h.subscribedEvents.join(", ")}</td>
                <td className="small">{h.lastTriggeredAt
                  ? `${new Date(h.lastTriggeredAt).toLocaleString("en-IN")} · HTTP ${h.lastStatusCode ?? "—"}`
                  : "never"}</td>
                <td style={{ whiteSpace: "nowrap" }}>
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    const r = await api<{ lastStatusCode: number | null }>(
                      `/api/v1/admin/alerts/${h.id}`, { method: "POST", body: JSON.stringify({ action: "test" }) });
                    setNotice(`Test alert sent — HTTP ${r.lastStatusCode ?? "no response"}`);
                    await reload();
                  }}>Send test</button>{" "}
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    if (!confirm(`Delete webhook ${h.name}?`)) return;
                    await api(`/api/v1/admin/alerts/${h.id}`, { method: "DELETE" }); await reload();
                  }}>Delete</button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {data?.data.length === 0 && <p className="small">No webhooks yet.</p>}
      </Card>
      <Card title="Add webhook">
        <p className="small">URLs are AES-256-GCM encrypted at rest and never returned by the API.</p>
        <form onSubmit={async (e) => {
          e.preventDefault();
          const f = new FormData(e.currentTarget);
          await api("/api/v1/admin/alerts", {
            method: "POST",
            body: JSON.stringify({
              name: f.get("name"), channelType: f.get("channelType"), url: f.get("url"),
              subscribedEvents: EVENTS.filter((ev) => f.get(`ev:${ev}`)),
              isActive: true,
            }),
          });
          e.currentTarget.reset(); await reload();
        }}>
          <div className="filters">
            <input name="name" placeholder="Name" required />
            <select name="channelType">
              <option>SLACK</option><option>DISCORD</option><option>TELEGRAM</option><option>CUSTOM</option>
            </select>
            <input name="url" placeholder="https:// webhook URL" required />
          </div>
          <div style={{ display: "flex", gap: 16, flexWrap: "wrap", marginBottom: 14 }}>
            {EVENTS.map((ev) => (
              <label key={ev} style={{ display: "flex", gap: 6, alignItems: "center" }} className="small">
                <input type="checkbox" name={`ev:${ev}`} style={{ width: "auto" }} />{ev}
              </label>
            ))}
          </div>
          <button className="btn primary" type="submit">Add webhook</button>
        </form>
      </Card>
    </Shell>
  );
}
