import { z } from "zod";

// ---------- Enums (mirror prisma/schema.prisma exactly) ----------
export const AdminRole = z.enum(["SUPER_ADMIN", "RELEASE_MANAGER", "MODERATOR", "VIEWER"]);
export type AdminRole = z.infer<typeof AdminRole>;
export const SigningKeyStatus = z.enum(["ACTIVE", "ROTATING", "REVOKED"]);
export const ChangeActionType = z.enum(["KILL_SWITCH", "FORCE_UPDATE", "ROLE_ESCALATION", "KEY_ROTATION"]);
export const ChangeRequestStatus = z.enum(["PENDING", "APPROVED", "REJECTED", "EXECUTED"]);
export const ModelType = z.enum(["LLM_GGUF", "VOICE_VOSK"]);
export const HardwareProfile = z.enum(["ECO", "BALANCED", "PERFORMANCE"]);
export const ReleaseChannel = z.enum(["STABLE", "BETA", "NIGHTLY"]);
export const SafetyCategory = z.enum(["PAYMENT", "DESTRUCTIVE", "PERMISSION", "CREDENTIAL", "CUSTOM"]);
export const SafetyRiskLevel = z.enum(["BLOCKED", "CONFIRM_REQUIRED"]);
export const SafetyMatchType = z.enum(["KEYWORD", "REGEX", "PACKAGE_NAME"]);
export const SnapshotType = z.enum(["SAFETY_RULES", "FEATURE_FLAGS"]);
export const AnnouncementSeverity = z.enum(["INFO", "WARNING", "CRITICAL"]);
export const AnnouncementSurface = z.enum(["WEB", "ANDROID", "BOTH"]);
export const TelemetryEventType = z.enum(["APP_SYNC", "MODEL_DOWNLOAD", "CRASH_REPORT"]);
export const TicketCategory = z.enum(["BUG", "FEATURE", "SECURITY", "MODEL_REQUEST"]);
export const TicketStatus = z.enum(["OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED"]);
export const TicketPriority = z.enum(["LOW", "MEDIUM", "HIGH", "CRITICAL"]);
export const AlertChannelType = z.enum(["SLACK", "DISCORD", "TELEGRAM", "GENERIC_WEBHOOK"]);

// ---------- BigInt helpers: sizeBytes crosses JSON as a string ----------
export const BigIntString = z
  .string()
  .regex(/^(0|[1-9]\d*)$/, "must be a non-negative integer string")
  .transform((v) => BigInt(v));
export function serializeBigInt(value: bigint): string {
  return value.toString();
}
export function parseBigInt(value: string): bigint {
  return BigIntString.parse(value);
}
/** Recursively convert bigint values to strings for JSON responses. */
export function jsonSafe<T>(value: T): unknown {
  if (typeof value === "bigint") return value.toString();
  if (value instanceof Date) return value.toISOString();
  if (Array.isArray(value)) return value.map(jsonSafe);
  if (value && typeof value === "object") {
    return Object.fromEntries(
      Object.entries(value as Record<string, unknown>).map(([k, v]) => [k, jsonSafe(v)]),
    );
  }
  return value;
}

// ---------- Cursor pagination ----------
export const CursorPageQuery = z.object({
  cursor: z.string().min(1).optional(),
  limit: z.coerce.number().int().min(1).max(100).default(25),
});
export type CursorPageQuery = z.infer<typeof CursorPageQuery>;
export interface CursorPage<T> {
  data: T[];
  nextCursor: string | null;
  hasMore: boolean;
}
export function encodeCursor(id: string): string {
  return Buffer.from(id, "utf8").toString("base64url");
}
export function decodeCursor(cursor: string): string {
  return Buffer.from(cursor, "base64url").toString("utf8");
}
/** Slice a limit+1 result set into a page envelope. */
export function paginate<T extends { id: string }>(rows: T[], limit: number): CursorPage<T> {
  const hasMore = rows.length > limit;
  const data = hasMore ? rows.slice(0, limit) : rows;
  return {
    data,
    hasMore,
    nextCursor: hasMore && data.length > 0 ? encodeCursor(data[data.length - 1].id) : null,
  };
}

// ---------- API errors ----------
export const ApiErrorCode = z.enum([
  "VALIDATION_ERROR", "UNAUTHORIZED", "FORBIDDEN", "NOT_FOUND", "CONFLICT",
  "RATE_LIMITED", "LOCKED_OUT", "MAINTENANCE_MODE", "TOTP_REQUIRED",
  "TWO_PERSON_REQUIRED", "INTERNAL_ERROR",
]);
export type ApiErrorCode = z.infer<typeof ApiErrorCode>;
export interface ApiErrorBody {
  error: { code: ApiErrorCode; message: string; requestId: string };
}

// ---------- RBAC permission matrix ----------
export const Permission = z.enum([
  "models:read", "models:write", "releases:read", "releases:write",
  "releases:kill_switch", "safety:read", "safety:write", "flags:read",
  "flags:write", "announcements:read", "announcements:write",
  "tickets:read", "tickets:write", "users:read", "users:write",
  "audit:read", "analytics:read", "keys:rotate", "maintenance:toggle",
  "change_requests:approve", "alerts:read", "alerts:write",
]);
export type Permission = z.infer<typeof Permission>;
const ALL: Permission[] = Permission.options;
export const RBAC: Record<AdminRole, readonly Permission[]> = {
  SUPER_ADMIN: ALL,
  RELEASE_MANAGER: [
    "models:read", "models:write", "releases:read", "releases:write",
    "safety:read", "flags:read", "flags:write", "announcements:read",
    "announcements:write", "tickets:read", "audit:read", "analytics:read",
    "alerts:read",
  ],
  MODERATOR: [
    "models:read", "releases:read", "safety:read", "safety:write",
    "flags:read", "announcements:read", "announcements:write",
    "tickets:read", "tickets:write", "audit:read", "analytics:read",
  ],
  VIEWER: [
    "models:read", "releases:read", "safety:read", "flags:read",
    "announcements:read", "tickets:read", "analytics:read",
  ],
};
export function hasPermission(role: AdminRole, permission: Permission): boolean {
  return RBAC[role].includes(permission);
}
/** Critical actions that require a second admin (two-person rule). */
export const TWO_PERSON_ACTIONS: readonly ChangeActionType[] = [
  "KILL_SWITCH", "FORCE_UPDATE", "ROLE_ESCALATION", "KEY_ROTATION",
];

// ---------- DTOs ----------
const sha256 = z.string().regex(/^[a-f0-9]{64}$/, "must be lowercase sha256 hex");
export const ModelCatalogItemDto = z.object({
  id: z.string(), slug: z.string(), type: ModelType, name: z.string(),
  quantization: z.string().nullable(), languageCode: z.string().nullable(),
  downloadUrl: z.string().url(), mirrorUrls: z.array(z.string().url()),
  fileName: z.string(), sizeBytes: z.string(), sha256,
  minRamGb: z.number(), recommendedProfile: HardwareProfile,
  isActive: z.boolean(), isFeatured: z.boolean(),
  downloadCount: z.number().int(),
});
export type ModelCatalogItemDto = z.infer<typeof ModelCatalogItemDto>;
export const CreateModelSchema = ModelCatalogItemDto.omit({
  id: true, downloadCount: true,
}).extend({ sizeBytes: BigIntString });
export const AppReleaseDto = z.object({
  id: z.string(), versionName: z.string(), versionCode: z.number().int(),
  channel: ReleaseChannel, apkUrl: z.string().url(), sha256,
  sizeBytes: z.string(), changelogMd: z.string(),
  rolloutPercentage: z.number().int().min(0).max(100),
  minSupportedVersionCode: z.number().int(), isForceUpdate: z.boolean(),
  isKillSwitched: z.boolean(),
});
export const SafetyRuleDto = z.object({
  id: z.string(), name: z.string(), category: SafetyCategory,
  riskLevel: SafetyRiskLevel, matchType: SafetyMatchType,
  pattern: z.string().min(1), isActive: z.boolean(),
  priority: z.number().int(),
});
export const CreateSafetyRuleSchema = SafetyRuleDto.omit({ id: true });
export const FeatureFlagDto = z.object({
  id: z.string(), key: z.string(), description: z.string(),
  isEnabled: z.boolean(), targetChannel: ReleaseChannel.nullable(),
  minVersionCode: z.number().int().nullable(),
  rolloutPercentage: z.number().int().min(0).max(100),
});
export const AnnouncementDto = z.object({
  id: z.string(), title: z.string(), bodyMd: z.string(),
  severity: AnnouncementSeverity, targetSurface: AnnouncementSurface,
  startsAt: z.string(), endsAt: z.string().nullable(), isActive: z.boolean(),
});
export const PublicKeyDto = z.object({
  kid: z.string(), publicKeyBase64: z.string(), status: SigningKeyStatus,
  algorithm: z.literal("Ed25519"),
});
export const TelemetryIngestSchema = z.object({
  appVersionCode: z.number().int().positive(),
  androidApiLevel: z.number().int().min(21).max(40),
  ramTier: HardwareProfile, eventType: TelemetryEventType,
  payloadJson: z.record(z.unknown()).default({}),
});
export const SupportTicketCreateSchema = z.object({
  email: z.string().email(), category: TicketCategory,
  subject: z.string().min(3).max(200), message: z.string().min(10).max(5000),
});
export const LoginSchema = z.object({
  email: z.string().email(), password: z.string().min(1),
  totpCode: z.string().regex(/^\d{6}$/).optional(),
});
export const ChangeRequestCreateSchema = z.object({
  actionType: ChangeActionType, targetEntityId: z.string().min(1),
  payloadJson: z.record(z.unknown()).default({}),
  reason: z.string().min(5).max(1000),
});
export type ChangeActionType = z.infer<typeof ChangeActionType>;
export type AppReleaseDto = z.infer<typeof AppReleaseDto>;
export type SafetyRuleDto = z.infer<typeof SafetyRuleDto>;
export type FeatureFlagDto = z.infer<typeof FeatureFlagDto>;
export type AnnouncementDto = z.infer<typeof AnnouncementDto>;
export type PublicKeyDto = z.infer<typeof PublicKeyDto>;
