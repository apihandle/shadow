import { z } from "zod";
export declare const AdminRole: z.ZodEnum<["SUPER_ADMIN", "RELEASE_MANAGER", "MODERATOR", "VIEWER"]>;
export type AdminRole = z.infer<typeof AdminRole>;
export declare const SigningKeyStatus: z.ZodEnum<["ACTIVE", "ROTATING", "REVOKED"]>;
export declare const ChangeActionType: z.ZodEnum<["KILL_SWITCH", "FORCE_UPDATE", "ROLE_ESCALATION", "KEY_ROTATION"]>;
export declare const ChangeRequestStatus: z.ZodEnum<["PENDING", "APPROVED", "REJECTED", "EXECUTED"]>;
export declare const ModelType: z.ZodEnum<["LLM_GGUF", "VOICE_VOSK"]>;
export declare const HardwareProfile: z.ZodEnum<["ECO", "BALANCED", "PERFORMANCE"]>;
export declare const ReleaseChannel: z.ZodEnum<["STABLE", "BETA", "NIGHTLY"]>;
export declare const SafetyCategory: z.ZodEnum<["PAYMENT", "DESTRUCTIVE", "PERMISSION", "CREDENTIAL", "CUSTOM"]>;
export declare const SafetyRiskLevel: z.ZodEnum<["BLOCKED", "CONFIRM_REQUIRED"]>;
export declare const SafetyMatchType: z.ZodEnum<["KEYWORD", "REGEX", "PACKAGE_NAME"]>;
export declare const SnapshotType: z.ZodEnum<["SAFETY_RULES", "FEATURE_FLAGS"]>;
export declare const AnnouncementSeverity: z.ZodEnum<["INFO", "WARNING", "CRITICAL"]>;
export declare const AnnouncementSurface: z.ZodEnum<["WEB", "ANDROID", "BOTH"]>;
export declare const TelemetryEventType: z.ZodEnum<["APP_SYNC", "MODEL_DOWNLOAD", "CRASH_REPORT"]>;
export declare const TicketCategory: z.ZodEnum<["BUG", "FEATURE", "SECURITY", "MODEL_REQUEST"]>;
export declare const TicketStatus: z.ZodEnum<["OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED"]>;
export declare const TicketPriority: z.ZodEnum<["LOW", "MEDIUM", "HIGH", "CRITICAL"]>;
export declare const AlertChannelType: z.ZodEnum<["SLACK", "DISCORD", "TELEGRAM", "GENERIC_WEBHOOK"]>;
export declare const BigIntString: z.ZodEffects<z.ZodString, bigint, string>;
export declare function serializeBigInt(value: bigint): string;
export declare function parseBigInt(value: string): bigint;
/** Recursively convert bigint values to strings for JSON responses. */
export declare function jsonSafe<T>(value: T): unknown;
export declare const CursorPageQuery: z.ZodObject<{
    cursor: z.ZodOptional<z.ZodString>;
    limit: z.ZodDefault<z.ZodNumber>;
}, "strip", z.ZodTypeAny, {
    limit: number;
    cursor?: string | undefined;
}, {
    cursor?: string | undefined;
    limit?: number | undefined;
}>;
export type CursorPageQuery = z.infer<typeof CursorPageQuery>;
export interface CursorPage<T> {
    data: T[];
    nextCursor: string | null;
    hasMore: boolean;
}
export declare function encodeCursor(id: string): string;
export declare function decodeCursor(cursor: string): string;
/** Slice a limit+1 result set into a page envelope. */
export declare function paginate<T extends {
    id: string;
}>(rows: T[], limit: number): CursorPage<T>;
export declare const ApiErrorCode: z.ZodEnum<["VALIDATION_ERROR", "UNAUTHORIZED", "FORBIDDEN", "NOT_FOUND", "CONFLICT", "RATE_LIMITED", "LOCKED_OUT", "MAINTENANCE_MODE", "TOTP_REQUIRED", "TWO_PERSON_REQUIRED", "INTERNAL_ERROR"]>;
export type ApiErrorCode = z.infer<typeof ApiErrorCode>;
export interface ApiErrorBody {
    error: {
        code: ApiErrorCode;
        message: string;
        requestId: string;
    };
}
export declare const Permission: z.ZodEnum<["models:read", "models:write", "releases:read", "releases:write", "releases:kill_switch", "safety:read", "safety:write", "flags:read", "flags:write", "announcements:read", "announcements:write", "tickets:read", "tickets:write", "users:read", "users:write", "audit:read", "analytics:read", "keys:rotate", "maintenance:toggle", "change_requests:approve", "alerts:read", "alerts:write"]>;
export type Permission = z.infer<typeof Permission>;
export declare const RBAC: Record<AdminRole, readonly Permission[]>;
export declare function hasPermission(role: AdminRole, permission: Permission): boolean;
/** Critical actions that require a second admin (two-person rule). */
export declare const TWO_PERSON_ACTIONS: readonly ChangeActionType[];
export declare const ModelCatalogItemDto: z.ZodObject<{
    id: z.ZodString;
    slug: z.ZodString;
    type: z.ZodEnum<["LLM_GGUF", "VOICE_VOSK"]>;
    name: z.ZodString;
    quantization: z.ZodNullable<z.ZodString>;
    languageCode: z.ZodNullable<z.ZodString>;
    downloadUrl: z.ZodString;
    mirrorUrls: z.ZodArray<z.ZodString, "many">;
    fileName: z.ZodString;
    sizeBytes: z.ZodString;
    sha256: z.ZodString;
    minRamGb: z.ZodNumber;
    recommendedProfile: z.ZodEnum<["ECO", "BALANCED", "PERFORMANCE"]>;
    isActive: z.ZodBoolean;
    isFeatured: z.ZodBoolean;
    downloadCount: z.ZodNumber;
}, "strip", z.ZodTypeAny, {
    type: "LLM_GGUF" | "VOICE_VOSK";
    id: string;
    slug: string;
    name: string;
    quantization: string | null;
    languageCode: string | null;
    downloadUrl: string;
    mirrorUrls: string[];
    fileName: string;
    sizeBytes: string;
    sha256: string;
    minRamGb: number;
    recommendedProfile: "ECO" | "BALANCED" | "PERFORMANCE";
    isActive: boolean;
    isFeatured: boolean;
    downloadCount: number;
}, {
    type: "LLM_GGUF" | "VOICE_VOSK";
    id: string;
    slug: string;
    name: string;
    quantization: string | null;
    languageCode: string | null;
    downloadUrl: string;
    mirrorUrls: string[];
    fileName: string;
    sizeBytes: string;
    sha256: string;
    minRamGb: number;
    recommendedProfile: "ECO" | "BALANCED" | "PERFORMANCE";
    isActive: boolean;
    isFeatured: boolean;
    downloadCount: number;
}>;
export type ModelCatalogItemDto = z.infer<typeof ModelCatalogItemDto>;
export declare const CreateModelSchema: z.ZodObject<{
    type: z.ZodEnum<["LLM_GGUF", "VOICE_VOSK"]>;
    slug: z.ZodString;
    name: z.ZodString;
    quantization: z.ZodNullable<z.ZodString>;
    languageCode: z.ZodNullable<z.ZodString>;
    downloadUrl: z.ZodString;
    mirrorUrls: z.ZodArray<z.ZodString, "many">;
    fileName: z.ZodString;
    sha256: z.ZodString;
    minRamGb: z.ZodNumber;
    recommendedProfile: z.ZodEnum<["ECO", "BALANCED", "PERFORMANCE"]>;
    isActive: z.ZodBoolean;
    isFeatured: z.ZodBoolean;
} & {
    sizeBytes: z.ZodEffects<z.ZodString, bigint, string>;
}, "strip", z.ZodTypeAny, {
    type: "LLM_GGUF" | "VOICE_VOSK";
    slug: string;
    name: string;
    quantization: string | null;
    languageCode: string | null;
    downloadUrl: string;
    mirrorUrls: string[];
    fileName: string;
    sizeBytes: bigint;
    sha256: string;
    minRamGb: number;
    recommendedProfile: "ECO" | "BALANCED" | "PERFORMANCE";
    isActive: boolean;
    isFeatured: boolean;
}, {
    type: "LLM_GGUF" | "VOICE_VOSK";
    slug: string;
    name: string;
    quantization: string | null;
    languageCode: string | null;
    downloadUrl: string;
    mirrorUrls: string[];
    fileName: string;
    sizeBytes: string;
    sha256: string;
    minRamGb: number;
    recommendedProfile: "ECO" | "BALANCED" | "PERFORMANCE";
    isActive: boolean;
    isFeatured: boolean;
}>;
export declare const AppReleaseDto: z.ZodObject<{
    id: z.ZodString;
    versionName: z.ZodString;
    versionCode: z.ZodNumber;
    channel: z.ZodEnum<["STABLE", "BETA", "NIGHTLY"]>;
    apkUrl: z.ZodString;
    sha256: z.ZodString;
    sizeBytes: z.ZodString;
    changelogMd: z.ZodString;
    rolloutPercentage: z.ZodNumber;
    minSupportedVersionCode: z.ZodNumber;
    isForceUpdate: z.ZodBoolean;
    isKillSwitched: z.ZodBoolean;
}, "strip", z.ZodTypeAny, {
    id: string;
    sizeBytes: string;
    sha256: string;
    versionName: string;
    versionCode: number;
    channel: "STABLE" | "BETA" | "NIGHTLY";
    apkUrl: string;
    changelogMd: string;
    rolloutPercentage: number;
    minSupportedVersionCode: number;
    isForceUpdate: boolean;
    isKillSwitched: boolean;
}, {
    id: string;
    sizeBytes: string;
    sha256: string;
    versionName: string;
    versionCode: number;
    channel: "STABLE" | "BETA" | "NIGHTLY";
    apkUrl: string;
    changelogMd: string;
    rolloutPercentage: number;
    minSupportedVersionCode: number;
    isForceUpdate: boolean;
    isKillSwitched: boolean;
}>;
export declare const SafetyRuleDto: z.ZodObject<{
    id: z.ZodString;
    name: z.ZodString;
    category: z.ZodEnum<["PAYMENT", "DESTRUCTIVE", "PERMISSION", "CREDENTIAL", "CUSTOM"]>;
    riskLevel: z.ZodEnum<["BLOCKED", "CONFIRM_REQUIRED"]>;
    matchType: z.ZodEnum<["KEYWORD", "REGEX", "PACKAGE_NAME"]>;
    pattern: z.ZodString;
    isActive: z.ZodBoolean;
    priority: z.ZodNumber;
}, "strip", z.ZodTypeAny, {
    id: string;
    name: string;
    isActive: boolean;
    category: "PAYMENT" | "DESTRUCTIVE" | "PERMISSION" | "CREDENTIAL" | "CUSTOM";
    riskLevel: "BLOCKED" | "CONFIRM_REQUIRED";
    matchType: "KEYWORD" | "REGEX" | "PACKAGE_NAME";
    pattern: string;
    priority: number;
}, {
    id: string;
    name: string;
    isActive: boolean;
    category: "PAYMENT" | "DESTRUCTIVE" | "PERMISSION" | "CREDENTIAL" | "CUSTOM";
    riskLevel: "BLOCKED" | "CONFIRM_REQUIRED";
    matchType: "KEYWORD" | "REGEX" | "PACKAGE_NAME";
    pattern: string;
    priority: number;
}>;
export declare const CreateSafetyRuleSchema: z.ZodObject<Omit<{
    id: z.ZodString;
    name: z.ZodString;
    category: z.ZodEnum<["PAYMENT", "DESTRUCTIVE", "PERMISSION", "CREDENTIAL", "CUSTOM"]>;
    riskLevel: z.ZodEnum<["BLOCKED", "CONFIRM_REQUIRED"]>;
    matchType: z.ZodEnum<["KEYWORD", "REGEX", "PACKAGE_NAME"]>;
    pattern: z.ZodString;
    isActive: z.ZodBoolean;
    priority: z.ZodNumber;
}, "id">, "strip", z.ZodTypeAny, {
    name: string;
    isActive: boolean;
    category: "PAYMENT" | "DESTRUCTIVE" | "PERMISSION" | "CREDENTIAL" | "CUSTOM";
    riskLevel: "BLOCKED" | "CONFIRM_REQUIRED";
    matchType: "KEYWORD" | "REGEX" | "PACKAGE_NAME";
    pattern: string;
    priority: number;
}, {
    name: string;
    isActive: boolean;
    category: "PAYMENT" | "DESTRUCTIVE" | "PERMISSION" | "CREDENTIAL" | "CUSTOM";
    riskLevel: "BLOCKED" | "CONFIRM_REQUIRED";
    matchType: "KEYWORD" | "REGEX" | "PACKAGE_NAME";
    pattern: string;
    priority: number;
}>;
export declare const FeatureFlagDto: z.ZodObject<{
    id: z.ZodString;
    key: z.ZodString;
    description: z.ZodString;
    isEnabled: z.ZodBoolean;
    targetChannel: z.ZodNullable<z.ZodEnum<["STABLE", "BETA", "NIGHTLY"]>>;
    minVersionCode: z.ZodNullable<z.ZodNumber>;
    rolloutPercentage: z.ZodNumber;
}, "strip", z.ZodTypeAny, {
    id: string;
    rolloutPercentage: number;
    key: string;
    description: string;
    isEnabled: boolean;
    targetChannel: "STABLE" | "BETA" | "NIGHTLY" | null;
    minVersionCode: number | null;
}, {
    id: string;
    rolloutPercentage: number;
    key: string;
    description: string;
    isEnabled: boolean;
    targetChannel: "STABLE" | "BETA" | "NIGHTLY" | null;
    minVersionCode: number | null;
}>;
export declare const AnnouncementDto: z.ZodObject<{
    id: z.ZodString;
    title: z.ZodString;
    bodyMd: z.ZodString;
    severity: z.ZodEnum<["INFO", "WARNING", "CRITICAL"]>;
    targetSurface: z.ZodEnum<["WEB", "ANDROID", "BOTH"]>;
    startsAt: z.ZodString;
    endsAt: z.ZodNullable<z.ZodString>;
    isActive: z.ZodBoolean;
}, "strip", z.ZodTypeAny, {
    id: string;
    isActive: boolean;
    title: string;
    bodyMd: string;
    severity: "INFO" | "WARNING" | "CRITICAL";
    targetSurface: "WEB" | "ANDROID" | "BOTH";
    startsAt: string;
    endsAt: string | null;
}, {
    id: string;
    isActive: boolean;
    title: string;
    bodyMd: string;
    severity: "INFO" | "WARNING" | "CRITICAL";
    targetSurface: "WEB" | "ANDROID" | "BOTH";
    startsAt: string;
    endsAt: string | null;
}>;
export declare const PublicKeyDto: z.ZodObject<{
    kid: z.ZodString;
    publicKeyBase64: z.ZodString;
    status: z.ZodEnum<["ACTIVE", "ROTATING", "REVOKED"]>;
    algorithm: z.ZodLiteral<"Ed25519">;
}, "strip", z.ZodTypeAny, {
    status: "ACTIVE" | "ROTATING" | "REVOKED";
    kid: string;
    publicKeyBase64: string;
    algorithm: "Ed25519";
}, {
    status: "ACTIVE" | "ROTATING" | "REVOKED";
    kid: string;
    publicKeyBase64: string;
    algorithm: "Ed25519";
}>;
export declare const TelemetryIngestSchema: z.ZodObject<{
    appVersionCode: z.ZodNumber;
    androidApiLevel: z.ZodNumber;
    ramTier: z.ZodEnum<["ECO", "BALANCED", "PERFORMANCE"]>;
    eventType: z.ZodEnum<["APP_SYNC", "MODEL_DOWNLOAD", "CRASH_REPORT"]>;
    payloadJson: z.ZodDefault<z.ZodRecord<z.ZodString, z.ZodUnknown>>;
}, "strip", z.ZodTypeAny, {
    appVersionCode: number;
    androidApiLevel: number;
    ramTier: "ECO" | "BALANCED" | "PERFORMANCE";
    eventType: "APP_SYNC" | "MODEL_DOWNLOAD" | "CRASH_REPORT";
    payloadJson: Record<string, unknown>;
}, {
    appVersionCode: number;
    androidApiLevel: number;
    ramTier: "ECO" | "BALANCED" | "PERFORMANCE";
    eventType: "APP_SYNC" | "MODEL_DOWNLOAD" | "CRASH_REPORT";
    payloadJson?: Record<string, unknown> | undefined;
}>;
export declare const SupportTicketCreateSchema: z.ZodObject<{
    email: z.ZodString;
    category: z.ZodEnum<["BUG", "FEATURE", "SECURITY", "MODEL_REQUEST"]>;
    subject: z.ZodString;
    message: z.ZodString;
}, "strip", z.ZodTypeAny, {
    message: string;
    category: "BUG" | "FEATURE" | "SECURITY" | "MODEL_REQUEST";
    email: string;
    subject: string;
}, {
    message: string;
    category: "BUG" | "FEATURE" | "SECURITY" | "MODEL_REQUEST";
    email: string;
    subject: string;
}>;
export declare const LoginSchema: z.ZodObject<{
    email: z.ZodString;
    password: z.ZodString;
    totpCode: z.ZodOptional<z.ZodString>;
}, "strip", z.ZodTypeAny, {
    email: string;
    password: string;
    totpCode?: string | undefined;
}, {
    email: string;
    password: string;
    totpCode?: string | undefined;
}>;
export declare const ChangeRequestCreateSchema: z.ZodObject<{
    actionType: z.ZodEnum<["KILL_SWITCH", "FORCE_UPDATE", "ROLE_ESCALATION", "KEY_ROTATION"]>;
    targetEntityId: z.ZodString;
    payloadJson: z.ZodDefault<z.ZodRecord<z.ZodString, z.ZodUnknown>>;
    reason: z.ZodString;
}, "strip", z.ZodTypeAny, {
    payloadJson: Record<string, unknown>;
    actionType: "KILL_SWITCH" | "FORCE_UPDATE" | "ROLE_ESCALATION" | "KEY_ROTATION";
    targetEntityId: string;
    reason: string;
}, {
    actionType: "KILL_SWITCH" | "FORCE_UPDATE" | "ROLE_ESCALATION" | "KEY_ROTATION";
    targetEntityId: string;
    reason: string;
    payloadJson?: Record<string, unknown> | undefined;
}>;
export type ChangeActionType = z.infer<typeof ChangeActionType>;
export type AppReleaseDto = z.infer<typeof AppReleaseDto>;
export type SafetyRuleDto = z.infer<typeof SafetyRuleDto>;
export type FeatureFlagDto = z.infer<typeof FeatureFlagDto>;
export type AnnouncementDto = z.infer<typeof AnnouncementDto>;
export type PublicKeyDto = z.infer<typeof PublicKeyDto>;
