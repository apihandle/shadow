import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";

const Body = z.object({
  status: z.enum(["NEW", "TRIAGED", "RESOLVED", "IGNORED"]),
  reason: z.string().max(1000).default(""),
});

/** Triage a crash fingerprint (audited). */
export async function PATCH(req: NextRequest, ctx: { params: Promise<{ id: string }> }) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  if (auth.admin.role === "VIEWER") {
    return apiError(req, "FORBIDDEN", "crash triage requires a non-VIEWER role");
  }
  const { id } = await ctx.params;
  const parsed = Body.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const before = await db.crashReport.findUnique({ where: { id } });
  if (!before) return apiError(req, "NOT_FOUND", "crash report not found");
  const row = await db.crashReport.update({
    where: { id }, data: { status: parsed.data.status },
  });
  await audit(req, auth.admin.sub, "CrashReport.status", "CrashReport", id,
    parsed.data.reason, before, row);
  return json(req, row);
}
