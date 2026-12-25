import type { NextRequest } from "next/server";
import { z } from "zod";
import { AdminRole, CursorPageQuery, decodeCursor, paginate } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, hashPassword, requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
const SAFE = {
  id: true, email: true, role: true, isTotpEnabled: true, isActive: true,
  lastLoginAt: true, ipAllowlist: true, createdAt: true,
} as const;
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "users:read");
  if (!auth.ok) return auth.response;
  const q = CursorPageQuery.safeParse(Object.fromEntries(req.nextUrl.searchParams));
  if (!q.success) return apiError(req, "VALIDATION_ERROR", q.error.issues[0].message);
  const rows = await db.adminUser.findMany({
    take: q.data.limit + 1,
    ...(q.data.cursor ? { cursor: { id: decodeCursor(q.data.cursor) }, skip: 1 } : {}),
    orderBy: { createdAt: "desc" }, select: SAFE,
  });
  return json(req, paginate(rows, q.data.limit));
}
const CreateUser = z.object({
  email: z.string().email(), password: z.string().min(12),
  role: AdminRole.default("VIEWER"), ipAllowlist: z.array(z.string()).default([]),
});
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "users:write");
  if (!auth.ok) return auth.response;
  const parsed = CreateUser.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  if (parsed.data.role !== "VIEWER" && auth.admin.role !== "SUPER_ADMIN") {
    return apiError(req, "TWO_PERSON_REQUIRED", "elevated roles need SUPER_ADMIN or approved change request");
  }
  const user = await db.adminUser.create({
    data: {
      email: parsed.data.email, role: parsed.data.role,
      ipAllowlist: parsed.data.ipAllowlist,
      passwordHash: await hashPassword(parsed.data.password),
    },
    select: SAFE,
  });
  await audit(req, auth.admin.sub, "AdminUser.create", "AdminUser", user.id);
  return json(req, user, 201);
}
