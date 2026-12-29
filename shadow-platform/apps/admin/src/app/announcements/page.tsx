"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, ConfirmDialog, State, StatusPill, Toggle, runToast } from "@/components/ui";
import { api, fmtDate, useApi, type Page } from "@/lib/api";

interface Announcement {
  id: string; title: string; bodyMd: string; severity: string; targetSurface: string;
  startsAt: string; endsAt: string | null; isActive: boolean;
  minVersionCode?: number | null; maxVersionCode?: number | null;
  targetMinVersionCode?: number | null; targetMaxVersionCode?: number | null;
}

function windowState(a: Announcement): string {
  const now = Date.now();
  if (!a.isActive) return "DISABLED";
  if (new Date(a.startsAt).getTime() > now) return "SCHEDULED";
  if (a.endsAt && new Date(a.endsAt).getTime() < now) return "ENDED";
  return "LIVE";
}
function versionRange(a: Announcement): string {
  const min = a.minVersionCode ?? a.targetMinVersionCode;
  const max = a.maxVersionCode ?? a.targetMaxVersionCode;
  if (min == null && max == null) return "All versions";
  return `code ${min ?? "…"} – ${max ?? "…"}`;
}

function PhonePreview({ title, body, severity }: { title: string; body: string; severity: string }) {
  return (
    <div className="phone" aria-label="Mobile preview">
      <div className="phone-screen">
        <div className="logo" style={{ marginBottom: 14 }}>
          <span className="logo-mark" />Nova<span className="logo-by">by Dark Shadow</span>
        </div>
        <div className={`phone-banner ${severity}`}>
          <div className="small" style={{ textTransform: "uppercase", letterSpacing: ".08em" }}>{severity}</div>
          <strong>{title || "Announcement title"}</strong>
          <p className="small" style={{ margin: "6px 0 0", color: "var(--text)" }}>
            {body || "Announcement body preview appears here as you type."}</p>
        </div>
        <p className="small" style={{ marginTop: 16 }}>Ask Nova anything…</p>
        <div className="skeleton" style={{ width: "70%" }} />
        <div className="skeleton" style={{ width: "45%" }} />
      </div>
    </div>
  );
}

export default function AnnouncementsPage() {
  const { data, error, loading, reload } = useApi<Page<Announcement>>("/api/v1/admin/announcements?limit=100");
  const [preview, setPreview] = useState({ title: "", body: "", severity: "INFO" });
  const [deleting, setDeleting] = useState<Announcement | null>(null);
  const rows = data?.data ?? [];

  async function toggle(a: Announcement, next: boolean) {
    await runToast(async () => {
      await api(`/api/v1/admin/announcements/${a.id}`, {
        method: "PUT", body: JSON.stringify({ isActive: next }),
      });
      await reload();
    }, next ? `"${a.title}" enabled` : `"${a.title}" disabled`);
  }

  return (
    <Shell title="Announcements">
      <State loading={loading} error={error} />
      <Card title="Banners">
        {rows.length === 0 && !loading && <p className="small">No announcements yet — create the first below.</p>}
        {rows.length > 0 && (
          <div className="table-wrap"><table className="list">
            <thead><tr><th>Title</th><th>Severity</th><th>Surface</th><th>Target versions</th><th>Window</th><th>State</th><th>On</th><th /></tr></thead>
            <tbody>
              {rows.map((a) => (
                <tr key={a.id}>
                  <td><button className="btn btn-sm" style={{ border: 0, padding: 0, fontWeight: 600 }}
                    onClick={() => setPreview({ title: a.title, body: a.bodyMd, severity: a.severity })}>
                    {a.title}</button>
                    <br /><span className="small">{a.bodyMd}</span></td>
                  <td><StatusPill status={a.severity} /></td>
                  <td>{a.targetSurface}</td>
                  <td>{versionRange(a)}</td>
                  <td className="small">{fmtDate(a.startsAt)}{a.endsAt ? ` → ${fmtDate(a.endsAt)}` : " → no end"}</td>
                  <td><StatusPill status={windowState(a)} /></td>
                  <td><Toggle label={`Toggle ${a.title}`} on={a.isActive}
                    onChange={(next) => void toggle(a, next)} /></td>
                  <td><button className="btn btn-sm" onClick={() => setDeleting(a)}>Delete</button></td>
                </tr>))}
            </tbody>
          </table></div>)}
      </Card>

      <div className="grid2" style={{ margin: 0 }}>
        <Card title="Create / schedule announcement">
          <form onSubmit={async (e) => {
            e.preventDefault();
            const form = e.currentTarget;
            const f = new FormData(form);
            const ends = String(f.get("endsAt") ?? "");
            const min = String(f.get("minVersionCode") ?? "");
            const max = String(f.get("maxVersionCode") ?? "");
            const ok = await runToast(async () => {
              await api("/api/v1/admin/announcements", {
                method: "POST",
                body: JSON.stringify({
                  title: f.get("title"), bodyMd: f.get("bodyMd"), severity: f.get("severity"),
                  targetSurface: f.get("targetSurface"),
                  startsAt: new Date(String(f.get("startsAt"))).toISOString(),
                  endsAt: ends ? new Date(ends).toISOString() : null,
                  isActive: Boolean(f.get("isActive")),
                  minVersionCode: min ? Number(min) : null,
                  maxVersionCode: max ? Number(max) : null,
                  targetMinVersionCode: min ? Number(min) : null,
                  targetMaxVersionCode: max ? Number(max) : null,
                }),
              });
              await reload();
            }, "Announcement saved");
            if (ok !== null) { form.reset(); setPreview({ title: "", body: "", severity: "INFO" }); }
          }}>
            <div className="filters">
              <input name="title" placeholder="Title" required aria-label="Title"
                onChange={(e) => setPreview((p) => ({ ...p, title: e.target.value }))} />
              <select name="severity" aria-label="Severity"
                onChange={(e) => setPreview((p) => ({ ...p, severity: e.target.value }))}>
                <option>INFO</option><option>WARNING</option><option>CRITICAL</option></select>
              <select name="targetSurface" aria-label="Surface">
                <option>APP</option><option>WEB</option><option>BOTH</option></select>
            </div>
            <label className="field"><span>Body (Markdown)</span>
              <textarea name="bodyMd" rows={3} required
                onChange={(e) => setPreview((p) => ({ ...p, body: e.target.value }))} /></label>
            <div className="filters">
              <label className="field"><span>Starts (schedule)</span>
                <input name="startsAt" type="datetime-local" required /></label>
              <label className="field"><span>Ends (optional)</span>
                <input name="endsAt" type="datetime-local" /></label>
            </div>
            <div className="filters">
              <label className="field"><span>Min version code (optional)</span>
                <input name="minVersionCode" type="number" min={1} placeholder="All versions" /></label>
              <label className="field"><span>Max version code (optional)</span>
                <input name="maxVersionCode" type="number" min={1} placeholder="All versions" /></label>
            </div>
            <label style={{ display: "flex", gap: 8, alignItems: "center", marginBottom: 14 }}>
              <input type="checkbox" name="isActive" defaultChecked style={{ width: "auto" }} />
              Active (uncheck to save as disabled draft)
            </label>
            <button className="btn primary" type="submit">Save announcement</button>
          </form>
        </Card>
        <Card title="Mobile preview">
          <PhonePreview {...preview} />
          <p className="small" style={{ textAlign: "center", marginTop: 12 }}>
            Live preview of the in-app banner. Click an existing title to preview it.</p>
        </Card>
      </div>

      {deleting && (
        <ConfirmDialog danger title={`Delete "${deleting.title}"?`}
          body="The banner is removed for all targeted installs."
          confirmLabel="Delete" onClose={() => setDeleting(null)}
          onConfirm={async () => {
            await runToast(async () => {
              await api(`/api/v1/admin/announcements/${deleting.id}`, { method: "DELETE" });
              await reload();
            }, "Announcement deleted");
          }} />)}
    </Shell>
  );
}
