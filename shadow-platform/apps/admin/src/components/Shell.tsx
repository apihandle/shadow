"use client";
import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import { useEffect, useState, type ReactNode } from "react";
import { api, getSession, setSession } from "@/lib/api";
import CommandPalette from "./CommandPalette";
import { ConfirmDialog, Toaster, Toggle, toast } from "./ui";

export const NAV_GROUPS: Array<[string, Array<[string, string]>]> = [
  ["Overview", [["/", "Mission Control"], ["/fleet", "Fleet & Crashes"], ["/telemetry", "Crash Explorer"]]],
  ["Release", [["/releases", "OTA Releases"], ["/remote-config", "Remote Config"],
    ["/flags", "Feature Flags"], ["/announcements", "Announcements"]]],
  ["Platform", [["/models", "Models & Mirrors"], ["/safety-rules", "SafetyGate Studio"],
    ["/sync-inspector", "Sync Inspector"], ["/approvals", "Approvals"],
    ["/alerts", "Alert Webhooks"], ["/support", "Support Triage"]]],
  ["Admin", [["/team", "Team & RBAC"], ["/audit-logs", "Audit Logs"], ["/security", "Security & Keys"]]],
];
const BOTTOM: Array<[string, string]> = [
  ["/", "Home"], ["/releases", "Releases"], ["/fleet", "Fleet"], ["/remote-config", "Config"],
];

export function useTheme() {
  const [theme, setTheme] = useState<"dark" | "light">("dark");
  useEffect(() => {
    const saved = localStorage.getItem("nova-admin-theme");
    const t = saved === "light" ? "light" : "dark";
    setTheme(t);
    document.documentElement.dataset.theme = t;
  }, []);
  const toggle = () => {
    const next = theme === "dark" ? "light" : "dark";
    setTheme(next);
    document.documentElement.dataset.theme = next;
    localStorage.setItem("nova-admin-theme", next);
  };
  return { theme, toggle };
}

export default function Shell({ title, children }: { title: string; children: ReactNode }) {
  const router = useRouter();
  const pathname = usePathname();
  const [session, setLocal] = useState<ReturnType<typeof getSession>>(null);
  const [maintenance, setMaintenance] = useState<boolean | null>(null);
  const [palette, setPalette] = useState(false);
  const [drawer, setDrawer] = useState(false);
  const [confirmMaint, setConfirmMaint] = useState<boolean | null>(null);
  const { theme, toggle } = useTheme();

  useEffect(() => {
    const s = getSession();
    if (!s) { router.replace("/login"); return; }
    setLocal(s);
    api<{ maintenanceMode: boolean }>("/api/v1/admin/maintenance-mode")
      .then((d) => setMaintenance(Boolean(d?.maintenanceMode))).catch(() => setMaintenance(null));
  }, [router]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault(); setPalette((p) => !p);
      }
      if (e.key === "Escape") setDrawer(false);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  if (!session) return <div className="wrap" style={{ paddingTop: 60 }}>Redirecting to login…</div>;
  return (
    <div className="shell">
      {drawer && <div className="drawer-back" onClick={() => setDrawer(false)} />}
      <aside className={`sidebar${drawer ? " open" : ""}`}>
        <Link href="/" className="logo" style={{ marginBottom: 4 }} onClick={() => setDrawer(false)}>
          <span className="logo-mark" />Nova Super Admin
        </Link>
        <div className="logo-by" style={{ marginBottom: 14 }}>Nova by Dark Shadow</div>
        <button className="btn" style={{ width: "100%", justifyContent: "space-between", marginBottom: 8 }}
          onClick={() => { setPalette(true); setDrawer(false); }}>
          Search… <span className="mono">Ctrl K</span>
        </button>
        <nav aria-label="Admin modules">
          {NAV_GROUPS.map(([group, links]) => (
            <div key={group}>
              <div className="nav-group">{group}</div>
              {links.map(([href, label]) => (
                <Link key={href} href={href} onClick={() => setDrawer(false)}
                  className={pathname === href ? "active" : undefined}>{label}</Link>
              ))}
            </div>
          ))}
        </nav>
        <div style={{ marginTop: 24 }} className="small">
          <span className="dot" /> {session.email}<br />{session.role}
          <br />
          <button className="btn btn-sm" style={{ marginTop: 10 }}
            onClick={async () => {
              await api("/api/v1/admin/auth/logout", { method: "POST" }).catch(() => null);
              setSession(null); router.replace("/login");
            }}>Sign out</button>
        </div>
      </aside>
      <div className="main">
        <div className="topbar">
          <button className="btn btn-sm menu-btn" aria-label="Open navigation"
            onClick={() => setDrawer(true)}>Menu</button>
          <h1 style={{ margin: 0, fontSize: "1.45rem", letterSpacing: "-0.02em" }}>{title}</h1>
          <div style={{ marginLeft: "auto", display: "flex", gap: 10, alignItems: "center", flexWrap: "wrap" }}>
            <button className="btn btn-sm" onClick={toggle}
              aria-label={`Switch to ${theme === "dark" ? "light" : "dark"} theme`}>
              {theme === "dark" ? "Light" : "Dark"}
            </button>
            <span className="small">Maintenance</span>
            <Toggle label="Toggle maintenance mode" on={Boolean(maintenance)}
              disabled={maintenance === null} onChange={(next) => setConfirmMaint(next)} />
            <span className="pill"><span className="dot" />{session.role} · 2FA</span>
          </div>
        </div>
        {maintenance && (
          <div className="banner" role="alert" style={{ marginBottom: 16 }}>
            <span className="sev">Maintenance</span>
            Read-only mode is on — telemetry/support writes pause; signed catalog/releases stay online.
          </div>
        )}
        {children}
      </div>
      <nav className="bottom-nav" aria-label="Quick navigation">
        {BOTTOM.map(([href, label]) => (
          <Link key={href} href={href} className={pathname === href ? "active" : undefined}>{label}</Link>
        ))}
        <button onClick={() => setDrawer(true)}>More</button>
      </nav>
      {palette && <CommandPalette onClose={() => setPalette(false)} />}
      {confirmMaint !== null && (
        <ConfirmDialog
          title={confirmMaint ? "Enable maintenance mode?" : "Disable maintenance mode?"}
          body={confirmMaint
            ? "Telemetry/support writes pause; signed catalog and releases stay online."
            : "Writes resume immediately."}
          confirmLabel={confirmMaint ? "Enable" : "Disable"}
          onClose={() => setConfirmMaint(null)}
          onConfirm={async () => {
            const d = await api<{ maintenanceMode: boolean }>("/api/v1/admin/maintenance-mode", {
              method: "POST",
              body: JSON.stringify({ enabled: confirmMaint, reason: "admin panel toggle" }),
            });
            setMaintenance(Boolean(d?.maintenanceMode));
            toast(d?.maintenanceMode ? "Maintenance mode on" : "Maintenance mode off");
          }}
        />
      )}
      <Toaster />
    </div>
  );
}
