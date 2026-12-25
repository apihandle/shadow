"use client";
import { useState } from "react";
import type { AppReleaseDto } from "@shadow/shared";
import Sha256Verifier from "./Sha256Verifier";
import CopyHash from "./CopyHash";
import { formatBytes } from "@/lib/api";

export type ReleaseByChannel = Record<string, (AppReleaseDto & { publishedAt: string | null }) | null>;
const CHANNELS = ["STABLE", "BETA", "NIGHTLY"] as const;

export default function DownloadHub({ releases }: { releases: ReleaseByChannel }) {
  const [channel, setChannel] = useState<(typeof CHANNELS)[number]>("STABLE");
  const release = releases[channel];
  return (
    <div>
      <div className="seg" role="tablist" aria-label="Release channel">
        {CHANNELS.map((c) => (
          <button key={c} role="tab" aria-selected={channel === c}
            className={channel === c ? "active" : ""} onClick={() => setChannel(c)}>
            {c.charAt(0) + c.slice(1).toLowerCase()}
          </button>
        ))}
      </div>
      {release ? (
        <div className="card" style={{ marginTop: 20 }}>
          <h3>
            Shadow v{release.versionName}{" "}
            <span className="pill"><span className="dot" />Verified</span>
          </h3>
          <p>
            {formatBytes(release.sizeBytes)} · version code {release.versionCode}
            {release.publishedAt
              ? ` · published ${new Date(release.publishedAt).toLocaleDateString("en-IN")}` : ""}
            {release.isKillSwitched ? " · kill-switched" : ""}
          </p>
          <p>SHA-256 <CopyHash hash={release.sha256} /></p>
          <div className="cta-row" style={{ justifyContent: "flex-start", margin: "16px 0" }}>
            <a className="btn primary" href={release.apkUrl}>Download APK</a>
          </div>
          {release.changelogMd && (
            <details>
              <summary style={{ cursor: "pointer" }}>Changelog</summary>
              <pre className="mono" style={{ whiteSpace: "pre-wrap", marginTop: 12 }}>
                {release.changelogMd}
              </pre>
            </details>
          )}
        </div>
      ) : (
        <div className="empty">
          No published {channel.toLowerCase()} release yet. The stable channel is
          the one to install; beta and nightly appear here when published.
        </div>
      )}
      <div className="card" style={{ marginTop: 16, marginBottom: 64 }}>
        <h3>Verify your download offline</h3>
        <p style={{ marginBottom: 14 }}>
          Drag the downloaded APK here. Hashing happens locally with the Web
          Crypto API — the file is never uploaded.
        </p>
        <Sha256Verifier
          expectedSha256={release?.sha256}
          expectedLabel={release ? `Shadow v${release.versionName}` : undefined}
        />
      </div>
    </div>
  );
}
