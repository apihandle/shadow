"use client";
import { useMemo, useState } from "react";
import type { ModelCatalogItemDto } from "@shadow/shared";
import type { MirrorStatus } from "@/lib/api";
import { formatBytes } from "@/lib/api";
import CopyHash from "./CopyHash";
import { Reveal, TiltCard } from "./motion";

export default function ModelDirectory({
  models, mirrors,
}: { models: ModelCatalogItemDto[]; mirrors: MirrorStatus[] }) {
  const [query, setQuery] = useState("");
  const [type, setType] = useState("ALL");
  const [tier, setTier] = useState("ALL");
  const [lang, setLang] = useState("ALL");
  const healthByUrl = new Map(mirrors.map((m) => [m.url, m]));

  const filtered = useMemo(() => models.filter((m) => {
    if (type !== "ALL" && m.type !== type) return false;
    if (tier !== "ALL" && m.recommendedProfile !== tier) return false;
    if (lang !== "ALL" && m.languageCode !== lang) return false;
    const q = query.trim().toLowerCase();
    if (q && !`${m.name} ${m.slug} ${m.quantization ?? ""}`.toLowerCase().includes(q)) return false;
    return true;
  }), [models, query, type, tier, lang]);

  return (
    <div>
      <div className="filters">
        <input aria-label="Search models" placeholder="Search models…"
          value={query} onChange={(e) => setQuery(e.target.value)} />
        <select aria-label="Type" value={type} onChange={(e) => setType(e.target.value)}>
          <option value="ALL">All types</option>
          <option value="LLM_GGUF">LLM GGUF</option>
          <option value="VOICE_VOSK">Vosk Voice</option>
        </select>
        <select aria-label="RAM tier" value={tier} onChange={(e) => setTier(e.target.value)}>
          <option value="ALL">All RAM tiers</option>
          <option value="ECO">Eco</option>
          <option value="BALANCED">Balanced</option>
          <option value="PERFORMANCE">Performance</option>
        </select>
        <select aria-label="Language" value={lang} onChange={(e) => setLang(e.target.value)}>
          <option value="ALL">All languages</option>
          <option value="en-IN">EN-IN</option>
          <option value="en-US">EN-US</option>
          <option value="hi">HI</option>
        </select>
      </div>
      {filtered.length === 0 ? (
        <div className="empty">No models match those filters.</div>
      ) : (
        <div style={{ display: "grid", gap: 18, marginBottom: 72, perspective: 1200 }}>
          {filtered.map((m, i) => {
            const health = healthByUrl.get(m.downloadUrl);
            return (
              <Reveal key={m.id} delay={Math.min(i,5)*0.07}><TiltCard>
                <h3>
                  {m.name}{" "}
                  {m.isFeatured && <span className="pill">Featured</span>}{" "}
                  <span className="pill">{m.type === "LLM_GGUF" ? "GGUF" : "Vosk"}</span>
                </h3>
                <p>
                  {m.quantization ? `${m.quantization} · ` : ""}
                  {m.languageCode ? `${m.languageCode} · ` : ""}
                  {formatBytes(m.sizeBytes)} · min {m.minRamGb} GB RAM · {m.recommendedProfile}
                </p>
                <p>
                  {health ? (
                    <>
                      <span className={`dot${health.isHealthy ? "" : " red"}`} />{" "}
                      {health.isHealthy ? `Mirror healthy · ${health.latencyMs}ms` : "Mirror down"}
                      {health.supportsRangeRequests ? " · 8x Range download" : ""}
                    </>
                  ) : (
                    <><span className="dot gray" /> Mirror health pending first check</>
                  )}
                </p>
                <p>SHA-256 <CopyHash hash={m.sha256} /></p>
                <p style={{ marginTop: 12 }}>
                  <a className="btn" href={m.downloadUrl}>Download {m.fileName}</a>
                </p>
              </TiltCard></Reveal>
            );
          })}
        </div>
      )}
    </div>
  );
}
