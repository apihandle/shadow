"use client";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { api, useApi, type Page } from "@/lib/api";

interface Announcement {
  id: string; title: string; bodyMd: string; severity: string; targetSurface: string;
  startsAt: string; endsAt: string | null; isActive: boolean;
}

export default function AnnouncementsPage() {
  const { data, error, loading, reload } = useApi<Page<Announcement>>("/api/v1/admin/announcements?limit=100");
  return (
    <Shell title="Announcements">
      <State loading={loading} error={error} />
      <Card title="Banners">
        <table className="list">
          <thead><tr><th>Title</th><th>Severity</th><th>Surface</th><th>Window</th><th>Active</th><th /></tr></thead>
          <tbody>
            {(data?.data ?? []).map((a) => (
              <tr key={a.id}>
                <td>{a.title}<br /><span className="small">{a.bodyMd}</span></td>
                <td>{a.severity}</td><td>{a.targetSurface}</td>
                <td className="small">{new Date(a.startsAt).toLocaleDateString("en-IN")}
                  {a.endsAt ? ` → ${new Date(a.endsAt).toLocaleDateString("en-IN")}` : ""}</td>
                <td><span className={`dot${a.isActive ? "" : " gray"}`} /></td>
                <td style={{ whiteSpace: "nowrap" }}>
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    await api(`/api/v1/admin/announcements/${a.id}`, {
                      method: "PUT", body: JSON.stringify({ isActive: !a.isActive }),
                    }); await reload();
                  }}>Toggle</button>{" "}
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    if (!confirm(`Delete "${a.title}"?`)) return;
                    await api(`/api/v1/admin/announcements/${a.id}`, { method: "DELETE" }); await reload();
                  }}>Delete</button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {data?.data.length === 0 && <p className="small">No announcements.</p>}
      </Card>
      <Card title="Create announcement">
        <form onSubmit={async (e) => {
          e.preventDefault();
          const f = new FormData(e.currentTarget);
          const ends = String(f.get("endsAt") ?? "");
          await api("/api/v1/admin/announcements", {
            method: "POST",
            body: JSON.stringify({
              title: f.get("title"), bodyMd: f.get("bodyMd"), severity: f.get("severity"),
              targetSurface: f.get("targetSurface"),
              startsAt: new Date(String(f.get("startsAt"))).toISOString(),
              endsAt: ends ? new Date(ends).toISOString() : null,
              isActive: true,
            }),
          });
          e.currentTarget.reset(); await reload();
        }}>
          <div className="filters">
            <input name="title" placeholder="Title" required />
            <select name="severity"><option>INFO</option><option>WARNING</option><option>CRITICAL</option></select>
            <select name="targetSurface"><option>WEB</option><option>APP</option><option>BOTH</option></select>
          </div>
          <label className="field"><span>Body (Markdown)</span><textarea name="bodyMd" rows={3} required /></label>
          <div className="filters">
            <label className="field"><span>Starts</span><input name="startsAt" type="datetime-local" required /></label>
            <label className="field"><span>Ends (optional)</span><input name="endsAt" type="datetime-local" /></label>
          </div>
          <button className="btn primary" type="submit">Publish banner</button>
        </form>
      </Card>
    </Shell>
  );
}
