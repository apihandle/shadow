"use client";
import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import { useEffect, useState, type ReactNode } from "react";
import { api, getSession, setSession } from "@/lib/api";
import CommandPalette from "./CommandPalette";

const NAV = [
  ["/", "Mission Control"], ["/models", "Models & Mirrors"],
  ["/releases", "OTA Releases"], ["/safety-rules", "SafetyGate Studio"],
  ["/sync-inspector", "Sync Inspector"], ["/approvals", "Approvals"],
  ["/alerts", "Alert Webhooks"], ["/flags", "Feature Flags"],
  ["/telemetry", "Crash Explorer"], ["/announcements", "Announcements"],
  ["/support", "Support Triage"], ["/team", "Team & RBAC"],
  ["/audit-logs", "Audit Logs"], ["/security", "Security & Keys"],
] as const;

export default function Shell({ title, children }: { title: string; children: ReactNode }) {
  const router = useRouter();
  const pathname = usePathname();
  const [session, setLocal] = useState<ReturnType<typeof getSession>>(null);
  const [maintenance, setMaintenance] = useState<boolean | null>(null);
  const [palette, setPalette] = useState(false);

  useEffect(() => {
    const s = getSession();
    if (!s) { router.replace("/login"); return; }
    setLocal(s);
    api<{ maintenanceMode: boolean }>("/api/v1/admin/maintenance-mode")
      .then((d) => setMaintenance(d.maintenanceMode)).catch(() => setMaintenance(null));
  }, [router]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault(); setPalette((p) => !p);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  async function toggleMaintenance() {
    if (maintenance === null) return;
    const next = !maintenance;
    if (!confirm(next
      ? "Enable Read-Only Maintenance Mode? Telemetry/support writes pause; signed catalog/releases stay online."
      : "Disable Maintenance Mode and resume writes?")) return;
    const d = await api<{ maintenanceMode: boolean }>("/api/v1/admin/maintenance-mode", {
      method: "POST", body: JSON.stringify({ enabled: next, reason: "admin panel toggle" }),
    });
    setMaintenance(d.maintenanceMode);
  }

  if (!session) return <div className="wrap" style={{ paddingTop: 60 }}>Redirecting to login…</div>;
  return (
    <div className="shell">
      <aside className="sidebar">
        <Link href="/" className="logo" style={{ marginBottom: 16 }}>
          <span className="logo-mark" />Nova Admin<span className="logo-by">by Dark Shadow</span>
        </Link>
        <button className="btn" style={{ width: "100%", justifyContent: "space-between", marginBottom: 14 }}
          onClick={() => setPalette(true)}>
          Search… <span className="mono">Ctrl K</span>
        </button>
        <nav aria-label="Admin modules">
          {NAV.map(([href, label]) => (
            <Link key={href} href={href}
              style={pathname === href ? { color: "var(--text)", background: "#1a1a1d" } : undefined}>
              {label}
            </Link>
          ))}
        </nav>
        <div style={{ marginTop: 24 }} className="small">
          <span className="dot" /> {session.email}<br />{session.role}
          <br />
          <button className="btn" style={{ marginTop: 10, padding: "5px 12px" }}
            onClick={async () => {
              await api("/api/v1/admin/auth/logout", { method: "POST" }).catch(() => null);
              setSession(null); router.replace("/login");
            }}>
            Sign out
          </button>
        </div>
      </aside>
      <div className="main">
        <div className="topbar">
          <h1 style={{ margin: 0, fontSize: "1.45rem", letterSpacing: "-0.02em" }}>{title}</h1>
          <div style={{ marginLeft: "auto", display: "flex", gap: 12, alignItems: "center" }}>
            <span className="small">Maintenance Mode</span>
            <button aria-label="Toggle maintenance mode"
              className={`switch${maintenance ? " on" : ""}`}
              onClick={toggleMaintenance} disabled={maintenance === null} />
            <span className="pill"><span className="dot" />{session.role} · 2FA</span>
          </div>
        </div>
        {children}
      </div>
      {palette && <CommandPalette onClose={() => setPalette(false)} />}
    </div>
  );
}
