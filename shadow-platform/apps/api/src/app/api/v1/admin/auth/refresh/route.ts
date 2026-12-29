import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, createSession, csrfCookie, issueAccessToken, refreshCookie } from "@/lib/auth";
import { randomToken, sha256Hex } from "@/lib/crypto";
export const dynamic = "force-dynamic";
/** Rotate the refresh token: old session revoked, new one issued. */
export async function POST(req: NextRequest) {
  const token = req.cookies.get("shadow_refresh")?.value ?? "";
  if (!token) return apiError(req, "UNAUTHORIZED", "no refresh cookie");
  const session = await db.adminSession.findUnique({
    where: { refreshTokenHash: sha256Hex(token) }, include: { admin: true },
  });
  if (!session || session.revokedAt || session.expiresAt < new Date() || !session.admin.isActive) {
    return apiError(req, "UNAUTHORIZED", "session expired or revoked");
  }
  await db.adminSession.update({ where: { id: session.id }, data: { revokedAt: new Date() } });
  await audit(req, session.admin.id, "auth.refresh", "AdminUser", session.admin.email);
  const accessToken = await issueAccessToken({
    sub: session.admin.id, email: session.admin.email, role: session.admin.role,
  });
  const refresh = await createSession(session.admin.id, req);
  const csrf = randomToken(24);
  const res = json(req, { accessToken, tokenType: "Bearer", expiresIn: 900, csrfToken: csrf });
  res.headers.append("Set-Cookie", refreshCookie(refresh));
  res.headers.append("Set-Cookie", csrfCookie(csrf));
  return res;
}
