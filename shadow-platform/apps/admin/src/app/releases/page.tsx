"use client";
import { useEffect, useState } from "react";
import Shell from "@/components/Shell";
import {
  Card, ConfirmDialog, ConfirmReason, JsonBlock, State, StatusPill, runToast, toast,
} from "@/components/ui";
import {
  api, apiFirst, asArray, asRec, fmtDate, formatBytes, num, pick, str, useApi,
  type Page, type Rec,
} from "@/lib/api";

interface Release {
  id: string; versionName: string; versionCode: number; channel: string;
  apkUrl?: string; sha256?: string; sizeBytes?: string; rolloutPercentage: number;
  scheduledPublishAt?: string | null; publishedAt?: string | null;
  isKillSwitched?: boolean; isForceUpdate?: boolean; autoHaltedAt?: string | null;
  minSupportedVersionCode?: number; status?: string; changelogMd?: string;
  source?: string; githubTag?: string; archivedAt?: string | null;
}
const STEPS = [0, 10, 25, 50, 100];

function releaseStatus(r: Release): string {
  if (r.status) return r.status;
  if (r.archivedAt) return "ARCHIVED";
  if (r.isKillSwitched) return "KILL-SWITCHED";
  if (r.autoHaltedAt) return "AUTO-HALTED";
  if (r.publishedAt) return "PUBLISHED";
  if (r.scheduledPublishAt) return "SCHEDULED";
  return "DRAFT";
}

/** Release action: POST /releases/:id/<action>, falling back to PATCH fields. */
async function releaseAction(r: Release, action: string, patchBody: Rec, reason?: string) {
  return apiFirst([
    { path: `/api/v1/admin/releases/${r.id}/${action}`,
      init: { method: "POST", body: JSON.stringify({ reason, ...patchBody }) } },
    { path: `/api/v1/admin/releases/${r.id}`,
      init: { method: "PATCH", body: JSON.stringify({ ...patchBody, reason }) } },
  ]);
}

function CatalogInspector() {
  const [data, setData] = useState<Rec | null>(null);
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  async function inspect() {
    setBusy(true);
    const r = await runToast(() => api<Rec>("/api/v1/admin/catalog/inspector"), "Catalog fetched");
    if (r) { setData(asRec(r)); setOpen(true); }
    setBusy(false);
  }
  const verified = data ? pick(data, "verified", "valid", "signatureValid", "catalog.verified", "signature.verified") : undefined;
  const kid = data ? str(pick(data, "kid", "keyId", "signature.kid", "catalog.kid")) : "";
  const modelCount = data ? num(pick(data, "modelCount", "catalog.modelCount", "count"))
    ?? (Array.isArray(pick(data, "catalog.models", "models")) ? (pick(data, "catalog.models", "models") as unknown[]).length : null) : null;
  return (
    <Card title="Signed catalog inspector" action={
      <button className="btn btn-sm" disabled={busy} onClick={inspect}>
        {busy ? "Fetching…" : "Fetch & verify catalog"}</button>}>
      {!data && <p className="small">Fetches the exact signed catalog Android receives and shows its verification state.</p>}
      {data && (
        <>
          <p style={{ display: "flex", gap: 10, flexWrap: "wrap", alignItems: "center" }}>
            <StatusPill status={verified === undefined ? "UNVERIFIED-REPORT" : verified ? "VERIFIED" : "INVALID"} />
            {kid && <span className="mono">kid {kid}</span>}
            {modelCount !== null && <span className="small">{modelCount} model(s) in catalog</span>}
            <button className="btn btn-sm" onClick={() => setOpen(!open)}>{open ? "Hide JSON" : "Show JSON"}</button>
          </p>
          {verified === undefined && <p className="small">API returned the catalog without a verification flag — inspect the JSON/signature fields below.</p>}
          {open && <JsonBlock value={data} />}
        </>)}
    </Card>
  );
}

export default function ReleasesPage() {
  const { data, error, loading, reload } = useApi<Page<Release>>("/api/v1/admin/releases?limit=100");
  const [confirm, setConfirm] = useState<{ title: string; body: string; label: string; danger?: boolean; run: () => Promise<void> } | null>(null);
  const [killTarget, setKillTarget] = useState<Release | null>(null);
  const [editing, setEditing] = useState<string | null>(null);
  const [syncing, setSyncing] = useState(false);
  const [formError, setFormError] = useState("");
  const releases = data?.data ?? [];
  const published = releases.filter((r) => r.publishedAt && !r.archivedAt)
    .sort((a, b) => b.versionCode - a.versionCode);

  useEffect(() => {
    if (window.location.hash === "#rollback") {
      document.getElementById("rollback")?.scrollIntoView({ behavior: "smooth" });
    }
  }, [loading]);

  async function patch(id: string, body: Rec) {
    await api(`/api/v1/admin/releases/${id}`, { method: "PATCH", body: JSON.stringify(body) });
    await reload();
  }
  async function act(r: Release, action: string, body: Rec, okMsg: string) {
    const done = await runToast(async () => { await releaseAction(r, action, body); await reload(); }, okMsg);
    return done !== null;
  }
  async function syncGithub() {
    setSyncing(true);
    const r = await runToast(
      () => api<Rec>("/api/v1/admin/releases/sync-github", { method: "POST", body: "{}" }),
      "GitHub sync finished");
    if (r) {
      const rec = asRec(r);
      const n = num(pick(rec, "synced", "imported", "created", "count"));
      const skipped = num(pick(rec, "skipped", "unchanged"));
      toast(n === null ? "Sync complete — release list refreshed"
        : `${n} synced${skipped !== null ? `, ${skipped} unchanged/skipped` : ""}`, "info");
      await reload();
    }
    setSyncing(false);
  }
  async function createRelease(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault(); setFormError("");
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
      e.currentTarget.reset(); await reload(); toast("Release saved");
    } catch (err) { setFormError(err instanceof Error ? err.message : "Create failed"); }
  }

  return (
    <Shell title="OTA Releases">
      <div className="quick-actions">
        <button className="btn primary" disabled={syncing} onClick={syncGithub}>
          {syncing ? "Syncing from GitHub…" : "Sync from GitHub"}</button>
        <button className="btn" onClick={() => void reload()}>Refresh</button>
        <span className="small" style={{ alignSelf: "center" }}>
          {published[0] ? `Live: v${published[0].versionName} (code ${published[0].versionCode})` : "Nothing published yet"}
        </span>
      </div>
      <State loading={loading} error={error}
        empty={!loading && !error && releases.length === 0
          ? "No releases yet — sync from GitHub or create the first below." : undefined} />

      <div id="rollback">
        {releases.map((r) => (
          <Card key={r.id} title={`v${r.versionName} · ${r.channel}`}
            action={<StatusPill status={releaseStatus(r)} />}>
            <p className="small">
              code {r.versionCode} · {formatBytes(r.sizeBytes)} · min supported {r.minSupportedVersionCode ?? "—"}
              {r.isForceUpdate ? " · force-update" : ""}
              {r.source || r.githubTag ? ` · ${str(r.source ?? r.githubTag)}` : ""}
              {r.publishedAt ? ` · published ${fmtDate(r.publishedAt)}` : ""}
              {r.scheduledPublishAt ? ` · scheduled ${fmtDate(r.scheduledPublishAt)}` : ""}
              {r.sha256 ? <><br /><span className="mono">sha256 {r.sha256.slice(0, 24)}…</span></> : null}
              {r.apkUrl ? <><br /><a href={r.apkUrl} target="_blank" rel="noreferrer">APK download</a></> : null}
            </p>
            <label className="field">
              <span>Staged rollout: {r.rolloutPercentage}%</span>
              <input type="range" min={0} max={4} step={1} aria-label={`Rollout for v${r.versionName}`}
                value={Math.max(0, STEPS.indexOf(r.rolloutPercentage))}
                onChange={(e) => {
                  const next = STEPS[Number(e.target.value)];
                  void runToast(() => patch(r.id, { rolloutPercentage: next }),
                    `v${r.versionName} rollout set to ${next}%`);
                }} />
            </label>
            <div className="progress" aria-hidden><span style={{ width: `${r.rolloutPercentage}%` }} /></div>
            <div style={{ display: "flex", gap: 10, flexWrap: "wrap", marginTop: 14 }}>
              {!r.publishedAt && !r.archivedAt && (
                <button className="btn" onClick={() => setConfirm({
                  title: `Stage v${r.versionName}?`,
                  body: "Marks the release staged (ready to publish) without exposing it to installs.",
                  label: "Stage release",
                  run: async () => { await act(r, "stage", { status: "STAGED" }, `v${r.versionName} staged`); },
                })}>Stage</button>)}
              {!r.publishedAt && (
                <button className="btn primary" onClick={() => setConfirm({
                  title: `Publish v${r.versionName}?`,
                  body: `Publishes to ${r.channel} at ${r.rolloutPercentage}% rollout. Installs in the rollout cohort will be offered this APK.`,
                  label: "Publish now",
                  run: async () => { await act(r, "publish", { publishNow: true }, `v${r.versionName} published`); },
                })}>Publish now</button>)}
              {r.publishedAt && published[0] && r.id !== published[0].id && (
                <button className="btn" onClick={() => setConfirm({
                  title: `Roll back to v${r.versionName}?`, danger: true,
                  body: `Makes v${r.versionName} (code ${r.versionCode}) the live release again, replacing v${published[0].versionName}. Confirm the older APK is safe for current installs.`,
                  label: "Roll back to this version",
                  run: async () => { await act(r, "rollback", { rollbackTo: r.id, isRollback: true }, `Rolled back to v${r.versionName}`); },
                })}>Roll back to this</button>)}
              <button className="btn" onClick={() => setEditing(editing === r.id ? null : r.id)}>
                {editing === r.id ? "Close editor" : "Edit"}</button>
              <button className="btn" onClick={() =>
                void runToast(() => patch(r.id, { isForceUpdate: !r.isForceUpdate }),
                  r.isForceUpdate ? "Force-update cleared" : "Force-update enabled (may need approval)")}>
                {r.isForceUpdate ? "Clear force-update" : "Force update"}</button>
              {!r.archivedAt && (
                <button className="btn" onClick={() => setConfirm({
                  title: `Archive v${r.versionName}?`,
                  body: "Archives the release so it is no longer offered. History and audit trail are kept.",
                  label: "Archive",
                  run: async () => { await act(r, "archive", { status: "ARCHIVED", archivedAt: new Date().toISOString() }, `v${r.versionName} archived`); },
                })}>Archive</button>)}
              <button className="btn" style={{ color: "var(--red)", borderColor: "var(--red)" }}
                onClick={() => setKillTarget(r)}>
                {r.isKillSwitched ? "Release kill-switch" : "Emergency kill-switch"}</button>
              <button className="btn" style={{ color: "var(--red)" }} onClick={() => setConfirm({
                title: `Delete v${r.versionName}?`, danger: true,
                body: "Permanently deletes this release record. Prefer Archive for anything that was ever published.",
                label: "Delete release",
                run: async () => {
                  await runToast(async () => {
                    await api(`/api/v1/admin/releases/${r.id}`, { method: "DELETE" });
                    await reload();
                  }, `v${r.versionName} deleted`);
                },
              })}>Delete</button>
            </div>

            {editing === r.id && (
              <form style={{ marginTop: 16 }} onSubmit={async (e) => {
                e.preventDefault();
                const f = new FormData(e.currentTarget);
                const ok = await runToast(() => patch(r.id, {
                  rolloutPercentage: Number(f.get("rolloutPercentage")),
                  minSupportedVersionCode: Number(f.get("minSupportedVersionCode") || 1),
                  channel: f.get("channel"),
                  changelogMd: f.get("changelogMd"),
                }), `v${r.versionName} updated`);
                if (ok !== null) setEditing(null);
              }}>
                <div className="filters">
                  <label className="field"><span>Rollout % (0–100)</span>
                    <input name="rolloutPercentage" type="number" min={0} max={100}
                      defaultValue={r.rolloutPercentage} required /></label>
                  <label className="field"><span>Min supported version code</span>
                    <input name="minSupportedVersionCode" type="number" min={1}
                      defaultValue={r.minSupportedVersionCode ?? 1} /></label>
                  <label className="field"><span>Channel</span>
                    <select name="channel" defaultValue={r.channel}>
                      <option>STABLE</option><option>BETA</option><option>NIGHTLY</option>
                    </select></label>
                </div>
                <label className="field"><span>Changelog (Markdown)</span>
                  <textarea name="changelogMd" rows={3} defaultValue={r.changelogMd ?? ""} /></label>
                <button className="btn primary" type="submit">Save changes</button>
              </form>)}
          </Card>))}
      </div>

      <CatalogInspector />

      <Card title="Create / schedule release">
        {formError && <p className="bad">{formError}</p>}
        <form onSubmit={createRelease}>
          <div className="filters">
            <input name="versionName" placeholder="1.0.0" required aria-label="Version name" />
            <input name="versionCode" placeholder="Version code" type="number" required aria-label="Version code" />
            <select name="channel" aria-label="Channel"><option>STABLE</option><option>BETA</option><option>NIGHTLY</option></select>
            <select name="rolloutPercentage" aria-label="Rollout">
              {STEPS.map((s) => <option key={s} value={s}>{s}% rollout</option>)}</select>
          </div>
          <div className="filters">
            <input name="apkUrl" placeholder="https:// APK URL" required aria-label="APK URL" />
            <input name="sha256" placeholder="SHA-256" required aria-label="SHA-256" />
            <input name="sizeBytes" placeholder="Size bytes" required aria-label="Size bytes" />
            <input name="minSupportedVersionCode" placeholder="Min supported code" type="number" aria-label="Min supported code" />
          </div>
          <label className="field"><span>Schedule publish</span>
            <input name="scheduledPublishAt" type="datetime-local" /></label>
          <label className="field"><span>Changelog (Markdown)</span>
            <textarea name="changelogMd" rows={4} /></label>
          <label style={{ display: "flex", gap: 8, alignItems: "center", marginBottom: 14 }}>
            <input type="checkbox" name="publishNow" style={{ width: "auto" }} /> Publish immediately
          </label>
          <button className="btn primary" type="submit">Save release</button>
        </form>
      </Card>

      {confirm && (
        <ConfirmDialog title={confirm.title} body={confirm.body} danger={confirm.danger}
          confirmLabel={confirm.label} onClose={() => setConfirm(null)}
          onConfirm={confirm.run} />)}
      {killTarget && (
        <ConfirmReason danger
          title={`${killTarget.isKillSwitched ? "Release kill-switch on" : "Kill-switch"} v${killTarget.versionName}?`}
          body="Non-SUPER_ADMIN requests route to the Two-Person Approval Queue. This stops the version for all installs."
          confirmLabel="Execute kill-switch"
          onClose={() => setKillTarget(null)}
          onConfirm={async (reason) => {
            try {
              await releaseAction(killTarget, "kill-switch",
                { isKillSwitched: !killTarget.isKillSwitched }, reason);
              await reload(); toast("Kill-switch updated");
            } catch {
              await api("/api/v1/admin/change-requests", {
                method: "POST",
                body: JSON.stringify({
                  actionType: "KILL_SWITCH", targetEntityType: "AppRelease",
                  targetEntityId: killTarget.id, reason,
                  payloadJson: { value: !killTarget.isKillSwitched },
                }),
              });
              toast("Kill-switch submitted to Two-Person Approval Queue", "info");
            }
          }} />)}
    </Shell>
  );
}
