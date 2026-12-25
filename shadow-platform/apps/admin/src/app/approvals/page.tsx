"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, JsonDiff, State } from "@/components/ui";
import { api, getSession, useApi, type Page } from "@/lib/api";

interface ChangeRequest {
  id: string; actionType: string; targetEntityType: string; targetEntityId: string;
  reason: string; status: string; requestedByAdminId: string;
  approvedByAdminId: string | null; payloadJson: unknown; createdAt: string;
}

export default function ApprovalsPage() {
  const { data, error, loading, reload } =
    useApi<Page<ChangeRequest>>("/api/v1/admin/change-requests?limit=100");
  const [notice, setNotice] = useState("");
  const session = typeof window !== "undefined" ? getSession() : null;

  async function decide(id: string, decision: "APPROVE" | "REJECT") {
    setNotice("");
    try {
      await api(`/api/v1/admin/change-requests/${id}`, {
        method: "POST", body: JSON.stringify({ decision }),
      });
      await reload();
    } catch (e) { setNotice(e instanceof Error ? e.message : "Decision failed"); }
  }

  return (
    <Shell title="Two-Person Approval Queue">
      <State loading={loading} error={error} />
      {notice && <p className="bad">{notice}</p>}
      <p className="small">Signed in as {session?.email}. You cannot approve your own requests — a second admin must decide.</p>
      {(data?.data ?? []).map((cr) => (
        <Card key={cr.id} title={`${cr.actionType} · ${cr.status}`}
          action={<span className="small">{new Date(cr.createdAt).toLocaleString("en-IN")}</span>}>
          <p className="small">
            Target {cr.targetEntityType} <span className="mono">{cr.targetEntityId}</span><br />
            Reason: {cr.reason}<br />
            Requested by <span className="mono">{cr.requestedByAdminId}</span>
            {cr.approvedByAdminId ? <> · decided by <span className="mono">{cr.approvedByAdminId}</span></> : null}
          </p>
          <JsonDiff before={{ status: cr.status }} after={cr.payloadJson} />
          {cr.status === "PENDING" && (
            <div style={{ display: "flex", gap: 10, marginTop: 14 }}>
              <button className="btn primary" onClick={() => decide(cr.id, "APPROVE")}>Approve & execute</button>
              <button className="btn" onClick={() => decide(cr.id, "REJECT")}>Reject</button>
            </div>
          )}
        </Card>
      ))}
      {data?.data.length === 0 && <div className="empty">No change requests. High-impact actions submitted by non-super-admins land here.</div>}
    </Shell>
  );
}
