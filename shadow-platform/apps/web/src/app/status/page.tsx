import { fetchKeys, fetchStatus } from "@/lib/api";

export const revalidate = 60;
export const metadata = { title: "Shadow Status — Mirror & Sync Uptime" };

export default async function StatusPage() {
  const [status, keys] = await Promise.all([fetchStatus(), fetchKeys()]);
  const activeKey = keys?.keys.find((k) => k.status === "ACTIVE");
  return (
    <div className="wrap">
      <div className="page-head">
        <h1>System status</h1>
        <p>
          Live mirror and sync health from the control plane. Mirror probes run
          every 15 minutes; the Android app works offline even if this page is down.
        </p>
      </div>
      <div className="grid3">
        <div className="card">
          <h3>API</h3>
          <p>
            <span className={`dot${status ? (status.maintenanceMode ? " amber" : "") : " red"}`} />{" "}
            {status
              ? status.maintenanceMode
                ? "Maintenance mode — signed reads online, writes paused"
                : "Healthy"
              : "Unreachable"}
          </p>
        </div>
        <div className="card">
          <h3>Ed25519 signing key</h3>
          {activeKey ? (
            <p className="mono">{activeKey.kid}<br />{activeKey.status}</p>
          ) : (
            <p>No active key reported.</p>
          )}
          {keys && keys.keys.length > 1 && (
            <p className="meta">{keys.keys.length} keys published for rotation</p>
          )}
        </div>
        <div className="card">
          <h3>Mirror uptime (24h)</h3>
          <p style={{ fontSize: "1.6rem", color: "var(--text)", margin: 0 }}>
            {status?.mirrorUptime !== null && status?.mirrorUptime !== undefined
              ? `${Math.round(status.mirrorUptime * 100)}%` : "—"}
          </p>
        </div>
      </div>
      <div className="card" style={{ marginBottom: 64 }}>
        <h3>Mirrors</h3>
        {status && status.mirrors.length > 0 ? (
          <table className="list">
            <thead>
              <tr><th>Host</th><th>Status</th><th>Latency</th><th>Range</th><th>Checked</th></tr>
            </thead>
            <tbody>
              {status.mirrors.map((m) => (
                <tr key={m.url}>
                  <td className="mono">{new URL(m.url).hostname}</td>
                  <td>
                    <span className={`dot${m.isHealthy ? "" : " red"}`} />{" "}
                    {m.isHealthy ? "Healthy" : "Down"}
                  </td>
                  <td>{m.latencyMs}ms</td>
                  <td>{m.supportsRangeRequests ? "8x Range" : "Single stream"}</td>
                  <td>{new Date(m.checkedAt).toLocaleString("en-IN")}</td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <p>No mirror checks recorded yet — the first probe runs within 15 minutes of deployment.</p>
        )}
      </div>
    </div>
  );
}
