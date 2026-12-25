"use client";
import Link from "next/link";
import { useEffect, useMemo, useState } from "react";

const COMMANDS = [
  ["/", "Mission Control dashboard"], ["/models", "Model registry & mirrors"],
  ["/releases", "OTA releases & rollout"], ["/safety-rules", "SafetyGate studio & simulator"],
  ["/sync-inspector", "Signed sync payload inspector"], ["/approvals", "Two-person approval queue"],
  ["/alerts", "Alert webhooks"], ["/flags", "Feature flags"],
  ["/telemetry", "Crash explorer"], ["/announcements", "Announcements"],
  ["/support", "Support triage"], ["/team", "Team & RBAC"],
  ["/audit-logs", "Audit logs & diffs"], ["/security", "Signing keys & rotation"],
] as const;

export default function CommandPalette({ onClose }: { onClose: () => void }) {
  const [query, setQuery] = useState("");
  const [index, setIndex] = useState(0);
  const filtered = useMemo(
    () => COMMANDS.filter(([, label]) => label.toLowerCase().includes(query.toLowerCase())),
    [query],
  );
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
      if (e.key === "ArrowDown") setIndex((i) => Math.min(i + 1, filtered.length - 1));
      if (e.key === "ArrowUp") setIndex((i) => Math.max(i - 1, 0));
      if (e.key === "Enter" && filtered[index]) window.location.href = filtered[index][0];
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [filtered, index, onClose]);
  return (
    <div className="palette" onClick={onClose}>
      <div className="palette-box" onClick={(e) => e.stopPropagation()}>
        <input autoFocus placeholder="Jump to module…" value={query}
          onChange={(e) => { setQuery(e.target.value); setIndex(0); }}
          style={{ border: 0, borderBottom: "1px solid var(--border)", borderRadius: 0, padding: 16 }} />
        {filtered.map(([href, label], i) => (
          <Link key={href} href={href} className={i === index ? "sel" : ""} onClick={onClose}>
            {label}
          </Link>
        ))}
        {filtered.length === 0 && <p className="small" style={{ padding: 16 }}>No matching module.</p>}
      </div>
    </div>
  );
}
