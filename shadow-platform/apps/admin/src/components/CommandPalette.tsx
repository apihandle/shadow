"use client";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useEffect, useMemo, useState } from "react";

const COMMANDS: Array<[string, string, string]> = [
  ["/", "Mission Control dashboard", "kpi installs health home"],
  ["/fleet", "Fleet & crash triage", "installs devices export csv crashes"],
  ["/releases", "OTA releases, GitHub sync & rollback", "apk publish stage archive rollout catalog"],
  ["/remote-config", "Remote config", "flags default model maintenance banner version rules"],
  ["/flags", "Feature flags", "toggle rollout"],
  ["/announcements", "Announcements", "banner schedule target versions"],
  ["/models", "Model registry & mirrors", "catalog mirrors"],
  ["/safety-rules", "SafetyGate studio & simulator", "rules"],
  ["/sync-inspector", "Signed sync payload inspector", "ed25519 signature"],
  ["/approvals", "Two-person approval queue", "change requests"],
  ["/alerts", "Alert webhooks", "notifications"],
  ["/telemetry", "Crash explorer", "rollups telemetry"],
  ["/support", "Support triage", "tickets"],
  ["/team", "Team & RBAC", "admins roles"],
  ["/audit-logs", "Audit logs & diffs", "before after history"],
  ["/security", "Security, env readiness & signing keys", "ed25519 totp session env"],
];

export default function CommandPalette({ onClose }: { onClose: () => void }) {
  const router = useRouter();
  const [query, setQuery] = useState("");
  const [index, setIndex] = useState(0);
  const filtered = useMemo(() => {
    const q = query.toLowerCase();
    return COMMANDS.filter(([, label, kw]) => `${label} ${kw}`.toLowerCase().includes(q));
  }, [query]);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
      if (e.key === "ArrowDown") { e.preventDefault(); setIndex((i) => Math.min(i + 1, filtered.length - 1)); }
      if (e.key === "ArrowUp") { e.preventDefault(); setIndex((i) => Math.max(i - 1, 0)); }
      if (e.key === "Enter" && filtered[index]) { onClose(); router.push(filtered[index][0]); }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [filtered, index, onClose, router]);
  return (
    <div className="palette" onClick={onClose}>
      <div className="palette-box" role="dialog" aria-label="Command palette"
        onClick={(e) => e.stopPropagation()}>
        <input autoFocus placeholder="Jump to module… (fleet, rollback, env, config)"
          value={query} onChange={(e) => { setQuery(e.target.value); setIndex(0); }}
          style={{ border: 0, borderBottom: "1px solid var(--border)", borderRadius: 0, padding: 16 }} />
        <div style={{ maxHeight: "55vh", overflow: "auto" }}>
          {filtered.map(([href, label], i) => (
            <Link key={href} href={href} className={i === index ? "sel" : ""} onClick={onClose}>
              {label} <span className="small mono">{href}</span>
            </Link>
          ))}
          {filtered.length === 0 && <p className="small" style={{ padding: 16 }}>No matching module.</p>}
        </div>
      </div>
    </div>
  );
}
