import { SignJWT, jwtVerify } from "jose";
import { hash, verify } from "@node-rs/argon2";
import * as OTPAuth from "otpauth";
import type { NextRequest } from "next/server";
import { hasPermission, type AdminRole, type Permission } from "@shadow/shared";
import { env } from "./env";
import { db } from "./db";
import { apiError, clientIp } from "./http";
import { decryptTotp, randomToken, safeEqual, sha256Hex } from "./crypto";

export const ACCESS_TTL_SECONDS = 15 * 60;
export const REFRESH_TTL_SECONDS = 7 * 24 * 3600;

export async function hashPassword(password: string): Promise<string> {
  return hash(password, { memoryCost: 19456, timeCost: 2, parallelism: 1 });
}
export async function verifyPassword(passwordHash: string, password: string): Promise<boolean> {
  try { return await verify(passwordHash, password); } catch { return false; }
}

export interface AdminClaims { sub: string; email: string; role: AdminRole }
function accessKey() { return new TextEncoder().encode(env().JWT_ACCESS_SECRET); }

export async function issueAccessToken(claims: AdminClaims): Promise<string> {
  return new SignJWT({ email: claims.email, role: claims.role })
    .setProtectedHeader({ alg: "HS256" })
    .setSubject(claims.sub)
    .setIssuedAt()
    .setExpirationTime(`${ACCESS_TTL_SECONDS}s`)
    .sign(accessKey());
}
export async function verifyAccessToken(token: string): Promise<AdminClaims | null> {
  try {
    const { payload } = await jwtVerify(token, accessKey());
    if (!payload.sub || typeof payload.email !== "string" || typeof payload.role !== "string") return null;
    return { sub: payload.sub, email: payload.email, role: payload.role as AdminRole };
  } catch { return null; }
}

/** Rotating refresh token: only its SHA-256 hash is stored. */
export async function createSession(adminId: string, req: NextRequest): Promise<string> {
  const token = randomToken(48);
  await db.adminSession.create({
    data: {
      adminId, refreshTokenHash: sha256Hex(token),
      userAgent: req.headers.get("user-agent") ?? "",
      ipAddress: clientIp(req),
      expiresAt: new Date(Date.now() + REFRESH_TTL_SECONDS * 1000),
    },
  });
  return token;
}
export function refreshCookie(token: string): string {
  return `shadow_refresh=${token}; HttpOnly; Secure; SameSite=Strict; Path=/api/v1/admin/auth; Max-Age=${REFRESH_TTL_SECONDS}`;
}
export function csrfCookie(token: string): string {
  return `shadow_csrf=${token}; Secure; SameSite=Strict; Path=/; Max-Age=${REFRESH_TTL_SECONDS}`;
}
/** Double-submit CSRF check for cookie-authenticated mutations. */
export function csrfOk(req: NextRequest): boolean {
  if (req.headers.get("authorization")) return true; // bearer API clients
  const cookie = req.cookies.get("shadow_csrf")?.value ?? "";
  const header = req.headers.get("x-csrf-token") ?? "";
  return cookie.length > 0 && safeEqual(cookie, header);
}

export function verifyTotp(secretBase32: string, code: string): boolean {
  return verifyTotpDelta(secretBase32, code) !== null;
}
/** validate() delta (-1/0/+1) or null. Callers convert to an absolute
 *  step (logic.totpStep) and require it to exceed the last used step,
 *  so a captured code cannot be replayed inside its window. */
export function verifyTotpDelta(secretBase32: string, code: string): number | null {
  try {
    const totp = new OTPAuth.TOTP({
      issuer: "Shadow", label: "admin", algorithm: "SHA1", digits: 6, period: 30,
      secret: OTPAuth.Secret.fromBase32(secretBase32),
    });
    return totp.validate({ token: code, window: 1 });
  } catch { return null; }
}
export function newTotpSecret(): string {
  return new OTPAuth.Secret({ size: 20 }).base32;
}
export function totpUri(email: string, secretBase32: string): string {
  return new OTPAuth.TOTP({
    issuer: "Shadow", label: email, algorithm: "SHA1", digits: 6, period: 30,
    secret: OTPAuth.Secret.fromBase32(secretBase32),
  }).toString();
}

export type AuthResult =
  | { ok: true; admin: AdminClaims }
  | { ok: false; response: ReturnType<typeof apiError> };

/** Authenticate + authorize an admin request against the RBAC matrix.
 *  permission=null authenticates any active admin (own-account actions
 *  like TOTP enrollment, which every role must be able to do). */
export async function requireAdmin(
  req: NextRequest, permission: Permission | null,
): Promise<AuthResult> {
  const header = req.headers.get("authorization") ?? "";
  const token = header.startsWith("Bearer ") ? header.slice(7) : "";
  const claims = token ? await verifyAccessToken(token) : null;
  if (!claims) return { ok: false, response: apiError(req, "UNAUTHORIZED", "missing or invalid access token") };
  const admin = await db.adminUser.findUnique({ where: { id: claims.sub } });
  if (!admin || !admin.isActive) {
    return { ok: false, response: apiError(req, "UNAUTHORIZED", "admin inactive") };
  }
  if (admin.ipAllowlist.length > 0 && !admin.ipAllowlist.includes(clientIp(req))) {
    return { ok: false, response: apiError(req, "FORBIDDEN", "ip not allowlisted") };
  }
  if (permission !== null && !hasPermission(admin.role, permission)) {
    return { ok: false, response: apiError(req, "FORBIDDEN", `requires ${permission}`) };
  }
  if (req.method !== "GET" && !csrfOk(req)) {
    return { ok: false, response: apiError(req, "FORBIDDEN", "csrf token mismatch") };
  }
  return { ok: true, admin: { sub: admin.id, email: admin.email, role: admin.role } };
}

export async function audit(
  req: NextRequest, adminId: string | null, action: string,
  entityType: string, entityId = "", reason = "",
  beforeJson?: unknown, afterJson?: unknown,
) {
  await db.auditLog.create({
    data: {
      adminId, action, entityType, entityId, reason,
      beforeJson: (beforeJson ?? undefined) as never,
      afterJson: (afterJson ?? undefined) as never,
      ipAddress: clientIp(req),
      requestId: req.headers.get("x-request-id") ?? "",
    },
  });
}
export { decryptTotp };

/** Any active, authenticated admin (no RBAC permission required). */
export async function requireAuthenticatedAdmin(req: NextRequest): Promise<AuthResult> {
  return requireAdmin(req, null);
}
