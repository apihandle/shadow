"use client";
import { useMemo, useState } from "react";
import type { ModelCatalogItemDto } from "@shadow/shared";
import { formatBytes } from "@/lib/api";

const RAM_OPTIONS = [3, 4, 6, 8, 12];
function profileForRam(ram: number): "ECO" | "BALANCED" | "PERFORMANCE" {
  if (ram <= 4) return "ECO";
  if (ram <= 6) return "BALANCED";
  return "PERFORMANCE";
}

export default function CompatibilityChecker({ models }: { models: ModelCatalogItemDto[] }) {
  const [android, setAndroid] = useState(13);
  const [ram, setRam] = useState(6);
  const profile = profileForRam(ram);
  const compatible = useMemo(
    () => models.filter((m) => m.type === "LLM_GGUF" && m.minRamGb <= ram),
    [models, ram],
  );
  const recommended = compatible.find((m) => m.recommendedProfile === profile)
    ?? compatible[compatible.length - 1];
  const voice = models.find((m) => m.type === "VOICE_VOSK" && m.languageCode === "en-IN")
    ?? models.find((m) => m.type === "VOICE_VOSK");
  const totalBytes = (recommended ? Number(recommended.sizeBytes) : 0)
    + (voice ? Number(voice.sizeBytes) : 0);
  const supported = android >= 7;

  return (
    <div>
      <div className="filters">
        <label className="field">
          <span>Android version</span>
          <select value={android} onChange={(e) => setAndroid(Number(e.target.value))}>
            {[7, 8, 9, 10, 11, 12, 13, 14, 15].map((v) => (
              <option key={v} value={v}>Android {v}</option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>Device RAM</span>
          <select value={ram} onChange={(e) => setRam(Number(e.target.value))}>
            {RAM_OPTIONS.map((r) => (
              <option key={r} value={r}>{r === 12 ? "12+ GB" : `${r} GB`}</option>
            ))}
          </select>
        </label>
      </div>

      {!supported ? (
        <div className="empty">Shadow needs Android 7 or newer.</div>
      ) : (
        <div className="grid2" style={{ marginTop: 8 }}>
          <div className="card">
            <h3>Hardware profile: {profile.charAt(0) + profile.slice(1).toLowerCase()}</h3>
            <p>
              {profile === "ECO" && "1024-token context, 4 threads — tuned to stay smooth on entry-level phones."}
              {profile === "BALANCED" && "2048-token context, 6 threads — the sweet spot for most phones."}
              {profile === "PERFORMANCE" && "4096-token context, 8 threads — full speed on flagship hardware."}
            </p>
            <p className="meta">
              Android {android} supported
              {android >= 13 ? " · Restricted Settings unlock needed for Accessibility (see Docs)" : ""}
            </p>
          </div>
          <div className="card">
            <h3>Recommended offline setup</h3>
            {recommended ? (
              <>
                <p><strong style={{ color: "var(--text)" }}>{recommended.name}</strong>{" "}
                  {recommended.quantization} · {formatBytes(recommended.sizeBytes)}</p>
                {voice && (
                  <p>{voice.name} · {formatBytes(voice.sizeBytes)}</p>
                )}
                <p className="meta">
                  Total offline storage: {formatBytes(totalBytes)} · works in Airplane Mode after download
                </p>
                <p style={{ marginTop: 12 }}>
                  <a className="btn primary" href={recommended.downloadUrl}>Download model</a>
                </p>
              </>
            ) : (
              <p>No catalog model fits {ram} GB RAM yet. Check the full directory on the Models page.</p>
            )}
          </div>
        </div>
      )}

      {compatible.length > 0 && (
        <div className="card" style={{ marginBottom: 64 }}>
          <h3>All compatible LLMs for {ram === 12 ? "12+ GB" : `${ram} GB`} RAM</h3>
          <table className="list">
            <thead><tr><th>Model</th><th>Size</th><th>Min RAM</th><th>Profile</th><th /></tr></thead>
            <tbody>
              {compatible.map((m) => (
                <tr key={m.id}>
                  <td>{m.name} {m.quantization}</td>
                  <td>{formatBytes(m.sizeBytes)}</td>
                  <td>{m.minRamGb} GB</td>
                  <td>{m.recommendedProfile}</td>
                  <td><a href={m.downloadUrl}>Download</a></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
