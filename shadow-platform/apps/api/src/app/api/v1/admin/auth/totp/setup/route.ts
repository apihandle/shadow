import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json, readJsonLimited } from "@/lib/http";
import {
  audit, requireAuthenticatedAdmin, newTotpSecret, totpUri, verifyTotpDelta,
} from "@/lib/auth";
import { decryptTotp, encryptTotp } from "@/lib/crypto";
import { totpStep, totpStepAcceptable } from "@/lib/logic";
export const dynamic = "force-dynamic";
/** POST {action:"begin"} -> pending secret + otpauth URI;
 *  {action:"confirm",code} promotes pending -> active.
 *  Every authenticated role may enroll its OWN TOTP (previously
 *  users:read meant only SUPER_ADMIN could). Begin writes only the
 *  pending secret: the working TOTP stays enabled until confirm, so
 *  an abandoned or attacker-started enrollment cannot disable 2FA.
 *  Re-enrollment while enabled requires a current valid code. */
export async function POST(req: NextRequest) {
  const auth = await requireAuthenticatedAdmin(req);
  if (!auth.ok) return auth.response;
  const body = z.object({
    action: z.enum(["begin", "confirm"]),
    code: z.string().regex(/^\d{6}$/).optional(),
    currentCode: z.string().regex(/^\d{6}$/).optional(),
  }).safeParse(await readJsonLimited(req, 4 * 1024));
  if (!body.success) return apiError(req, "VALIDATION_ERROR", "action begin|confirm required");
  const admin = await db.adminUser.findUnique({ where: { id: auth.admin.sub } });
  if (!admin) return apiError(req, "UNAUTHORIZED", "admin not found");
  if (body.data.action === "begin") {
    if (admin.isTotpEnabled) {
      const delta = admin.totpSecretEncrypted && body.data.currentCode
        ? verifyTotpDelta(decryptTotp(admin.totpSecretEncrypted), body.data.currentCode)
        : null;
      if (delta === null
        || !totpStepAcceptable(totpStep(Date.now(), delta), admin.totpLastUsedStep)) {
        return apiError(req, "TOTP_REQUIRED",
          "current totp code required to re-enroll");
      }
    }
    const secret = newTotpSecret();
    await db.adminUser.update({
      where: { id: admin.id },
      data: { totpPendingSecretEncrypted: encryptTotp(secret) },
    });
    return json(req, { secret, otpauthUri: totpUri(admin.email, secret) });
  }
  const pending = admin.totpPendingSecretEncrypted;
  const delta = pending && body.data.code
    ? verifyTotpDelta(decryptTotp(pending), body.data.code)
    : null;
  if (!pending || delta === null) {
    return apiError(req, "VALIDATION_ERROR", "invalid totp code");
  }
  await db.adminUser.update({
    where: { id: admin.id },
    data: {
      totpSecretEncrypted: pending,
      totpPendingSecretEncrypted: null,
      isTotpEnabled: true,
      totpLastUsedStep: totpStep(Date.now(), delta),
    },
  });
  await audit(req, admin.id, "auth.totp_enabled", "AdminUser", admin.id);
  return json(req, { isTotpEnabled: true });
}
