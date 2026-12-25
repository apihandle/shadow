"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { api, useApi, type Page } from "@/lib/api";

interface User {
  id: string; email: string; role: string; isActive: boolean;
  isTotpEnabled: boolean; ipAllowlist: string[]; lastLoginAt: string | null;
}

export default function TeamPage() {
  const { data, error, loading, reload } = useApi<Page<User>>("/api/v1/admin/users?limit=100");
  const [notice, setNotice] = useState("");
  return (
    <Shell title="Team & RBAC">
      <State loading={loading} error={error} />
      {notice && <p className="bad">{notice}</p>}
      <Card title="Admins">
        <table className="list">
          <thead><tr><th>Email</th><th>Role</th><th>2FA</th><th>IP allowlist</th><th>Active</th><th /></tr></thead>
          <tbody>
            {(data?.data ?? []).map((u) => (
              <tr key={u.id}>
                <td>{u.email}<br /><span className="small">
                  {u.lastLoginAt ? `last login ${new Date(u.lastLoginAt).toLocaleString("en-IN")}` : "never logged in"}</span></td>
                <td>
                  <select aria-label={`Role for ${u.email}`} value={u.role}
                    style={{ width: 180, padding: "5px 8px" }}
                    onChange={async (e) => {
                      try {
                        await api(`/api/v1/admin/users/${u.id}`, {
                          method: "PUT",
                          body: JSON.stringify({ role: e.target.value, reason: "team manager" }),
                        }); await reload();
                      } catch (err) {
                        setNotice(err instanceof Error ? err.message : "Role change needs approval");
                      }
                    }}>
                    <option>SUPER_ADMIN</option><option>RELEASE_MANAGER</option>
                    <option>MODERATOR</option><option>VIEWER</option>
                  </select>
                </td>
                <td>{u.isTotpEnabled ? <span className="ok">On</span> : <span className="warn">Off</span>}</td>
                <td className="mono">{u.ipAllowlist.join(", ") || "any"}</td>
                <td><span className={`dot${u.isActive ? "" : " red"}`} /></td>
                <td>
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    if (!confirm(u.isActive
                      ? `Deactivate ${u.email}? Sessions stop working immediately.`
                      : `Reactivate ${u.email}?`)) return;
                    await api(`/api/v1/admin/users/${u.id}`, {
                      method: "PUT", body: JSON.stringify({ isActive: !u.isActive, reason: "team manager" }),
                    }); await reload();
                  }}>{u.isActive ? "Deactivate" : "Reactivate"}</button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {data?.data.length === 0 && <p className="small">No admins yet — seed creates the first SUPER_ADMIN.</p>}
      </Card>
      <Card title="Invite admin">
        <p className="small">Elevated roles need SUPER_ADMIN or an approved change request.</p>
        <form onSubmit={async (e) => {
          e.preventDefault(); setNotice("");
          const f = new FormData(e.currentTarget);
          try {
            await api("/api/v1/admin/users", {
              method: "POST",
              body: JSON.stringify({
                email: f.get("email"), password: f.get("password"), role: f.get("role"),
                ipAllowlist: String(f.get("ipAllowlist") ?? "").split(",").map((s) => s.trim()).filter(Boolean),
              }),
            });
            e.currentTarget.reset(); await reload();
          } catch (err) { setNotice(err instanceof Error ? err.message : "Create failed"); }
        }}>
          <div className="filters">
            <input name="email" type="email" placeholder="Email" required />
            <input name="password" type="password" placeholder="Password (12+ chars)" minLength={12} required />
            <select name="role"><option>VIEWER</option><option>MODERATOR</option><option>RELEASE_MANAGER</option><option>SUPER_ADMIN</option></select>
            <input name="ipAllowlist" placeholder="IP allowlist (comma separated)" />
          </div>
          <button className="btn primary" type="submit">Create admin</button>
        </form>
      </Card>
    </Shell>
  );
}
