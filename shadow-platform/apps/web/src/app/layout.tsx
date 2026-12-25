import type { ReactNode } from "react";
import Link from "next/link";
import "./globals.css";

export const metadata = {
  title: "Shadow — Offline AI control for Android",
  description:
    "Offline AI control for Android. Zero cloud. Zero root. Verified on-device execution with llama.cpp, Vosk voice and Ed25519-signed sync.",
  metadataBase: new URL("https://shadowx.vercel.app"),
};

export default function RootLayout({ children }: { children: ReactNode }) {
  return (
    <html lang="en">
      <body>
        <header className="site">
          <div className="wrap nav">
            <Link href="/" className="logo"><span className="logo-mark" />Shadow</Link>
            <nav aria-label="Primary">
              <Link href="/download">Download</Link>
              <Link href="/models">Models</Link>
              <Link href="/compatibility">Compatibility</Link>
              <Link href="/docs">Docs</Link>
              <Link href="/status">Status</Link>
              <Link href="/support">Support</Link>
            </nav>
            <div className="nav-right">
              <span className="pill"><span className="dot" />Offline Ready</span>
            </div>
          </div>
        </header>
        <main>{children}</main>
        <footer className="site">
          <div className="wrap cols">
            <div style={{ flex: "1 1 260px" }}>
              <div className="logo"><span className="logo-mark" />Shadow</div>
              <p>Offline AI control for Android.<br />Zero cloud. Zero root.</p>
            </div>
            <div>
              <strong style={{ color: "var(--text)" }}>Product</strong>
              <Link href="/download">Download</Link>
              <Link href="/models">Models</Link>
              <Link href="/compatibility">Compatibility</Link>
            </div>
            <div>
              <strong style={{ color: "var(--text)" }}>Resources</strong>
              <Link href="/docs">Docs</Link>
              <Link href="/status">Status</Link>
              <Link href="/support">Support</Link>
            </div>
            <div>
              <strong style={{ color: "var(--text)" }}>Source</strong>
              <a href="https://github.com/apihandle/shadow">GitHub repository</a>
              <a href="https://github.com/apihandle/shadow/actions">Android CI</a>
            </div>
          </div>
        </footer>
      </body>
    </html>
  );
}
