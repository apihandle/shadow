"use client";
import { useEffect, useState, type ReactNode } from "react";
import { isRec, num, str, type Rec } from "@/lib/api";

/* ---------------- Toasts (global, via window event; <Toaster/> in Shell) ---------------- */
export function toast(message: string, kind: "ok" | "bad" | "info" = "ok") {
  if (typeof window !== "undefined") {
    window.dispatchEvent(new CustomEvent("nova-toast", { detail: { message, kind } }));
  }
}
export function Toaster() {
  const [items, setItems] = useState<Array<{ id: number; message: string; kind: string }>>([]);
  useEffect(() => {
    const on = (e: Event) => {
      const d = (e as CustomEvent).detail as { message: string; kind: string };
      const id = Date.now() + Math.random();
      setItems((p) => [...p.slice(-3), { id, ...d }]);
      setTimeout(() => setItems((p) => p.filter((i) => i.id !== id)), 4200);
    };
    window.addEventListener("nova-toast", on);
    return () => window.removeEventListener("nova-toast", on);
  }, []);
  return (
    <div className="toasts" aria-live="polite">
      {items.map((i) => <div key={i.id} className={`toast ${i.kind}`}>{i.message}</div>)}
    </div>
  );
}
export async function runToast<T>(fn: () => Promise<T>, ok: string): Promise<T | null> {
  try { const r = await fn(); toast(ok); return r; }
  catch (e) { toast(e instanceof Error ? e.message : "Failed", "bad"); return null; }
}

/* ---------------- Basics ---------------- */
export function Skeleton({ rows = 3 }: { rows?: number }) {
  return <div aria-hidden>{Array.from({ length: rows }).map((_, i) =>
    <div key={i} className="skeleton" style={{ width: `${92 - i * 14}%` }} />)}</div>;
}
export function State({ loading, error, empty }: { loading?: boolean; error?: string; empty?: string }) {
  if (loading) return <div className="card" style={{ marginBottom: 16 }}><Skeleton /></div>;
  if (error) return <div className="empty"><span className="bad">{error}</span></div>;
  if (empty) return <div className="empty">{empty}</div>;
  return null;
}
export function Card({ title, children, action }: { title: string; children: ReactNode; action?: ReactNode }) {
  return (
    <div className="card" style={{ marginBottom: 16 }}>
      <div style={{ display: "flex", alignItems: "center", gap: 12, flexWrap: "wrap" }}>
        <h3 style={{ flex: 1 }}>{title}</h3>{action}
      </div>
      {children}
    </div>
  );
}
export function Kpi({ label, value, sub, tone }: {
  label: string; value: ReactNode; sub?: ReactNode; tone?: "ok" | "warn" | "bad" | "gray";
}) {
  return (
    <div className="kpi">
      <div className="label">{label}</div>
      <div className="value">{value}{tone && <> <span className={`dot${tone === "ok" ? "" : tone === "warn" ? " amber" : tone === "bad" ? " red" : " gray"}`} /></>}</div>
      {sub ? <div className="small">{sub}</div> : null}
    </div>
  );
}
export function StatusPill({ status }: { status: unknown }) {
  const s = str(status) || "UNKNOWN";
  const u = s.toUpperCase();
  const tone = /PUBLISH|ACTIVE|HEALTHY|OK|READY|VERIFIED|ENABLED|OPEN|RESOLVED|SUCCESS|LIVE|CONFIGURED|PRESENT|SET/.test(u)
    ? "ok" : /HALT|KILL|FAIL|ERROR|BAD|MISSING|CRITICAL|REJECT|ARCHIV|DISABLED|INVALID/.test(u)
    ? "bad" : /DRAFT|STAGED|PENDING|WARN|ROTAT|TRIAG|INVESTIGAT|PARTIAL|SCHEDULED|PAUSED/.test(u)
    ? "warn" : "gray";
  return <span className={`pill status-${tone}`}><span className={`dot${tone === "ok" ? "" : tone === "warn" ? " amber" : tone === "bad" ? " red" : " gray"}`} />{s}</span>;
}
export function Toggle({ on, onChange, label, disabled }: {
  on: boolean; onChange: (next: boolean) => void; label: string; disabled?: boolean;
}) {
  return <button type="button" aria-label={label} aria-pressed={on} disabled={disabled}
    className={`switch${on ? " on" : ""}`} onClick={() => onChange(!on)} />;
}

/* ---------------- Confirm dialogs ---------------- */
export function ConfirmDialog({ title, body, confirmLabel = "Confirm", danger, onConfirm, onClose }: {
  title: string; body: string; confirmLabel?: string; danger?: boolean;
  onConfirm: () => Promise<void>; onClose: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  return (
    <div className="modal-back" onClick={onClose}>
      <div className="modal" role="dialog" aria-label={title} onClick={(e) => e.stopPropagation()}>
        <h3 style={{ marginTop: 0 }}>{title}</h3>
        <p className="small">{body}</p>
        {error && <p className="bad">{error}</p>}
        <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
          <button className="btn" onClick={onClose}>Cancel</button>
          <button className={`btn ${danger ? "danger" : "primary"}`} disabled={busy}
            onClick={async () => {
              setBusy(true);
              try { await onConfirm(); onClose(); }
              catch (e) { setError(e instanceof Error ? e.message : "Failed"); }
              finally { setBusy(false); }
            }}>{busy ? "Working…" : confirmLabel}</button>
        </div>
      </div>
    </div>
  );
}
/** Double-confirmation modal with mandatory audit reason. */
export function ConfirmReason({ title, body, confirmLabel, danger, onConfirm, onClose }: {
  title: string; body: string; confirmLabel: string; danger?: boolean;
  onConfirm: (reason: string) => Promise<void>; onClose: () => void;
}) {
  const [reason, setReason] = useState("");
  const [typed, setTyped] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const ready = reason.trim().length >= 3 && typed === "CONFIRM";
  return (
    <div className="modal-back" onClick={onClose}>
      <div className="modal" role="dialog" aria-label={title} onClick={(e) => e.stopPropagation()}>
        <h3 style={{ marginTop: 0 }}>{title}</h3>
        <p className="small">{body}</p>
        {error && <p className="bad">{error}</p>}
        <label className="field"><span>Audit reason (required)</span>
          <input value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <label className="field"><span>Type CONFIRM to proceed</span>
          <input value={typed} onChange={(e) => setTyped(e.target.value)} /></label>
        <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
          <button className="btn" onClick={onClose}>Cancel</button>
          <button className={`btn ${danger ? "danger" : "primary"}`} disabled={!ready || busy}
            onClick={async () => {
              setBusy(true);
              try { await onConfirm(reason); onClose(); }
              catch (e) { setError(e instanceof Error ? e.message : "Failed"); }
              finally { setBusy(false); }
            }}>{busy ? "Working…" : confirmLabel}</button>
        </div>
      </div>
    </div>
  );
}

/* ---------------- JSON diff (changed keys highlighted) ---------------- */
function changedKeys(before: unknown, after: unknown): string[] {
  const b: Rec = isRec(before) ? before : {};
  const a: Rec = isRec(after) ? after : {};
  return [...new Set([...Object.keys(b), ...Object.keys(a)])]
    .filter((k) => JSON.stringify(b[k]) !== JSON.stringify(a[k]));
}
export function JsonDiff({ before, after }: { before: unknown; after: unknown }) {
  const [onlyChanged, setOnlyChanged] = useState(true);
  const keys = changedKeys(before, after);
  const slice = (v: unknown): unknown => {
    if (!onlyChanged || !isRec(v) || keys.length === 0) return v ?? null;
    return Object.fromEntries(keys.filter((k) => k in v).map((k) => [k, v[k]]));
  };
  return (
    <div>
      <div style={{ display: "flex", gap: 10, alignItems: "center", flexWrap: "wrap", marginBottom: 8 }}>
        <span className="small">{keys.length ? `${keys.length} changed field(s): ${keys.join(", ")}` : "No field-level changes recorded."}</span>
        {keys.length > 0 && (
          <button className="btn btn-sm" onClick={() => setOnlyChanged(!onlyChanged)}>
            {onlyChanged ? "Show full JSON" : "Show changed only"}
          </button>)}
      </div>
      <div className="diff">
        <div><div className="small">Before</div>
          <pre className="mono">{JSON.stringify(slice(before), null, 2)}</pre></div>
        <div><div className="small">After</div>
          <pre className="mono">{JSON.stringify(slice(after), null, 2)}</pre></div>
      </div>
    </div>
  );
}
export function JsonBlock({ value, maxHeight = 420 }: { value: unknown; maxHeight?: number }) {
  return <pre className="mono json-block" style={{ maxHeight }}>
    {typeof value === "string" ? value : JSON.stringify(value ?? null, null, 2)}</pre>;
}

/* ---------------- Lightweight SVG charts (no chart dependency) ---------------- */
export interface SeriesPoint { label: string; value: number }
export function LineChart({ points, label }: { points: SeriesPoint[]; label: string }) {
  if (points.length < 2) return <p className="small">Not enough data yet for a chart.</p>;
  const max = Math.max(...points.map((p) => p.value), 1);
  const pts = points.map((p, i) =>
    `${(i / (points.length - 1)) * 100},${36 - (p.value / max) * 32}`).join(" ");
  const area = `0,40 ${pts} 100,40`;
  return (
    <div>
      <svg viewBox="0 0 100 40" preserveAspectRatio="none" style={{ width: "100%", height: 120 }}
        role="img" aria-label={label}>
        <polygon points={area} fill="var(--chart-fill)" />
        <polyline points={pts} fill="none" stroke="var(--chart-line)" strokeWidth="0.8" />
      </svg>
      <div className="chart-axis"><span>{points[0].label}</span>
        <span>peak {max.toLocaleString("en-IN")}</span>
        <span>{points[points.length - 1].label}</span></div>
    </div>
  );
}
export function BarList({ items, empty }: { items: SeriesPoint[]; empty: string }) {
  const shown = items.filter((i) => Number.isFinite(i.value)).slice(0, 8);
  if (!shown.length) return <p className="small">{empty}</p>;
  const max = Math.max(...shown.map((i) => i.value), 1);
  const total = shown.reduce((s, i) => s + i.value, 0);
  return (
    <div>{shown.map((i) => (
      <div key={i.label} className="bar-row">
        <span className="bar-label" title={i.label}>{i.label}</span>
        <span className="bar-track"><span className="bar-fill" style={{ width: `${Math.max(2, (i.value / max) * 100)}%` }} /></span>
        <span className="small">{i.value.toLocaleString("en-IN")}
          {total > 0 ? ` · ${Math.round((i.value / total) * 100)}%` : ""}</span>
      </div>))}</div>
  );
}
/** Normalize [{label/name/version/abi, value/count/installs}] or {key: count} into points. */
export function toPoints(v: unknown): SeriesPoint[] {
  if (Array.isArray(v)) {
    return v.flatMap((row) => {
      if (!isRec(row)) return [];
      const label = str(row.label ?? row.name ?? row.version ?? row.versionName ??
        row.abi ?? row.architecture ?? row.date ?? row.day ?? row.key);
      const value = num(row.value ?? row.count ?? row.installs ?? row.syncs ??
        row.syncCount ?? row.total ?? row.users);
      return label && value !== null ? [{ label: label.slice(0, 10) === label ? label : label, value }] : [];
    });
  }
  if (isRec(v)) {
    return Object.entries(v).flatMap(([label, value]) => {
      const n = num(value);
      return n !== null ? [{ label, value: n }] : [];
    });
  }
  return [];
}
