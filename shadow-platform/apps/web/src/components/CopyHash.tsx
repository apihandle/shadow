"use client";
import { useState } from "react";
export default function CopyHash({ hash }: { hash: string }) {
  const [copied, setCopied] = useState(false);
  return (
    <span>
      <span className="mono">{hash.slice(0, 12)}…{hash.slice(-8)}</span>{" "}
      <button
        className="btn" style={{ padding: "2px 10px", fontSize: "0.78rem" }}
        onClick={async () => {
          await navigator.clipboard.writeText(hash);
          setCopied(true);
          setTimeout(() => setCopied(false), 1600);
        }}
      >
        {copied ? "Copied" : "Copy"}
      </button>
    </span>
  );
}
