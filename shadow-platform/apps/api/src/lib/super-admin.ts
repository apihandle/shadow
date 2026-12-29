/** Pure Super Admin domain logic: release lifecycle, crash sanitizing /
 *  fingerprinting, GitHub release mapping, announcement targeting, CSV,
 *  env readiness. No DB access here — routes call these.
 *  Unit-tested in src/lib/super-admin.test.ts. */
import { createHash } from "node:crypto";
import { z } from "zod";

// ---------- Release lifecycle ----------

export const ReleaseStatus = z.enum(["DRAFT", "STAGED", "PUBLISHED", "ARCHIVED"]);
export type ReleaseStatus = z.infer<typeof ReleaseStatus>;
export const ReleaseAction = z.enum(["publish", "stage", "archive", "rollback"]);
export type ReleaseAction = z.infer<typeof ReleaseAction>;

export interface ReleaseLike {
  status: ReleaseStatus;
  publishedAt: Date | null;
  rolloutPercentage: number;
  sha256: string;
  apkUrl: string;
  channel: string;
  versionCode: number;
}

export interface ReleaseTransition {
  ok: boolean;
  reason: string;
  /** Fields to write on the target release when ok. */
  data?: {
    status: ReleaseStatus;
    publishedAt: Date | null;
    rolloutPercentage: number;
    scheduledPublishAt: null;
  };
  /** Rollback only: archive other live releases in the channel above target. */
  archiveOthersAboveVersionCode?: number;
}

const SHA256_RE = /^[a-f0-9]{64}$/;

/** Plan a publish/stage/archive/rollback. Publishing requires a real
 *  sha256 + apkUrl so a GitHub-synced draft with unknown digest can never
 *  go live silently. Rollback re-publishes a previously-live release and
 *  archives every newer live release in the same channel. */
export function planReleaseAction(
  release: ReleaseLike,
  action: ReleaseAction,
  opts: { rolloutPercentage?: number; now?: Date } = {},
): ReleaseTransition {
  const now = opts.now ?? new Date();
  const needsArtifact = action === "publish" || action === "stage" || action === "rollback";
  if (needsArtifact && !SHA256_RE.test(release.sha256)) {
    return { ok: false, reason: "release sha256 is missing/invalid; set it before publishing" };
  }
  if (needsArtifact && !release.apkUrl) {
    return { ok: false, reason: "release apkUrl is empty; set it before publishing" };
  }
  switch (action) {
    case "publish": {
      if (release.status === "PUBLISHED") return { ok: false, reason: "already PUBLISHED" };
      const rollout = opts.rolloutPercentage
        ?? (release.rolloutPercentage > 0 ? release.rolloutPercentage : 100);
      return {
        ok: true, reason: "publish",
        data: { status: "PUBLISHED", publishedAt: now, rolloutPercentage: rollout, scheduledPublishAt: null },
      };
    }
    case "stage": {
      if (release.status === "ARCHIVED") return { ok: false, reason: "archived release cannot be staged; publish or rollback instead" };
      const rollout = Math.min(99, Math.max(1, opts.rolloutPercentage ?? 10));
      return {
        ok: true, reason: "stage",
        data: {
          status: "STAGED",
          publishedAt: release.publishedAt ?? now,
          rolloutPercentage: rollout,
          scheduledPublishAt: null,
        },
      };
    }
    case "archive": {
      if (release.status === "ARCHIVED") return { ok: false, reason: "already ARCHIVED" };
      return {
        ok: true, reason: "archive",
        data: {
          status: "ARCHIVED",
          publishedAt: release.publishedAt, // keep history
          rolloutPercentage: 0,
          scheduledPublishAt: null,
        },
      };
    }
    case "rollback": {
      if (!release.publishedAt) {
        return { ok: false, reason: "rollback target was never published" };
      }
      if (release.status === "PUBLISHED" && release.rolloutPercentage >= 100) {
        return { ok: false, reason: "already the live release at 100% rollout" };
      }
      return {
        ok: true, reason: "rollback",
        data: { status: "PUBLISHED", publishedAt: now, rolloutPercentage: 100, scheduledPublishAt: null },
        archiveOthersAboveVersionCode: release.versionCode,
      };
    }
  }
}

/** Derive status for a legacy row (migration backfill mirror). */
export function deriveReleaseStatus(
  publishedAt: Date | null, rolloutPercentage: number,
): ReleaseStatus {
  if (!publishedAt) return "DRAFT";
  return rolloutPercentage > 0 && rolloutPercentage < 100 ? "STAGED" : "PUBLISHED";
}

// ---------- Announcement targeting ----------

export function announcementMatchesVersion(
  a: { targetMinVersionCode: number | null; targetMaxVersionCode: number | null },
  versionCode: number | null,
): boolean {
  if (versionCode === null) return true; // no version given: unfiltered (legacy)
  if (a.targetMinVersionCode !== null && versionCode < a.targetMinVersionCode) return false;
  if (a.targetMaxVersionCode !== null && versionCode > a.targetMaxVersionCode) return false;
  return true;
}

// ---------- Crash sanitizing + fingerprint ----------

/** Strip anything that could be PII or a secret from a crash summary
 *  before storage: emails, URLs (query strings carry tokens), long hex /
 *  base64 blobs, absolute paths, phone-like digit runs. Truncates. */
export function sanitizeCrashSummary(raw: string): string {
  return raw
    .replace(/[\w.+-]+@[\w-]+\.[\w.]+/g, "<email>")
    .replace(/https?:\/\/\S+/g, "<url>")
    .replace(/\b(?:[A-Za-z0-9+/=_-]{32,})\b/g, "<token>")
    .replace(/\b[0-9a-f]{16,}\b/gi, "<hex>")
    .replace(/(?:\/[\w.@-]+){2,}/g, "<path>")
    .replace(/\b\d{7,}\b/g, "<number>")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 500);
}

/** Stable dedupe key: normalized summary with volatile numbers removed,
 *  so the same crash across versions/devices counts once. */
export function crashFingerprint(sanitizedSummary: string): string {
  const normalized = sanitizedSummary
    .toLowerCase()
    .replace(/\d+/g, "#")
    .replace(/[^a-z#<>\s.]/g, " ")
    .replace(/\s+/g, " ")
    .trim();
  return createHash("sha256").update(normalized).digest("hex");
}

// ---------- GitHub release mapping ----------

export interface GithubAsset {
  name: string;
  browser_download_url: string;
  size: number;
  digest?: string | null; // "sha256:<hex>" on newer GitHub API responses
}
export interface GithubRelease {
  tag_name: string;
  name: string | null;
  body: string | null;
  prerelease: boolean;
  draft: boolean;
  published_at: string | null;
  assets: GithubAsset[];
}

export interface MappedGithubRelease {
  tag: string;
  versionName: string;
  versionCode: number | null; // null = cannot determine, needs admin override
  channel: "STABLE" | "BETA";
  apkUrl: string;
  sha256: string; // "" when GitHub gives no digest — publish is blocked until set
  sizeBytes: bigint;
  changelogMd: string;
}

/** versionCode is a small sequential int in this app (not derivable from
 *  semver), so only explicit markers count: tag "v1.5.13+25", asset
 *  "...-vc25.apk" / "versionCode=25", or an admin-supplied override.
 *  Guessing a code would publish a wrong update to real installs. */
export function parseExplicitVersionCode(tag: string, assetName: string): number | null {
  const fromTag = tag.match(/\+(\d+)$/);
  if (fromTag) return Number(fromTag[1]);
  const fromAsset = assetName.match(/(?:versionCode[-_=]?|[-_]vc)(\d+)/i);
  if (fromAsset) return Number(fromAsset[1]);
  return null;
}

export function mapGithubRelease(
  rel: GithubRelease,
  versionCodeOverrides: Record<string, number> = {},
): MappedGithubRelease | { tag: string; skip: string } {
  const apk = rel.assets.find((a) => a.name.toLowerCase().endsWith(".apk"));
  if (!apk) return { tag: rel.tag_name, skip: "no .apk asset" };
  const versionName = rel.tag_name.replace(/^v/i, "").replace(/\+\d+$/, "");
  const digest = apk.digest?.startsWith("sha256:") ? apk.digest.slice(7).toLowerCase() : "";
  return {
    tag: rel.tag_name,
    versionName,
    versionCode: versionCodeOverrides[rel.tag_name]
      ?? parseExplicitVersionCode(rel.tag_name, apk.name),
    channel: rel.prerelease ? "BETA" : "STABLE",
    apkUrl: apk.browser_download_url,
    sha256: SHA256_RE.test(digest) ? digest : "",
    sizeBytes: BigInt(apk.size),
    changelogMd: (rel.body ?? "").slice(0, 20_000),
  };
}

// ---------- CSV ----------

export function csvEscape(value: unknown): string {
  const s = value === null || value === undefined ? "" : String(value);
  return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}
export function toCsv(headers: string[], rows: unknown[][]): string {
  return [headers, ...rows].map((r) => r.map(csvEscape).join(",")).join("\r\n") + "\r\n";
}

// ---------- Env readiness (booleans only, never values) ----------

export const ENV_KEYS = [
  "DATABASE_URL", "DIRECT_URL", "SUPABASE_URL", "SUPABASE_SERVICE_ROLE_KEY",
  "JWT_ACCESS_SECRET", "JWT_REFRESH_SECRET", "TOTP_ENCRYPTION_KEY",
  "KEYSTORE_MASTER_SECRET", "WEB_REVALIDATE_SECRET", "CRON_SECRET",
  "METRICS_BEARER_TOKEN", "CORS_ORIGINS", "GITHUB_TOKEN",
] as const;
const ENV_REQUIRED = new Set<string>([
  "DATABASE_URL", "DIRECT_URL", "JWT_ACCESS_SECRET", "JWT_REFRESH_SECRET",
  "TOTP_ENCRYPTION_KEY", "KEYSTORE_MASTER_SECRET", "WEB_REVALIDATE_SECRET",
  "CRON_SECRET", "METRICS_BEARER_TOKEN",
]);
export function envReadiness(env: Record<string, string | undefined>) {
  const vars = ENV_KEYS.map((key) => ({
    key,
    required: ENV_REQUIRED.has(key),
    present: typeof env[key] === "string" && env[key]!.length > 0,
    // Length floor mirrors env.ts min(32) secrets without revealing values.
    looksValid: typeof env[key] === "string" && env[key]!.length >= 8,
  }));
  return {
    ready: vars.every((v) => !v.required || (v.present && v.looksValid)),
    vars,
  };
}

// ---------- Remote config ----------

export const RemoteConfigSchema = z.object({
  defaultModel: z.string().max(200).default(""),
  duplexBeta: z.boolean().default(false),
  wakeWordEnabled: z.boolean().default(false),
  studyModeEnabled: z.boolean().default(false),
  hudEnabled: z.boolean().default(false),
  screenControlEnabled: z.boolean().default(false),
  safetyEnabled: z.boolean().default(true),
  maintenanceBanner: z.string().max(500).default(""),
  versionRulesJson: z.record(z.unknown()).default({}),
}).strict();
export type RemoteConfigInput = z.infer<typeof RemoteConfigSchema>;
export const REMOTE_CONFIG_DEFAULTS: RemoteConfigInput = RemoteConfigSchema.parse({});
