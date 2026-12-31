import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { dispatchAlerts } from "@/lib/services";
import { ReleaseAction, planReleaseAction } from "@/lib/super-admin";
export const dynamic = "force-dynamic";

const Body = z.object({
  action: ReleaseAction,
  rolloutPercentage: z.number().int().min(0).max(100).optional(),
  reason: z.string().max(1000).default(""),
});

/** Release lifecycle: publish / stage / archive / rollback.
 *  Rollback archives newer live releases in the same channel in the
 *  same transaction, so /public/releases/latest serves the target. */
export async function POST(req: NextRequest, ctx: { params: Promise<{ id: string }> }) {
  const auth = await requireAdmin(req, "releases:write");
  if (!auth.ok) return auth.response;
  const { id } = await ctx.params;
  const parsed = Body.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const before = await db.appRelease.findUnique({ where: { id } });
  if (!before) return apiError(req, "NOT_FOUND", "release not found");

  if ((parsed.data.action === "publish" || parsed.data.action === "rollback")
    && (before.isForceUpdate || before.isKillSwitched)
    && auth.admin.role !== "SUPER_ADMIN") {
    return apiError(req, "TWO_PERSON_REQUIRED",
      "publishing a force-update/kill-switched release needs SUPER_ADMIN or an approved change request");
  }
  const plan = planReleaseAction(before, parsed.data.action, {
    rolloutPercentage: parsed.data.rolloutPercentage,
  });
  if (!plan.ok || !plan.data) return apiError(req, "CONFLICT", plan.reason);
  const data = plan.data;

  const row = await db.$transaction(async (tx) => {
    if (plan.archiveOthersAboveVersionCode !== undefined) {
      await tx.appRelease.updateMany({
        where: {
          channel: before.channel,
          versionCode: { gt: plan.archiveOthersAboveVersionCode },
          status: { in: ["PUBLISHED", "STAGED"] },
        },
        data: { status: "ARCHIVED", rolloutPercentage: 0 },
      });
    }
    return tx.appRelease.update({ where: { id }, data });
  });

  await audit(req, auth.admin.sub, `AppRelease.${parsed.data.action}`, "AppRelease", id,
    parsed.data.reason, before, row);
  if (parsed.data.action === "publish" || parsed.data.action === "rollback") {
    await dispatchAlerts("release.published", {
      versionName: row.versionName, action: parsed.data.action,
    });
  }
  return json(req, row);
}
