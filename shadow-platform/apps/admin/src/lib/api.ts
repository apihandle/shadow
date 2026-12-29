"use client";
import { useCallback, useEffect, useState } from "react";

// Correct Nova API. Env override stays for local/preview backends.
export const API_BASE =
  process.env.NEXT_PUBLIC_SHADOW_API_URL?.replace(/\/$/, "") ??
  "https://shadowx-api-bice.vercel.app";

export interface AdminSession { accessToken: string; email: string; role: string }

export function getSession(): AdminSession | null {
  try {
    const raw = sessionStorage.getItem("shadow-admin-session");
    return raw ? (JSON.parse(raw) as AdminSession) : null;
  } catch { return null; }
}
export function setSession(s: AdminSession | null) {
  if (s) sessionStorage.setItem("shadow-admin-session", JSON.stringify(s));
  else sessionStorage.removeItem("shadow-admin-session");
}

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string) {
    super(message);
  }
}

export async function api<T = unknown>(path: string, init: RequestInit = {}): Promise<T> {
  const session = getSession();
  const res = await fetch(`${API_BASE}${path}`, {
    ...init,
    headers: {
      "Content-Type": "application/json",
      ...(session ? { Authorization: `Bearer ${session.accessToken}` } : {}),
      ...(init.headers ?? {}),
    },
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    throw new ApiError(res.status, data?.error?.code ?? "ERROR",
      data?.error?.message ?? `Request failed (${res.status})`);
  }
  return data as T;
}

/** Try endpoints in order; only fall through on 404/405 (route not built yet). */
export async function apiFirst<T = unknown>(
  attempts: Array<{ path: string; init?: RequestInit }>,
): Promise<T> {
  let last: unknown;
  for (const a of attempts) {
    try { return await api<T>(a.path, a.init); }
    catch (e) {
      last = e;
      if (!(e instanceof ApiError) || (e.status !== 404 && e.status !== 405)) throw e;
    }
  }
  throw last instanceof Error ? last : new Error("Request failed");
}

export function useApi<T>(path: string | null) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(Boolean(path));
  const reload = useCallback(async () => {
    if (!path) return;
    setLoading(true); setError("");
    try { setData(await api<T>(path)); }
    catch (e) { setError(e instanceof Error ? e.message : "Request failed"); }
    finally { setLoading(false); }
  }, [path]);
  useEffect(() => { void reload(); }, [reload]);
  return { data, error, loading, reload, setData };
}

export interface Page<T> { data: T[]; nextCursor: string | null; hasMore: boolean }
export function formatBytes(bytes: string | number | null | undefined): string {
  const n = typeof bytes === "string" ? Number(bytes) : bytes;
  if (n == null || !Number.isFinite(n) || n <= 0) return "—";
  const units = ["B", "KB", "MB", "GB"];
  let v = n; let i = 0;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i += 1; }
  return `${v.toFixed(v >= 100 ? 0 : 1)} ${units[i]}`;
}

/* Defensive shape helpers — backend shapes may still be settling. */
export type Rec = Record<string, unknown>;
export const isRec = (v: unknown): v is Rec =>
  typeof v === "object" && v !== null && !Array.isArray(v);
export function unwrap(v: unknown): unknown {
  if (isRec(v) && ("data" in v || "result" in v)) {
    const inner = v.data ?? v.result;
    if (isRec(inner)) return inner; // paginated {data:[...]} stays as-is
  }
  return v;
}
export function asRec(v: unknown): Rec { const u = unwrap(v); return isRec(u) ? u : {}; }
/** First present value among dotted paths. */
export function pick(v: unknown, ...paths: string[]): unknown {
  const root = asRec(v);
  for (const p of paths) {
    let cur: unknown = root;
    for (const part of p.split(".")) cur = isRec(cur) ? cur[part] : undefined;
    if (cur !== undefined && cur !== null && cur !== "") return cur;
  }
  return undefined;
}
export function asArray(v: unknown): Rec[] {
  if (Array.isArray(v)) return v.filter(isRec);
  const r = asRec(v);
  for (const k of ["data", "items", "rows", "results", "installs", "devices",
    "crashes", "releases", "flags", "env", "checks", "variables"]) {
    if (Array.isArray(r[k])) return (r[k] as unknown[]).filter(isRec);
  }
  return [];
}
export function num(v: unknown): number | null {
  if (typeof v === "number" && Number.isFinite(v)) return v;
  if (typeof v === "string" && v.trim() !== "" && Number.isFinite(Number(v))) return Number(v);
  if (typeof v === "boolean") return v ? 1 : 0;
  return null;
}
export function str(v: unknown): string {
  if (typeof v === "string") return v;
  if (typeof v === "number" || typeof v === "boolean") return String(v);
  return "";
}
export function fmtNum(v: unknown): string {
  const n = num(v);
  return n === null ? "—" : n.toLocaleString("en-IN");
}
export function fmtDate(v: unknown): string {
  const s = str(v);
  if (!s) return "—";
  const d = new Date(s);
  return Number.isNaN(d.getTime()) ? s
    : d.toLocaleString("en-IN", { dateStyle: "medium", timeStyle: "short" });
}
export function downloadFile(name: string, content: string, type = "application/json") {
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([content], { type }));
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}
export function toCsv(rows: Rec[]): string {
  if (!rows.length) return "";
  const keys = [...new Set(rows.flatMap((r) => Object.keys(r)))];
  const esc = (v: unknown) => {
    const s = v == null ? "" : typeof v === "object" ? JSON.stringify(v) : String(v);
    return /[",\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  return [keys.join(","), ...rows.map((r) => keys.map((k) => esc(r[k])).join(","))].join("\n");
}
