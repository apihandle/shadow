"use client";
import { useCallback, useEffect, useState } from "react";

export const API_BASE =
  process.env.NEXT_PUBLIC_SHADOW_API_URL?.replace(/\/$/, "") ??
  "https://shadowx.vercel.app";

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

export async function api<T = unknown>(
  path: string, init: RequestInit = {},
): Promise<T> {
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
  return { data, error, loading, reload };
}

export interface Page<T> { data: T[]; nextCursor: string | null; hasMore: boolean }
export function formatBytes(bytes: string | number): string {
  const n = typeof bytes === "string" ? Number(bytes) : bytes;
  if (!Number.isFinite(n) || n <= 0) return "—";
  const units = ["B", "KB", "MB", "GB"];
  let v = n; let i = 0;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i += 1; }
  return `${v.toFixed(v >= 100 ? 0 : 1)} ${units[i]}`;
}
