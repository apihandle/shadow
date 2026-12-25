"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card } from "@/components/ui";
import { API_BASE } from "@/lib/api";

const ENDPOINTS = [
  ["/api/v1/public/catalog", "Model catalog"],
  ["/api/v1/public/releases/latest?channel=STABLE", "Latest stable release"],
  ["/api/v1/public/releases/latest?channel=BETA", "Latest beta release"],
  ["/api/v1/public/safety-rules", "Safety rules"],
  ["/api/v1/public/flags", "Feature flags"],
  ["/api/v1/public/keys", "Ed25519 public keys"],
] as const;

export default function SyncInspector() {
  const [path, setPath] = useState<string>(ENDPOINTS[0][0]);
  const [result, setResult] = useState("");
  const [headers, setHeaders] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);

  async function inspect() {
    setBusy(true); setResult(""); setHeaders({});
    try {
      const res = await fetch(`${API_BASE}${path}`);
      const text = await res.text();
      setHeaders({
        "x-shadow-signature": res.headers.get("x-shadow-signature") ?? "(unsigned endpoint)",
        "x-shadow-key-id": res.headers.get("x-shadow-key-id") ?? "—",
        "x-shadow-timestamp": res.headers.get("x-shadow-timestamp") ?? "—",
        "x-request-id": res.headers.get("x-request-id") ?? "—",
        status: String(res.status),
      });
      try { setResult(JSON.stringify(JSON.parse(text), null, 2)); }
      catch { setResult(text); }
    } catch (e) {
      setResult(e instanceof Error ? e.message : "Fetch failed");
    } finally { setBusy(false); }
  }

  return (
    <Shell title="Signed Sync Inspector">
      <Card title="Exact Android sync payload">
        <p className="small">
          Fetches the live signed endpoint and shows the Ed25519 headers Android
          verifies before trusting the payload.
        </p>
        <div className="filters">
          <select value={path} onChange={(e) => setPath(e.target.value)} aria-label="Endpoint">
            {ENDPOINTS.map(([p, label]) => <option key={p} value={p}>{label}</option>)}
          </select>
          <button className="btn primary" onClick={inspect} disabled={busy} style={{ flex: "0 0 auto" }}>
            {busy ? "Fetching…" : "Inspect"}
          </button>
        </div>
        {Object.keys(headers).length > 0 && (
          <table className="list"><tbody>
            {Object.entries(headers).map(([k, v]) => (
              <tr key={k}><td className="mono">{k}</td><td className="mono">{v}</td></tr>
            ))}
          </tbody></table>
        )}
        {result && (
          <pre className="mono" style={{ whiteSpace: "pre-wrap", marginTop: 16, maxHeight: 520, overflow: "auto" }}>
            {result}
          </pre>
        )}
      </Card>
    </Shell>
  );
}
