"use client";
import { useState } from "react";
import { useRouter } from "next/navigation";
import { api, setSession } from "@/lib/api";

interface LoginResponse { accessToken: string; admin: { email: string; role: string } }

export default function LoginPage() {
  const router = useRouter();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [needsTotp, setNeedsTotp] = useState(false);
  const [setup, setSetup] = useState<{ secret: string; uri: string } | null>(null);

  async function submit(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const form = new FormData(e.currentTarget);
    setBusy(true); setError("");
    try {
      const data = await api<LoginResponse>("/api/v1/admin/auth/login", {
        method: "POST",
        body: JSON.stringify({
          email: String(form.get("email")),
          password: String(form.get("password")),
          totpCode: String(form.get("totpCode") ?? "") || undefined,
        }),
      });
      setSession({ accessToken: data.accessToken, email: data.admin.email, role: data.admin.role });
      router.replace("/");
    } catch (err) {
      const message = err instanceof Error ? err.message : "Login failed";
      if (/totp|2fa|code/i.test(message)) setNeedsTotp(true);
      setError(message);
    } finally { setBusy(false); }
  }

  return (
    <div className="wrap" style={{ maxWidth: 440, paddingTop: 90 }}>
      <div className="logo" style={{ marginBottom: 8 }}><span className="logo-mark" />Nova Admin<span className="logo-by">by Dark Shadow</span></div>
      <p className="small" style={{ marginBottom: 22 }}>
        Super Admin Control Center. Argon2id + mandatory TOTP 2FA + RBAC.
      </p>
      <form onSubmit={submit} className="card">
        {error && <p className="bad" role="alert">{error}</p>}
        <label className="field"><span>Email</span>
          <input name="email" type="email" required autoComplete="username" /></label>
        <label className="field"><span>Password</span>
          <input name="password" type="password" required autoComplete="current-password" /></label>
        <label className="field">
          <span>TOTP code {needsTotp ? "(required)" : "(if 2FA enabled)"}</span>
          <input name="totpCode" inputMode="numeric" autoComplete="one-time-code"
            placeholder="123456" />
        </label>
        <button className="btn primary" type="submit" disabled={busy} style={{ width: "100%", justifyContent: "center" }}>
          {busy ? "Verifying…" : "Sign in"}
        </button>
      </form>
      <div className="card" style={{ marginTop: 16 }}>
        <h3>First-time TOTP setup</h3>
        <p>Sign in once, then start 2FA enrollment from Security &amp; Keys. The
          setup secret is shown once — add it to your authenticator app and confirm a code.</p>
        {setup && <p className="mono">{setup.uri}</p>}
        <button className="btn" onClick={() => setSetup(null)} hidden={!setup}>Hide</button>
      </div>
    </div>
  );
}
