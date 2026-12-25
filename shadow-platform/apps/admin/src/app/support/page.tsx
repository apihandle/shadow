"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { api, useApi, type Page } from "@/lib/api";

interface Ticket {
  id: string; email: string; category: string; subject: string; message: string;
  status: string; priority: string; createdAt: string;
}

export default function SupportPage() {
  const { data, error, loading, reload } = useApi<Page<Ticket>>("/api/v1/admin/support-tickets?limit=100");
  const [filter, setFilter] = useState("ALL");
  const rows = (data?.data ?? []).filter((t) => filter === "ALL" || t.status === filter);
  return (
    <Shell title="Support Triage">
      <State loading={loading} error={error} />
      <Card title="Tickets" action={
        <select aria-label="Status filter" value={filter} onChange={(e) => setFilter(e.target.value)}
          style={{ width: 180, padding: "6px 10px" }}>
          <option value="ALL">All statuses</option><option>OPEN</option>
          <option>IN_PROGRESS</option><option>RESOLVED</option><option>CLOSED</option>
        </select>
      }>
        {rows.map((t) => (
          <details key={t.id} style={{ borderBottom: "1px solid var(--border)", padding: "10px 0" }}>
            <summary style={{ cursor: "pointer" }}>
              <span className={`dot${t.status === "OPEN" ? " amber" : t.status === "RESOLVED" ? "" : " gray"}`} />{" "}
              {t.subject} <span className="small">· {t.category} · {t.priority} · {t.email}</span>
            </summary>
            <p className="small" style={{ marginTop: 10 }}>{t.message}</p>
            <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
              {["OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED"].map((s) => (
                <button key={s} className="btn" style={{ padding: "4px 10px" }}
                  disabled={t.status === s}
                  onClick={async () => {
                    await api(`/api/v1/admin/support-tickets/${t.id}`, {
                      method: "PUT", body: JSON.stringify({ status: s }),
                    }); await reload();
                  }}>{s}</button>
              ))}
              {["LOW", "NORMAL", "HIGH", "CRITICAL"].map((p) => (
                <button key={p} className="btn" style={{ padding: "4px 10px" }}
                  disabled={t.priority === p}
                  onClick={async () => {
                    await api(`/api/v1/admin/support-tickets/${t.id}`, {
                      method: "PUT", body: JSON.stringify({ priority: p }),
                    }); await reload();
                  }}>{p}</button>
              ))}
            </div>
          </details>
        ))}
        {rows.length === 0 && <p className="small">No tickets in this state.</p>}
      </Card>
    </Shell>
  );
}
