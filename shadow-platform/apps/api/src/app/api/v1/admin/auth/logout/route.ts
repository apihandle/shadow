import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { sha256Hex } from "@/lib/crypto";
import { audit } from "@/lib/auth";
export const dynamic = "force-dynamic";
export async function POST(req: NextRequest) {
  const token = req.cookies.get("shadow_refresh")?.value ?? "";
  if (token) {
    const session = await db.adminSession.findUnique({
      where: { refreshTokenHash: sha256Hex(token) },
      select: { adminId: true, revokedAt: true },
    });
    await db.adminSession.updateMany({
      where: { refreshTokenHash: sha256Hex(token), revokedAt: null },
      data: { revokedAt: new Date() },
    });
    if (session && !session.revokedAt) {
      await audit(req, session.adminId, "auth.logout", "AdminUser", session.adminId);
    }
  }
  const res = json(req, { loggedOut: true });
  res.headers.append("Set-Cookie",
    "shadow_refresh=; HttpOnly; Secure; SameSite=Strict; Path=/api/v1/admin/auth; Max-Age=0");
  return res;
}
