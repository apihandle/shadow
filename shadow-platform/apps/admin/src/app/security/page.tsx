"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, ConfirmReason, State } from "@/components/ui";
import { api, useApi } from "@/lib/api";

interface Key { id: string; kid: string; publicKeyBase64: string; status: string; createdAt: string; rotatedAt: string | null }

export default function SecurityPage() {
  const { data, error, loading, reload } = useApi<{ keys: Key[] }>("/api/v1/admin/signing-keys/rotate");
  const [confirming, setConfirming] = useState(false);
  const [totp, setTotp] = useState<{ secret: string; uri: string } | null>(null);
  const [notice, setNotice] = useState("");

  return (
    <Shell title="Security & Keys">
      <State loading={loading} error={error} />
      {notice && <p className="ok">{notice}</p>}
      <Card title="Ed25519 signing keys"
        action={<button className="btn primary" onClick={() => setConfirming(true)}>Rotate key</button>}>
        <p className="small">Rotation is zero-downtime: the old ACTIVE key becomes ROTATING and stays published at /public/keys.</p>
        <table className="list">
          <thead><tr><th>Key ID</th><th>Status</th><th>Public key</th><th>Created</th></tr></thead>
          <tbody>
            {(data?.keys ?? []).map((k) => (
              <tr key={k.id}>
                <td className="mono">{k.kid}</td>
                <td><span className={`dot${k.status === "ACTIVE" ? "" : k.status === "ROTATING" ? " amber" : " red"}`} /> {k.status}</td>
                <td className="mono">{k.publicKeyBase64.slice(0, 24)}…</td>
                <td>{new Date(k.createdAt).toLocaleDateString("en-IN")}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {data?.keys.length === 0 && <p className="small">No keys yet — run the seed to create the first ACTIVE key.</p>}
      </Card>

      <Card title="TOTP 2FA enrollment">
        <p className="small">Start enrollment, add the secret to your authenticator, then confirm a code.</p>
        {!totp ? (
          <button className="btn" onClick={async () => {
            const d = await api<{ secret: string; uri: string }>("/api/v1/admin/auth/totp/setup", {
              method: "POST", body: JSON.stringify({ action: "begin" }),
            });
            setTotp(d);
          }}>Begin TOTP setup</button>
        ) : (
          <form onSubmit={async (e) => {
            e.preventDefault();
            const code = String(new FormData(e.currentTarget).get("code"));
            await api("/api/v1/admin/auth/totp/setup", {
              method: "POST", body: JSON.stringify({ action: "confirm", code }),
            });
            setTotp(null); setNotice("TOTP 2FA enabled.");
          }}>
            <p className="mono" style={{ wordBreak: "break-all" }}>{totp.uri}</p>
            <p className="small">Secret: <span className="mono">{totp.secret}</span></p>
            <div className="filters">
              <input name="code" placeholder="6-digit code" inputMode="numeric" required />
              <button className="btn primary" type="submit" style={{ flex: "0 0 auto" }}>Confirm & enable</button>
            </div>
          </form>
        )}
      </Card>

      {confirming && (
        <ConfirmReason danger
          title="Rotate Ed25519 signing key?"
          body="A new ACTIVE key is issued immediately; the previous key keeps verifying as ROTATING. SUPER_ADMIN only — others must use the approval queue."
          confirmLabel="Rotate now"
          onClose={() => setConfirming(false)}
          onConfirm={async () => {
            await api("/api/v1/admin/signing-keys/rotate", { method: "POST" });
            await reload(); setNotice("Key rotated.");
          }}
        />
      )}
    </Shell>
  );
}
