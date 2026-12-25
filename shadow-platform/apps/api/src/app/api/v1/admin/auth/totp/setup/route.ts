import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin, newTotpSecret, totpUri, verifyTotp } from "@/lib/auth";
import { decryptTotp, encryptTotp } from "@/lib/crypto";
export const dynamic = "force-dynamic";
/** POST {action:"begin"} -> secret + otpauth URI; {action:"confirm",code} enables. */
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "users:read");
  if (!auth.ok) return auth.response;
  const body = z.object({
    action: z.enum(["begin", "confirm"]), code: z.string().regex(/^\d{6}$/).optional(),
  }).safeParse(await req.json().catch(() => null));
  if (!body.success) return apiError(req, "VALIDATION_ERROR", "action begin|confirm required");
  if (body.data.action === "begin") {
    const secret = newTotpSecret();
    await db.adminUser.update({
      where: { id: auth.admin.sub },
      data: { totpSecretEncrypted: encryptTotp(secret), isTotpEnabled: false },
    });
    return json(req, { secret, otpauthUri: totpUri(auth.admin.email, secret) });
  }
  const admin = await db.adminUser.findUnique({ where: { id: auth.admin.sub } });
  if (!admin?.totpSecretEncrypted || !body.data.code ||
      !verifyTotp(decryptTotp(admin.totpSecretEncrypted), body.data.code)) {
    return apiError(req, "VALIDATION_ERROR", "invalid totp code");
  }
  await db.adminUser.update({ where: { id: admin.id }, data: { isTotpEnabled: true } });
  await audit(req, admin.id, "auth.totp_enabled", "AdminUser", admin.id);
  return json(req, { isTotpEnabled: true });
}
