"use client";
import { useMemo, useState } from "react";
import Shell from "@/components/Shell";
import { Card, JsonDiff, State, StatusPill, toast } from "@/components/ui";
import { API_BASE, fmtDate, getSession, useApi, type Page } from "@/lib/api";

interface Audit {
  id: string; action: string; entityType: string; entityId: string | null;
  reason: string; ipAddress: string | null; requestId: string | null;
  beforeJson: unknown; afterJson: unknown; createdAt: string; adminId: string | null;
  adminEmail?: string | null;
}

export default function AuditPage() {
  const [entity, setEntity] = useState("");
  const [search, setSearch] = useState("");
  const path = `/api/v1/admin/audit-logs?limit=50${entity ? `&entityType=${encodeURIComponent(entity)}` : ""}`;
  const { data, error, loading } = useApi<Page<Audit>>(path);
  const rows = useMemo(() => (data?.data ?? []).filter((log) =>
    !search || `${log.action} ${log.entityType} ${log.reason ?? ""} ${log.adminEmail ?? ""}`
      .toLowerCase().includes(search.toLowerCase())), [data, search]);
  const entities = useMemo(() => [...new Set((data?.data ?? []).map((l) => l.entityType))], [data]);

  async function exportAs(format: "csv" | "json") {
    try {
      const session = getSession();
      const res = await fetch(`${API_BASE}/api/v1/admin/audit-logs?format=${format}`, {
        headers: session ? { Authorization: `Bearer ${session.accessToken}` } : {},
      });
      if (!res.ok) throw new Error(`Export failed (${res.status})`);
      const blob = await res.blob();
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = `nova-audit-logs.${format}`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(a.href), 1000);
      toast(`Audit logs exported (${format.toUpperCase()})`);
    } catch (e) { toast(e instanceof Error ? e.message : "Export failed", "bad"); }
  }

  return (
    <Shell title="Audit Logs">
      <Card title="Immutable audit trail" action={
        <span style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
          <button className="btn btn-sm" onClick={() => exportAs("csv")}>Export CSV</button>
          <button className="btn btn-sm" onClick={() => exportAs("json")}>Export JSON</button>
        </span>}>
        <div className="filters">
          <input aria-label="Search audit logs" placeholder="Search action, reason, admin…"
            value={search} onChange={(e) => setSearch(e.target.value)} />
          <select aria-label="Filter by entity type" value={entity}
            onChange={(e) => setEntity(e.target.value)}>
            <option value="">All entity types</option>
            {entities.map((t) => <option key={t} value={t}>{t}</option>)}
            {entity && !entities.includes(entity) && <option value={entity}>{entity}</option>}
          </select>
        </div>
        <State loading={loading} error={error} />
        {rows.map((log) => (
          <details key={log.id} style={{ borderBottom: "1px solid var(--border)", padding: "10px 0" }}>
            <summary style={{ cursor: "pointer", display: "flex", gap: 10, flexWrap: "wrap", alignItems: "center" }}>
              <StatusPill status={log.entityType} />
              <span className="mono">{log.action}</span>
              <span className="small">
                {fmtDate(log.createdAt)}
                {log.adminEmail ? ` · ${log.adminEmail}` : ""}
                {log.requestId ? ` · req ${log.requestId.slice(0, 8)}` : ""}
              </span>
            </summary>
            <p className="small" style={{ marginTop: 10 }}>
              {log.reason && <>Reason: {log.reason}<br /></>}
              {log.entityId && <>Entity <span className="mono">{log.entityId}</span><br /></>}
              {log.ipAddress && <>IP {log.ipAddress}<br /></>}
              {log.adminId && <>Admin <span className="mono">{log.adminId}</span></>}
            </p>
            <JsonDiff before={log.beforeJson} after={log.afterJson} />
          </details>))}
        {!loading && rows.length === 0 && (
          <p className="small">No audit entries match{search || entity ? " these filters" : ""}.</p>)}
      </Card>
    </Shell>
  );
}
