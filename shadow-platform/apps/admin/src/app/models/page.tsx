"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, State } from "@/components/ui";
import { api, formatBytes, useApi, type Page } from "@/lib/api";

interface Model {
  id: string; slug: string; name: string; type: string; downloadUrl: string;
  mirrorUrls: string[]; fileName: string; sizeBytes: string; sha256: string;
  minRamGb: number; recommendedProfile: string; languageCode: string | null;
  isActive: boolean; downloadCount: number;
}

export default function ModelsPage() {
  const { data, error, loading, reload } = useApi<Page<Model>>("/api/v1/admin/models?limit=100");
  const [importText, setImportText] = useState("");
  const [importResult, setImportResult] = useState("");
  const [probe, setProbe] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState("");

  async function createModel(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault(); setFormError("");
    const f = new FormData(e.currentTarget);
    try {
      await api("/api/v1/admin/models", {
        method: "POST",
        headers: { "Idempotency-Key": crypto.randomUUID() },
        body: JSON.stringify({
          slug: f.get("slug"), name: f.get("name"), type: f.get("type"),
          downloadUrl: f.get("downloadUrl"),
          mirrorUrls: String(f.get("mirrorUrls") ?? "").split("\n").map((s) => s.trim()).filter(Boolean),
          fileName: f.get("fileName"), sizeBytes: String(f.get("sizeBytes")),
          sha256: f.get("sha256"), minRamGb: Number(f.get("minRamGb")),
          recommendedProfile: f.get("recommendedProfile"),
          languageCode: String(f.get("languageCode") ?? "") || null,
          quantization: String(f.get("quantization") ?? "") || null,
          isActive: true, isFeatured: false,
        }),
      });
      e.currentTarget.reset(); await reload();
    } catch (err) { setFormError(err instanceof Error ? err.message : "Create failed"); }
  }

  async function runImport(dryRun: boolean) {
    setImportResult("");
    try {
      let items: unknown;
      const text = importText.trim();
      if (text.startsWith("[")) items = JSON.parse(text);
      else {
        const [header, ...lines] = text.split("\n").filter(Boolean);
        const cols = header.split(",").map((c) => c.trim());
        items = lines.map((line) => {
          const vals = line.split(",");
          return Object.fromEntries(cols.map((c, i) => [c, vals[i]?.trim()]));
        });
      }
      const result = await api("/api/v1/admin/models/import", {
        method: "POST", body: JSON.stringify({ dryRun, items }),
      });
      setImportResult(JSON.stringify(result, null, 2));
      if (!dryRun) await reload();
    } catch (err) {
      setImportResult(err instanceof Error ? err.message : "Import failed");
    }
  }

  async function probeMirror(model: Model) {
    setProbe((p) => ({ ...p, [model.id]: "Probing…" }));
    const started = Date.now();
    try {
      const res = await fetch(model.downloadUrl, { method: "HEAD" });
      const range = res.headers.get("accept-ranges") ?? "";
      setProbe((p) => ({ ...p, [model.id]:
        `${res.status} · ${Date.now() - started}ms · ${range.includes("bytes") ? "8x Range OK" : "no Range"}` }));
    } catch {
      setProbe((p) => ({ ...p, [model.id]: "Probe blocked by CORS/network — cron history is authoritative" }));
    }
  }

  return (
    <Shell title="Models & Mirrors">
      <State loading={loading} error={error} />
      <Card title="Registry">
        {data?.data.length === 0 && <p className="small">No models yet — create one below or run the seed.</p>}
        <table className="list">
          <thead><tr><th>Model</th><th>Size</th><th>RAM</th><th>Downloads</th><th>SHA-256</th><th>Mirror</th><th /></tr></thead>
          <tbody>
            {(data?.data ?? []).map((m) => (
              <tr key={m.id}>
                <td>{m.name}<br /><span className="small">{m.slug} · {m.type}{m.languageCode ? ` · ${m.languageCode}` : ""}</span></td>
                <td>{formatBytes(m.sizeBytes)}</td><td>{m.minRamGb} GB · {m.recommendedProfile}</td>
                <td>{m.downloadCount}</td>
                <td className="mono">{m.sha256.slice(0, 12)}…</td>
                <td className="small">{probe[m.id] ?? `${1 + m.mirrorUrls.length} URL(s)`}</td>
                <td style={{ whiteSpace: "nowrap" }}>
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={() => probeMirror(m)}>Probe</button>{" "}
                  <button className="btn" style={{ padding: "4px 10px" }} onClick={async () => {
                    if (!confirm(`Delete ${m.name}?`)) return;
                    await api(`/api/v1/admin/models/${m.id}`, { method: "DELETE" }); await reload();
                  }}>Delete</button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </Card>

      <Card title="Create model">
        {formError && <p className="bad">{formError}</p>}
        <form onSubmit={createModel}>
          <div className="filters">
            <input name="name" placeholder="Name" required />
            <input name="slug" placeholder="slug" required />
            <select name="type"><option value="LLM_GGUF">LLM GGUF</option><option value="VOICE_VOSK">Vosk Voice</option></select>
            <input name="fileName" placeholder="file.gguf" required />
          </div>
          <div className="filters">
            <input name="downloadUrl" placeholder="https:// download URL" required />
            <input name="sizeBytes" placeholder="Size bytes" required inputMode="numeric" />
            <input name="sha256" placeholder="SHA-256 (64 hex)" required />
          </div>
          <div className="filters">
            <input name="minRamGb" placeholder="Min RAM GB" type="number" min={1} max={64} required />
            <select name="recommendedProfile"><option>ECO</option><option>BALANCED</option><option>PERFORMANCE</option></select>
            <input name="languageCode" placeholder="en-IN / hi (voice)" />
            <input name="quantization" placeholder="Q4_K_M" />
          </div>
          <label className="field"><span>Mirror URLs (one per line)</span>
            <textarea name="mirrorUrls" rows={2} /></label>
          <button className="btn primary" type="submit">Create</button>
        </form>
      </Card>

      <Card title="Bulk CSV / JSON import">
        <p className="small">Paste a JSON array or CSV with header row. Always dry-run first.</p>
        <textarea rows={7} value={importText} onChange={(e) => setImportText(e.target.value)}
          placeholder='[{"slug":"…","name":"…",…}]' className="mono" />
        <div style={{ display: "flex", gap: 10, marginTop: 12 }}>
          <button className="btn" onClick={() => runImport(true)}>Dry-run validate</button>
          <button className="btn primary" onClick={() => runImport(false)}>Import</button>
        </div>
        {importResult && <pre className="mono" style={{ whiteSpace: "pre-wrap", marginTop: 14 }}>{importResult}</pre>}
      </Card>
    </Shell>
  );
}
