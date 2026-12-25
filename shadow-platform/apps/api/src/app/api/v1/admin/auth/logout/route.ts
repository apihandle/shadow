import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { sha256Hex } from "@/lib/crypto";
export const dynamic = "force-dynamic";
export async function POST(req: NextRequest) {
  const token = req.cookies.get("shadow_refresh")?.value ?? "";
  if (token) {
    await db.adminSession.updateMany({
      where: { refreshTokenHash: sha256Hex(token), revokedAt: null },
      data: { revokedAt: new Date() },
    });
  }
  const res = json(req, { loggedOut: true });
  res.headers.append("Set-Cookie",
    "shadow_refresh=; HttpOnly; Secure; SameSite=Strict; Path=/api/v1/admin/auth; Max-Age=0");
  return res;
}
