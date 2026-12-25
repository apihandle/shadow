"use client";
import { useState } from "react";
import Shell from "@/components/Shell";
import { Card, ConfirmReason, State } from "@/components/ui";
import { api, formatBytes, useApi, type Page } from "@/lib/api";

interface Release {
  id: string; versionName: string; versionCode: number; channel: string;
  apkUrl: string; sha256: string; sizeBytes: string; rolloutPercentage: number;
  scheduledPublishAt: string | null; publishedAt: string | null;
  isKillSwitched: boolean; isForceUpdate: boolean; autoHaltedAt: string | null;
  minSupportedVersionCode: number;
}
const STEPS = [0, 10, 25, 50, 100];

export default function ReleasesPage() {
  const { data, error, loading, reload } = useApi<Page<Release>>("/api/v1/admin/releases?limit=100");
  const [killTarget, setKillTarget] = useState<Release | null>(null);
  const [formError, setFormError] = useState("");
  const [notice, setNotice] = useState("");

  async function patch(id: string, body: Record<string, unknown>) {
    await api(`/api/v1/admin/releases/${id}`, { method: "PATCH", body: JSON.stringify(body) });
    await reload();
  }

  async function createRelease(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault(); setFormError(""); setNotice("");
    const f = new FormData(e.currentTarget);
    const scheduled = String(f.get("scheduledPublishAt") ?? "");
    try {
      await api("/api/v1/admin/releases", {
        method: "POST",
        body: JSON.stringify({
          versionName: f.get("versionName"), versionCode: Number(f.get("versionCode")),
          channel: f.get("channel"), apkUrl: f.get("apkUrl"), sha256: f.get("sha256"),
          sizeBytes: String(f.get("sizeBytes")), changelogMd: f.get("changelogMd"),
          rolloutPercentage: Number(f.get("rolloutPercentage")),
          minSupportedVersionCode: Number(f.get("minSupportedVersionCode") || 1),
          scheduledPublishAt: scheduled ? new Date(scheduled).toISOString() : null,
          publishedAt: f.get("publishNow") ? new Date().toISOString() : null,
        }),
      });
      e.currentTarget.reset(); await reload();
      setNotice("Release saved.");
    } catch (err) { setFormError(err instanceof Error ? err.message : "Create failed"); }
  }

  return (
    <Shell title="OTA Releases">
      <State loading={loading} error={error} />
      {notice && <p className="ok">{notice}</p>}
      {(data?.data ?? []).map((r) => (
        <Card key={r.id} title={`v${r.versionName} · ${r.channel}`}
          action={r.autoHaltedAt
            ? <span className="pill" style={{ color: "var(--amber)" }}>Canary auto-halted</span>
            : r.isKillSwitched
              ? <span className="pill" style={{ color: "var(--red)" }}>Kill-switched</span>
              : <span className="pill"><span className="dot" />{r.publishedAt ? "Published" : "Draft"}</span>}>
          <p className="small">
            code {r.versionCode} · {formatBytes(r.sizeBytes)} · min supported {r.minSupportedVersionCode}
            {r.scheduledPublishAt ? ` · scheduled ${new Date(r.scheduledPublishAt).toUTCString()}` : ""}
            <br /><span className="mono">sha256 {r.sha256.slice(0, 16)}…</span>
          </p>
          <label className="field">
            <span>Staged rollout: {r.rolloutPercentage}%</span>
            <input type="range" min={0} max={4} step={1}
              value={Math.max(0, STEPS.indexOf(r.rolloutPercentage))}
              onChange={(e) => patch(r.id, { rolloutPercentage: STEPS[Number(e.target.value)] })} />
          </label>
          <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
            {!r.publishedAt && (
              <button className="btn" onClick={() => patch(r.id, { publishNow: true })}>Publish now</button>
            )}
            <button className="btn" onClick={() => patch(r.id, { isForceUpdate: !r.isForceUpdate })
              .catch((e) => setNotice(e instanceof Error ? e.message : "Needs approval"))}>
              {r.isForceUpdate ? "Clear force-update" : "Force update"}
            </button>
            <button className="btn" style={{ color: "var(--red)", borderColor: "var(--red)" }}
              onClick={() => setKillTarget(r)}>
              {r.isKillSwitched ? "Release kill-switch" : "Emergency kill-switch"}
            </button>
          </div>
        </Card>
      ))}
      {data?.data.length === 0 && <div className="empty">No releases yet — create the first below.</div>}

      <Card title="Create / schedule release">
        {formError && <p className="bad">{formError}</p>}
        <form onSubmit={createRelease}>
          <div className="filters">
            <input name="versionName" placeholder="1.0.0" required />
            <input name="versionCode" placeholder="Version code" type="number" required />
            <select name="channel"><option>STABLE</option><option>BETA</option><option>NIGHTLY</option></select>
            <select name="rolloutPercentage">{STEPS.map((s) => <option key={s} value={s}>{s}% rollout</option>)}</select>
          </div>
          <div className="filters">
            <input name="apkUrl" placeholder="https:// APK URL" required />
            <input name="sha256" placeholder="SHA-256" required />
            <input name="sizeBytes" placeholder="Size bytes" required />
            <input name="minSupportedVersionCode" placeholder="Min supported code" type="number" />
          </div>
          <label className="field"><span>Schedule publish (UTC)</span>
            <input name="scheduledPublishAt" type="datetime-local" /></label>
          <label className="field"><span>Changelog (Markdown)</span>
            <textarea name="changelogMd" rows={4} /></label>
          <label style={{ display: "flex", gap: 8, alignItems: "center", marginBottom: 14 }}>
            <input type="checkbox" name="publishNow" style={{ width: "auto" }} /> Publish immediately
          </label>
          <button className="btn primary" type="submit">Save release</button>
        </form>
      </Card>

      {killTarget && (
        <ConfirmReason danger
          title={`Kill-switch v${killTarget.versionName}?`}
          body="Non-SUPER_ADMIN requests route to the Two-Person Approval Queue. This stops the version for all installs."
          confirmLabel="Execute kill-switch"
          onClose={() => setKillTarget(null)}
          onConfirm={async (reason) => {
            try {
              await patch(killTarget.id, { isKillSwitched: !killTarget.isKillSwitched, reason });
            } catch {
              await api("/api/v1/admin/change-requests", {
                method: "POST",
                body: JSON.stringify({
                  actionType: "KILL_SWITCH", targetEntityType: "AppRelease",
                  targetEntityId: killTarget.id, reason,
                  payloadJson: { value: !killTarget.isKillSwitched },
                }),
              });
              setNotice("Kill-switch submitted to Two-Person Approval Queue.");
            }
          }}
        />
      )}
    </Shell>
  );
}
