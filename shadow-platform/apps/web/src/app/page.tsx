import Link from "next/link";
import HeroStage from "@/components/HeroStage";
import Sha256Verifier from "@/components/Sha256Verifier";
import { Reveal, TiltCard } from "@/components/motion";
import {
  fetchAnnouncements, fetchLatestRelease, fetchStatus, formatBytes,
} from "@/lib/api";

export const revalidate = 60;

const icons = {
  gguf: (
    <svg className="card-icon" viewBox="0 0 48 48" fill="none" aria-hidden>
      <defs><linearGradient id="ig1" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0" stopColor="#fafafa" /><stop offset="1" stopColor="#52525b" />
      </linearGradient></defs>
      <path d="M24 6l14 8v16l-14 12L10 30V14l14-8z" stroke="url(#ig1)" strokeWidth="1.8" strokeLinejoin="round" />
      <path d="M24 6v16m0 0l14-8M24 22L10 14m14 8v20" stroke="url(#ig1)" strokeWidth="1.4" opacity=".65" />
      <circle cx="24" cy="22" r="3.2" fill="url(#ig1)" />
      <circle cx="24" cy="6" r="2.4" fill="#fafafa" /><circle cx="38" cy="30" r="2.4" fill="#a1a1aa" />
      <circle cx="10" cy="30" r="2.4" fill="#a1a1aa" />
    </svg>
  ),
  voice: (
    <svg className="card-icon" viewBox="0 0 48 48" fill="none" aria-hidden>
      <defs><linearGradient id="ig2" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0" stopColor="#fafafa" /><stop offset="1" stopColor="#52525b" />
      </linearGradient></defs>
      {[8, 15, 22, 29, 36].map((x, i) => {
        const h = [14, 26, 36, 24, 12][i];
        return <rect key={x} x={x} y={24 - h / 2} width="4.4" height={h} rx="2.2" fill="url(#ig2)" />;
      })}
    </svg>
  ),
  shield: (
    <svg className="card-icon" viewBox="0 0 48 48" fill="none" aria-hidden>
      <defs><linearGradient id="ig3" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0" stopColor="#fafafa" /><stop offset="1" stopColor="#52525b" />
      </linearGradient></defs>
      <path d="M24 4l15 5.6V21c0 10-6.4 17.4-15 22C15.4 38.4 9 31 9 21V9.6L24 4z"
        stroke="url(#ig3)" strokeWidth="1.9" strokeLinejoin="round" />
      <rect x="17.5" y="21" width="13" height="10.5" rx="2.4" fill="url(#ig3)" />
      <path d="M20 21v-3.4a4 4 0 018 0V21" stroke="url(#ig3)" strokeWidth="2.2" />
      <circle cx="24" cy="26.2" r="1.9" fill="#09090b" />
    </svg>
  ),
};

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

      <section className="hero-grid">
        <div className="hero-copy">
          <Reveal>
            <span className="eyebrow">
              Nova by Dark Shadow · Local Architecture{release ? ` · v${release.versionName}` : ""}
            </span>
            <h1 className="display">Offline AI control for Android.</h1>
            <p className="lede">Zero cloud. Zero root. 100% on-device.</p>
            <div className="cta-row">
              {release ? (
                <a className="btn primary" href={release.apkUrl}>
                  ↓ Download APK v{release.versionName}
                </a>
              ) : (
                <Link className="btn primary" href="/download">↓ Download APK</Link>
              )}
              <Link className="btn" href="/compatibility">Check Compatibility</Link>
            </div>
            {release && (
              <p className="hero-meta">
                <span className="dot" /> Verified release · {formatBytes(release.sizeBytes)} ·
                SHA-256 <span className="mono">{release.sha256.slice(0, 16)}…</span>
              </p>
            )}
          </Reveal>
        </div>
        <HeroStage />
      </section>

      <section className="section" id="features" aria-label="Features">
        <div className="grid3" style={{ margin: 0 }}>
          <Reveal delay={0}>
            <TiltCard>
              {icons.gguf}
              <h3>On-Device GGUF Engine</h3>
              <p>Strict local JSON reasoning. The model plans every action on the phone itself — no server round-trip, no account.</p>
              <p className="meta">4-bit quantization · llama.cpp · GBNF grammars</p>
            </TiltCard>
          </Reveal>
          <Reveal delay={0.12}>
            <TiltCard>
              {icons.voice}
              <h3>Offline Vosk Voice</h3>
              <p>English, Hindi &amp; Hinglish in Airplane Mode. Wake word, command capture and transcription never leave the device.</p>
              <p className="meta">Zero-latency STT · Voice-to-action offline pipeline</p>
            </TiltCard>
          </Reveal>
          <Reveal delay={0.24}>
            <TiltCard>
              {icons.shield}
              <h3>Deterministic SafetyGate</h3>
              <p>Cryptographically verified policy protection. Payments, OTPs and destructive actions are blocked or confirmed locally.</p>
              <p className="meta">Local guardrails · Zero telemetry · Hardened sandbox</p>
            </TiltCard>
          </Reveal>
        </div>
      </section>

      <section className="section" id="architecture" aria-label="Architecture">
        <Reveal>
          <div className="section-head">
            <span className="eyebrow">Architecture</span>
            <h2>Everything runs on the phone.</h2>
            <p>
              Voice in, structured action out — the full loop is local. The cloud
              only publishes signed catalogs and releases; it never sees your screen,
              your voice, or your commands.
            </p>
          </div>
        </Reveal>
        <div className="grid3" style={{ margin: 0 }}>
          {[
            ["1 · Listen", "Vosk wake word + command capture at 16 kHz, fully offline in English, Hindi and Hinglish.", "Vosk small · en-IN / en-US / hi"],
            ["2 · Reason", "A quantized GGUF model plans one strict JSON action per step, constrained by a GBNF grammar.", "llama.cpp · Q4_K_M · 15-step cap"],
            ["3 · Act", "Accessibility execution behind SafetyGate, with a monochrome cursor and double-volume kill switch.", "No root · No QUERY_ALL_PACKAGES"],
          ].map(([title, body, meta], i) => (
            <Reveal key={title} delay={i * 0.12}>
              <TiltCard>
                <h3>{title}</h3><p>{body}</p><p className="meta">{meta}</p>
              </TiltCard>
            </Reveal>
          ))}
        </div>
      </section>

      <section className="section" id="security" aria-label="Security">
        <Reveal>
          <div className="section-head">
            <span className="eyebrow">Security</span>
            <h2>Signed, verifiable, local-first.</h2>
            <p>
              Every catalog, release and safety-rule payload is Ed25519-signed by the
              control plane. Verify the APK checksum in your browser before installing.
            </p>
          </div>
        </Reveal>
        <div className="grid2" style={{ margin: 0 }}>
          <Reveal>
            <TiltCard>
              <h3>Browser SHA-256 Verifier</h3>
              <p style={{ marginBottom: 14 }}>
                Check any downloaded APK or model file against the official checksum,
                right here in your browser.
              </p>
              <Sha256Verifier
                expectedSha256={release?.sha256}
                expectedLabel={release ? `Nova v${release.versionName}` : undefined}
              />
            </TiltCard>
          </Reveal>
          <Reveal delay={0.12}>
            <TiltCard>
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
                      : "Mirror checks run on a schedule"}
                  </p>
                  {status.mirrors.slice(0, 3).map((m) => (
                    <p key={m.url} className="meta">
                      <span className={`dot${m.isHealthy ? "" : " red"}`} />{" "}
                      <span className="mono">{new URL(m.url).hostname}</span> · {m.latencyMs}ms
                      {m.supportsRangeRequests ? " · 8x Range" : ""}
                    </p>
                  ))}
                  <p className="meta" style={{ marginTop: 10 }}>
                    All payloads Ed25519-signed · <Link href="/status">Full status</Link>
                  </p>
                </>
              ) : (
                <p>
                  Live status is unavailable right now. The Android app keeps working
                  fully offline regardless — <Link href="/status">check the status page</Link>.
                </p>
              )}
            </TiltCard>
          </Reveal>
        </div>
      </section>
      <div style={{ height: 72 }} />
    </div>
  );
}
