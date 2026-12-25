"use client";
import { useState, type ReactNode } from "react";

export function State({ loading, error, empty }: { loading?: boolean; error?: string; empty?: string }) {
  if (loading) return <div className="empty">Loading live data…</div>;
  if (error) return <div className="empty"><span className="bad">{error}</span></div>;
  if (empty) return <div className="empty">{empty}</div>;
  return null;
}

export function JsonDiff({ before, after }: { before: unknown; after: unknown }) {
  return (
    <div className="diff">
      <div><div className="small">Before</div>
        <pre className="mono">{JSON.stringify(before ?? null, null, 2)}</pre></div>
      <div><div className="small">After</div>
        <pre className="mono">{JSON.stringify(after ?? null, null, 2)}</pre></div>
    </div>
  );
}

/** Double-confirmation modal with mandatory audit reason. */
export function ConfirmReason({
  title, body, confirmLabel, danger, onConfirm, onClose,
}: {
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
      <div className="modal" onClick={(e) => e.stopPropagation()}>
        <h3 style={{ marginTop: 0 }}>{title}</h3>
        <p className="small">{body}</p>
        {error && <p className="bad">{error}</p>}
        <label className="field"><span>Audit reason (required)</span>
          <input value={reason} onChange={(e) => setReason(e.target.value)} />
        </label>
        <label className="field"><span>Type CONFIRM to proceed</span>
          <input value={typed} onChange={(e) => setTyped(e.target.value)} />
        </label>
        <div style={{ display: "flex", gap: 10 }}>
          <button className="btn" onClick={onClose}>Cancel</button>
          <button className="btn primary" disabled={!ready || busy}
            style={danger ? { background: "var(--red)", borderColor: "var(--red)", color: "#fff" } : undefined}
            onClick={async () => {
              setBusy(true);
              try { await onConfirm(reason); onClose(); }
              catch (e) { setError(e instanceof Error ? e.message : "Failed"); }
              finally { setBusy(false); }
            }}>
            {busy ? "Working…" : confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
}

export function Card({ title, children, action }: { title: string; children: ReactNode; action?: ReactNode }) {
  return (
    <div className="card" style={{ marginBottom: 16 }}>
      <div style={{ display: "flex", alignItems: "center", gap: 12 }}>
        <h3 style={{ flex: 1 }}>{title}</h3>{action}
      </div>
      {children}
    </div>
  );
}
