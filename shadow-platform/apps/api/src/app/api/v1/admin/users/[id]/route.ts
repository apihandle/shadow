import type { NextRequest } from "next/server";
import { z } from "zod";
import { AdminRole } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
const Patch = z.object({
  role: AdminRole.optional(), isActive: z.boolean().optional(),
  ipAllowlist: z.array(z.string()).optional(), reason: z.string().max(1000).default(""),
});
export async function PUT(req: NextRequest, ctx: { params: Promise<{ id: string }> }) {
  const auth = await requireAdmin(req, "users:write");
  if (!auth.ok) return auth.response;
  const { id } = await ctx.params;
  const parsed = Patch.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const before = await db.adminUser.findUnique({ where: { id } });
  if (!before) return apiError(req, "NOT_FOUND", "user not found");
  if (parsed.data.role && parsed.data.role !== before.role && auth.admin.role !== "SUPER_ADMIN") {
    return apiError(req, "TWO_PERSON_REQUIRED", "role escalation needs SUPER_ADMIN or approved change request");
  }
  const { reason, ...data } = parsed.data;
  const user = await db.adminUser.update({
    where: { id }, data,
    select: { id: true, email: true, role: true, isActive: true, ipAllowlist: true },
  });
  await audit(req, auth.admin.sub, "AdminUser.update", "AdminUser", id, reason,
    { role: before.role, isActive: before.isActive }, user);
  return json(req, user);
}
