import type { NextRequest } from "next/server";
import { LoginSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, clientIp, json, rateLimited, readJsonLimited } from "@/lib/http";
import {
  audit, createSession, csrfCookie, decryptTotp, issueAccessToken,
  refreshCookie, verifyPassword, verifyTotpDelta,
} from "@/lib/auth";
import { evaluateLockout, totpStep, totpStepAcceptable } from "@/lib/logic";
import { randomToken } from "@/lib/crypto";
import { loginLimiter } from "@/lib/guards";
export const dynamic = "force-dynamic";

/** Argon2id + mandatory TOTP (when enabled, replay-protected) +
 *  brute-force lockout scoped to (account + IP) and to IP alone —
 *  never to the account globally, so an attacker cannot lock the
 *  owner out from the owner's address — with cooldown capped at 60m.
 *  Issues 15m JWT + rotating refresh cookie + CSRF token. */
export async function POST(req: NextRequest) {
  const parsed = LoginSchema.safeParse(await readJsonLimited(req, 8 * 1024));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", "email and password required");
  const { password, totpCode } = parsed.data;
  const email = parsed.data.email.toLowerCase();
  const ip = clientIp(req);
  const limit = loginLimiter.check(`${ip}:${email}`);
  if (!limit.allowed) return rateLimited(req, limit, "login");
  const admin = await db.adminUser.findFirst({
    where: { email: { equals: email, mode: "insensitive" } },
  });

  const lastSuccess = await db.auditLog.findFirst({
    where: { action: "auth.login", entityId: email }, orderBy: { createdAt: "desc" },
  });
  const since = lastSuccess?.createdAt ?? new Date(Date.now() - 24 * 3600_000);
  const [pairFailures, ipFailures] = await Promise.all([
    db.auditLog.findMany({
      where: {
        action: "auth.login_failed", entityId: email, ipAddress: ip,
        createdAt: { gt: since },
      },
      orderBy: { createdAt: "desc" }, take: 20,
    }),
    db.auditLog.findMany({
      where: {
        action: "auth.login_failed", ipAddress: ip,
        createdAt: { gt: new Date(Date.now() - 60 * 60_000) },
      },
      orderBy: { createdAt: "desc" }, take: 40,
    }),
  ]);
  const pairLock = evaluateLockout({
    failedAttempts: pairFailures.length,
    lastFailureAt: pairFailures[0]?.createdAt ?? null,
    now: new Date(),
  });
  // IP-wide dimension: credential stuffing across accounts from one
  // address locks that address (20 failures/hour), not the accounts.
  const ipLock = ipFailures.length >= 20
    ? evaluateLockout({
        failedAttempts: 5 + Math.floor((ipFailures.length - 20) / 5),
        lastFailureAt: ipFailures[0]?.createdAt ?? null,
        now: new Date(),
      })
    : { locked: false, retryAfterSeconds: 0 };
  const lockout = pairLock.locked ? pairLock : ipLock;
  if (lockout.locked) {
    const res = apiError(req, "LOCKED_OUT", `too many failures; retry in ${lockout.retryAfterSeconds}s`);
    res.headers.set("Retry-After", String(lockout.retryAfterSeconds));
    return res;
  }

  const fail = async (message: string) => {
    await audit(req, admin?.id ?? null, "auth.login_failed", "AdminUser", email);
    return apiError(req, "UNAUTHORIZED", message);
  };
  if (!admin || !admin.isActive) return fail("invalid credentials");
  if (admin.ipAllowlist.length > 0 && !admin.ipAllowlist.includes(ip)) {
    return apiError(req, "FORBIDDEN", "ip not allowlisted");
  }
  if (!(await verifyPassword(admin.passwordHash, password))) return fail("invalid credentials");
  let usedTotpStep: number | null = null;
  if (admin.isTotpEnabled) {
    if (!totpCode) return apiError(req, "TOTP_REQUIRED", "totp code required");
    const delta = admin.totpSecretEncrypted
      ? verifyTotpDelta(decryptTotp(admin.totpSecretEncrypted), totpCode)
      : null;
    if (delta === null) return fail("invalid totp code");
    usedTotpStep = totpStep(Date.now(), delta);
    if (!totpStepAcceptable(usedTotpStep, admin.totpLastUsedStep)) {
      return fail("totp code already used");
    }
  }

  await db.adminUser.update({
    where: { id: admin.id },
    data: {
      lastLoginAt: new Date(),
      ...(usedTotpStep !== null ? { totpLastUsedStep: usedTotpStep } : {}),
    },
  });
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
