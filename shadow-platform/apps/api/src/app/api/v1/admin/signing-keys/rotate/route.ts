import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { encryptWithKeystore, generateSigningKey } from "@/lib/crypto";
import { dispatchAlerts } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Zero-downtime rotation: old ACTIVE -> ROTATING (still served by
 *  /public/keys), new key becomes ACTIVE. SUPER_ADMIN only. */
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "keys:rotate");
  if (!auth.ok) return auth.response;
  if (auth.admin.role !== "SUPER_ADMIN") {
    return apiError(req, "TWO_PERSON_REQUIRED", "key rotation needs SUPER_ADMIN or approved change request");
  }
  await db.signingKey.updateMany({
    where: { status: "ACTIVE" }, data: { status: "ROTATING", rotatedAt: new Date() },
  });
  const key = generateSigningKey();
  const row = await db.signingKey.create({
    data: {
      kid: key.kid, publicKeyBase64: key.publicKeyBase64,
      privateKeyEncrypted: encryptWithKeystore(key.privateKeyPem), status: "ACTIVE",
    },
    select: { id: true, kid: true, publicKeyBase64: true, status: true, createdAt: true },
  });
  await audit(req, auth.admin.sub, "SigningKey.rotate", "SigningKey", row.id);
  await dispatchAlerts("signing_key.rotated", { kid: row.kid });
  return json(req, row, 201);
}
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "audit:read");
  if (!auth.ok) return auth.response;
  const keys = await db.signingKey.findMany({
    orderBy: { createdAt: "desc" },
    select: { id: true, kid: true, publicKeyBase64: true, status: true, createdAt: true, rotatedAt: true },
  });
  return json(req, { keys });
}
