import type { ReactNode } from "react";
import Link from "next/link";
import { Inter, JetBrains_Mono } from "next/font/google";
import { fetchLatestRelease } from "@/lib/api";
import "./globals.css";

const inter = Inter({
  subsets: ["latin"], variable: "--font-inter", display: "swap",
});
const jetbrains = JetBrains_Mono({
  subsets: ["latin"], variable: "--font-jetbrains", display: "swap",
});

export const metadata = {
  title: "Nova by Dark Shadow — Offline AI control for Android",
  description:
    "Nova by Dark Shadow — offline AI control for Android. Zero cloud. Zero root. 100% on-device execution with llama.cpp, Vosk voice and Ed25519-signed sync.",
  metadataBase: new URL("https://shadowx-seven.vercel.app"),
};

export default async function RootLayout({ children }: { children: ReactNode }) {
  const release = (await fetchLatestRelease("STABLE"))?.release ?? null;
  return (
    <html lang="en" className={`${inter.variable} ${jetbrains.variable}`}>
      <body>
        <header className="site">
          <div className="wrap nav">
            <Link href="/" className="logo"><span className="logo-mark" />Nova<span className="logo-by">by Dark Shadow</span></Link>
            <nav aria-label="Primary">
              <Link href="/#features">Features</Link>
              <Link href="/models">Models</Link>
              <Link href="/#architecture">Architecture</Link>
              <Link href="/#security">Security</Link>
              <Link href="/docs">Docs</Link>
              <a href="https://github.com/apihandle/shadow">
                GitHub{release && <>{" "}<span className="pill mono">v{release.versionName}</span></>}
              </a>
            </nav>
            <div className="nav-right">
              {release ? (
                <a className="btn-getapk" href={release.apkUrl}>Get APK</a>
              ) : (
                <Link className="btn-getapk" href="/download">Get APK</Link>
              )}
            </div>
          </div>
        </header>
        <main>{children}</main>
        <footer className="site">
          <div className="wrap cols">
            <div style={{ flex: "1 1 260px" }}>
              <div className="logo"><span className="logo-mark" />Nova<span className="logo-by">by Dark Shadow</span></div>
              <p>Offline AI control for Android.<br />Zero cloud. Zero root. 100% on-device.</p>
              {release && (
                <p className="mono small">
                  v{release.versionName} · SHA-256 {release.sha256.slice(0, 16)}…
                </p>
              )}
            </div>
            <div>
              <strong style={{ color: "var(--text)" }}>Product</strong>
              <Link href="/download">Download</Link>
              <Link href="/models">Models</Link>
              <Link href="/compatibility">Compatibility</Link>
              <Link href="/#features">Features</Link>
            </div>
            <div>
              <strong style={{ color: "var(--text)" }}>Resources</strong>
              <Link href="/docs">Docs</Link>
              <Link href="/status">Status</Link>
              <Link href="/support">Support</Link>
              <Link href="/#security">Security</Link>
            </div>
            <div>
              <strong style={{ color: "var(--text)" }}>Source</strong>
              <a href="https://github.com/apihandle/shadow">GitHub repository</a>
              <a href="https://github.com/apihandle/shadow/actions">Android CI</a>
              <a href="https://github.com/apihandle/shadow/releases">Releases</a>
            </div>
          </div>
        </footer>
      </body>
    </html>
  );
}
