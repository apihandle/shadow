"use client";
import { useEffect, useState } from "react";
import Shell from "@/components/Shell";
import { Card, ConfirmReason, Kpi, State, StatusPill, runToast, toast } from "@/components/ui";
import {
  API_BASE, api, apiFirst, asArray, asRec, fmtDate, getSession, isRec, pick, str,
  useApi, type Rec,
} from "@/lib/api";

interface Key { id: string; kid: string; publicKeyBase64: string; status: string; createdAt: string; rotatedAt: string | null }

interface EnvRow { name: string; ready: boolean | null; detail: string }
function normalizeEnv(data: unknown): EnvRow[] {
  const rows = asArray(pick(asRec(data), "env", "checks", "variables", "readiness") ?? data);
  if (rows.length) {
    return rows.map((r) => {
      const raw = r.configured ?? r.present ?? r.set ?? r.ready ?? r.ok ?? r.status;
      return {
        name: str(r.name ?? r.key ?? r.variable),
        ready: typeof raw === "boolean" ? raw
          : typeof raw === "string" ? /^(ok|ready|set|present|configured|true)$/i.test(raw) : null,
        detail: str(r.detail ?? r.description ?? r.purpose),
      };
    }).filter((r) => r.name);
  }
  const rec = asRec(pick(asRec(data), "env", "checks", "variables") ?? data);
  return Object.entries(rec).flatMap(([name, v]) => {
    if (typeof v === "boolean") return [{ name, ready: v, detail: "" }];
    if (isRec(v)) {
      const raw = v.configured ?? v.present ?? v.set ?? v.ready ?? v.ok;
      // Never render a value field even if the API mistakenly sends one.
      return [{ name, ready: typeof raw === "boolean" ? raw : null, detail: str(v.detail ?? v.description) }];
    }
    return [];
  });
}

function SessionCard() {
  const [info, setInfo] = useState<{ email: string; role: string; expires: string }>({ email: "—", role: "—", expires: "—" });
  useEffect(() => {
    const s = getSession();
    if (!s) return;
    let expires = "Not in token";
    try {
      const payload = JSON.parse(atob(s.accessToken.split(".")[1].replace(/-/g, "+").replace(/_/g, "/")));
      if (payload.exp) expires = fmtDate(new Date(payload.exp * 1000).toISOString());
    } catch { /* opaque token */ }
    setInfo({ email: s.email, role: s.role, expires });
  }, []);
  return (
    <Card title="Current session">
      <div className="table-wrap"><table className="list"><tbody>
        <tr><td className="small">Signed in as</td><td>{info.email}</td></tr>
        <tr><td className="small">Role</td><td><StatusPill status={info.role} /></td></tr>
        <tr><td className="small">Token expires</td><td>{info.expires}</td></tr>
        <tr><td className="small">API base</td><td className="mono">{API_BASE}</td></tr>
        <tr><td className="small">Storage</td><td>sessionStorage only — cleared when the tab closes. Token value is never displayed.</td></tr>
      </tbody></table></div>
    </Card>
  );
}

export default function SecurityPage() {
  const { data, error, loading, reload } = useApi<{ keys: Key[] }>("/api/v1/admin/signing-keys/rotate");
  const [env, setEnv] = useState<EnvRow[] | null>(null);
  const [envError, setEnvError] = useState("");
  const [envLoading, setEnvLoading] = useState(true);
  const [confirming, setConfirming] = useState(false);
  const [totp, setTotp] = useState<{ secret: string; uri: string } | null>(null);

  async function loadEnv() {
    setEnvLoading(true); setEnvError("");
    try {
      const r = await apiFirst<Rec>([
        { path: "/api/v1/admin/env-readiness" },
        { path: "/api/v1/admin/security/env-readiness" },
        { path: "/api/v1/admin/env" },
      ]);
      setEnv(normalizeEnv(r));
    } catch (e) {
      setEnv(null);
      setEnvError(e instanceof Error ? e.message : "Env readiness unavailable");
    } finally { setEnvLoading(false); }
  }
  useEffect(() => { void loadEnv(); }, []);

  const readyCount = env?.filter((r) => r.ready).length ?? 0;
  const missing = env?.filter((r) => r.ready === false) ?? [];

  return (
    <Shell title="Security & Keys">
      <div className="kpis">
        <Kpi label="Env readiness"
          value={env ? `${readyCount}/${env.length}` : "—"}
          tone={!env ? "gray" : missing.length ? "bad" : "ok"}
          sub={missing.length ? `Missing: ${missing.map((m) => m.name).join(", ")}` : "Names only — values are never shown"} />
        <Kpi label="Signing keys" value={data?.keys?.length ?? "—"}
          sub={data?.keys?.find((k) => k.status === "ACTIVE")
            ? `Active kid ${data.keys.find((k) => k.status === "ACTIVE")?.kid}` : "No ACTIVE key reported"}
          tone={data?.keys?.some((k) => k.status === "ACTIVE") ? "ok" : "gray"} />
      </div>

      <Card title="Environment readiness" action={
        <button className="btn btn-sm" onClick={() => void loadEnv()}>Re-check</button>}>
        <p className="small">Whether each required variable is configured on the API. Values are never returned or displayed here.</p>
        {envLoading && <State loading />}
        {!envLoading && envError && (
          <p className="small"><span className="bad">{envError}</span> — env readiness endpoint not responding yet.</p>)}
        {!envLoading && env && env.length === 0 && (
          <p className="small">Endpoint responded with no variables to check.</p>)}
        {env && env.length > 0 && (
          <div className="table-wrap"><table className="list">
            <thead><tr><th>Variable</th><th>Status</th><th>Purpose</th></tr></thead>
            <tbody>
              {env.map((r) => (
                <tr key={r.name}>
                  <td className="mono">{r.name}</td>
                  <td><StatusPill status={r.ready === null ? "UNKNOWN" : r.ready ? "CONFIGURED" : "MISSING"} /></td>
                  <td className="small">{r.detail || "—"}</td>
                </tr>))}
            </tbody>
          </table></div>)}
      </Card>

      <SessionCard />

      <State loading={loading} error={error} />
      <Card title="Ed25519 signing keys"
        action={<button className="btn primary" onClick={() => setConfirming(true)}>Rotate key</button>}>
        <p className="small">Rotation is zero-downtime: the old ACTIVE key becomes ROTATING and stays published at /public/keys.</p>
        <div className="table-wrap"><table className="list">
          <thead><tr><th>Key ID</th><th>Status</th><th>Public key</th><th>Created</th></tr></thead>
          <tbody>
            {(data?.keys ?? []).map((k) => (
              <tr key={k.id}>
                <td className="mono">{k.kid}</td>
                <td><StatusPill status={k.status} /></td>
                <td className="mono">{k.publicKeyBase64?.slice(0, 24)}…</td>
                <td>{fmtDate(k.createdAt)}</td>
              </tr>))}
          </tbody>
        </table></div>
        {data?.keys?.length === 0 && <p className="small">No keys yet — run the seed to create the first ACTIVE key.</p>}
      </Card>

      <Card title="TOTP 2FA enrollment">
        <p className="small">Start enrollment, add the secret to your authenticator, then confirm a code.</p>
        {!totp ? (
          <form onSubmit={async (e) => {
            e.preventDefault();
            const currentCode = String(
              new FormData(e.currentTarget).get("currentCode") ?? "",
            ) || undefined;
            const d = await runToast(() => api<{ secret: string; uri: string }>(
              "/api/v1/admin/auth/totp/setup",
              { method: "POST", body: JSON.stringify({ action: "begin", currentCode }) }), "TOTP setup started");
            if (d) setTotp(d);
          }}>
            <div className="filters">
              <input name="currentCode" placeholder="Current code (only if re-enrolling)"
                inputMode="numeric" autoComplete="one-time-code"
                aria-label="Current TOTP code" />
              <button className="btn" type="submit" style={{ flex: "0 0 auto" }}>
                Begin TOTP setup</button>
            </div>
            <p className="small">Your current TOTP stays active until the new one is confirmed.</p>
          </form>
        ) : (
          <form onSubmit={async (e) => {
            e.preventDefault();
            const code = String(new FormData(e.currentTarget).get("code"));
            const ok = await runToast(() => api("/api/v1/admin/auth/totp/setup", {
              method: "POST", body: JSON.stringify({ action: "confirm", code }),
            }), "TOTP 2FA enabled");
            if (ok !== null) setTotp(null);
          }}>
            <p className="mono" style={{ wordBreak: "break-all" }}>{totp.uri}</p>
            <p className="small">Secret (shown once): <span className="mono">{totp.secret}</span></p>
            <div className="filters">
              <input name="code" placeholder="6-digit code" inputMode="numeric" required aria-label="TOTP code" />
              <button className="btn primary" type="submit" style={{ flex: "0 0 auto" }}>Confirm &amp; enable</button>
            </div>
          </form>)}
      </Card>

      {confirming && (
        <ConfirmReason danger
          title="Rotate Ed25519 signing key?"
          body="A new ACTIVE key is issued immediately; the previous key keeps verifying as ROTATING. SUPER_ADMIN only — others must use the approval queue."
          confirmLabel="Rotate now"
          onClose={() => setConfirming(false)}
          onConfirm={async () => {
            await api("/api/v1/admin/signing-keys/rotate", { method: "POST" });
            await reload(); toast("Key rotated");
          }} />)}
    </Shell>
  );
}
