"use client";
import { useCallback, useRef, useState } from "react";

interface Props { expectedSha256?: string; expectedLabel?: string }

/** Offline drag-and-drop SHA-256 verifier. The file never leaves the
 *  browser: hashing uses the Web Crypto API locally. */
export default function Sha256Verifier({ expectedSha256, expectedLabel }: Props) {
  const [drag, setDrag] = useState(false);
  const [busy, setBusy] = useState(false);
  const [fileName, setFileName] = useState("");
  const [hash, setHash] = useState("");
  const [error, setError] = useState("");
  const inputRef = useRef<HTMLInputElement>(null);

  const hashFile = useCallback(async (file: File) => {
    setBusy(true); setError(""); setHash(""); setFileName(file.name);
    try {
      const buffer = await file.arrayBuffer();
      const digest = await crypto.subtle.digest("SHA-256", buffer);
      const hex = [...new Uint8Array(digest)]
        .map((b) => b.toString(16).padStart(2, "0")).join("");
      setHash(hex);
    } catch {
      setError("Could not hash this file in the browser.");
    } finally {
      setBusy(false);
    }
  }, []);

  const matches = expectedSha256 && hash
    ? hash.toLowerCase() === expectedSha256.toLowerCase() : null;

  return (
    <div>
      <div
        className={`dropzone${drag ? " drag" : ""}`}
        role="button" tabIndex={0}
        aria-label="Drop an APK or GGUF file to verify its SHA-256 locally"
        onClick={() => inputRef.current?.click()}
        onKeyDown={(e) => { if (e.key === "Enter") inputRef.current?.click(); }}
        onDragOver={(e) => { e.preventDefault(); setDrag(true); }}
        onDragLeave={() => setDrag(false)}
        onDrop={(e) => {
          e.preventDefault(); setDrag(false);
          const file = e.dataTransfer.files[0];
          if (file) void hashFile(file);
        }}
      >
        {busy ? "Hashing locally…" : "Drop .apk or .gguf to verify locally"}
        <div className="small" style={{ marginTop: 6 }}>
          Zero upload — Web Crypto API, fully offline
        </div>
      </div>
      <input
        ref={inputRef} type="file" hidden
        onChange={(e) => { const f = e.target.files?.[0]; if (f) void hashFile(f); }}
      />
      {fileName && <p className="small" style={{ marginTop: 12 }}>{fileName}</p>}
      {hash && (
        <p className="mono" style={{ marginTop: 8 }}>sha256: {hash}</p>
      )}
      {matches === true && (
        <p className="ok">✓ Verified — matches {expectedLabel ?? "the official checksum"}</p>
      )}
      {matches === false && (
        <p className="bad">✗ Mismatch — this file does not match {expectedLabel ?? "the official checksum"}. Do not install it.</p>
      )}
      {error && <p className="bad">{error}</p>}
    </div>
  );
}
