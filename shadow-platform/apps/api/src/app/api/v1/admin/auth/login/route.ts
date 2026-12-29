import type { NextRequest } from "next/server";
import { LoginSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, clientIp, json } from "@/lib/http";
import {
  audit, createSession, csrfCookie, decryptTotp, issueAccessToken,
  refreshCookie, verifyPassword, verifyTotp,
} from "@/lib/auth";
import { evaluateLockout } from "@/lib/logic";
import { randomToken } from "@/lib/crypto";
import { loginLimiter } from "@/lib/guards";
export const dynamic = "force-dynamic";

/** Argon2id + mandatory TOTP (when enabled) + brute-force lockout
 *  (5 failures -> 15m exponential cooldown, counted from the audit log)
 *  + IP allowlist. Issues 15m JWT + rotating refresh cookie + CSRF token. */
export async function POST(req: NextRequest) {
  const parsed = LoginSchema.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", "email and password required");
  const { email, password, totpCode } = parsed.data;
  // Best-effort per-instance brake (10/15m per ip+email) in front of the
  // DB-backed exponential lockout below.
  const limit = loginLimiter.check(`${clientIp(req)}:${email.toLowerCase()}`);
  if (!limit.allowed) {
    const res = apiError(req, "RATE_LIMITED",
      `too many login attempts; retry in ${limit.retryAfterSeconds}s`);
    res.headers.set("Retry-After", String(limit.retryAfterSeconds));
    return res;
  }
  const admin = await db.adminUser.findUnique({ where: { email } });

  const failures = await db.auditLog.findMany({
    where: { action: "auth.login_failed", entityId: email },
    orderBy: { createdAt: "desc" }, take: 20,
  });
  const lastSuccess = await db.auditLog.findFirst({
    where: { action: "auth.login", entityId: email }, orderBy: { createdAt: "desc" },
  });
  const recentFailures = failures.filter(
    (f) => !lastSuccess || f.createdAt > lastSuccess.createdAt,
  );
  const lockout = evaluateLockout({
    failedAttempts: recentFailures.length,
    lastFailureAt: recentFailures[0]?.createdAt ?? null,
    now: new Date(),
  });
  if (lockout.locked) {
    return apiError(req, "LOCKED_OUT", `too many failures; retry in ${lockout.retryAfterSeconds}s`);
  }

  const fail = async (message: string) => {
    await audit(req, admin?.id ?? null, "auth.login_failed", "AdminUser", email);
    return apiError(req, "UNAUTHORIZED", message);
  };
  if (!admin || !admin.isActive) return fail("invalid credentials");
  if (admin.ipAllowlist.length > 0 && !admin.ipAllowlist.includes(clientIp(req))) {
    return apiError(req, "FORBIDDEN", "ip not allowlisted");
  }
  if (!(await verifyPassword(admin.passwordHash, password))) return fail("invalid credentials");
  if (admin.isTotpEnabled) {
    if (!totpCode) return apiError(req, "TOTP_REQUIRED", "totp code required");
    if (!admin.totpSecretEncrypted || !verifyTotp(decryptTotp(admin.totpSecretEncrypted), totpCode)) {
      return fail("invalid totp code");
    }
  }

  await db.adminUser.update({ where: { id: admin.id }, data: { lastLoginAt: new Date() } });
  await audit(req, admin.id, "auth.login", "AdminUser", email);
  const accessToken = await issueAccessToken({ sub: admin.id, email: admin.email, role: admin.role });
  const refresh = await createSession(admin.id, req);
  const csrf = randomToken(24);
  const res = json(req, {
    accessToken, tokenType: "Bearer", expiresIn: 900,
    admin: { id: admin.id, email: admin.email, role: admin.role, isTotpEnabled: admin.isTotpEnabled },
    csrfToken: csrf,
  });
  res.headers.append("Set-Cookie", refreshCookie(refresh));
  res.headers.append("Set-Cookie", csrfCookie(csrf));
  return res;
}
