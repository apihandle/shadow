"use client";
import { useEffect, useState } from "react";
import Link from "next/link";
import Shell from "@/components/Shell";
import { Card, ConfirmDialog, JsonBlock, State, StatusPill, Toggle, runToast } from "@/components/ui";
import { api, asArray, asRec, isRec, num, pick, str, useApi, type Rec } from "@/lib/api";

interface FlagState { key: string; description: string; enabled: boolean; rollout: number }

function normalizeFlags(cfg: Rec): FlagState[] {
  const raw = pick(cfg, "flags", "featureFlags");
  if (Array.isArray(raw)) {
    return asArray(raw).map((f) => ({
      key: str(f.key ?? f.name),
      description: str(f.description),
      enabled: Boolean(f.isEnabled ?? f.enabled ?? f.value),
      rollout: num(f.rolloutPercentage ?? f.rollout) ?? 100,
    })).filter((f) => f.key);
  }
  if (isRec(raw)) {
    return Object.entries(raw).map(([key, v]) => ({
      key, description: "",
      enabled: isRec(v) ? Boolean(v.enabled ?? v.isEnabled ?? v.value) : Boolean(v),
      rollout: isRec(v) ? num(v.rolloutPercentage ?? v.rollout) ?? 100 : 100,
    }));
  }
  const known: Array<[string, string]> = [
    ["duplexBeta", "Duplex beta"], ["wakeWordEnabled", "Wake word"],
    ["studyModeEnabled", "Study mode"], ["hudEnabled", "Floating HUD"],
    ["screenControlEnabled", "Screen control"], ["safetyEnabled", "Safety gate"],
  ];
  return known.filter(([k]) => k in cfg).map(([key, description]) => ({
    key, description, enabled: Boolean(cfg[key]), rollout: 100,
  }));
}

export default function RemoteConfigPage() {
  const { data, error, loading, reload } = useApi<Rec>("/api/v1/admin/remote-config");
  const models = useApi<unknown>("/api/v1/admin/models?limit=100");
  const [flags, setFlags] = useState<FlagState[]>([]);
  const [defaultModel, setDefaultModel] = useState("");
  const [bannerOn, setBannerOn] = useState(false);
  const [bannerText, setBannerText] = useState("");
  const [minVersion, setMinVersion] = useState("");
  const [latestVersion, setLatestVersion] = useState("");
  const [forceBelow, setForceBelow] = useState("");
  const [dirty, setDirty] = useState(false);
  const [confirmSave, setConfirmSave] = useState(false);
  const [showJson, setShowJson] = useState(false);
  const [newFlag, setNewFlag] = useState("");

  const cfg = asRec(asRec(data).remoteConfig ?? data);
  useEffect(() => {
    if (!data) return;
    const c = asRec(asRec(data).remoteConfig ?? data);
    setFlags(normalizeFlags(c));
    setDefaultModel(str(pick(c, "defaultModel", "defaultModelSlug", "model.default", "defaults.model")));
    const bannerRaw = pick(c, "maintenanceBanner", "banner", "maintenance");
    const banner = asRec(bannerRaw);
    setBannerOn(Boolean(pick(banner, "enabled", "isActive", "active") ?? pick(c, "maintenanceBannerEnabled") ?? (typeof bannerRaw === "string" && bannerRaw)));
    setBannerText(str(pick(banner, "text", "message", "body") ?? pick(c, "maintenanceBannerText", "bannerText") ?? (typeof bannerRaw === "string" ? bannerRaw : "")));
    const rules = asRec(pick(c, "versionRulesJson", "versionRules", "versions", "updatePolicy"));
    setMinVersion(str(pick(rules, "minSupportedVersionCode", "minVersionCode", "minSupported") ?? pick(c, "minSupportedVersionCode")));
    setLatestVersion(str(pick(rules, "latestVersionCode", "latestVersion", "recommendedVersionCode") ?? pick(c, "latestVersionCode")));
    setForceBelow(str(pick(rules, "forceUpdateBelowVersionCode", "forceBelow", "forceUpdateBelow") ?? pick(c, "forceUpdateBelowVersionCode")));
    setDirty(false);
  }, [data]);

  const modelOptions = asArray(models.data)
    .map((m) => str(m.slug ?? m.id ?? m.name)).filter(Boolean);
  const touch = () => setDirty(true);

  function payload(): Rec {
    const byKey = (k: string) => flags.find((f) => f.key === k)?.enabled ?? false;
    return {
      defaultModel: defaultModel || "",
      duplexBeta: byKey("duplexBeta"),
      wakeWordEnabled: byKey("wakeWordEnabled"),
      studyModeEnabled: byKey("studyModeEnabled"),
      hudEnabled: byKey("hudEnabled"),
      screenControlEnabled: byKey("screenControlEnabled"),
      safetyEnabled: flags.some((f) => f.key === "safetyEnabled") ? byKey("safetyEnabled") : true,
      maintenanceBanner: bannerOn ? bannerText : "",
      versionRulesJson: {
        minSupportedVersionCode: num(minVersion),
        latestVersionCode: num(latestVersion),
        forceUpdateBelowVersionCode: num(forceBelow),
      },
    };
  }

  async function save() {
    const r = await runToast(async () => {
      await api("/api/v1/admin/remote-config", { method: "PUT", body: JSON.stringify(payload()) });
      await reload();
    }, "Remote config saved — installs pick it up on next sync");
    if (r !== null) setDirty(false);
  }

  return (
    <Shell title="Remote Config">
      <State loading={loading} error={error} />
      {error && <p className="small">If the remote-config endpoint is not live yet, feature flags still work on the <Link href="/flags">Feature Flags</Link> page.</p>}
      {!loading && (
        <>
          <div className="quick-actions">
            <button className="btn primary" disabled={!dirty} onClick={() => setConfirmSave(true)}>
              {dirty ? "Save remote config" : "Saved"}</button>
            <button className="btn" onClick={() => void reload()}>Reload from server</button>
            <button className="btn" onClick={() => setShowJson(!showJson)}>
              {showJson ? "Hide payload" : "Preview payload"}</button>
            {dirty && <StatusPill status="UNSAVED CHANGES" />}
          </div>
          {showJson && <Card title="Payload sent on save"><JsonBlock value={payload()} /></Card>}

          <Card title="Feature flags">
            {flags.length === 0 && <p className="small">No flags in remote config yet. Add one below, or manage flags on the <Link href="/flags">Feature Flags</Link> page.</p>}
            <div className="table-wrap"><table className="list">
              <thead><tr><th>Key</th><th>Description</th><th>Rollout %</th><th>Enabled</th><th /></tr></thead>
              <tbody>
                {flags.map((f, i) => (
                  <tr key={f.key}>
                    <td className="mono">{f.key}</td>
                    <td>{f.description || "—"}</td>
                    <td><input type="number" min={0} max={100} value={f.rollout} aria-label={`Rollout for ${f.key}`}
                      style={{ width: 84, padding: "5px 8px" }}
                      onChange={(e) => { const n = [...flags]; n[i] = { ...f, rollout: Number(e.target.value) }; setFlags(n); touch(); }} /></td>
                    <td><Toggle label={`Toggle ${f.key}`} on={f.enabled}
                      onChange={(next) => { const n = [...flags]; n[i] = { ...f, enabled: next }; setFlags(n); touch(); }} /></td>
                    <td><button className="btn btn-sm" onClick={() => { setFlags(flags.filter((x) => x.key !== f.key)); touch(); }}>Remove</button></td>
                  </tr>))}
              </tbody>
            </table></div>
            <div className="filters">
              <input placeholder="new_flag_key" value={newFlag} aria-label="New flag key"
                onChange={(e) => setNewFlag(e.target.value)} />
              <button className="btn" style={{ flex: "0 0 auto" }} disabled={!newFlag.trim()}
                onClick={() => {
                  const key = newFlag.trim();
                  if (flags.some((f) => f.key === key)) return;
                  setFlags([...flags, { key, description: "", enabled: false, rollout: 100 }]);
                  setNewFlag(""); touch();
                }}>Add flag</button>
            </div>
          </Card>

          <div className="grid2" style={{ margin: 0 }}>
            <Card title="Default model">
              <label className="field"><span>Model slug new installs default to</span>
                {modelOptions.length > 0 ? (
                  <select value={defaultModel} onChange={(e) => { setDefaultModel(e.target.value); touch(); }}>
                    <option value="">(server default)</option>
                    {modelOptions.map((m) => <option key={m} value={m}>{m}</option>)}
                    {defaultModel && !modelOptions.includes(defaultModel) &&
                      <option value={defaultModel}>{defaultModel}</option>}
                  </select>
                ) : (
                  <input value={defaultModel} placeholder="model-slug"
                    onChange={(e) => { setDefaultModel(e.target.value); touch(); }} />)}
              </label>
              <p className="small">Existing installs keep their chosen model; this only seeds fresh installs.</p>
            </Card>
            <Card title="Maintenance banner">
              <p style={{ display: "flex", gap: 10, alignItems: "center" }}>
                <Toggle label="Toggle maintenance banner" on={bannerOn}
                  onChange={(next) => { setBannerOn(next); touch(); }} />
                <span>{bannerOn ? "Banner shown in app" : "Banner hidden"}</span>
                <StatusPill status={bannerOn ? "ACTIVE" : "DISABLED"} />
              </p>
              <label className="field"><span>Banner text</span>
                <textarea rows={3} value={bannerText} placeholder="Scheduled maintenance tonight…"
                  onChange={(e) => { setBannerText(e.target.value); touch(); }} /></label>
              {bannerOn && bannerText && (
                <div className="phone-banner WARNING"><strong>Maintenance</strong><br />{bannerText}</div>)}
            </Card>
          </div>

          <Card title="Version rules">
            <div className="filters">
              <label className="field"><span>Min supported version code</span>
                <input type="number" min={1} value={minVersion} placeholder="e.g. 10"
                  onChange={(e) => { setMinVersion(e.target.value); touch(); }} /></label>
              <label className="field"><span>Latest / recommended version code</span>
                <input type="number" min={1} value={latestVersion} placeholder="e.g. 16"
                  onChange={(e) => { setLatestVersion(e.target.value); touch(); }} /></label>
              <label className="field"><span>Force update below version code</span>
                <input type="number" min={1} value={forceBelow} placeholder="optional"
                  onChange={(e) => { setForceBelow(e.target.value); touch(); }} /></label>
            </div>
            <p className="small">Installs below the minimum are told to update; below the force threshold the update is mandatory. Leave blank to not set a rule.</p>
          </Card>
        </>)}
      {confirmSave && (
        <ConfirmDialog title="Save remote config?"
          body="This changes behaviour for every install on its next sync: flags, default model, maintenance banner and version rules."
          confirmLabel="Save config" onClose={() => setConfirmSave(false)}
          onConfirm={save} />)}
    </Shell>
  );
}
