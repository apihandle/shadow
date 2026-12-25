import Link from "next/link";
import Sha256Verifier from "@/components/Sha256Verifier";
import {
  fetchAnnouncements, fetchLatestRelease, fetchStatus, formatBytes,
} from "@/lib/api";

export const revalidate = 60;

export default async function HomePage() {
  const [announcements, releaseRes, status] = await Promise.all([
    fetchAnnouncements(), fetchLatestRelease("STABLE"), fetchStatus(),
  ]);
  const release = releaseRes?.release ?? null;
  const banner = announcements?.announcements.find(
    (a) => a.targetSurface === "WEB" || a.targetSurface === "BOTH",
  );
  const healthyMirrors = status?.mirrors.filter((m) => m.isHealthy).length ?? 0;

  return (
    <div className="wrap">
      {banner && (
        <div className="banner" role="status">
          <span className="sev">{banner.severity}</span>
          <strong>{banner.title}</strong>
          <span style={{ color: "var(--muted)" }}>{banner.bodyMd}</span>
        </div>
      )}

      <section className="hero">
        <span className="eyebrow">
          {release ? `Version ${release.versionName} · Offline-first` : "Offline-first"}
        </span>
        <h1 className="display">Offline AI control for Android.</h1>
        <p className="lede">Zero cloud. Zero root. Verified on-device execution.</p>
        <div className="cta-row">
          {release ? (
            <a className="btn primary" href={release.apkUrl}>
              Download APK · v{release.versionName} ({formatBytes(release.sizeBytes)})
            </a>
          ) : (
            <Link className="btn primary" href="/download">Download APK</Link>
          )}
          <Link className="btn" href="/compatibility">Check Phone Compatibility</Link>
        </div>
        {release && (
          <p className="small" style={{ marginTop: 14 }}>
            <span className="dot" /> Verified release · SHA-256{" "}
            <span className="mono">{release.sha256.slice(0, 16)}…</span>
          </p>
        )}
      </section>

      <section className="grid3" aria-label="Architecture">
        <div className="card">
          <h3>On-Device llama.cpp + GBNF</h3>
          <p>Strict local JSON reasoning. The model plans every action on the phone itself — no server round-trip, no account.</p>
          <p className="meta">GGUF Q4_K_M · Structured output grammars · Low latency</p>
        </div>
        <div className="card">
          <h3>Offline Vosk Voice</h3>
          <p>English, Hindi &amp; Hinglish in Airplane Mode. Wake word, command capture and transcription never leave the device.</p>
          <p className="meta">Zero-latency on-device STT · Multi-lingual phonetic models</p>
        </div>
        <div className="card">
          <h3>Ed25519 SafetyGate</h3>
          <p>Cryptographically verified policy protection. Payments, OTPs and destructive actions are blocked or confirmed locally.</p>
          <p className="meta">Local payload verification · Zero-trust access controls</p>
        </div>
      </section>

      <section className="grid2">
        <div className="card">
          <h3>Browser SHA-256 Verifier</h3>
          <p style={{ marginBottom: 14 }}>
            Check any downloaded APK or model file against the official checksum,
            right here in your browser.
          </p>
          <Sha256Verifier
            expectedSha256={release?.sha256}
            expectedLabel={release ? `Shadow v${release.versionName}` : undefined}
          />
        </div>
        <div className="card">
          <h3>Live Mirror Status</h3>
          {status ? (
            <>
              <p>
                <span className={`dot${status.maintenanceMode ? " amber" : ""}`} />{" "}
                {status.maintenanceMode ? "Maintenance mode — signed reads online" : "API Healthy"}
              </p>
              <p>
                <span className={`dot${healthyMirrors > 0 ? "" : " gray"}`} />{" "}
                {status.mirrors.length > 0
                  ? `${healthyMirrors}/${status.mirrors.length} mirrors healthy · uptime ${
                      status.mirrorUptime !== null
                        ? `${Math.round(status.mirrorUptime * 100)}%` : "—"}`
                  : "Mirror checks run every 15 minutes"}
              </p>
              {status.mirrors.slice(0, 3).map((m) => (
                <p key={m.url} className="meta">
                  <span className={`dot${m.isHealthy ? "" : " red"}`} />{" "}
                  <span className="mono">{new URL(m.url).hostname}</span> · {m.latencyMs}ms
                  {m.supportsRangeRequests ? " · 8x Range" : ""}
                </p>
              ))}
              <p className="meta" style={{ marginTop: 10 }}>
                All mirrors cryptographically signed · <Link href="/status">Full status</Link>
              </p>
            </>
          ) : (
            <p>
              Live status is unavailable right now. The Android app keeps working
              fully offline regardless — <Link href="/status">check the status page</Link>.
            </p>
          )}
        </div>
      </section>
    </div>
  );
}
