"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, ConfirmReason, JsonDiff, State } from "@/components/ui";
import { api, useApi, type Page } from "@/lib/api";

interface Rule {
  id: string; name: string; category: string; riskLevel: string;
  matchType: string; pattern: string; priority: number; isActive: boolean;
}
interface Snapshot { id: string; snapshotType: string; version: number; reason: string; createdAt: string; payloadJson: unknown }

export default function SafetyPage() {
  const rules = useApi<Page<Rule>>("/api/v1/admin/safety-rules?limit=100");
  const snapshots = useApi<{ snapshots: Snapshot[] }>("/api/v1/admin/snapshots?type=SAFETY_RULES");
  const [simResult, setSimResult] = useState("");
  const [rollback, setRollback] = useState<Snapshot | null>(null);
  const [error, setError] = useState("");

  async function createRule(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault(); setError("");
    const f = new FormData(e.currentTarget);
    try {
      await api("/api/v1/admin/safety-rules", {
        method: "POST",
        body: JSON.stringify({
          name: f.get("name"), category: f.get("category"), riskLevel: f.get("riskLevel"),
          matchType: f.get("matchType"), pattern: f.get("pattern"),
          priority: Number(f.get("priority") || 50), isActive: true,
        }),
      });
      e.currentTarget.reset(); await rules.reload(); await snapshots.reload();
    } catch (err) { setError(err instanceof Error ? err.message : "Create failed"); }
  }

  async function simulate(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault(); setSimResult("Running…");
    const f = new FormData(e.currentTarget);
    const samples = String(f.get("samples") ?? "").split("\n").map((s) => s.trim()).filter(Boolean);
    try {
      const result = await api("/api/v1/admin/safety-rules/simulate", {
        method: "POST",
        body: JSON.stringify({
          candidateRule: {
            name: f.get("name"), category: f.get("category"), riskLevel: f.get("riskLevel"),
            matchType: f.get("matchType"), pattern: f.get("pattern"),
            priority: Number(f.get("priority") || 50), isActive: true,
          },
          samples: samples.length ? samples : undefined,
        }),
      });
      setSimResult(JSON.stringify(result, null, 2));
    } catch (err) { setSimResult(err instanceof Error ? err.message : "Simulation failed"); }
  }

  return (
    <Shell title="SafetyGate Studio">
      <State loading={rules.loading} error={rules.error} />
      <Card title="Rules (priority order)">
        <table className="list">
          <thead><tr><th>Rule</th><th>Category</th><th>Risk</th><th>Pattern</th><th>Priority</th><th /></tr></thead>
          <tbody>
            {(rules.data?.data ?? []).map((r) => (
              <tr key={r.id}>
                <td>{r.name}</td><td>{r.category}</td>
                <td style={{ color: r.riskLevel === "BLOCKED" ? "var(--red)" : "var(--amber)" }}>{r.riskLevel}</td>
                <td className="mono">{r.matchType}: {r.pattern}</td><td>{r.priority}</td>
                <td><button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                  if (!confirm(`Delete rule ${r.name}? A snapshot is captured first.`)) return;
                  await api(`/api/v1/admin/safety-rules/${r.id}`, { method: "DELETE" });
                  await rules.reload(); await snapshots.reload();
                }}>Delete</button></td>
              </tr>
            ))}
          </tbody>
        </table>
        {rules.data?.data.length === 0 && <p className="small">No rules yet.</p>}
      </Card>

      <div className="grid2" style={{ margin: 0 }}>
        <Card title="Create rule">
          {error && <p className="bad">{error}</p>}
          <form onSubmit={createRule}>
            <label className="field"><span>Name</span><input name="name" required /></label>
            <div className="filters">
              <select name="category">
                <option>PAYMENT</option><option>CREDENTIAL</option><option>DESTRUCTIVE</option>
                <option>COMMUNICATION</option><option>SYSTEM</option><option>OTHER</option>
              </select>
              <select name="riskLevel"><option>BLOCKED</option><option>CONFIRM_REQUIRED</option><option>SAFE</option></select>
              <select name="matchType"><option>KEYWORD</option><option>REGEX</option></select>
            </div>
            <label className="field"><span>Pattern</span><input name="pattern" required /></label>
            <label className="field"><span>Priority</span>
              <input name="priority" type="number" defaultValue={50} /></label>
            <button className="btn primary" type="submit">Create + snapshot</button>
          </form>
        </Card>

        <Card title="Historical impact simulator">
          <p className="small">Leave samples empty to run against the last 1,000 anonymized telemetry patterns.</p>
          <form onSubmit={simulate}>
            <div className="filters">
              <input name="name" placeholder="Candidate name" required />
              <select name="category"><option>PAYMENT</option><option>CREDENTIAL</option><option>DESTRUCTIVE</option><option>COMMUNICATION</option><option>SYSTEM</option><option>OTHER</option></select>
              <select name="riskLevel"><option>BLOCKED</option><option>CONFIRM_REQUIRED</option></select>
              <select name="matchType"><option>KEYWORD</option><option>REGEX</option></select>
            </div>
            <label className="field"><span>Pattern</span><input name="pattern" required /></label>
            <input name="priority" type="hidden" value={50} />
            <label className="field"><span>Sample commands (one per line, optional)</span>
              <textarea name="samples" rows={4} placeholder={"Enter OTP to pay\nOpen settings"} /></label>
            <button className="btn primary" type="submit">Run simulation</button>
          </form>
          {simResult && <pre className="mono" style={{ whiteSpace: "pre-wrap", marginTop: 14, maxHeight: 300, overflow: "auto" }}>{simResult}</pre>}
        </Card>
      </div>

      <Card title="Policy snapshots & 1-click rollback">
        <State loading={snapshots.loading} error={snapshots.error} />
        {(snapshots.data?.snapshots ?? []).map((s) => (
          <details key={s.id} style={{ borderBottom: "1px solid var(--border)", padding: "10px 0" }}>
            <summary style={{ cursor: "pointer" }}>
              v{s.version} · {new Date(s.createdAt).toLocaleString("en-IN")} · {s.reason || "snapshot"}
            </summary>
            <div style={{ marginTop: 12 }}>
              <JsonDiff before={rules.data?.data ?? []} after={s.payloadJson} />
              <button className="btn" style={{ marginTop: 12 }} onClick={() => setRollback(s)}>
                Roll back to v{s.version}
              </button>
            </div>
          </details>
        ))}
        {snapshots.data?.snapshots.length === 0 && <p className="small">No snapshots yet — they are captured on every rule change.</p>}
      </Card>

      {rollback && (
        <ConfirmReason danger
          title={`Roll back safety rules to v${rollback.version}?`}
          body="Current rules are snapshotted first, then replaced with the snapshot contents."
          confirmLabel="Roll back"
          onClose={() => setRollback(null)}
          onConfirm={async () => {
            await api(`/api/v1/admin/snapshots/SAFETY_RULES/rollback/${rollback.id}`, { method: "POST" });
            await rules.reload(); await snapshots.reload();
          }}
        />
      )}
    </Shell>
  );
}
