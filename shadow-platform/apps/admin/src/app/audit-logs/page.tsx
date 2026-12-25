"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, JsonDiff, State } from "@/components/ui";
import { API_BASE, api, getSession, useApi, type Page } from "@/lib/api";

interface Audit {
  id: string; action: string; entityType: string; entityId: string | null;
  reason: string; ipAddress: string | null; requestId: string | null;
  beforeJson: unknown; afterJson: unknown; createdAt: string; adminId: string | null;
}

export default function AuditPage() {
  const [entity, setEntity] = useState("");
  const path = `/api/v1/admin/audit-logs?limit=50${entity ? `&entityType=${encodeURIComponent(entity)}` : ""}`;
  const { data, error, loading } = useApi<Page<Audit>>(path);

  async function exportAs(format: "csv" | "json") {
    const session = getSession();
    const res = await fetch(`${API_BASE}/api/v1/admin/audit-logs?format=${format}`, {
      headers: session ? { Authorization: `Bearer ${session.accessToken}` } : {},
    });
    const blob = await res.blob();
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = `shadow-audit-logs.${format}`;
    a.click();
  }

  return (
    <Shell title="Audit Logs">
      <Card title="Immutable audit trail" action={
        <span style={{ display: "flex", gap: 8 }}>
          <input aria-label="Filter by entity type" placeholder="Entity type…"
            value={entity} onChange={(e) => setEntity(e.target.value)}
            style={{ width: 170, padding: "6px 10px" }} />
          <button className="btn" style={{ padding: "6px 12px" }} onClick={() => exportAs("csv")}>CSV</button>
          <button className="btn" style={{ padding: "6px 12px" }} onClick={() => exportAs("json")}>JSON</button>
        </span>
      }>
        <State loading={loading} error={error} />
        {(data?.data ?? []).map((log) => (
          <details key={log.id} style={{ borderBottom: "1px solid var(--border)", padding: "10px 0" }}>
            <summary style={{ cursor: "pointer" }}>
              <span className="mono">{log.action}</span>{" "}
              <span className="small">
                {log.entityType} · {new Date(log.createdAt).toLocaleString("en-IN")}
                {log.requestId ? ` · req ${log.requestId.slice(0, 8)}` : ""}
              </span>
            </summary>
            <p className="small" style={{ marginTop: 10 }}>
              {log.reason && <>Reason: {log.reason}<br /></>}
              {log.ipAddress && <>IP {log.ipAddress}<br /></>}
              {log.adminId && <>Admin <span className="mono">{log.adminId}</span></>}
            </p>
            <JsonDiff before={log.beforeJson} after={log.afterJson} />
          </details>
        ))}
        {data?.data.length === 0 && <p className="small">No audit entries match.</p>}
      </Card>
    </Shell>
  );
}
