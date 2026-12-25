import type {
  AnnouncementDto, AppReleaseDto, ModelCatalogItemDto, PublicKeyDto,
} from "@shadow/shared";

/** Phase 9 API base. Set NEXT_PUBLIC_SHADOW_API_URL in Vercel env vars;
 *  defaults to the production domain. No secrets ever ship to the client. */
export const API_BASE =
  process.env.NEXT_PUBLIC_SHADOW_API_URL?.replace(/\/$/, "") ??
  "https://shadowx-api-bice.vercel.app";

async function getJson<T>(path: string): Promise<T | null> {
  try {
    const res = await fetch(`${API_BASE}${path}`, {
      next: { revalidate: 60 },
      signal: AbortSignal.timeout(8000),
    });
    if (!res.ok) return null;
    return (await res.json()) as T;
  } catch {
    return null;
  }
}

export interface CatalogResponse { models: ModelCatalogItemDto[]; generatedAt: string }
export interface ReleaseResponse { release: AppReleaseDto & { publishedAt: string | null } }
export interface AnnouncementsResponse { announcements: AnnouncementDto[] }
export interface KeysResponse { keys: PublicKeyDto[] }
export interface MirrorStatus {
  url: string; isHealthy: boolean; latencyMs: number;
  supportsRangeRequests: boolean; checkedAt: string;
}
export interface StatusResponse {
  maintenanceMode: boolean; mirrorUptime: number | null; mirrors: MirrorStatus[];
}

export const fetchCatalog = () => getJson<CatalogResponse>("/api/v1/public/catalog");
export const fetchLatestRelease = (channel = "STABLE") =>
  getJson<ReleaseResponse>(`/api/v1/public/releases/latest?channel=${channel}`);
export const fetchAnnouncements = () =>
  getJson<AnnouncementsResponse>("/api/v1/public/announcements");
export const fetchKeys = () => getJson<KeysResponse>("/api/v1/public/keys");
export const fetchStatus = () => getJson<StatusResponse>("/api/v1/public/status");

export function formatBytes(bytes: string | number): string {
  const n = typeof bytes === "string" ? Number(bytes) : bytes;
  if (!Number.isFinite(n) || n <= 0) return "—";
  const units = ["B", "KB", "MB", "GB"];
  let v = n; let i = 0;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i += 1; }
  return `${v.toFixed(v >= 100 ? 0 : 1)} ${units[i]}`;
}
export function shortHash(hash: string): string {
  return hash.length > 20 ? `${hash.slice(0, 10)}…${hash.slice(-8)}` : hash;
}
