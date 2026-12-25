import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { dispatchAlerts } from "@/lib/services";
export const dynamic = "force-dynamic";
const Patch = z.object({
  rolloutPercentage: z.number().int().min(0).max(100).optional(),
  isForceUpdate: z.boolean().optional(),
  isKillSwitched: z.boolean().optional(),
  scheduledPublishAt: z.string().datetime().nullable().optional(),
  publishNow: z.boolean().optional(),
  reason: z.string().max(1000).default(""),
});
/** Rollout / schedule / kill-switch. Kill-switch and force-update are
 *  critical: direct use needs SUPER_ADMIN; others go through the
 *  two-person change-request queue. */
export async function PATCH(req: NextRequest, ctx: { params: Promise<{ id: string }> }) {
  const auth = await requireAdmin(req, "releases:write");
  if (!auth.ok) return auth.response;
  const { id } = await ctx.params;
  const parsed = Patch.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const before = await db.appRelease.findUnique({ where: { id } });
  if (!before) return apiError(req, "NOT_FOUND", "release not found");
  const critical = parsed.data.isKillSwitched === true || parsed.data.isForceUpdate === true;
  if (critical && auth.admin.role !== "SUPER_ADMIN") {
    return apiError(req, "TWO_PERSON_REQUIRED",
      "kill-switch / force-update needs SUPER_ADMIN or an approved change request");
  }
  const { publishNow, reason, scheduledPublishAt, ...rest } = parsed.data;
  const row = await db.appRelease.update({
    where: { id },
    data: {
      ...rest,
      ...(scheduledPublishAt !== undefined
        ? { scheduledPublishAt: scheduledPublishAt ? new Date(scheduledPublishAt) : null } : {}),
      ...(publishNow ? { publishedAt: new Date() } : {}),
    },
  });
  await audit(req, auth.admin.sub, "AppRelease.update", "AppRelease", id, reason, before, row);
  if (row.isKillSwitched) {
    await dispatchAlerts("release.kill_switched", { id, versionName: row.versionName });
  }
  // ISR revalidate webhook for the public web frontend (Phase 10).
  const secret = process.env.WEB_REVALIDATE_SECRET;
  if (secret && publishNow) {
    await fetch("https://shadowx.vercel.app/api/revalidate", {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-revalidate-secret": secret },
      body: JSON.stringify({ path: "/download" }),
      signal: AbortSignal.timeout(5000),
    }).catch(() => undefined);
  }
  return json(req, row);
}
